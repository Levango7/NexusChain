package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.approval.WithdrawalExecutionRecoveryService;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryEntity;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 H2 测试：stale EXECUTING 恢复按执行 marker 分流。
 *
 * <p>不能只靠 mock：三条恢复 UPDATE 的 WHERE 谓词（status / marker / approvalId）
 * 与 {@code updated_at} 阈值共同决定「能不能安全退回」，必须在真实 SQL 上验证。
 * 崩溃残留的行通过 JdbcTemplate 回拨 {@code updated_at} 模拟（JPQL 更新绕过
 * {@code @PreUpdate}，普通 save 无法写入过去时间）。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nexus_wallet_stale_recovery_it;DB_CLOSE_DELAY=-1;"
                + "DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL",
        "nexus.withdrawal.stale-executing-recovery-enabled=false"
})
@ActiveProfiles("test")
class WithdrawalStaleExecutionRecoveryTest {

    private static final LocalDateTime STALE_TIME = LocalDateTime.now().minusMinutes(30);

    @Autowired
    private WithdrawalRequestRepository withdrawalRequestRepository;

    @Autowired
    private WithdrawalExecutionRecoveryService recoveryService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CustodyBalanceRepository custodyBalanceRepository;

    @Autowired
    private CustodyWithdrawalDebitRepository debitRepository;

    @Autowired
    private CustodyLedgerEntryRepository ledgerEntryRepository;

    private final List<String> createdRequestIds = new ArrayList<>();

    @BeforeEach
    void zeroHotBalance() {
        // 恢复出的 UNVERIFIED 会补建扣账意图；HOT=0 保证只留 PENDING intent、
        // 不写 ledger 分录，避免污染其他用例的余额/分录断言。
        CustodyBalanceEntity hot = custodyBalanceRepository.findByTier("HOT").orElseThrow();
        hot.setAsset("NEX");
        hot.setBalance(BigDecimal.ZERO);
        custodyBalanceRepository.save(hot);
    }

    @AfterEach
    void cleanup() {
        for (String requestId : createdRequestIds) {
            debitRepository.findById(requestId).ifPresent(debitRepository::delete);
            ledgerEntryRepository.findByEntryKey("WITHDRAWAL:" + requestId)
                    .ifPresent(ledgerEntryRepository::delete);
            withdrawalRequestRepository.findByRequestId(requestId)
                    .ifPresent(withdrawalRequestRepository::delete);
        }
        createdRequestIds.clear();
    }

    @Test
    @DisplayName("无 marker、无 signingApprovalId：退回 APPROVED（安全重试）")
    void staleWithoutMarkerOrApproval_resetsToApproved() {
        String requestId = insert("WD-stale-plain-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING, null, null, STALE_TIME);

        recoveryService.recoverStaleExecutions();

        WithdrawalRequestEntity recovered = reload(requestId);
        assertEquals(WithdrawalRequest.WithdrawalStatus.APPROVED, recovered.getStatus());
        assertNull(recovered.getRejectionReason());
        assertTrue(recovered.getUpdatedAt().isAfter(STALE_TIME),
                "恢复动作必须刷新 updated_at，否则会被下一轮扫描反复处理");
    }

    @Test
    @DisplayName("无 marker、有 signingApprovalId：退回 AWAITING_APPROVAL（复用既有审批）")
    void staleWithoutMarkerButWithApproval_resetsToAwaiting() {
        String requestId = insert("WD-stale-approval-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING, null,
                "SAP-stale-recovery-0001", STALE_TIME);

        recoveryService.recoverStaleExecutions();

        WithdrawalRequestEntity recovered = reload(requestId);
        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, recovered.getStatus());
        assertEquals("SAP-stale-recovery-0001", recovered.getSigningApprovalId());
        assertNull(recovered.getRejectionReason());
    }

    @Test
    @DisplayName("有执行 marker：落 EXECUTED_UNVERIFIED，绝不退回可重试状态")
    void staleWithMarker_marksExecutedUnverified() {
        // H2 TIMESTAMP 精度到微秒；截到秒，避免 reload 后纳秒差导致相等断言误红。
        LocalDateTime attemptedAt = LocalDateTime.now().minusMinutes(20).withNano(0);
        String requestId = insert("WD-stale-marker-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING, attemptedAt, null, STALE_TIME);

        recoveryService.recoverStaleExecutions();

        WithdrawalRequestEntity recovered = reload(requestId);
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, recovered.getStatus());
        assertNotNull(recovered.getRejectionReason());
        assertTrue(recovered.getRejectionReason().contains("possible prior broadcast"),
                "原因必须说明可能已广播: " + recovered.getRejectionReason());
        assertEquals(attemptedAt, recovered.getSigningExecutionAttemptedAt(),
                "UNVERIFIED 恢复不得清除执行 marker");

        // 可能已广播 ⇒ 必须与正常执行路径一样补建幂等扣账意图（HOT=0 ⇒ PENDING）。
        CustodyWithdrawalDebitEntity debit = debitRepository.findById(requestId).orElseThrow();
        assertEquals(CustodyWithdrawalDebitEntity.STATUS_PENDING, debit.getStatus());
        assertEquals(0, new BigDecimal("12.500").compareTo(debit.getAmount()));
    }

    @Test
    @DisplayName("足额 HOT：恢复 UNVERIFIED 必须真实扣账并写 POSTED 分录")
    void staleWithMarker_debitsHotWhenSufficient() {
        CustodyBalanceEntity hot = custodyBalanceRepository.findByTier("HOT").orElseThrow();
        hot.setAsset("NEX");
        hot.setBalance(new BigDecimal("1000"));
        custodyBalanceRepository.save(hot);

        String requestId = insert("WD-stale-debit-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now().minusMinutes(20).withNano(0), null, STALE_TIME);

        recoveryService.recoverStaleExecutions();

        assertEquals(CustodyWithdrawalDebitEntity.STATUS_DEBITED,
                debitRepository.findById(requestId).orElseThrow().getStatus());
        CustodyLedgerEntryEntity entry = ledgerEntryRepository
                .findByEntryKey("WITHDRAWAL:" + requestId).orElseThrow();
        assertEquals(CustodyLedgerStatus.POSTED, entry.getStatus());
        assertEquals(0, new BigDecimal("-12.500").compareTo(entry.getAmount()));
        assertEquals(0, new BigDecimal("987.498").compareTo(
                custodyBalanceRepository.findByTier("HOT").orElseThrow().getBalance()));
        assertEquals(CustodyLedgerStatus.POSTED, ledgerEntryRepository
                .findByEntryKey("WITHDRAWAL_FEE:" + requestId).orElseThrow().getStatus());
    }

    @Test
    @DisplayName("恢复开关关闭：scheduledRecovery 只告警不改写、不建 debit")
    void scheduledRecoveryDisabledOnlyAlerts() {
        String requestId = insert("WD-stale-disabled-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now().minusMinutes(20).withNano(0), null, STALE_TIME);

        // 测试 profile 未设置 enabled ⇒ @Value 默认 false。
        recoveryService.scheduledRecovery();

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTING, reload(requestId).getStatus());
        assertTrue(debitRepository.findById(requestId).isEmpty());
    }

    @Test
    @DisplayName("marker 与 signingApprovalId 同时存在：仍按 marker 落 UNVERIFIED，保留审批 ID")
    void staleWithMarkerAndApproval_marksExecutedUnverified() {
        String requestId = insert("WD-stale-both-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now().minusMinutes(20).withNano(0),
                "SAP-stale-both-0001", STALE_TIME);

        recoveryService.recoverStaleExecutions();

        WithdrawalRequestEntity recovered = reload(requestId);
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, recovered.getStatus());
        assertEquals("SAP-stale-both-0001", recovered.getSigningApprovalId());
        assertTrue(recovered.getRejectionReason().contains("possible prior broadcast"));
    }

    @Test
    @DisplayName("未超过阈值的 EXECUTING 行不被恢复任务触碰")
    void freshExecuting_isNotTouched() {
        String requestId = insert("WD-stale-fresh-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING, null, null, LocalDateTime.now());

        recoveryService.recoverStaleExecutions();

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTING, reload(requestId).getStatus());
    }

    @Test
    @DisplayName("非 EXECUTING 的旧行不被触碰")
    void oldNonExecutingRow_isNotTouched() {
        String requestId = insert("WD-stale-pending-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.PENDING, null, null, STALE_TIME);

        recoveryService.recoverStaleExecutions();

        assertEquals(WithdrawalRequest.WithdrawalStatus.PENDING, reload(requestId).getStatus());
    }

    @Test
    @DisplayName("抢占 CAS 刷新 updated_at：在执行中的提现不会被恢复任务误判为崩溃残留")
    void claimCasRefreshesUpdatedAt() {
        String requestId = insert("WD-stale-cas-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.APPROVED, null, null, STALE_TIME);

        int claimed = withdrawalRequestRepository.compareAndSetStatus(
                requestId,
                WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now());
        assertEquals(1, claimed);

        WithdrawalRequestEntity claimedRow = reload(requestId);
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTING, claimedRow.getStatus());
        assertTrue(claimedRow.getUpdatedAt().isAfter(STALE_TIME.plusMinutes(20)),
                "抢占必须把 updated_at 刷新到当前时间，实际=" + claimedRow.getUpdatedAt());
    }

    @Test
    @DisplayName("终态行：三条恢复 UPDATE 的 status 谓词必须让它返回 0")
    void terminalRowRecoveryUpdatesReturnZero() {
        // marker 非空，让分支 C 只可能因 status 谓词失败（而非 marker 条件）返回 0。
        String requestId = insert("WD-stale-terminal-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTED,
                LocalDateTime.now().minusMinutes(20).withNano(0), null, STALE_TIME);
        LocalDateTime now = LocalDateTime.now();

        assertEquals(0, withdrawalRequestRepository.recoverStaleExecutingWithoutAttempt(
                requestId, WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, now, now));
        assertEquals(0, withdrawalRequestRepository.recoverStaleExecutingToAwaiting(
                requestId, WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, now, now));
        assertEquals(0, withdrawalRequestRepository.markStaleExecutingUnverified(
                requestId, WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, "must not apply", now, now));
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, reload(requestId).getStatus());
    }

    @Test
    @DisplayName("快照后 marker 被 claim：APPROVED 分支 UPDATE 必须返回 0（不退回可重试）")
    void markerClaimAfterSnapshotBlocksApprovedRecovery() {
        String requestId = insert("WD-stale-race-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING, null, null, STALE_TIME);
        assertEquals(1, withdrawalRequestRepository.claimSigningExecutionAttempt(
                requestId, LocalDateTime.now(), WithdrawalRequest.WithdrawalStatus.EXECUTING));

        assertEquals(0, withdrawalRequestRepository.recoverStaleExecutingWithoutAttempt(
                requestId, WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, LocalDateTime.now(), LocalDateTime.now()));
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTING, reload(requestId).getStatus());
    }

    @Test
    @DisplayName("恢复 UPDATE 必须重新校验 updated_at < cutoff（快照后重新抢占的行不被改写）")
    void recoveryUpdateRechecksStaleness() {
        String requestId = insert("WD-stale-toctou-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING, null, null, STALE_TIME);
        LocalDateTime now = LocalDateTime.now();

        // cutoff 早于该行的 updated_at：stale 谓词不成立 ⇒ 0 行。
        assertEquals(0, withdrawalRequestRepository.recoverStaleExecutingWithoutAttempt(
                requestId, WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, now, STALE_TIME.minusMinutes(10)));
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTING, reload(requestId).getStatus());

        assertEquals(1, withdrawalRequestRepository.recoverStaleExecutingWithoutAttempt(
                requestId, WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, now, now));
        assertEquals(WithdrawalRequest.WithdrawalStatus.APPROVED, reload(requestId).getStatus());
    }

    @Test
    @DisplayName("空字符串 signingApprovalId：应按「无审批」退回 APPROVED，不得永久卡死")
    void blankApprovalIdResetsToApproved() {
        String requestId = insert("WD-stale-blank-" + UUID.randomUUID(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING, null, "", STALE_TIME);

        recoveryService.recoverStaleExecutions();

        assertEquals(WithdrawalRequest.WithdrawalStatus.APPROVED, reload(requestId).getStatus());
    }

    private String insert(String requestId, WithdrawalRequest.WithdrawalStatus status,
                          LocalDateTime attemptedAt, String approvalId, LocalDateTime updatedAt) {
        WithdrawalRequestEntity entity = new WithdrawalRequestEntity();
        entity.setRequestId(requestId);
        entity.setToAddress("0xstaleRecoveryTarget1234567890");
        entity.setAmount(new BigDecimal("12.500"));
        entity.setCurrency("NEX");
        entity.setStatus(status);
        entity.setRequiredApprovers(2);
        entity.setApprovedCount(2);
        entity.setSigningApprovalId(approvalId);
        entity.setSigningExecutionAttemptedAt(attemptedAt);
        withdrawalRequestRepository.save(entity);
        jdbcTemplate.update(
                "UPDATE withdrawal_requests SET updated_at = ? WHERE request_id = ?",
                Timestamp.valueOf(updatedAt), requestId);
        createdRequestIds.add(requestId);
        return requestId;
    }

    private WithdrawalRequestEntity reload(String requestId) {
        return withdrawalRequestRepository.findByRequestId(requestId).orElseThrow();
    }
}
