package org.nexus.gateway.execution;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.nexus.gateway.client.ChainRpcClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 悬挂执行收敛器（R13）。
 *
 * <p>独立调度器扫描 {@link ExecutionAttemptStatus#SUBMITTED} 且
 * {@code next_check_at <= now} 的台账，用 {@link ChainRpcClient#getTransactionStatus}
 * 查询链上状态收敛：</p>
 * <ul>
 *   <li>{@code CONFIRMED} → 置 {@link ExecutionAttemptStatus#CONFIRMED}，清空 {@code next_check_at}；</li>
 *   <li>{@code NOT_FOUND} / {@code PENDING} / 异常 → {@code attempts+1}，
 *       {@code next_check_at = now + min(2^attempts*10s, 600s)}，计 {@code nexus.execution.stuck}；</li>
 *   <li>{@code attempts} 达到 {@code max-checks} → 置 {@link ExecutionAttemptStatus#EXECUTION_UNKNOWN}
 *       并计 {@code nexus.execution.unknown}。该状态<b>非终态</b>：查询异常、超时或长期
 *       未确认都不能证明资金未动，禁止自动重放，交人工核对。</li>
 * </ul>
 *
 * <p><b>只查不发</b>：本类绝不重新广播交易（防双花）；重发由
 * {@link CompensationService}/人工决定。多副本下由 ShedLock 串行化扫描。</p>
 */
@Component
public class ExecutionReconciler {

    private static final Logger log = LoggerFactory.getLogger(ExecutionReconciler.class);

    private final ExecutionAttemptRepository repository;
    private final ChainRpcClient chainRpcClient;
    private final Counter stuckCounter;
    private final Counter unknownCounter;

    /** 单条记录最多查询次数，达到后置 EXECUTION_UNKNOWN（非终态），默认 20。 */
    @Value("${nexus.execution.max-checks:20}")
    private int maxChecks = 20;

    /** 终态台账保留天数，超过后由 {@link #cleanupTerminal()} 单批最多删除 5000 条。 */
    @Value("${nexus.execution.retention-days:30}")
    private int retentionDays = 30;

    /** 仅终态可被清理；PENDING/SUBMITTED 等非终态记录不在删除范围内。 */
    private static final List<ExecutionAttemptStatus> TERMINAL_STATUSES =
            List.of(ExecutionAttemptStatus.CONFIRMED, ExecutionAttemptStatus.FAILED);

    public ExecutionReconciler(ExecutionAttemptRepository repository,
                               ChainRpcClient chainRpcClient,
                               MeterRegistry meterRegistry) {
        this.repository = repository;
        this.chainRpcClient = chainRpcClient;
        this.stuckCounter = Counter.builder("nexus.execution.stuck")
                .description("Total stuck execution checks that were not yet confirmed").register(meterRegistry);
        this.unknownCounter = Counter.builder("nexus.execution.unknown")
                .description("Total execution attempts that reached EXECUTION_UNKNOWN (manual reconciliation required)")
                .register(meterRegistry);
    }

    /**
     * 每 {@code nexus.execution.reconcile-interval-ms}（默认 60s）收敛一批悬挂记录。
     */
    @Scheduled(fixedDelayString = "${nexus.execution.reconcile-interval-ms:60000}")
    @SchedulerLock(name = "executionReconciler", lockAtMostFor = "PT30M", lockAtLeastFor = "PT5S")
    public void reconcile() {
        List<ExecutionAttempt> batch = repository
                .findTop50ByStatusAndNextCheckAtLessThanEqualOrderByNextCheckAtAsc(
                        ExecutionAttemptStatus.SUBMITTED, LocalDateTime.now());
        if (batch.isEmpty()) {
            return;
        }
        int confirmed = 0;
        int stuck = 0;
        int unknown = 0;
        for (ExecutionAttempt attempt : batch) {
            try {
                switch (reconcileOne(attempt)) {
                    case CONFIRMED -> confirmed++;
                    case UNKNOWN -> unknown++;
                    default -> stuck++;
                }
            } catch (RuntimeException e) {
                // 单条异常隔离，不影响同批其他记录
                log.warn("执行台账收敛失败（跳过本条）: key={}, error={}",
                        attempt.getIdempotencyKey(), e.getMessage());
            }
        }
        log.info("执行台账收敛完成: candidates={}, confirmed={}, stuck={}, unknown={}",
                batch.size(), confirmed, stuck, unknown);
    }

    /**
     * 每日清理终态（CONFIRMED/FAILED）且超过保留期的台账（R20）。
     *
     * <p>单次删除上限 5000 条，剩余记录由下一次调度继续清理；ShedLock 保证多副本
     * 下同一轮只有一方执行。</p>
     */
    @Scheduled(cron = "${nexus.execution.cleanup-cron:0 45 3 * * *}")
    @SchedulerLock(name = "executionCleanup", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    @Transactional
    public void cleanupTerminal() {
        int days = Math.max(1, retentionDays);
        LocalDateTime cutoff = LocalDateTime.now().minusDays(days);
        long deleted = repository.deleteByStatusInAndUpdatedAtBefore(TERMINAL_STATUSES, cutoff);
        log.info("执行台账保留清理完成: deleted={}, retentionDays={}, cutoff={}", deleted, days, cutoff);
    }

    private Outcome reconcileOne(ExecutionAttempt attempt) {
        String txHash = attempt.getTxHash();
        Map<String, Object> status = null;
        if (txHash != null && !txHash.isBlank()) {
            try {
                status = chainRpcClient.getTransactionStatus(txHash);
            } catch (RuntimeException e) {
                log.warn("查询链上交易状态异常: key={}, txHash={}, error={}",
                        attempt.getIdempotencyKey(), txHash, e.getMessage());
            }
        }

        if (isConfirmed(status)) {
            attempt.setStatus(ExecutionAttemptStatus.CONFIRMED);
            attempt.setNextCheckAt(null);
            attempt.setLastError(null);
            repository.save(attempt);
            return Outcome.CONFIRMED;
        }

        int attempts = attempt.getAttempts() + 1;
        attempt.setAttempts(attempts);
        String reason = describeFailure(status, txHash);
        stuckCounter.increment();
        if (attempts >= maxChecks) {
            // 查询异常/超时/长期未确认都不能证明「资金未动」：只可落非终态
            // EXECUTION_UNKNOWN，禁止按 FAILED 处理（否则可能触发自动重放/重复出款）。
            attempt.setStatus(ExecutionAttemptStatus.EXECUTION_UNKNOWN);
            attempt.setNextCheckAt(null);
            attempt.setLastError("超过最大查询次数 " + maxChecks
                    + " 仍未确认，结果未知（禁自动重放，需人工核对）: " + reason);
            repository.save(attempt);
            unknownCounter.increment();
            log.warn("执行台账达到最大查询次数，置 EXECUTION_UNKNOWN（需人工核对）: "
                            + "key={}, txHash={}, attempts={}",
                    attempt.getIdempotencyKey(), txHash, attempts);
            return Outcome.UNKNOWN;
        }

        long delaySeconds = Math.min((long) Math.pow(2, attempts) * 10L, 600L);
        attempt.setNextCheckAt(LocalDateTime.now().plusSeconds(delaySeconds));
        attempt.setLastError(reason);
        repository.save(attempt);
        log.debug("执行台账未确认，退避 {}s: key={}, attempts={}",
                delaySeconds, attempt.getIdempotencyKey(), attempts);
        return Outcome.STUCK;
    }

    private static boolean isConfirmed(Map<String, Object> status) {
        if (status == null) {
            return false;
        }
        Object value = status.get("status");
        if (value == null) {
            return false;
        }
        String s = String.valueOf(value);
        return "CONFIRMED".equalsIgnoreCase(s) || "SUCCESS".equalsIgnoreCase(s);
    }

    private static String describeFailure(Map<String, Object> status, String txHash) {
        if (txHash == null || txHash.isBlank()) {
            return "缺少交易哈希";
        }
        if (status == null) {
            return "链上查询无结果/异常";
        }
        Object value = status.get("status");
        return value != null ? "链上状态=" + value : "链上状态缺失";
    }

    /** 单条收敛结果。 */
    private enum Outcome {
        CONFIRMED,
        STUCK,
        UNKNOWN
    }
}