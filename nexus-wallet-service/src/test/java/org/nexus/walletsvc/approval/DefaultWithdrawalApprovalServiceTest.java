package org.nexus.walletsvc.approval;

import org.junit.jupiter.api.BeforeEach;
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
import org.nexus.walletsvc.repository.WhitelistEntryRepository;
import org.nexus.walletsvc.repository.WithdrawalApproverRepository;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link DefaultWithdrawalApprovalService} 单元测试（Phase 3 任务 T13，Phase 4 任务 T9 改造）。
 *
 * <p>验证多审批人提现工作流（request → approve → reject → execute），
 * 通过 {@link MockitoExtension} Mock {@link SigningServiceFeignClient}，
 * 覆盖正常流程与异常流程（Feign 调用失败 / 返回 null / 状态机非法迁移）。</p>
 *
 * <p><strong>Phase 4 任务 T9 改造</strong>（设计文档 §4.6.1）：
 * 原直接操作 {@code ConcurrentHashMap} 内存字段 + {@code DefaultApprovalPolicy.addToWhitelist()}
 * 维护白名单，现改为 Mock 三个 Repository：
 * <ul>
 *   <li>{@link WhitelistEntryRepository}：供 {@link DefaultApprovalPolicy} 查询白名单
 *       （用 Set + Answer 模拟 existsByAddressAndActiveTrue）</li>
 *   <li>{@link WithdrawalRequestRepository}：用 Map + Answer 模拟
 *       findByRequestId / save（requestId → entity）</li>
 *   <li>{@link WithdrawalApproverRepository}：用 Map + Answer 模拟
 *       findByRequestId / existsByRequestIdAndApproverId / countByRequestId / save</li>
 * </ul>
 * 测试断言不变（行为契约保持），仅调整 Arrange 阶段。
 * {@link DefaultApprovalPolicy} 构造器新增 {@link WhitelistEntryRepository} 参数，
 * {@code addToWhitelist()} 已标记 {@code @Deprecated} 且为 no-op，白名单通过 Mock 设置。</p>
 *
 * <p>设计文档 §4.4.3：{@code executeApprovedWithdrawal} 通过 Feign 调
 * signing-service 的 {@code /api/v1/transfers/sign} 完成签名广播；
 * FallbackFactory 返回 null 时本服务置 FAILED。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DefaultWithdrawalApprovalServiceTest {

    /**
     * 测试用白名单地址（base58）：A2 §7.5 ③ 词表对齐后执行腿会把收款地址转成
     * toPubkeyHash 再发给 signing，种子地址必须是校验和可通过的合法 base58
     * （由 pubkeyHash 经 {@link WalletUtils#pubkeyHashToAddress} 构造，长度亦满足
     * DefaultAddressWhitelistService 的校验）。
     */
    private static final String WHITELISTED_PUBKEY_HASH = "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef";
    private static final String WHITELISTED_ADDR = WalletUtils.pubkeyHashToAddress(WHITELISTED_PUBKEY_HASH);
    private static final String PLATFORM_WALLET = "PLATFORM_HOT_WALLET";

    @Mock private SigningServiceFeignClient signingServiceClient;
    @Mock private WhitelistEntryRepository whitelistEntryRepository;
    @Mock private WithdrawalRequestRepository withdrawalRequestRepository;
    @Mock private WithdrawalApproverRepository withdrawalApproverRepository;

    /** 模拟 address_whitelist 表中活跃地址集合（供 DefaultApprovalPolicy 查询）。 */
    private final Set<String> whitelistStore = new HashSet<>();
    /** 模拟 withdrawal_requests 表（requestId → entity）。 */
    private final Map<String, WithdrawalRequestEntity> requestStore = new ConcurrentHashMap<>();
    /** 模拟 withdrawal_approvers 表（requestId → approvers list）。 */
    private final Map<String, List<WithdrawalApproverEntity>> approverStore = new ConcurrentHashMap<>();

    private DefaultApprovalPolicy approvalPolicy;
    private DefaultWithdrawalApprovalService service;

    @BeforeEach
    void setUp() {
        whitelistStore.clear();
        requestStore.clear();
        approverStore.clear();

        // ---- Mock WhitelistEntryRepository（供 DefaultApprovalPolicy 查询白名单）----
        when(whitelistEntryRepository.existsByAddressAndActiveTrue(anyString())).thenAnswer(inv -> {
            String addr = inv.getArgument(0);
            return whitelistStore.contains(addr);
        });

        // ---- Mock WithdrawalRequestRepository ----
        when(withdrawalRequestRepository.findByRequestId(anyString())).thenAnswer(inv -> {
            String requestId = inv.getArgument(0);
            return Optional.ofNullable(requestStore.get(requestId));
        });
        when(withdrawalRequestRepository.save(any(WithdrawalRequestEntity.class))).thenAnswer(inv -> {
            WithdrawalRequestEntity entity = inv.getArgument(0);
            // 模拟 @PrePersist：createdAt / updatedAt 由 JPA 自动维护，
            // 单元测试无 JPA 容器，手动设置以保持 Entity 生命周期语义
            if (entity.getCreatedAt() == null) {
                entity.setCreatedAt(LocalDateTime.now());
            }
            if (entity.getUpdatedAt() == null) {
                entity.setUpdatedAt(LocalDateTime.now());
            }
            requestStore.put(entity.getRequestId(), entity);
            return entity;
        });

        // ---- 原子状态抢占（2026-10-12）：模拟「条件 UPDATE」语义 ----
        // 只在当前状态等于 from 时改为 to 并返回 1，否则返回 0（与数据库行级锁下的
        // `UPDATE ... WHERE status = :from` 一致）。execute 路径依赖它做并发互斥。
        when(withdrawalRequestRepository.compareAndSetStatus(anyString(), any(), any(), any()))
                .thenAnswer(inv -> {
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

        // ---- 原子标记「已发起签名执行」（V7 防双花）----
        when(withdrawalRequestRepository.claimSigningExecutionAttempt(anyString(), any(), any()))
                .thenAnswer(inv -> {
                    String requestId = inv.getArgument(0);
                    LocalDateTime now = inv.getArgument(1);
                    WithdrawalRequestEntity e = requestStore.get(requestId);
                    if (e != null && e.getSigningExecutionAttemptedAt() == null) {
                        e.setSigningExecutionAttemptedAt(now);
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

        // ---- Mock WithdrawalApproverRepository ----
        when(withdrawalApproverRepository.findByRequestId(anyString())).thenAnswer(inv -> {
            String requestId = inv.getArgument(0);
            return new ArrayList<>(approverStore.getOrDefault(requestId, Collections.emptyList()));
        });
        when(withdrawalApproverRepository.existsByRequestIdAndApproverId(anyString(), anyString()))
                .thenAnswer(inv -> {
                    String requestId = inv.getArgument(0);
                    String approverId = inv.getArgument(1);
                    List<WithdrawalApproverEntity> approvers =
                            approverStore.getOrDefault(requestId, Collections.emptyList());
                    return approvers.stream().anyMatch(a -> a.getApproverId().equals(approverId));
                });
        when(withdrawalApproverRepository.countByRequestId(anyString())).thenAnswer(inv -> {
            String requestId = inv.getArgument(0);
            return (long) approverStore.getOrDefault(requestId, Collections.emptyList()).size();
        });
        when(withdrawalApproverRepository.save(any(WithdrawalApproverEntity.class))).thenAnswer(inv -> {
            WithdrawalApproverEntity approver = inv.getArgument(0);
            approverStore.computeIfAbsent(approver.getRequestId(), k -> new ArrayList<>()).add(approver);
            return approver;
        });

        // ---- 构造 DefaultApprovalPolicy + DefaultWithdrawalApprovalService ----
        approvalPolicy = new DefaultApprovalPolicy(whitelistEntryRepository);
        // addToWhitelist 已 @Deprecated 且为 no-op；白名单通过 Mock 设置
        whitelistStore.add(WHITELISTED_ADDR);

        service = new DefaultWithdrawalApprovalService(
                approvalPolicy, signingServiceClient, PLATFORM_WALLET,
                withdrawalRequestRepository, withdrawalApproverRepository);
    }

    // ==================== requestWithdrawal ====================

    @Test
    void requestWithdrawal_smallAmountNeedsOneApprover() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("5000"), "NEX");

        assertNotNull(request.getRequestId());
        assertTrue(request.getRequestId().startsWith("WD-"));
        assertEquals(WHITELISTED_ADDR, request.getToAddress());
        assertEquals(0, new BigDecimal("5000").compareTo(request.getAmount()));
        assertEquals("NEX", request.getCurrency());
        assertEquals(WithdrawalRequest.WithdrawalStatus.PENDING, request.getStatus());
        assertEquals(Integer.valueOf(1), request.getRequiredApprovers());
        assertEquals(Integer.valueOf(0), request.getApprovedCount());
        assertNotNull(request.getCreatedAt());
        // 请求阶段不应触发签名服务
        verify(signingServiceClient, never()).signTransfer(any(), any(), any());
    }

    @Test
    void requestWithdrawal_mediumAmountNeedsTwoApprovers() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("50000"), "NEX");
        assertEquals(Integer.valueOf(2), request.getRequiredApprovers());
    }

    @Test
    void requestWithdrawal_largeAmountNeedsThreeApprovers() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("500000"), "NEX");
        assertEquals(Integer.valueOf(3), request.getRequiredApprovers());
    }

    @Test
    void requestWithdrawal_nullToThrows() {
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> service.requestWithdrawal(null, new BigDecimal("100"), "NEX"));
        assertTrue(ex.getMessage().contains("to address is required"));
    }

    @Test
    void requestWithdrawal_emptyToThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.requestWithdrawal("", new BigDecimal("100"), "NEX"));
    }

    @Test
    void requestWithdrawal_nullAmountThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.requestWithdrawal(WHITELISTED_ADDR, null, "NEX"));
    }

    @Test
    void requestWithdrawal_zeroAmountThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.requestWithdrawal(WHITELISTED_ADDR, BigDecimal.ZERO, "NEX"));
    }

    @Test
    void requestWithdrawal_negativeAmountThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.requestWithdrawal(WHITELISTED_ADDR, new BigDecimal("-1"), "NEX"));
    }

    @Test
    void requestWithdrawal_rejectsSubSatoshiAndOutOfRangeAmounts() {
        assertThrows(IllegalArgumentException.class,
                () -> service.requestWithdrawal(
                        WHITELISTED_ADDR, new BigDecimal("1.000000001"), "NEX"));
        assertThrows(IllegalArgumentException.class,
                () -> service.requestWithdrawal(
                        WHITELISTED_ADDR, new BigDecimal("1E+19"), "NEX"));
        assertThrows(IllegalArgumentException.class,
                () -> service.requestWithdrawal(
                        WHITELISTED_ADDR, new BigDecimal("1E-1000000000"), "NEX"));
    }

    @Test
    void requestWithdrawal_nullCurrencyThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.requestWithdrawal(WHITELISTED_ADDR, new BigDecimal("100"), null));
    }

    @Test
    void requestWithdrawal_nonWhitelistedThrows() {
        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> service.requestWithdrawal("0xunknown1234567890", new BigDecimal("100"), "NEX"));
        assertTrue(ex.getMessage().contains("not whitelisted"));
    }

    // ==================== approve ====================

    @Test
    void approve_reachesThresholdTransitionsToApproved() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("50000"), "NEX"); // 需 2 人
        assertEquals(Integer.valueOf(2), request.getRequiredApprovers());

        // 第 1 个审批人：仍未达阈值，保持 PENDING
        WithdrawalRequest afterFirst = service.approve(request.getRequestId(), "approver-1");
        assertEquals(WithdrawalRequest.WithdrawalStatus.PENDING, afterFirst.getStatus());
        assertEquals(Integer.valueOf(1), afterFirst.getApprovedCount());
        assertTrue(afterFirst.getApprovers().contains("approver-1"));

        // 第 2 个审批人：达到阈值，转 APPROVED
        WithdrawalRequest approved = service.approve(request.getRequestId(), "approver-2");
        assertEquals(WithdrawalRequest.WithdrawalStatus.APPROVED, approved.getStatus());
        assertEquals(Integer.valueOf(2), approved.getApprovedCount());
    }

    @Test
    void approve_singleApproverImmediatelyApproved() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX"); // 需 1 人

        WithdrawalRequest approved = service.approve(request.getRequestId(), "approver-1");
        assertEquals(WithdrawalRequest.WithdrawalStatus.APPROVED, approved.getStatus());
        assertEquals(Integer.valueOf(1), approved.getApprovedCount());
    }

    @Test
    void approve_nullApprovalIdThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.approve(null, "approver-1"));
    }

    @Test
    void approve_nullApproverIdThrows() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        assertThrows(IllegalArgumentException.class,
                () -> service.approve(request.getRequestId(), null));
    }

    @Test
    void approve_unknownRequest_throwsNotFound() {
        // 2026-12-17：与 reconcile 对齐——单号不存在是「资源不存在」(404)，
        // 不是参数非法(400)；调用方据状态码区分「拿错单号」与「参数写错」
        WithdrawalNotFoundException ex = assertThrows(
                WithdrawalNotFoundException.class,
                () -> service.approve("WD-nonexistent", "approver-1"));
        assertTrue(ex.getMessage().contains("not found"));
        assertTrue(ex.getMessage().contains("WD-nonexistent"));
    }

    @Test
    void approve_duplicateApproverThrows() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("50000"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> service.approve(request.getRequestId(), "approver-1"));
        assertTrue(ex.getMessage().contains("already approved"));
    }

    @Test
    void approve_nonPendingThrows() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1"); // 转 APPROVED

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> service.approve(request.getRequestId(), "approver-2"));
        assertTrue(ex.getMessage().contains("not pending"));
    }

    // ==================== reject ====================

    @Test
    void reject_setsRejectedWithReason() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");

        WithdrawalRequest rejected = service.reject(
                request.getRequestId(), "approver-1", "suspicious activity");

        assertEquals(WithdrawalRequest.WithdrawalStatus.REJECTED, rejected.getStatus());
        assertEquals("suspicious activity", rejected.getRejectionReason());
    }

    @Test
    void reject_nullReasonUsesDefault() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");

        WithdrawalRequest rejected = service.reject(
                request.getRequestId(), "approver-1", null);

        assertEquals(WithdrawalRequest.WithdrawalStatus.REJECTED, rejected.getStatus());
        assertNotNull(rejected.getRejectionReason());
        assertTrue(rejected.getRejectionReason().contains("approver-1"));
    }

    @Test
    void reject_nullApprovalIdThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.reject(null, "approver-1", "reason"));
    }

    @Test
    void reject_nullApproverIdThrows() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        assertThrows(IllegalArgumentException.class,
                () -> service.reject(request.getRequestId(), null, "reason"));
    }

    @Test
    void reject_unknownRequestThrows() {
        // 2026-12-17：单号不存在 → WithdrawalNotFoundException（404），不再混作参数错误
        WithdrawalNotFoundException ex = assertThrows(WithdrawalNotFoundException.class,
                () -> service.reject("WD-nonexistent", "approver-1", "reason"));
        assertTrue(ex.getMessage().contains("not found"));
    }

    @Test
    void reject_nonPendingThrows() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1"); // 转 APPROVED

        assertThrows(IllegalStateException.class,
                () -> service.reject(request.getRequestId(), "approver-2", "reason"));
    }

    // ==================== executeApprovedWithdrawal ====================

    @Test
    void execute_feignReturnsTxHash_setsExecuted() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        String signedTxHash = "0xsignedtxhash1234567890abcdef";
        when(signingServiceClient.signTransfer(
                eq(PLATFORM_WALLET), eq(WHITELISTED_PUBKEY_HASH), eq(new BigDecimal("100"))))
                .thenReturn(okResp(signedTxHash));

        WithdrawalRequest executed = service.executeApprovedWithdrawal(request.getRequestId());

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, executed.getStatus());
        assertEquals(signedTxHash, executed.getChainTxHash());
        assertNotNull(executed.getExecutedAt());
        verify(signingServiceClient).signTransfer(
                PLATFORM_WALLET, WHITELISTED_PUBKEY_HASH, new BigDecimal("100"));
    }

    @Test
    void execute_feignReturnsNull_isExecutedUnverified() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        when(signingServiceClient.signTransfer(any(), any(), any())).thenReturn(null);

        WithdrawalRequest executed = service.executeApprovedWithdrawal(request.getRequestId());

        // fail-closed（2026-10-31 口径变更）：Feign 降级 null 不能证明"没广播"——
        // 熔断/读超时都可能发生在签名广播之后。落非终态 EXECUTED_UNVERIFIED 交人工核对，
        // 而不是 FAILED（FAILED 会被重提 ⇒ 与可能已上链的那笔构成二次出款）。
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, executed.getStatus());
        assertNotNull(executed.getRejectionReason());
        assertTrue(executed.getRejectionReason().contains("indeterminate"),
                "须写明「结果不明」而非「确定未动账」，实得：" + executed.getRejectionReason());
        assertNull(executed.getChainTxHash());
    }

    @Test
    void execute_status2000WithoutHash_isExecutedUnverified() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        when(signingServiceClient.signTransfer(any(), any(), any())).thenReturn(okResp(""));

        WithdrawalRequest executed = service.executeApprovedWithdrawal(request.getRequestId());

        // 2000 = signing 报告已签名并广播，只是没回传哈希 ⇒ 更加不能当"未动账"。
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, executed.getStatus());
        assertNotNull(executed.getRejectionReason());
    }

    @Test
    void legacyLeg_businessFail5000_staysTerminalFailed() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        when(signingServiceClient.signTransfer(any(), any(), any()))
                .thenReturn(envelope(5000, "tx build failed"));

        WithdrawalRequest executed = service.executeApprovedWithdrawal(request.getRequestId());

        // 白名单不动：5000 是 signing 在广播之前自己判定的业务失败（确定未动账）。
        assertEquals(WithdrawalRequest.WithdrawalStatus.FAILED, executed.getStatus());
    }

    @Test
    void legacyLeg_executionConflict5001_isExecutedUnverified() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        when(signingServiceClient.signTransfer(any(), any(), any()))
                .thenReturn(envelope(5001, "execution conflict"));

        WithdrawalRequest executed = service.executeApprovedWithdrawal(request.getRequestId());

        // 5001 = 另一路持执行权且可能正在广播 ⇒ 结果不明，禁止重提。
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, executed.getStatus());
        assertTrue(executed.getRejectionReason().contains("code=5001"),
                "须带上 signing 返回的码，实得：" + executed.getRejectionReason());
    }

    @Test
    void legacyLeg_internalError5002_isExecutedUnverified() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        when(signingServiceClient.signTransfer(any(), any(), any()))
                .thenReturn(envelope(5002, "Internal error"));

        WithdrawalRequest executed = service.executeApprovedWithdrawal(request.getRequestId());

        // 5002 = 服务端未处理异常，异常点可能在广播之后 ⇒ 结果不明。
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, executed.getStatus());
        assertTrue(executed.getRejectionReason().contains("code=5002"),
                "实得：" + executed.getRejectionReason());
    }

    @Test
    void execute_feignThrowsException_rethrowsAfterMarkingUnverified() {
        // P1-F3：catch 块先落库留痕再重抛。提现执行已无全局/外层事务（2026-12-06），
        // 阶段3 的本地提交不会被这次重抛撤销；调用方看到错误但本地留痕仍在。
        // 2026-11-01 fail-closed 收敛：落的状态是 EXECUTED_UNVERIFIED 而不是 FAILED——
        // 阶段2 的异常可能在广播之后才抛出，FAILED 可被重提 ⇒ 双重支付风险。
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        when(signingServiceClient.signTransfer(any(), any(), any()))
                .thenThrow(new RuntimeException("signing-service unavailable"));

        // 首腿现在与 A2 腿一致：异常在 executeOnChain 内被翻译为 UNVERIFIED 并返回，
        // 不再向外抛出（三阶段模板本来也会把阶段2 异常归一为 UNVERIFIED）。
        WithdrawalRequest executed = service.executeApprovedWithdrawal(request.getRequestId());
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, executed.getStatus());
        assertNotEquals(WithdrawalRequest.WithdrawalStatus.FAILED, executed.getStatus(),
                "抛异常不得记「确定未动账」的终态 FAILED");
    }

    @Test
    void execute_feignThrowsFeignLikeException_rethrowsAfterMarkingUnverified() {
        // 模拟 Feign 降级场景：签名服务返回 5xx，Feign 抛异常透传到本服务
        // （用 RuntimeException 模拟 FeignException 以避免跨 feign 版本构造签名差异）
        // P1-F3：catch 块重抛触发全局回滚；留痕为非终态 UNVERIFIED（见上一条用例注释）。
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        when(signingServiceClient.signTransfer(any(), any(), any()))
                .thenThrow(new RuntimeException("feign.FeignException: signing-service 500"));

        WithdrawalRequest executed = service.executeApprovedWithdrawal(request.getRequestId());
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, executed.getStatus());
    }

    @Test
    void execute_nullApprovalIdThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> service.executeApprovedWithdrawal(null));
    }

    @Test
    void execute_unknownRequestThrows() {
        WithdrawalNotFoundException ex = assertThrows(
                WithdrawalNotFoundException.class,
                () -> service.executeApprovedWithdrawal("WD-nonexistent"));
        assertTrue(ex.getMessage().contains("not found"));
    }

    @Test
    void execute_pendingRequestThrows() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        // 未审批，状态为 PENDING → 原子抢占失败（0 行）

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> service.executeApprovedWithdrawal(request.getRequestId()));
        // 2026-10-12：错误文案由 "not approved" 改为 "not claimable"（抢占语义）
        assertTrue(ex.getMessage().contains("not claimable"));
        assertTrue(ex.getMessage().contains("PENDING"));
        // 未触发签名服务
        verify(signingServiceClient, never()).signTransfer(any(), any(), any());
    }

    /**
     * 重复执行同一笔已成功的提现：第二次必须被抢占拦下，且**不得**再次广播。
     *
     * <p>回归门禁（2026-10-12）：原实现只判 APPROVED，两个并发/重复调用都能各自触发
     * 一次 signing 广播 —— 同一笔提现可能被放款两次。</p>
     */
    @Test
    void execute_duplicateAfterSuccess_rejectedWithoutSecondBroadcast() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");
        when(signingServiceClient.signTransfer(any(), any(), any())).thenReturn(okResp("0xdup"));

        WithdrawalRequest first = service.executeApprovedWithdrawal(request.getRequestId());
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, first.getStatus());

        assertThrows(IllegalStateException.class,
                () -> service.executeApprovedWithdrawal(request.getRequestId()));

        // 关键断言：只广播过一次
        verify(signingServiceClient, times(1)).signTransfer(any(), any(), any());
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED,
                requestStore.get(request.getRequestId()).getStatus());
    }

    /**
     * 并发场景：另一实例已抢占到 EXECUTING（本实例读到的还是 APPROVED）时，
     * 抢占必须失败并**不触碰**签名服务。
     */
    @Test
    void execute_whenAlreadyClaimedByConcurrentExecutor_rejectedWithoutBroadcast() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");

        // 模拟「另一个执行方已把状态推进到 EXECUTING」：此时条件 UPDATE 会拿到 0 行
        requestStore.get(request.getRequestId())
                .setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTING);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.executeApprovedWithdrawal(request.getRequestId()));
        assertTrue(ex.getMessage().contains("not claimable"));
        assertTrue(ex.getMessage().contains("EXECUTING"));
        verify(signingServiceClient, never()).signTransfer(any(), any(), any());
    }

    @Test
    void execute_rejectedRequestThrows() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.reject(request.getRequestId(), "approver-1", "suspicious");

        assertThrows(IllegalStateException.class,
                () -> service.executeApprovedWithdrawal(request.getRequestId()));
    }

    @Test
    void execute_noSigningClient_failsClosed() {
        // Fail-closed（资金安全）：签名服务客户端未注入时不再伪造 SIMULATED txHash，
        // 提币必须标记 FAILED，绝不把未上链的提币记为 EXECUTED。
        DefaultWithdrawalApprovalService standaloneService =
                new DefaultWithdrawalApprovalService(
                        approvalPolicy, null, PLATFORM_WALLET,
                        withdrawalRequestRepository, withdrawalApproverRepository);
        WithdrawalRequest request = standaloneService.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        standaloneService.approve(request.getRequestId(), "approver-1");

        WithdrawalRequest executed = standaloneService.executeApprovedWithdrawal(request.getRequestId());

        assertEquals(WithdrawalRequest.WithdrawalStatus.FAILED, executed.getStatus());
        assertNull(executed.getChainTxHash());
        assertNotNull(executed.getRejectionReason());
        assertTrue(executed.getRejectionReason().contains("fail-closed"));
        assertNull(executed.getExecutedAt());
    }

    @Test
    void execute_unsetPlatformWallet_failsClosed() {
        // 2026-10-27（板 20261027-0306 §五）：**语义反转**——空平台地址不再回退占位符字面量，
        // 而是执行前 fail-closed 拒绝。原行为会把 "PLATFORM_HOT_WALLET" 假地址发给 signing，
        // 提现必然失败且原因不可辨认（与 #269 "cold-sweep" 同型）。
        DefaultWithdrawalApprovalService svc = new DefaultWithdrawalApprovalService(
                approvalPolicy, signingServiceClient, "",
                withdrawalRequestRepository, withdrawalApproverRepository);
        WithdrawalRequest request = svc.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        svc.approve(request.getRequestId(), "approver-1");

        WithdrawalRequest executed = svc.executeApprovedWithdrawal(request.getRequestId());

        assertEquals(WithdrawalRequest.WithdrawalStatus.FAILED, executed.getStatus());
        assertNotNull(executed.getRejectionReason());
        assertTrue(executed.getRejectionReason().contains("not configured"),
                "原因须明写未配置（fail-closed），实得：" + executed.getRejectionReason());
        verify(signingServiceClient, never()).signTransfer(any(), any(), any());
    }

    // ==================== getRequest ====================

    @Test
    void getRequest_returnsExistingRequest() {
        WithdrawalRequest request = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");

        WithdrawalRequest fetched = service.getRequest(request.getRequestId());
        assertNotNull(fetched);
        assertEquals(request.getRequestId(), fetched.getRequestId());
    }

    @Test
    void getRequest_unknownReturnsNull() {
        assertNull(service.getRequest("WD-nonexistent"));
    }

    @Test
    void getRequest_nullReturnsNull() {
        assertNull(service.getRequest(null));
    }

    // ==================== reconcileUnverified / listUnverified（2026-12-17 人工核对入口） ====================

    /**
     * 造一条 EXECUTED_UNVERIFIED：signing 降级返回 null（读超时/熔断，可能已广播）。
     */
    private WithdrawalRequest seedUnverified(String amount) {
        WithdrawalRequest request = service.requestWithdrawal(WHITELISTED_ADDR, new BigDecimal(amount), "NEX");
        service.approve(request.getRequestId(), "approver-1");
        when(signingServiceClient.signTransfer(any(), any(), any())).thenReturn(null);
        WithdrawalRequest executed = service.executeApprovedWithdrawal(request.getRequestId());
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, executed.getStatus());
        return executed;
    }

    @Test
    void reconcile_unverifiedToExecuted_setsTxHashAndClearsReason() {
        WithdrawalRequest unverified = seedUnverified("100");
        String txHash = "0xreconciledtxhash000000000000000000";

        WithdrawalRequest reconciled = service.reconcileUnverified(
                unverified.getRequestId(), true, txHash, "链上已确认，区块 1024", "ops-admin");

        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED, reconciled.getStatus());
        assertEquals(txHash, reconciled.getChainTxHash());
        assertNotNull(reconciled.getExecutedAt());
        assertNull(reconciled.getRejectionReason(), "核对通过后不应再挂着「结果不明」原因");
    }

    @Test
    void reconcile_unverifiedToFailed_requiresAndKeepsNote() {
        WithdrawalRequest unverified = seedUnverified("100");

        WithdrawalRequest reconciled = service.reconcileUnverified(
                unverified.getRequestId(), false, null, "链上无此交易，已确认未出账", "ops-admin");

        assertEquals(WithdrawalRequest.WithdrawalStatus.FAILED, reconciled.getStatus());
        assertEquals("链上无此交易，已确认未出账", reconciled.getRejectionReason());
        assertNull(reconciled.getExecutedAt());
        assertNull(reconciled.getChainTxHash());
    }

    @Test
    void reconcile_executedWithoutTxHash_isRejected() {
        WithdrawalRequest unverified = seedUnverified("100");

        assertThrows(IllegalArgumentException.class, () ->
                service.reconcileUnverified(unverified.getRequestId(), true, "  ", null, "ops-admin"));
        // 状态必须保持不变，交给下一位核对人
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED,
                requestStore.get(unverified.getRequestId()).getStatus());
    }

    @Test
    void reconcile_failedWithoutNote_isRejected() {
        WithdrawalRequest unverified = seedUnverified("100");

        assertThrows(IllegalArgumentException.class, () ->
                service.reconcileUnverified(unverified.getRequestId(), false, null, "", "ops-admin"));
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED,
                requestStore.get(unverified.getRequestId()).getStatus());
    }

    @Test
    void reconcile_alreadyExecuted_isRejected() {
        WithdrawalRequest request = service.requestWithdrawal(WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        service.approve(request.getRequestId(), "approver-1");
        when(signingServiceClient.signTransfer(any(), any(), any())).thenReturn(okResp("0xsignedtx"));
        service.executeApprovedWithdrawal(request.getRequestId());

        // 必须是有状态明确语义的 WithdrawalStateException（→ 409），不能被当成普通
        // IllegalStateException 落到 500 兜底
        WithdrawalStateException ex = assertThrows(WithdrawalStateException.class, () ->
                service.reconcileUnverified(request.getRequestId(), true, "0xother", null, "ops-admin"));
        assertTrue(ex.getMessage().contains("status=EXECUTED"), "应回显当前状态，便于前端提示刷新");
        assertEquals(WithdrawalRequest.WithdrawalStatus.EXECUTED,
                requestStore.get(request.getRequestId()).getStatus());
    }

    @Test
    void reconcile_unknownRequest_throwsNotFound() {
        WithdrawalNotFoundException ex = assertThrows(WithdrawalNotFoundException.class, () ->
                service.reconcileUnverified("WD-nonexistent", false, null, "不存在", "ops-admin"));
        assertTrue(ex.getMessage().contains("WD-nonexistent"), "错误信息应带上单号，便于排查");
        assertTrue(ex.getMessage().contains("not found"));
    }

    @Test
    void listUnverified_returnsOnlyUnverifiedRequests() {
        WithdrawalRequest unverified = seedUnverified("100");
        // 另造一条已执行的，确保列表只回 EXECUTED_UNVERIFIED
        WithdrawalRequest executedReq = service.requestWithdrawal(WHITELISTED_ADDR, new BigDecimal("200"), "NEX");
        service.approve(executedReq.getRequestId(), "approver-1");
        when(signingServiceClient.signTransfer(any(), any(), any())).thenReturn(okResp("0xsignedtx2"));
        service.executeApprovedWithdrawal(executedReq.getRequestId());

        when(withdrawalRequestRepository.findByStatusOrderByCreatedAtDesc(
                WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED))
                .thenAnswer(inv -> requestStore.values().stream()
                        .filter(e -> e.getStatus() == WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED)
                        .collect(java.util.stream.Collectors.toList()));

        List<WithdrawalRequest> list = service.listUnverified();
        assertEquals(1, list.size());
        assertEquals(unverified.getRequestId(), list.get(0).getRequestId());
    }

    @Test
    void listActionable_keepsApprovedRequestsInTheConsoleQueue() {
        whitelistStore.add(WHITELISTED_ADDR);
        WithdrawalRequest pending = service.requestWithdrawal(
                WHITELISTED_ADDR, new BigDecimal("100"), "NEX");
        WithdrawalRequestEntity entity = requestStore.get(pending.getRequestId());
        entity.setStatus(WithdrawalRequest.WithdrawalStatus.APPROVED);
        when(withdrawalRequestRepository.findByStatusInOrderByCreatedAtDesc(
                org.mockito.ArgumentMatchers.anyList())).thenReturn(List.of(entity));

        List<WithdrawalRequest> queue = service.listActionable();

        assertEquals(1, queue.size());
        assertEquals(WithdrawalRequest.WithdrawalStatus.APPROVED, queue.get(0).getStatus());
        verify(withdrawalRequestRepository).findByStatusInOrderByCreatedAtDesc(
                org.mockito.ArgumentMatchers.anyList());
    }

    /** 契约修正（2026-09-10）：signTransfer 真实响应形状 {statusCode, data, message} 的成功响应构造器。 */
    private static java.util.Map<String, Object> okResp(String txHash) {
        return java.util.Map.of("statusCode", 2000, "data", txHash);
    }

    /** 失败信封构造器（HTTP 200 + statusCode=业务码）；data 缺省为空串，与 signing 的 fail() 形状一致。 */
    private static java.util.Map<String, Object> envelope(int statusCode, String message) {
        return java.util.Map.of("statusCode", statusCode, "data", "", "message", message);
    }
}
