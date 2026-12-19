package org.nexus.walletsvc.approval;

import jakarta.annotation.PostConstruct;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.audit.WalletAuditService;
import org.nexus.walletsvc.custody.WithdrawalDebitService;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * stale EXECUTING 恢复（2026-12-06，配套「提现执行改本地三阶段状态机」）。
 *
 * <p>提现执行不再有分布式/外层事务后，进程在阶段2（签名广播）与阶段3（结果落库）
 * 之间崩溃会留下永久 {@code EXECUTING} 行——入口 CAS 只接受 APPROVED/AWAITING，
 * 没有任何代码会再推进它。本任务按执行 marker 分流：</p>
 *
 * <ul>
 *   <li><b>marker 为空、无 signingApprovalId</b> ⇒ 抢占后尚未真正发起签名
 *       ⇒ 退回 {@code APPROVED}，允许安全重试；</li>
 *   <li><b>marker 为空、有 signingApprovalId</b> ⇒ 审批可能仍 OPEN
 *       ⇒ 退回 {@code AWAITING_APPROVAL}，下次走 resume 腿复用既有审批；</li>
 *   <li><b>marker 非空</b> ⇒ 上次可能已广播、只是结果未落库
 *       ⇒ 落非终态 {@code EXECUTED_UNVERIFIED}，同时补建 HOT 扣账意图
 *       （可能已出账，禁止只广播不扣账），<b>绝不</b>自动重放，交人工核对。</li>
 * </ul>
 *
 * <p><b>扫描阈值</b>：{@code compareAndSetStatus} 在抢占时用同一 JVM 时钟刷新
 * {@code updated_at}，因此阈值内的行视为仍在执行。默认 10 分钟；代码强制下限
 * {@code max(60s, 3 × phase2 硬超时)}，环境变量配得过小只会告警并按下限处理。
 * 三条恢复 UPDATE 都带 {@code status=EXECUTING} + marker/approvalId + 快照时
 * {@code updated_at < cutoff} 谓词，多副本/TOCTOU 下同一行只有一个能命中。</p>
 *
 * <p><b>升级安全</b>：默认<b>关闭</b>。升级前可能存在 marker 列上线前的历史
 * EXECUTING 行，无法区分「从未签名」与「已广播但无 marker」；必须先人工清理
 * 历史行，再显式设置 {@code NEX_WALLET_STALE_RECOVERY_ENABLED=true} 开启。</p>
 *
 * <p>恢复动作写审计事件；审计失败不影响恢复结果（旁路）。</p>
 */
@Service
public class WithdrawalExecutionRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(WithdrawalExecutionRecoveryService.class);

    /** 有执行 marker 的 stale 行落 UNVERIFIED 时写入的拒绝原因。 */
    static final String STALE_UNVERIFIED_REASON =
            "stale EXECUTING recovered: signing execution marker present;"
                    + " possible prior broadcast, manual reconciliation required";

    /** 阈值硬下限：60s；且不得小于 3 倍阶段2 硬超时。 */
    private static final long MIN_THRESHOLD_MS = 60_000L;

    /**
     * 默认关闭：升级前历史 EXECUTING 行没有可用的 marker 证据，自动分流可能把
     * 「已广播但无 marker」误判为可重试。上线 runbook 要求先人工清零历史行再开启。
     */
    @Value("${nexus.withdrawal.stale-executing-recovery-enabled:false}")
    private boolean enabled = false;

    @Value("${nexus.withdrawal.stale-executing-threshold-ms:600000}")
    private long staleThresholdMs = 600_000L;

    @Value("${nexus.walletservice.execution.phase2-timeout-seconds:30}")
    private long phase2TimeoutSeconds = 30L;

    /** {@link #initEffectiveThreshold()} 解析出的生效阈值（毫秒）。 */
    private long effectiveThresholdMs;

    private final WithdrawalRequestRepository withdrawalRequestRepository;
    private final WithdrawalDebitService withdrawalDebitService;

    /** 审计（旁路）：恢复动作留痕，失败不影响状态机。 */
    private WalletAuditService walletAuditService;

    @Autowired(required = false)
    public void setWalletAuditService(WalletAuditService walletAuditService) {
        this.walletAuditService = walletAuditService;
    }

    public WithdrawalExecutionRecoveryService(
            WithdrawalRequestRepository withdrawalRequestRepository,
            WithdrawalDebitService withdrawalDebitService) {
        this.withdrawalRequestRepository = withdrawalRequestRepository;
        this.withdrawalDebitService = withdrawalDebitService;
    }

    /**
     * 定时入口。测试 profile 把 initial-delay 设得足够大，避免后台任务与用例竞争；
     * 测试直接调用 {@link #recoverStaleExecutions()}。
     */
    @Scheduled(
            fixedDelayString = "${nexus.withdrawal.stale-recovery-interval-ms:60000}",
            initialDelayString = "${nexus.withdrawal.stale-recovery-initial-delay-ms:180000}")
    public void scheduledRecovery() {
        if (!enabled) {
            // 关闭 = 只告警不自动改写：崩溃残留仍必须对运维可见，否则会被静默积压。
            alertOnly();
            return;
        }
        recoverStaleExecutions();
    }

    /** kill switch 下的只读告警：不修改任何行。 */
    private void alertOnly() {
        long threshold = effectiveThresholdMs();
        LocalDateTime cutoff = LocalDateTime.now().minus(Duration.ofMillis(threshold));
        List<WithdrawalRequestEntity> stale = withdrawalRequestRepository.findStaleByStatus(
                WithdrawalRequest.WithdrawalStatus.EXECUTING, cutoff, PageRequest.of(0, 100));
        if (!stale.isEmpty()) {
            log.error("CRITICAL: {} stale EXECUTING withdrawal(s) detected but automatic recovery"
                            + " is disabled (NEX_WALLET_STALE_RECOVERY_ENABLED=false);"
                            + " manual reconciliation required. firstRequestId={}, updatedAt={}",
                    stale.size(), stale.get(0).getRequestId(), stale.get(0).getUpdatedAt());
        }
    }

    /**
     * 扫描并恢复 stale EXECUTING 行（公开以便测试/运维直接触发）。
     *
     * <p>本方法<b>不检查</b> {@code enabled} 开关：开关只治理 {@link #scheduledRecovery()}
     * 的自动执行；显式调用等于运维确认要立即跑一次（测试也用它绕过定时延迟）。</p>
     *
     * @return 本次实际恢复（状态被本任务改写）的行数
     */
    public int recoverStaleExecutions() {
        long threshold = effectiveThresholdMs();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime cutoff = now.minus(Duration.ofMillis(threshold));
        List<WithdrawalRequestEntity> stale = withdrawalRequestRepository.findStaleByStatus(
                WithdrawalRequest.WithdrawalStatus.EXECUTING, cutoff, PageRequest.of(0, 100));
        if (stale.isEmpty()) {
            return 0;
        }
        int recovered = 0;
        for (WithdrawalRequestEntity row : stale) {
            try {
                recovered += recoverOne(row, now, cutoff);
            } catch (RuntimeException e) {
                // 单行失败不阻塞其余行；下一轮扫描会重试（谓词幂等）。
                log.error("stale EXECUTING recovery failed: requestId={}, error={}",
                        row.getRequestId(), e.getMessage(), e);
            }
        }
        if (recovered > 0) {
            log.warn("stale EXECUTING recovery applied: candidates={}, recovered={}",
                    stale.size(), recovered);
        }
        return recovered;
    }

    private int recoverOne(WithdrawalRequestEntity row, LocalDateTime now, LocalDateTime cutoff) {
        String requestId = row.getRequestId();
        if (row.getSigningExecutionAttemptedAt() != null) {
            int updated = withdrawalRequestRepository.markStaleExecutingUnverified(
                    requestId,
                    WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED,
                    WithdrawalRequest.WithdrawalStatus.EXECUTING,
                    STALE_UNVERIFIED_REASON,
                    now,
                    cutoff);
            if (updated == 1) {
                log.error("CRITICAL: stale EXECUTING with signing attempt marker -> EXECUTED_UNVERIFIED"
                                + " (possible prior broadcast): requestId={}, attemptedAt={}",
                        requestId, row.getSigningExecutionAttemptedAt());
                audit("WITHDRAWAL_STALE_UNVERIFIED", row, STALE_UNVERIFIED_REASON);
                // 可能已出账：与正常执行路径一致，补建幂等 HOT 扣账意图。
                // 余额不足会留 PENDING 由重试任务补做；失败不回滚 UNVERIFIED 状态。
                debitPossiblyBroadcast(row);
            }
            return updated;
        }
        if (row.getSigningApprovalId() != null && !row.getSigningApprovalId().isBlank()) {
            int updated = withdrawalRequestRepository.recoverStaleExecutingToAwaiting(
                    requestId,
                    WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                    WithdrawalRequest.WithdrawalStatus.EXECUTING,
                    now,
                    cutoff);
            if (updated == 1) {
                log.warn("stale EXECUTING without signing attempt -> AWAITING_APPROVAL:"
                        + " requestId={}, approvalId={}", requestId, row.getSigningApprovalId());
                audit("WITHDRAWAL_STALE_REQUEUED", row, "back to AWAITING_APPROVAL");
            }
            return updated;
        }
        int updated = withdrawalRequestRepository.recoverStaleExecutingWithoutAttempt(
                requestId,
                WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                now,
                cutoff);
        if (updated == 1) {
            log.warn("stale EXECUTING before signing -> APPROVED (safe retry): requestId={}",
                    requestId);
            audit("WITHDRAWAL_STALE_REQUEUED", row, "back to APPROVED");
        }
        return updated;
    }

    /**
     * 恢复出的 UNVERIFIED 行必须与正常执行路径一样补扣 HOT：幂等键
     * {@code WITHDRAWAL:<requestId>} 保证重复/并发只扣一次；余额不足留 PENDING。
     */
    private void debitPossiblyBroadcast(WithdrawalRequestEntity row) {
        try {
            String result = withdrawalDebitService.recordAndDebit(
                    row.getRequestId(), row.getAmount(), row.getCurrency());
            if (CustodyWithdrawalDebitEntity.STATUS_PENDING.equals(result)) {
                log.error("CRITICAL: stale-recovered UNVERIFIED withdrawal has no HOT debit"
                                + " (insufficient balance); debit left PENDING: requestId={},"
                                + " amount={}, currency={}",
                        row.getRequestId(), row.getAmount(), row.getCurrency());
                audit("WITHDRAWAL_STALE_DEBIT_PENDING", row, "insufficient custody hot balance");
            } else {
                audit("WITHDRAWAL_STALE_DEBITED", row, "hot debit applied after stale recovery");
            }
        } catch (RuntimeException e) {
            log.error("CRITICAL: stale-recovered UNVERIFIED withdrawal could not be debited;"
                            + " manual reconciliation required: requestId={}",
                    row.getRequestId(), e);
            audit("WITHDRAWAL_STALE_DEBIT_FAILED", row, "error=" + e.getMessage());
        }
    }

    /**
     * 启动时解析一次的生效阈值：配置必须显著大于阶段2 硬超时；配得过小时按安全
     * 下限执行并只告警一次，不静默接受「1 秒也会生效」，也不每轮刷日志。
     */
    @PostConstruct
    void initEffectiveThreshold() {
        long configured = staleThresholdMs > 0 ? staleThresholdMs : 600_000L;
        long floor = Math.max(MIN_THRESHOLD_MS, Math.max(0L, phase2TimeoutSeconds) * 3_000L);
        if (configured < floor) {
            log.error("nexus.withdrawal.stale-executing-threshold-ms={} is below the safety floor"
                            + " {}ms (max(60s, 3x phase2 timeout)); using the floor",
                    configured, floor);
            effectiveThresholdMs = floor;
        } else {
            effectiveThresholdMs = configured;
        }
        log.info("stale EXECUTING recovery configured: enabled={}, effectiveThresholdMs={},"
                        + " phase2TimeoutSeconds={}",
                enabled, effectiveThresholdMs, phase2TimeoutSeconds);
    }

    private long effectiveThresholdMs() {
        if (effectiveThresholdMs > 0) {
            return effectiveThresholdMs;
        }
        // 非 Spring 构造（不应出现）时的保守回退。
        return Math.max(MIN_THRESHOLD_MS,
                Math.max(600_000L, Math.max(0L, phase2TimeoutSeconds) * 3_000L));
    }

    private void audit(String action, WithdrawalRequestEntity row, String detail) {
        if (walletAuditService == null) {
            return;
        }
        try {
            walletAuditService.record(action, row.getRequestId(), row.getToAddress(),
                    row.getAmount(), row.getCurrency(), detail);
        } catch (RuntimeException ignored) {
            // 旁路：审计失败不影响恢复结果
        }
    }
}
