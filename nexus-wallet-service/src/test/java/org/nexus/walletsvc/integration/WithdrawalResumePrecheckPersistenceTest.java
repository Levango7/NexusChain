package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 真实 H2 落库测试：resume 预检拒绝必须把已有 signingApprovalId 的行从
 * EXECUTING 退回 AWAITING_APPROVAL，并清掉执行 marker。
 *
 * <p>不能只靠 mock：首腿的 persistAwaitingApprovalAndClearAttempt 谓词含
 * {@code signingApprovalId IS NULL}，resume 请求必然不匹配。本测试直接执行 SQL，
 * 锁住 resume 专用方法的 WHERE 谓词。</p>
 */
@SpringBootTest
@ActiveProfiles("test")
class WithdrawalResumePrecheckPersistenceTest {

    private static final String APPROVAL_ID = "SAP-resume-persist-0001";

    @Autowired
    private WithdrawalRequestRepository withdrawalRequestRepository;

    private String requestId;

    @BeforeEach
    void insertExecutingWithApproval() {
        requestId = "WD-resume-persist-" + UUID.randomUUID();
        WithdrawalRequestEntity entity = new WithdrawalRequestEntity();
        entity.setRequestId(requestId);
        entity.setToAddress("0xresumePersistTarget1234567890");
        entity.setAmount(new BigDecimal("500.000"));
        entity.setCurrency("NEX");
        entity.setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTING);
        entity.setRequiredApprovers(2);
        entity.setApprovedCount(2);
        entity.setSigningApprovalId(APPROVAL_ID);
        entity.setSigningExecutionAttemptedAt(LocalDateTime.now().minusMinutes(1));
        withdrawalRequestRepository.save(entity);
    }

    @AfterEach
    void cleanup() {
        withdrawalRequestRepository.findByRequestId(requestId)
                .ifPresent(withdrawalRequestRepository::delete);
    }

    @Test
    @DisplayName("已有 signingApprovalId：EXECUTING → AWAITING 且清 marker；重复调用返回 0")
    void resumePrecheckPersistenceMatchesExistingApproval() {
        int legacy = withdrawalRequestRepository.persistAwaitingApprovalAndClearAttempt(
                requestId, APPROVAL_ID,
                WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now());
        assertEquals(0, legacy,
                "首腿方法的谓词是 signingApprovalId IS NULL，不能用于 resume；resume 必须走专用方法");

        int updated = withdrawalRequestRepository.persistAwaitingAfterResumePrecheck(
                requestId, APPROVAL_ID,
                WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now());

        assertEquals(1, updated, "已有 approvalId 的 resume 行必须命中，不能复用首腿的 IS NULL 谓词");
        WithdrawalRequestEntity reloaded = withdrawalRequestRepository.findByRequestId(requestId)
                .orElseThrow();
        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, reloaded.getStatus());
        assertEquals(APPROVAL_ID, reloaded.getSigningApprovalId(), "审批 ID 不得丢失");
        assertNull(reloaded.getSigningExecutionAttemptedAt(), "预检拒绝未广播，marker 必须清空");
        assertNull(reloaded.getRejectionReason());
        assertNotNull(reloaded.getUpdatedAt());

        int second = withdrawalRequestRepository.persistAwaitingAfterResumePrecheck(
                requestId, APPROVAL_ID,
                WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now());
        assertEquals(0, second, "状态已不是 EXECUTING，重复调用不得再次更新");
    }

    @Test
    @DisplayName("approvalId 不匹配：不得覆盖其他审批")
    void resumePrecheckPersistenceRejectsOtherApproval() {
        int updated = withdrawalRequestRepository.persistAwaitingAfterResumePrecheck(
                requestId, "SAP-other-approval",
                WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL,
                WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now());

        assertEquals(0, updated);
        WithdrawalRequestEntity reloaded = withdrawalRequestRepository.findByRequestId(requestId)
                .orElseThrow();
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTING, reloaded.getStatus());
        assertEquals(APPROVAL_ID, reloaded.getSigningApprovalId());
        assertNotNull(reloaded.getSigningExecutionAttemptedAt());
    }
}