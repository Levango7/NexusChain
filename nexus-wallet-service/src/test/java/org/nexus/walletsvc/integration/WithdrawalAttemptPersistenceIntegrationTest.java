package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 防双花 marker 的真实 SQL 语义（H2 + Flyway）。
 *
 * <p>不使用类级 {@code @Transactional}：claim/clear 是 REQUIRES_NEW，必须在
 * 已提交的行上验证 {@code IS NULL} 谓词、定向 UPDATE 不触碰 marker、以及
 * {@code version}/{@code updatedAt} 的维护。</p>
 */
@SpringBootTest
@ActiveProfiles("test")
class WithdrawalAttemptPersistenceIntegrationTest {

    private static final String REQ_ID = "WD-it-attempt-001";

    @Autowired
    private WithdrawalRequestRepository withdrawalRequestRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @AfterEach
    void cleanup() {
        withdrawalRequestRepository.findByRequestId(REQ_ID)
                .ifPresent(withdrawalRequestRepository::delete);
    }

    private void seed() {
        WithdrawalRequestEntity e = new WithdrawalRequestEntity();
        e.setRequestId(REQ_ID);
        e.setToAddress("0xattemptTargetAddr1234567890");
        e.setAmount(new BigDecimal("100.000"));
        e.setCurrency("NEX");
        e.setStatus(WithdrawalRequest.WithdrawalStatus.APPROVED);
        e.setRequiredApprovers(1);
        e.setApprovedCount(1);
        withdrawalRequestRepository.saveAndFlush(e);
    }

    @Test
    @DisplayName("claim 原子：第一次 1、第二次 0；定向更新保留 marker 并递增 version")
    void claimAndTargetedUpdatePreserveMarker() {
        seed();
        assertEquals(1, withdrawalRequestRepository.compareAndSetStatus(
                REQ_ID, WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, LocalDateTime.now()),
                "阶段3 定向更新只允许在本次抢占的 EXECUTING 行上写入");
        LocalDateTime attemptedAt = LocalDateTime.now().minusSeconds(1);

        assertEquals(1, withdrawalRequestRepository.claimSigningExecutionAttempt(
                        REQ_ID, attemptedAt, WithdrawalRequest.WithdrawalStatus.EXECUTING),
                "首次 claim 必须抢到");
        assertEquals(0, withdrawalRequestRepository.claimSigningExecutionAttempt(
                        REQ_ID, LocalDateTime.now(), WithdrawalRequest.WithdrawalStatus.EXECUTING),
                "marker 已存在时第二次 claim 必须失败");

        WithdrawalRequestEntity before = withdrawalRequestRepository.findByRequestId(REQ_ID).orElseThrow();
        assertNotNull(before.getSigningExecutionAttemptedAt());
        Long versionBefore = before.getVersion();

        int updated = withdrawalRequestRepository.updateExecutionOutcome(
                REQ_ID,
                WithdrawalRequest.WithdrawalStatus.EXECUTED,
                "0xattemptTxHash",
                null,
                null,
                LocalDateTime.now(),
                LocalDateTime.now(),
                WithdrawalRequest.WithdrawalStatus.EXECUTING);
        assertEquals(1, updated);

        WithdrawalRequestEntity after = withdrawalRequestRepository.findByRequestId(REQ_ID).orElseThrow();
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, after.getStatus());
        assertEquals("0xattemptTxHash", after.getChainTxHash());
        assertNotNull(after.getSigningExecutionAttemptedAt(),
                "定向 UPDATE 绝不能把阶段2 写入的 marker 覆盖掉");
        assertEquals(versionBefore + 1, after.getVersion(), "批量 UPDATE 必须显式递增 version");

        assertEquals(1, withdrawalRequestRepository.clearSigningExecutionAttempt(REQ_ID));
        assertNull(withdrawalRequestRepository.findByRequestId(REQ_ID).orElseThrow()
                .getSigningExecutionAttemptedAt());
    }

    @Test
    @DisplayName("2001：原子写入 approvalId + AWAITING 并清 marker，version 递增")
    void persistAwaitingApprovalAtomicallyClearsMarker() {
        seed();
        assertEquals(1, withdrawalRequestRepository.compareAndSetStatus(
                REQ_ID, WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, LocalDateTime.now()));
        assertEquals(1, withdrawalRequestRepository.claimSigningExecutionAttempt(
                REQ_ID, LocalDateTime.now(), WithdrawalRequest.WithdrawalStatus.EXECUTING));
        Long versionBefore = withdrawalRequestRepository.findByRequestId(REQ_ID)
                .orElseThrow().getVersion();

        int persisted = withdrawalRequestRepository.persistAwaitingApprovalAndClearAttempt(
                REQ_ID, "SAP-it-001",
                WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now());
        assertEquals(1, persisted);

        WithdrawalRequestEntity after = withdrawalRequestRepository.findByRequestId(REQ_ID).orElseThrow();
        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, after.getStatus());
        assertEquals("SAP-it-001", after.getSigningApprovalId());
        assertNull(after.getSigningExecutionAttemptedAt(),
                "2001 只有审批、没有广播：marker 必须与 approvalId 在同一条 UPDATE 里清掉");
        assertEquals(versionBefore + 1, after.getVersion());

        assertEquals(0, withdrawalRequestRepository.persistAwaitingApprovalAndClearAttempt(
                        REQ_ID, "SAP-it-002",
                        WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                        WithdrawalRequest.WithdrawalStatus.EXECUTING,
                        LocalDateTime.now()),
                "approvalId 已存在时不得再次覆盖");
        assertEquals("SAP-it-001", withdrawalRequestRepository.findByRequestId(REQ_ID)
                .orElseThrow().getSigningApprovalId());
    }

    @Test
    @DisplayName("REQUIRES_NEW：外层回滚后 2001 的 AWAITING+approvalId 仍已提交")
    void persistAwaitingSurvivesOuterTransactionRollback() {
        seed();
        assertEquals(1, withdrawalRequestRepository.compareAndSetStatus(
                REQ_ID, WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, LocalDateTime.now()));
        assertEquals(1, withdrawalRequestRepository.claimSigningExecutionAttempt(
                REQ_ID, LocalDateTime.now(), WithdrawalRequest.WithdrawalStatus.EXECUTING));

        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        outer.executeWithoutResult(status -> {
            assertEquals(1, withdrawalRequestRepository.persistAwaitingApprovalAndClearAttempt(
                    REQ_ID, "SAP-it-rollback",
                    WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                    WithdrawalRequest.WithdrawalStatus.EXECUTING,
                    LocalDateTime.now()));
            status.setRollbackOnly();
        });

        WithdrawalRequestEntity after = withdrawalRequestRepository.findByRequestId(REQ_ID).orElseThrow();
        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, after.getStatus(),
                "2001 的原子落库必须在外层回滚后仍在");
        assertEquals("SAP-it-rollback", after.getSigningApprovalId());
        assertNull(after.getSigningExecutionAttemptedAt());
    }

    @Test
    @DisplayName("claim 状态守卫：APPROVED/AWAITING 行不得取得签名广播权")
    void claimRequiresExecutingStatus() {
        seed(); // APPROVED
        assertEquals(0, withdrawalRequestRepository.claimSigningExecutionAttempt(
                        REQ_ID, LocalDateTime.now(), WithdrawalRequest.WithdrawalStatus.EXECUTING),
                "未 CAS 到 EXECUTING 的行不得取得广播权（旧执行线程可能已被恢复任务退回）");

        assertEquals(1, withdrawalRequestRepository.compareAndSetStatus(
                REQ_ID, WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, LocalDateTime.now()));
        assertEquals(1, withdrawalRequestRepository.claimSigningExecutionAttempt(
                        REQ_ID, LocalDateTime.now(), WithdrawalRequest.WithdrawalStatus.EXECUTING),
                "同一次执行 CAS 到 EXECUTING 后必须可以 claim");
    }

    @Test
    @DisplayName("REQUIRES_NEW：外层事务回滚后 marker 仍然存在")
    void claimSurvivesOuterTransactionRollback() {
        seed();
        assertEquals(1, withdrawalRequestRepository.compareAndSetStatus(
                REQ_ID, WithdrawalRequest.WithdrawalStatus.APPROVED,
                WithdrawalRequest.WithdrawalStatus.EXECUTING, LocalDateTime.now()));
        TransactionTemplate outer = new TransactionTemplate(transactionManager);

        outer.executeWithoutResult(status -> {
            assertEquals(1, withdrawalRequestRepository.claimSigningExecutionAttempt(
                    REQ_ID, LocalDateTime.now(), WithdrawalRequest.WithdrawalStatus.EXECUTING));
            status.setRollbackOnly();
        });

        assertNotNull(withdrawalRequestRepository.findByRequestId(REQ_ID).orElseThrow()
                        .getSigningExecutionAttemptedAt(),
                "claim 必须在外层事务回滚后仍保留；否则三阶段失败/回滚会丢失防双花标记");
    }
}
