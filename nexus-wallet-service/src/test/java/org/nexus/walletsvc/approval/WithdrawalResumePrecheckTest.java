package org.nexus.walletsvc.approval;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.sdk.signing.ApprovalPolicy;
import org.nexus.sdk.wallet.WalletUtils;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.custody.WithdrawalDebitService;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.WithdrawalApproverRepository;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 回归：resume 路径不得被 HOT 预检提前判 FAILED。
 *
 * <p>提现处于 AWAITING_APPROVAL 时，signing 侧可能已经审批并广播；wallet 必须先查询
 * 审批状态。若在查询前用「HOT 余额不足/币种不支持」把它改成 FAILED，就可能把一笔
 * 已出款的提现判成未执行，人工重提会构成二次出款。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WithdrawalResumePrecheckTest {

    private static final String PLATFORM_WALLET = "0xplatform0000000000000000000000deadbeef";
    private static final String REQ_ID = "WD-resume-precheck-0001";
    private static final String SIGNING_APPROVAL_ID = "SAP-resume-0001";

    @Mock private SigningServiceFeignClient signingServiceClient;
    @Mock private WithdrawalRequestRepository withdrawalRequestRepository;
    @Mock private WithdrawalApproverRepository withdrawalApproverRepository;
    @Mock private ApprovalPolicy approvalPolicy;
    @Mock private WithdrawalDebitService withdrawalDebitService;

    private WithdrawalRequestEntity entity;

    @BeforeEach
    void setUp() {
        entity = new WithdrawalRequestEntity();
        entity.setRequestId(REQ_ID);
        entity.setToAddress("0xrecipient000000000000");
        entity.setAmount(new BigDecimal("50000"));
        entity.setCurrency("NEX");
        entity.setRequiredApprovers(2);
        entity.setApprovedCount(2);
        entity.setStatus(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL);
        entity.setSigningApprovalId(SIGNING_APPROVAL_ID);
        entity.setCreatedAt(LocalDateTime.now());

        when(withdrawalRequestRepository.findByRequestId(REQ_ID))
                .thenAnswer(inv -> Optional.of(entity));
        when(withdrawalRequestRepository.compareAndSetStatus(anyString(), any(), any(), any()))
                .thenAnswer(inv -> {
                    WithdrawalRequest.WithdrawalStatus from = inv.getArgument(1);
                    WithdrawalRequest.WithdrawalStatus to = inv.getArgument(2);
                    if (entity.getStatus() == from) {
                        entity.setStatus(to);
                        return 1;
                    }
                    return 0;
                });
        when(withdrawalRequestRepository.updateExecutionOutcome(
                anyString(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(withdrawalRequestRepository.claimSigningExecutionAttempt(anyString(), any(), any()))
                .thenAnswer(inv -> {
                    if (entity.getSigningExecutionAttemptedAt() == null) {
                        entity.setSigningExecutionAttemptedAt(inv.getArgument(1));
                        return 1;
                    }
                    return 0;
                });
        when(withdrawalRequestRepository.persistAwaitingAfterResumePrecheck(
                anyString(), anyString(), any(), any(), any()))
                .thenAnswer(inv -> {
                    String approvalId = inv.getArgument(1);
                    WithdrawalRequest.WithdrawalStatus expected = inv.getArgument(3);
                    boolean matches = entity.getSigningApprovalId() != null
                            && entity.getSigningApprovalId().equals(approvalId)
                            && entity.getStatus() == expected;
                    if (!matches) {
                        return 0; // 模拟真实 SQL 的 WHERE 不匹配
                    }
                    entity.setStatus(inv.getArgument(2));
                    entity.setSigningExecutionAttemptedAt(null);
                    return 1;
                });
        when(withdrawalRequestRepository.clearSigningExecutionAttempt(anyString()))
                .thenAnswer(inv -> {
                    entity.setSigningExecutionAttemptedAt(null);
                    return 1;
                });
        when(withdrawalApproverRepository.findByRequestId(anyString()))
                .thenReturn(new ArrayList<>(Collections.emptyList()));

        // HOT 账本当前不足；但 signing 侧已 EXECUTED —— 这是本用例的关键冲突。
        when(withdrawalDebitService.isSupportedCurrency("NEX")).thenReturn(true);
        when(withdrawalDebitService.hasSufficientHot(any())).thenReturn(false);
        when(withdrawalDebitService.getHotBalance()).thenReturn(BigDecimal.ZERO);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("EXECUTED"));
    }

    @Test
    @DisplayName("resume 时 HOT 不足但 signing 已 EXECUTED：必须查审批并落 EXECUTED_UNVERIFIED")
    void resumeMustQuerySigningBeforeHotPrecheck() {
        DefaultWithdrawalApprovalService service = new DefaultWithdrawalApprovalService(
                approvalPolicy, signingServiceClient, PLATFORM_WALLET,
                withdrawalRequestRepository, withdrawalApproverRepository);
        service.setWithdrawalDebitService(withdrawalDebitService);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, entity.getStatus(),
                "signing 已执行时不得因 HOT 不足判 FAILED；实际=" + entity.getStatus());
        verify(signingServiceClient).getApprovalStatus(SIGNING_APPROVAL_ID);
        verify(withdrawalDebitService).recordAndDebit(anyString(), any(), anyString());
        verify(signingServiceClient, never()).signTransfer(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("resume 时 signing 仍 APPROVED 且 HOT 不足：不得 executeApproved，保持 AWAITING")
    void resumeApprovedInsufficientHot_staysAwaiting() {
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        DefaultWithdrawalApprovalService service = new DefaultWithdrawalApprovalService(
                approvalPolicy, signingServiceClient, PLATFORM_WALLET,
                withdrawalRequestRepository, withdrawalApproverRepository);
        service.setWithdrawalDebitService(withdrawalDebitService);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, entity.getStatus(),
                "未广播的 OPEN 审批不能因 HOT 不足被判 FAILED；实际=" + entity.getStatus());
        assertNull(entity.getSigningExecutionAttemptedAt(),
                "未发起 executeApproved，marker 必须清掉，补足 HOT 后仍可推进");
        verify(signingServiceClient, never()).executeApproved(anyString());
        verify(withdrawalDebitService, never()).recordAndDebit(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("首腿已有执行尝试标记且 HOT 不足：必须先判 UNVERIFIED，不得判 FAILED")
    void firstLegPriorAttemptInsufficientHot_isUnverified() {
        entity.setStatus(WithdrawalRequest.WithdrawalStatus.APPROVED);
        entity.setSigningApprovalId(null);
        entity.setSigningExecutionAttemptedAt(LocalDateTime.now().minusMinutes(1));
        entity.setToAddress(WalletUtils.pubkeyHashToAddress(
                "aaaa2222deadbeefdeadbeefdeadbeefdeadbeef"));
        DefaultWithdrawalApprovalService service = new DefaultWithdrawalApprovalService(
                approvalPolicy, signingServiceClient, PLATFORM_WALLET,
                withdrawalRequestRepository, withdrawalApproverRepository);
        service.setWithdrawalDebitService(withdrawalDebitService);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, entity.getStatus(),
                "marker 表示上次可能已广播，HOT 不足不能把它压成 FAILED；实际=" + entity.getStatus());
        verify(signingServiceClient, never()).signTransfer(anyString(), anyString(), any());
        verify(withdrawalDebitService).recordAndDebit(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("首腿已有执行尝试标记且 platform-pubkey 缺失：先判 UNVERIFIED，不得判配置错误 FAILED")
    void firstLegPriorAttemptMissingPubkey_isUnverified() {
        entity.setStatus(WithdrawalRequest.WithdrawalStatus.APPROVED);
        entity.setSigningApprovalId(null);
        entity.setSigningExecutionAttemptedAt(LocalDateTime.now().minusMinutes(1));
        entity.setToAddress(WalletUtils.pubkeyHashToAddress(
                "aaaa2222deadbeefdeadbeefdeadbeefdeadbeef"));
        DefaultWithdrawalApprovalService service = new DefaultWithdrawalApprovalService(
                approvalPolicy, signingServiceClient, PLATFORM_WALLET,
                withdrawalRequestRepository, withdrawalApproverRepository);
        service.setWithdrawalDebitService(withdrawalDebitService);
        service.setBusinessApprovalEnabled(true);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, entity.getStatus(),
                "上次可能已广播，配置错误不能把它压成 FAILED；实际=" + entity.getStatus());
        verify(signingServiceClient, never()).signTransfer(anyString(), anyString(), any());
        verify(withdrawalDebitService).recordAndDebit(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("resume 时 signing client 不可用：保持 AWAITING，不得把可能已执行的审批判 FAILED")
    void resumeWithNoSigningClient_staysAwaiting() {
        DefaultWithdrawalApprovalService service = new DefaultWithdrawalApprovalService(
                approvalPolicy, null, PLATFORM_WALLET,
                withdrawalRequestRepository, withdrawalApproverRepository);
        service.setWithdrawalDebitService(withdrawalDebitService);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, entity.getStatus(),
                "无法查询 signing 审批时只能保守等待；实际=" + entity.getStatus());
        verify(withdrawalDebitService, never()).recordAndDebit(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("首腿已有执行尝试标记且 platform-address 缺失：先判 UNVERIFIED，不得判配置错误 FAILED")
    void firstLegPriorAttemptMissingPlatformAddress_isUnverified() {
        entity.setStatus(WithdrawalRequest.WithdrawalStatus.APPROVED);
        entity.setSigningApprovalId(null);
        entity.setSigningExecutionAttemptedAt(LocalDateTime.now().minusMinutes(1));
        entity.setToAddress(WalletUtils.pubkeyHashToAddress(
                "aaaa2222deadbeefdeadbeefdeadbeefdeadbeef"));
        DefaultWithdrawalApprovalService service = new DefaultWithdrawalApprovalService(
                approvalPolicy, signingServiceClient, "",
                withdrawalRequestRepository, withdrawalApproverRepository);
        service.setWithdrawalDebitService(withdrawalDebitService);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, entity.getStatus(),
                "上次可能已广播，平台地址缺失不能把它压成 FAILED；实际=" + entity.getStatus());
        verify(signingServiceClient, never()).signTransfer(anyString(), anyString(), any());
        verify(withdrawalDebitService).recordAndDebit(anyString(), any(), anyString());
    }

    private static Map<String, Object> approvalStatusEnvelope(String status) {
        Map<String, Object> data = new HashMap<>();
        data.put("requestId", SIGNING_APPROVAL_ID);
        data.put("status", status);
        Map<String, Object> envelope = new HashMap<>();
        envelope.put("statusCode", 2000);
        envelope.put("data", data);
        return envelope;
    }
}