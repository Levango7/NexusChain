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
import org.nexus.sdk.wallet.WalletUtils;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.entity.WithdrawalApproverEntity;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.execution.ThreePhaseExecutionTemplate;
import org.nexus.walletsvc.repository.WithdrawalApproverRepository;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.nexus.walletsvc.repository.WhitelistEntryRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V7 防双花用例（打捞自 #280 的设计，板 20261027-1830）。
 *
 * <p>钉住的不变式：</p>
 * <ol>
 *   <li>审批曾尝试执行（{@code signingExecutionAttemptedAt} 非空）且 signing 侧又回到
 *       {@code APPROVED}（TTL 超时从 EXECUTING 回退）⇒ <b>判 EXECUTED_UNVERIFIED 且绝不再次
 *       executeApproved</b>——上次可能已广播只是响应丢失，重试即双花；</li>
 *   <li>signing 明确告知「本次未动账」（仅 5000 审批未通过）⇒ 清空标记，
 *       允许下次推进（否则一笔从未广播的提现会被永久判死）；5001 并发冲突
 *       另一路可能正在广播，属结果不明，必须保留标记；</li>
 *   <li>结果不明（executeApproved 抛异常 / 响应形状异常）⇒ EXECUTED_UNVERIFIED，
 *       保留标记（不得压成 FAILED）；</li>
 *   <li>查审批状态抛异常（fallback 未覆盖的 Feign 错误）⇒ AWAITING_APPROVAL，
 *       不得判 FAILED（未知不能当确定，与 R1 同源）。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WithdrawalDoubleSpendGuardTest {

    private static final String PLATFORM_WALLET = "0xplatform0000000000000000000000deadbeef";
    private static final String REQ_ID = "WD-doublespend-0001";
    private static final String SIGNING_APPROVAL_ID = "SAP-ds-0001";

    @Mock private SigningServiceFeignClient signingServiceClient;
    @Mock private WhitelistEntryRepository whitelistEntryRepository;
    @Mock private WithdrawalRequestRepository withdrawalRequestRepository;
    @Mock private WithdrawalApproverRepository withdrawalApproverRepository;

    private final Map<String, WithdrawalRequestEntity> requestStore = new ConcurrentHashMap<>();

    /** 最近一次 claim 所在线程名：用于钉住生产模板的 phase2 异步执行前提。 */
    private volatile String lastClaimThread;

    /** 最近一次 2001 原子持久化所在线程名。 */
    private volatile String lastPersistThread;

    private DefaultWithdrawalApprovalService service;

    @BeforeEach
    void setUp() {
        requestStore.clear();
        when(withdrawalRequestRepository.findByRequestId(anyString())).thenAnswer(inv ->
                Optional.ofNullable(requestStore.get(inv.getArgument(0))));
        when(withdrawalRequestRepository.save(any(WithdrawalRequestEntity.class))).thenAnswer(inv -> {
            WithdrawalRequestEntity e = inv.getArgument(0);
            if (e.getCreatedAt() == null) {
                e.setCreatedAt(LocalDateTime.now());
            }
            if (e.getUpdatedAt() == null) {
                e.setUpdatedAt(LocalDateTime.now());
            }
            requestStore.put(e.getRequestId(), e);
            return e;
        });
        when(withdrawalRequestRepository.compareAndSetStatus(anyString(), any(), any(), any())).thenAnswer(inv -> {
            String requestId = inv.getArgument(0);
            WithdrawalRequest.WithdrawalStatus from = inv.getArgument(1);
            WithdrawalRequest.WithdrawalStatus to = inv.getArgument(2);
            WithdrawalRequestEntity e = requestStore.get(requestId);
            if (e != null && e.getStatus() == from) {
                e.setStatus(to);
                return 1;
            }
            return 0;
        });
        when(withdrawalRequestRepository.claimSigningExecutionAttempt(anyString(), any(), any()))
                .thenAnswer(inv -> {
                    lastClaimThread = Thread.currentThread().getName();
                    WithdrawalRequestEntity e = requestStore.get(inv.getArgument(0));
                    if (e != null && e.getSigningExecutionAttemptedAt() == null) {
                        e.setSigningExecutionAttemptedAt(inv.getArgument(1));
                        return 1;
                    }
                    return 0;
                });
        when(withdrawalRequestRepository.clearSigningExecutionAttempt(anyString()))
                .thenAnswer(inv -> {
                    WithdrawalRequestEntity e = requestStore.get(inv.getArgument(0));
                    if (e != null) {
                        e.setSigningExecutionAttemptedAt(null);
                    }
                    return 1;
                });
        when(withdrawalRequestRepository.persistAwaitingApprovalAndClearAttempt(
                anyString(), anyString(), any(), any(), any())).thenAnswer(inv -> {
                    lastPersistThread = Thread.currentThread().getName();
                    WithdrawalRequestEntity e = requestStore.get(inv.getArgument(0));
                    if (e != null) {
                        WithdrawalRequest.WithdrawalStatus status = inv.getArgument(2);
                        e.setSigningApprovalId(inv.getArgument(1));
                        e.setStatus(status);
                        e.setSigningExecutionAttemptedAt(null);
                    }
                    return 1;
                });
        when(withdrawalRequestRepository.updateExecutionOutcome(
                anyString(), any(), any(), any(), any(), any(), any(), any())).thenReturn(1);
        when(withdrawalApproverRepository.findByRequestId(anyString()))
                .thenReturn(new ArrayList<>(Collections.emptyList()));

        DefaultApprovalPolicy policy = new DefaultApprovalPolicy(whitelistEntryRepository);
        service = new DefaultWithdrawalApprovalService(
                policy, signingServiceClient, PLATFORM_WALLET,
                withdrawalRequestRepository, withdrawalApproverRepository);
    }

    private WithdrawalRequestEntity seedAwaitingWithAttempt() {
        WithdrawalRequestEntity e = new WithdrawalRequestEntity();
        e.setRequestId(REQ_ID);
        e.setToAddress("0xrecipient000000000000");
        e.setAmount(new BigDecimal("50000"));
        e.setCurrency("NEX");
        e.setRequiredApprovers(2);
        e.setApprovedCount(2);
        e.setStatus(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL);
        e.setSigningApprovalId(SIGNING_APPROVAL_ID);
        // 关键前提：上一次推进已发起过 executeApproved（响应丢失/超时，结果不明）
        e.setSigningExecutionAttemptedAt(LocalDateTime.now().minusMinutes(3));
        requestStore.put(REQ_ID, e);
        return e;
    }

    private static Map<String, Object> envelope(int statusCode, Object data, String message) {
        Map<String, Object> m = new HashMap<>();
        m.put("statusCode", statusCode);
        if (data != null) {
            m.put("data", data);
        }
        if (message != null) {
            m.put("message", message);
        }
        return m;
    }

    private static Map<String, Object> approvalStatusEnvelope(String status) {
        Map<String, Object> data = new HashMap<>();
        data.put("requestId", SIGNING_APPROVAL_ID);
        data.put("status", status);
        return envelope(2000, data, null);
    }

    // ==================== 防双花：曾尝试执行 ⇒ 绝不重试 ====================

    @Test
    @DisplayName("曾尝试执行 + signing 回退到 APPROVED：EXECUTED_UNVERIFIED，绝不再次 executeApproved")
    void resume_afterPriorAttempt_doesNotRetry() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus(),
                "上次可能已广播，重试即双花；判 EXECUTED_UNVERIFIED 交人工核对");
        assertNotNull(e.getRejectionReason());
        org.junit.jupiter.api.Assertions.assertTrue(
                e.getRejectionReason().contains("already claimed")
                        || e.getRejectionReason().contains("could not be claimed"),
                "原因须指向已有执行尝试：" + e.getRejectionReason());
        verify(signingServiceClient, never()).executeApproved(anyString());
    }

    @Test
    @DisplayName("未尝试执行 + APPROVED：正常 executeApproved 并落 attempted 标记")
    void resume_firstAttempt_executesAndMarks() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID))
                .thenReturn(envelope(2000, "0xhash-ccc", null));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, e.getStatus());
        assertEquals("0xhash-ccc", e.getChainTxHash());
        assertNotNull(e.getSigningExecutionAttemptedAt(),
                "执行前必须落 attempted 标记，下次推进才有防双花依据");
    }

    // ==================== 确定未动账：清空标记 ====================

    @Test
    @DisplayName("executeApproved 返回 5000（审批未通过）：清空 attempted，允许下次推进")
    void resume_definitelyNotExecuted_5000_clearsAttempted() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID))
                .thenReturn(envelopeWithStatus(5000, "REJECTED", "approval rejected by signers"));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, e.getStatus(),
                "5000 = 本次确定未动账，保持等待留待人工再推进");
        assertNull(e.getSigningExecutionAttemptedAt(),
                "确定未动账必须清标记：否则下次推进被误判成「可能已广播」而永久判死");
    }

    @Test
    @DisplayName("executeApproved 返回 5001（并发冲突）：保留 attempted 且落 EXECUTED_UNVERIFIED")
    void resume_executionConflict5001_keepsAttempted() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID))
                .thenReturn(envelope(5001, null, "execution taken by another caller"));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus(),
                "5001 = 另一路可能正在广播，整体属结果不明，不得当作可重试的未动账");
        assertNotNull(e.getSigningExecutionAttemptedAt(),
                "5001 必须保留 marker：另一路广播后 TTL 回退到 APPROVED 时不得再次 executeApproved");
        verify(withdrawalRequestRepository, never()).clearSigningExecutionAttempt(anyString());
    }

    // ==================== 结果不明：不判 FAILED、保留标记 ====================

    @Test
    @DisplayName("executeApproved 抛异常：EXECUTED_UNVERIFIED 且保留 attempted（请求已发出）")
    void resume_executeApprovedThrows_executedUnverifiedKeepsAttempted() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID))
                .thenThrow(new RuntimeException("feign decode error"));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus(),
                "请求已发出但结果不明：不得压成 FAILED，否则下一步可能被当「没出」清账再放款");
        assertNotNull(e.getSigningExecutionAttemptedAt());
    }

    @Test
    @DisplayName("executeApproved 响应形状异常（2000 但无 data）：EXECUTED_UNVERIFIED 保留 attempted")
    void resume_outcomeUnknown_keepsAttempted() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID))
                .thenReturn(envelope(2000, null, null));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus());
        assertNotNull(e.getSigningExecutionAttemptedAt(),
                "结果不明必须保留标记：写回可重试语义会在下次推进时双花");
    }

    // ==================== 查状态失败：不判 FAILED ====================

    @Test
    @DisplayName("getApprovalStatus 抛异常：AWAITING_APPROVAL（查询失败≠钱动了，与 R1 同源）")
    void resume_statusQueryThrows_staysAwaiting() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenThrow(new RuntimeException("connect timeout"));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, e.getStatus(),
                "查询失败不代表钱动了；判 FAILED 会把本可继续等待的提现判死");
        verify(signingServiceClient, never()).executeApproved(anyString());
    }

    // ==================== 首腿（无 signingApprovalId）也必须 claim ====================

    private WithdrawalRequestEntity seedFirstLeg() {
        WithdrawalRequestEntity e = new WithdrawalRequestEntity();
        e.setRequestId(REQ_ID);
        e.setToAddress(WalletUtils.pubkeyHashToAddress(
                "dddd5555deadbeefdeadbeefdeadbeefdeadbeef"));
        e.setAmount(new BigDecimal("50000"));
        e.setCurrency("NEX");
        e.setRequiredApprovers(2);
        e.setApprovedCount(2);
        e.setStatus(WithdrawalRequest.WithdrawalStatus.APPROVED);
        requestStore.put(REQ_ID, e);
        return e;
    }

    @Test
    @DisplayName("首腿：claim 在 signTransfer 之前，成功后保留 marker")
    void firstLeg_claimsBeforeSignTransfer_andKeepsMarkerOnSuccess() {
        WithdrawalRequestEntity e = seedFirstLeg();
        when(signingServiceClient.signTransfer(anyString(), anyString(), any()))
                .thenReturn(envelope(2000, "0xhash-first-leg", null));

        service.executeApprovedWithdrawal(REQ_ID);

        org.mockito.InOrder order = inOrder(withdrawalRequestRepository, signingServiceClient);
        order.verify(withdrawalRequestRepository).claimSigningExecutionAttempt(anyString(), any(), any());
        order.verify(signingServiceClient).signTransfer(anyString(), anyString(), any());
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, e.getStatus());
        assertNotNull(e.getSigningExecutionAttemptedAt(),
                "成功执行后 marker 无妨；关键是它必须在广播前已持久化");
    }

    @Test
    @DisplayName("首腿：claim 返回 0（已被抢占）⇒ 绝不 signTransfer，落 EXECUTED_UNVERIFIED")
    void firstLeg_claimRejected_doesNotSign() {
        WithdrawalRequestEntity e = seedFirstLeg();
        e.setSigningExecutionAttemptedAt(LocalDateTime.now().minusMinutes(1));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus());
        verify(signingServiceClient, never()).signTransfer(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("首腿 2001（仅创建审批，未广播）：清 marker，允许之后 resume 执行")
    void firstLeg_awaitingApproval_clearsMarker() {
        WithdrawalRequestEntity e = seedFirstLeg();
        Map<String, Object> pending = new HashMap<>();
        pending.put("statusCode", 2001);
        pending.put("approvalId", SIGNING_APPROVAL_ID);
        when(signingServiceClient.signTransfer(anyString(), anyString(), any())).thenReturn(pending);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, e.getStatus());
        assertEquals(SIGNING_APPROVAL_ID, e.getSigningApprovalId());
        assertNull(e.getSigningExecutionAttemptedAt(),
                "2001 尚未广播；若保留 marker，resume 会永远判 UNVERIFIED");
        verify(withdrawalRequestRepository).persistAwaitingApprovalAndClearAttempt(
                anyString(), anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("首腿 5000（确定未动账）：清 marker 并落 FAILED")
    void firstLeg_definiteFailure_clearsMarker() {
        WithdrawalRequestEntity e = seedFirstLeg();
        when(signingServiceClient.signTransfer(anyString(), anyString(), any()))
                .thenReturn(envelope(5000, null, "tx build failed"));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.FAILED, e.getStatus());
        assertNull(e.getSigningExecutionAttemptedAt());
    }

    @Test
    @DisplayName("首腿 5001（并发冲突）：保留 marker，落 EXECUTED_UNVERIFIED")
    void firstLeg_conflict5001_keepsMarker() {
        WithdrawalRequestEntity e = seedFirstLeg();
        when(signingServiceClient.signTransfer(anyString(), anyString(), any()))
                .thenReturn(envelope(5001, null, "execution conflict"));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus());
        assertNotNull(e.getSigningExecutionAttemptedAt());
    }

    // ==================== 真实三阶段模板：阶段3 不整实体 save ====================

    @Test
    @DisplayName("真实模板：阶段2 异步 claim，阶段3 定向更新且不调用整实体 save")
    void threePhaseTemplate_phase3UsesTargetedUpdate() {
        DefaultWithdrawalApprovalService templateService = new DefaultWithdrawalApprovalService(
                new DefaultApprovalPolicy(whitelistEntryRepository), signingServiceClient,
                PLATFORM_WALLET, withdrawalRequestRepository, withdrawalApproverRepository,
                new ThreePhaseExecutionTemplate(new NoOpTransactionManager()));
        WithdrawalRequestEntity e = seedFirstLeg();
        when(signingServiceClient.signTransfer(anyString(), anyString(), any()))
                .thenReturn(envelope(2000, "0xhash-template", null));

        templateService.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, e.getStatus());
        assertNotNull(e.getSigningExecutionAttemptedAt());
        assertNotNull(lastClaimThread);
        org.junit.jupiter.api.Assertions.assertTrue(
                lastClaimThread.startsWith("wallet-phase2-exec"),
                "claim 必须运行在 phase2 异步执行器（无 Seata XID），实际线程=" + lastClaimThread);
        verify(withdrawalRequestRepository).updateExecutionOutcome(
                anyString(), any(), any(), any(), any(), any(), any(), any());
        verify(withdrawalRequestRepository, never()).save(any(WithdrawalRequestEntity.class));
    }

    @Test
    @DisplayName("executeApproved 以 FeignException 携 5000：清 marker 并保持待审批")
    void resume_executeApprovedFeign5000_clearsAttempted() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));

        feign.FeignException failure = feignFailure(500,
                "{\"statusCode\":5000,\"status\":\"REJECTED\","
                        + "\"message\":\"approval rejected by signers\"}");
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID)).thenThrow(failure);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, e.getStatus(),
                "Feign 信封里的 5000 与 200+5000 同义：确定未动账，保持待审批");
        assertNull(e.getSigningExecutionAttemptedAt());
        verify(withdrawalRequestRepository).clearSigningExecutionAttempt(REQ_ID);
    }

    @Test
    @DisplayName("5000 + status=EXECUTING（另一路执行中）：保留 marker，落 UNVERIFIED")
    void resume_5000Executing_keepsAttempted() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID))
                .thenReturn(envelopeWithStatus(5000, "EXECUTING", "approval is executing elsewhere"));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus(),
                "5000 只在审批确为非执行态时才等于确定未动账");
        assertNotNull(e.getSigningExecutionAttemptedAt());
        verify(withdrawalRequestRepository, never()).clearSigningExecutionAttempt(anyString());
    }

    @Test
    @DisplayName("首腿 2001 原子落库返回 0：保留 marker，落 UNVERIFIED")
    void firstLeg_awaitingApprovalPersistZero_keepsMarker() {
        WithdrawalRequestEntity e = seedFirstLeg();
        Map<String, Object> pending = new HashMap<>();
        pending.put("statusCode", 2001);
        pending.put("approvalId", SIGNING_APPROVAL_ID);
        when(signingServiceClient.signTransfer(anyString(), anyString(), any())).thenReturn(pending);
        when(withdrawalRequestRepository.persistAwaitingApprovalAndClearAttempt(
                anyString(), anyString(), any(), any(), any())).thenReturn(0);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus());
        assertNotNull(e.getSigningExecutionAttemptedAt());
        verify(withdrawalRequestRepository, never()).clearSigningExecutionAttempt(anyString());
    }

    @Test
    @DisplayName("claim 后重读：拿到并发首腿写入的 approvalId，走 resume 而非第二次 signTransfer")
    void claimRereadsApprovalIdWrittenByConcurrentFirstLeg() {
        WithdrawalRequestEntity store = seedFirstLeg();
        store.setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTING);
        final WithdrawalRequestEntity staleSnapshot = copyOf(store);
        java.util.concurrent.atomic.AtomicInteger reads =
                new java.util.concurrent.atomic.AtomicInteger();
        when(withdrawalRequestRepository.findByRequestId(REQ_ID)).thenAnswer(inv ->
                Optional.of(reads.incrementAndGet() == 1 ? staleSnapshot : store));
        when(withdrawalRequestRepository.compareAndSetStatus(anyString(), any(), any(), any()))
                .thenAnswer(inv -> {
                    WithdrawalRequest.WithdrawalStatus from = inv.getArgument(1);
                    WithdrawalRequest.WithdrawalStatus to = inv.getArgument(2);
                    if (from == WithdrawalRequest.WithdrawalStatus.APPROVED) {
                        return 0; // 另一路已把状态推进到 EXECUTING
                    }
                    if (from == WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL) {
                        // 并发首腿在此刻原子写入 approvalId 并置 AWAITING
                        store.setStatus(to);
                        store.setSigningApprovalId(SIGNING_APPROVAL_ID);
                        return 1;
                    }
                    return 0;
                });
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID))
                .thenReturn(envelope(2000, "0xhash-reread", null));

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, store.getStatus());
        verify(signingServiceClient, never()).signTransfer(anyString(), anyString(), any());
        verify(signingServiceClient).executeApproved(SIGNING_APPROVAL_ID);
    }

    private static Map<String, Object> envelopeWithStatus(int code, String status, String message) {
        Map<String, Object> m = envelope(code, null, message);
        m.put("status", status);
        return m;
    }

    private static WithdrawalRequestEntity copyOf(WithdrawalRequestEntity src) {
        WithdrawalRequestEntity copy = new WithdrawalRequestEntity();
        copy.setRequestId(src.getRequestId());
        copy.setToAddress(src.getToAddress());
        copy.setAmount(src.getAmount());
        copy.setCurrency(src.getCurrency());
        copy.setStatus(src.getStatus());
        copy.setRequiredApprovers(src.getRequiredApprovers());
        copy.setApprovedCount(src.getApprovedCount());
        copy.setSigningApprovalId(src.getSigningApprovalId());
        copy.setSigningExecutionAttemptedAt(src.getSigningExecutionAttemptedAt());
        return copy;
    }

    @Test
    @DisplayName("executeApproved HTTP500+5000 无 status（failResponse 预广播失败）：清 marker")
    void resume_executeApprovedHttp500NoStatus_clearsAttempted() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        feign.FeignException failure = feignFailure(500,
                "{\"statusCode\":5000,\"message\":\"No signing key available\"}");
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID)).thenThrow(failure);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, e.getStatus(),
                "failResponse 的 5000 是预广播失败，审批已 revertExecuting");
        assertNull(e.getSigningExecutionAttemptedAt());
        verify(withdrawalRequestRepository).clearSigningExecutionAttempt(REQ_ID);
    }

    @Test
    @DisplayName("executeApproved HTTP403+4030（授权失败，预广播）：清 marker")
    void resume_executeApprovedHttp403Forbidden_clearsAttempted() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        feign.FeignException failure = feignFailure(403,
                "{\"statusCode\":4030,\"message\":\"forbidden\"}");
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID)).thenThrow(failure);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, e.getStatus());
        assertNull(e.getSigningExecutionAttemptedAt());
        verify(withdrawalRequestRepository).clearSigningExecutionAttempt(REQ_ID);
    }

    @Test
    @DisplayName("executeApproved HTTP504+5000（MPC 超时）：保留 marker，落 UNVERIFIED")
    void resume_executeApprovedHttp504NoStatus_keepsAttempted() {
        WithdrawalRequestEntity e = seedAwaitingWithAttempt();
        e.setSigningExecutionAttemptedAt(null);
        when(signingServiceClient.getApprovalStatus(SIGNING_APPROVAL_ID))
                .thenReturn(approvalStatusEnvelope("APPROVED"));
        feign.FeignException failure = feignFailure(504,
                "{\"statusCode\":5000,\"message\":\"MPC timeout\"}");
        when(signingServiceClient.executeApproved(SIGNING_APPROVAL_ID)).thenThrow(failure);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus());
        assertNotNull(e.getSigningExecutionAttemptedAt());
        verify(withdrawalRequestRepository, never()).clearSigningExecutionAttempt(anyString());
    }

    @Test
    @DisplayName("首腿 FeignException 信封 5000：落 FAILED 并清 marker")
    void firstLeg_feign5000_failsAndClearsMarker() {
        WithdrawalRequestEntity e = seedFirstLeg();
        feign.FeignException failure = feignFailure(
                "{\"statusCode\":5000,\"message\":\"tx build failed\"}");
        when(signingServiceClient.signTransfer(anyString(), anyString(), any()))
                .thenThrow(failure);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.FAILED, e.getStatus());
        assertNull(e.getSigningExecutionAttemptedAt());
        verify(withdrawalRequestRepository).clearSigningExecutionAttempt(REQ_ID);
    }

    @Test
    @DisplayName("首腿 FeignException 信封 5001：保留 marker，落 UNVERIFIED")
    void firstLeg_feign5001_keepsMarker() {
        WithdrawalRequestEntity e = seedFirstLeg();
        feign.FeignException failure = feignFailure(
                "{\"statusCode\":5001,\"message\":\"execution conflict\"}");
        when(signingServiceClient.signTransfer(anyString(), anyString(), any()))
                .thenThrow(failure);

        service.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, e.getStatus());
        assertNotNull(e.getSigningExecutionAttemptedAt());
        verify(withdrawalRequestRepository, never()).clearSigningExecutionAttempt(anyString());
    }

    private static feign.FeignException feignFailure(String body) {
        return feignFailure(500, body);
    }

    private static feign.FeignException feignFailure(int httpStatus, String body) {
        feign.FeignException failure = org.mockito.Mockito.mock(feign.FeignException.class);
        when(failure.status()).thenReturn(httpStatus);
        when(failure.content()).thenReturn(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        when(failure.getMessage()).thenReturn("signing-service returned an error envelope");
        return failure;
    }

    @Test
    @DisplayName("真实模板 2001：phase2 原子持久化，阶段3 不再重复写 AWAITING")
    void threePhaseTemplate_firstLeg2001_persistsInPhase2AndSkipsPhase3Write() {
        DefaultWithdrawalApprovalService templateService = new DefaultWithdrawalApprovalService(
                new DefaultApprovalPolicy(whitelistEntryRepository), signingServiceClient,
                PLATFORM_WALLET, withdrawalRequestRepository, withdrawalApproverRepository,
                new ThreePhaseExecutionTemplate(new NoOpTransactionManager()));
        WithdrawalRequestEntity e = seedFirstLeg();
        Map<String, Object> pending = new HashMap<>();
        pending.put("statusCode", 2001);
        pending.put("approvalId", SIGNING_APPROVAL_ID);
        when(signingServiceClient.signTransfer(anyString(), anyString(), any()))
                .thenReturn(pending);

        templateService.executeApprovedWithdrawal(REQ_ID);

        assertEquals(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL, e.getStatus());
        assertEquals(SIGNING_APPROVAL_ID, e.getSigningApprovalId());
        assertNull(e.getSigningExecutionAttemptedAt());
        verify(withdrawalRequestRepository).persistAwaitingApprovalAndClearAttempt(
                anyString(), anyString(), any(), any(), any());
        verify(withdrawalRequestRepository, never()).updateExecutionOutcome(
                anyString(), any(), any(), any(), any(), any(), any(), any());
        assertNotNull(lastPersistThread);
        org.junit.jupiter.api.Assertions.assertTrue(
                lastPersistThread.startsWith("wallet-phase2-exec"),
                "2001 原子持久化也必须运行在 phase2 异步线程（无 Seata XID），实际线程=" + lastPersistThread);
    }

    /** 无资源事务管理器：仅让 TransactionTemplate 能开始/提交空事务，测试不依赖真实 DB。 */
    private static final class NoOpTransactionManager implements PlatformTransactionManager {
        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            // no-op
        }

        @Override
        public void rollback(TransactionStatus status) {
            // no-op
        }
    }
}
