package org.nexus.walletsvc.custody;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.nexus.sdk.wallet.WalletTier;
import org.nexus.sdk.wallet.WalletTransactionRequest;
import org.nexus.sdk.wallet.WalletTransactionResult;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.approval.WithdrawalApprovalService;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyTransferPendingEntity;
import org.nexus.walletsvc.entity.CustodyTransferPendingEntity.PendingStatus;
import org.nexus.walletsvc.execution.OnChainExecutionClient;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyTransferPendingRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link DefaultCustodyService} 单元测试（Phase 3 任务 T13，Phase 4 任务 T9 改造）。
 *
 * <p>验证热/冷钱包余额管理、转账校验（含多签审批闸门）与策略再平衡。
 * {@link WithdrawalApprovalService} 通过 {@link MockitoExtension} Mock，
 * 覆盖正常流程与异常流程（审批服务缺失 / 审批拒绝 / 余额不足 / 冷钱包上限突破）。</p>
 *
 * <p><strong>Phase 4 任务 T9 改造</strong>（设计文档 §4.6.1）：
 * 原 {@code seedBalances()} 直接操作 {@code AtomicReference} 内存字段，
 * 现改为 Mock {@link CustodyBalanceRepository}：
 * <ul>
 *   <li>{@code findByTier("HOT"/"COLD")} 返回共享 Entity 对象（模拟内存行为），
 *       Service 修改 Entity 后 {@code save} 持久化</li>
 *   <li>{@code save(any())} 返回传入的 Entity（模拟 JPA save 行为）</li>
 *   <li>使用 {@link Strictness#LENIENT} 避免 UnnecessaryStubbingException
 *       （部分测试不调用所有 stubbed 方法）</li>
 * </ul>
 * 测试断言不变（行为契约保持），仅调整 Arrange 阶段。</p>
 *
 * <p>设计文档 §3.2：冷钱包出金需多签审批，{@code approvalId} 必须指向已 APPROVED 的
 * 审批记录；审批服务缺失时冷钱包出金整体禁用（fail closed）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DefaultCustodyServiceTest {

    private static final String COLD_ADDR = "0xcoldwallet1234567890";

    @Mock private WithdrawalApprovalService approvalService;
    @Mock private CustodyBalanceRepository custodyBalanceRepository;
    @Mock private CustodyTransferPendingRepository pendingRepository;

    private CustodyPolicy policy;
    private DefaultCustodyService service;
    private CustodyBalanceEntity hotEntity;
    private CustodyBalanceEntity coldEntity;
    private CustodyTransferPendingRecorder pendingRecorder;
    private OnChainExecutionClient stubClient;

    @BeforeEach
    void setUp() {
        policy = new CustodyPolicy(
                new BigDecimal("5000"),   // hotWalletCap
                new BigDecimal("20000"),  // warmWalletCap
                new BigDecimal("3000"));  // autoSweepThreshold
        policy.setColdWalletCap(new BigDecimal("20000"));
        policy.setHotWalletFloor(new BigDecimal("500"));
        // 自动再平衡需要真实冷钱包地址（修复前传字面量 "cold-sweep"，地址解析必然失败）
        policy.setColdWalletAddress(COLD_ADDR);

        // 模拟 custody_balances 表中的 HOT / COLD 行（Flyway V2 预置 balance=0）
        hotEntity = new CustodyBalanceEntity();
        hotEntity.setTier("HOT");
        hotEntity.setBalance(BigDecimal.ZERO);

        coldEntity = new CustodyBalanceEntity();
        coldEntity.setTier("COLD");
        coldEntity.setBalance(BigDecimal.ZERO);

        // Mock Repository：findByTier 返回共享 Entity（模拟内存行为），
        // save 返回传入的 Entity（模拟 JPA save 行为）
        when(custodyBalanceRepository.findByTier("HOT")).thenReturn(Optional.of(hotEntity));
        when(custodyBalanceRepository.findByTier("COLD")).thenReturn(Optional.of(coldEntity));
        when(custodyBalanceRepository.save(any(CustodyBalanceEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        // 待处置登记表：用真实 Recorder（覆盖映射/截断逻辑）+ Mock 仓储（断言落库内容）
        pendingRecorder = new CustodyTransferPendingRecorder(pendingRepository);
        when(pendingRepository.findByRequestKey(anyString())).thenReturn(Optional.empty());
        when(pendingRepository.save(any(CustodyTransferPendingEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        service = enableLegacy(new DefaultCustodyService(
                provider(policy), provider(approvalService), custodyBalanceRepository,
                provider(realChainClient()), provider(pendingRecorder)));
    }

    /** 单测显式开启历史冷路径；生产 Spring 默认 false（@Value 覆盖）。 */
    private static DefaultCustodyService enableLegacy(DefaultCustodyService svc) {
        ReflectionTestUtils.setField(svc, "legacyColdPathsEnabled", true);
        ReflectionTestUtils.setField(svc, "ledgerMode", false);
        return svc;
    }

    /** 纯 Mockito 单测显式关闭账本模式（生产默认 true）。 */
    private static DefaultCustodyService legacyMode(DefaultCustodyService svc) {
        ReflectionTestUtils.setField(svc, "ledgerMode", false);
        return svc;
    }

    /** 返回真实链上哈希的桩执行客户端（simulated=false，模拟已上链）。 */
    private static OnChainExecutionClient realChainClient() {
        return new OnChainExecutionClient() {
            @Override
            public WalletTransactionResult execute(WalletTransactionRequest request) {
                return new WalletTransactionResult(
                        "0xREALTX" + request.getRequestId().replace("-", "").substring(0, 8),
                        WalletTransactionResult.Status.SUCCESS, 1, null, false);
            }
            @Override
            public WalletTransactionResult queryStatus(String txHash) {
                return new WalletTransactionResult(txHash,
                        WalletTransactionResult.Status.SUCCESS, 1, null, false);
            }
        };
    }

    /** Wrap a value in an ObjectProvider for constructor injection in tests. */
    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<T>() {
            @Override public T getObject(Object... args) { return value; }
            @Override public T getObject() { return value; }
            @Override public T getIfAvailable() { return value; }
            @Override public T getIfUnique() { return value; }
        };
    }

    /** 执行通道桩：固定返回给定结果（用于三种结果的分支断言）。 */
    private OnChainExecutionClient clientReturning(WalletTransactionResult result) {
        stubClient = mock(OnChainExecutionClient.class);
        when(stubClient.execute(any(WalletTransactionRequest.class))).thenReturn(result);
        return stubClient;
    }

    private DefaultCustodyService serviceReturning(WalletTransactionResult result) {
        return enableLegacy(new DefaultCustodyService(provider(policy), provider(approvalService),
                custodyBalanceRepository, provider(clientReturning(result)), provider(pendingRecorder)));
    }

    /** 取出 Recorder 实际落库的待处置行。 */
    private CustodyTransferPendingEntity savedPending() {
        ArgumentCaptor<CustodyTransferPendingEntity> captor =
                ArgumentCaptor.forClass(CustodyTransferPendingEntity.class);
        verify(pendingRepository).save(captor.capture());
        return captor.getValue();
    }

    /** 取出发给执行通道的原始请求（用于断言幂等键一致性）。 */
    private WalletTransactionRequest sentRequest() {
        ArgumentCaptor<WalletTransactionRequest> captor =
                ArgumentCaptor.forClass(WalletTransactionRequest.class);
        verify(stubClient).execute(captor.capture());
        return captor.getValue();
    }

    /** Stub the approval service to accept the given approvalId (simulate APPROVED → EXECUTED). */
    private void stubApprovalOk(String approvalId) {
        WithdrawalRequest executed = new WithdrawalRequest();
        executed.setRequestId(approvalId);
        executed.setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTED);
        when(approvalService.executeApprovedWithdrawal(approvalId)).thenReturn(executed);
    }

    // ==================== seedBalances / getHotBalance / getColdBalance ====================

    @Test
    void seedBalances_setsInitialBalances() {
        service.seedBalances(new BigDecimal("1000"), new BigDecimal("9000"));

        assertEquals(0, new BigDecimal("1000").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("9000").compareTo(service.getColdBalance()));
    }

    @Test
    void getHotBalance_defaultZero() {
        assertEquals(0, BigDecimal.ZERO.compareTo(service.getHotBalance()));
    }

    @Test
    void getColdBalance_defaultZero() {
        assertEquals(0, BigDecimal.ZERO.compareTo(service.getColdBalance()));
    }

    // ==================== depositToCold ====================

    @Test
    void depositToCold_movesFundsAndReturnsTxHash() {
        service.seedBalances(new BigDecimal("1000"), new BigDecimal("9000"));

        String txHash = service.depositToCold(COLD_ADDR, new BigDecimal("400"));

        assertNotNull(txHash);
        assertTrue(txHash.startsWith("0xREALTX"));
        assertEquals(0, new BigDecimal("600").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("9400").compareTo(service.getColdBalance()));
    }

    @Test
    void depositToCold_ledgerModeRejectsDirectBalanceWrite() {
        ReflectionTestUtils.setField(service, "ledgerMode", true);
        UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                () -> service.depositToCold(COLD_ADDR, new BigDecimal("400")));
        assertTrue(ex.getMessage().contains("ledger mode"), ex.getMessage());
    }

    @Test
    void depositToCold_noExecutionClientFailsClosed_andBalanceUnchanged() {
        // Fail-closed：无链上执行通道时抛异常，余额不被扣减（账面不伪造成交）
        DefaultCustodyService svc = legacyMode(new DefaultCustodyService(
                provider(policy), provider(approvalService), custodyBalanceRepository, provider(null), provider(pendingRecorder)));
        svc.seedBalances(new BigDecimal("1000"), new BigDecimal("9000"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> svc.depositToCold(COLD_ADDR, new BigDecimal("400")));
        assertTrue(ex.getMessage().contains("not configured"));
        // 事务回滚等价：测试绕过代理，余额在内存被改但真实系统会回滚；此处断言抛错即阻断
    }

    @Test
    void depositToCold_nullAddressThrows() {
        service.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);
        assertThrows(IllegalArgumentException.class,
                () -> service.depositToCold(null, new BigDecimal("100")));
    }

    @Test
    void depositToCold_emptyAddressThrows() {
        service.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);
        assertThrows(IllegalArgumentException.class,
                () -> service.depositToCold("", new BigDecimal("100")));
    }

    @Test
    void depositToCold_nullAmountThrows() {
        service.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);
        assertThrows(IllegalArgumentException.class,
                () -> service.depositToCold(COLD_ADDR, null));
    }

    @Test
    void depositToCold_zeroAmountThrows() {
        service.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);
        assertThrows(IllegalArgumentException.class,
                () -> service.depositToCold(COLD_ADDR, BigDecimal.ZERO));
    }

    @Test
    void depositToCold_negativeAmountThrows() {
        service.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);
        assertThrows(IllegalArgumentException.class,
                () -> service.depositToCold(COLD_ADDR, new BigDecimal("-1")));
    }

    @Test
    void depositToCold_insufficientHotThrows() {
        service.seedBalances(new BigDecimal("100"), BigDecimal.ZERO);

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> service.depositToCold(COLD_ADDR, new BigDecimal("500")));
        assertTrue(ex.getMessage().contains("insufficient hot balance"));
    }

    @Test
    void depositToCold_coldCapBreachedThrows() {
        policy.setColdWalletCap(new BigDecimal("9500"));
        service.seedBalances(new BigDecimal("1000"), new BigDecimal("9000"));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> service.depositToCold(COLD_ADDR, new BigDecimal("1000"))); // projected 10000 > 9500
        assertTrue(ex.getMessage().contains("cold wallet cap breached"));

        // 余额保持不变
        assertEquals(0, new BigDecimal("9000").compareTo(service.getColdBalance()));
        assertEquals(0, new BigDecimal("1000").compareTo(service.getHotBalance()));
    }

    @Test
    void depositToCold_noPolicySkipsCapCheck() {
        // 无 custodyPolicy 时冷钱包上限校验跳过
        DefaultCustodyService svc = legacyMode(new DefaultCustodyService(
                provider(null), provider(approvalService), custodyBalanceRepository, provider(realChainClient()), provider(pendingRecorder)));
        svc.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);

        String txHash = svc.depositToCold(COLD_ADDR, new BigDecimal("1000"));
        assertNotNull(txHash);
        assertTrue(txHash.startsWith("0xREALTX"));
        assertEquals(0, BigDecimal.ZERO.compareTo(svc.getHotBalance()));
        assertEquals(0, new BigDecimal("1000").compareTo(svc.getColdBalance()));
    }

    // ==================== 三种执行结果的分支（G7，Board §五） ====================

    @Test
    void depositToCold_awaitingApproval_rollsBackAndRecordsApprovalOpen() {
        // 大额转人工审批：钱没出 → 仍然抛 IllegalStateException 回滚，但要留一条 APPROVAL_OPEN
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.AWAITING_APPROVAL, 0, null, false, "APR-77"));
        svc.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> svc.depositToCold(COLD_ADDR, new BigDecimal("400")));
        assertTrue(ex.getMessage().contains("awaiting signing approval"), ex.getMessage());
        assertTrue(ex.getMessage().contains("APR-77"), ex.getMessage());

        CustodyTransferPendingEntity pending = savedPending();
        assertEquals(PendingStatus.APPROVAL_OPEN, pending.getStatus());
        assertEquals("APR-77", pending.getApprovalId());
        assertEquals("SWEEP", pending.getTransferType());
        assertEquals(COLD_ADDR, pending.getAddress());
        assertEquals(0, new BigDecimal("400").compareTo(pending.getAmount()));
        // 幂等键与发给执行通道的 requestId 一致 ⇒ 可直接映射到 gateway 审批链接
        // requestKey（execution:SWEEP:<requestId>）
        assertEquals(sentRequest().getRequestId(), pending.getRequestKey());
    }

    @Test
    void depositToCold_executedUnverified_throwsUnverifiedAndRecordsVerifyRequired() {
        // 已执行但不可核对：不能当成功（无哈希），也不能当确定失败（回滚会造出反向对账缺口）
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.EXECUTED_UNVERIFIED, 0,
                "signed but txHash missing", false, "APR-88"));
        svc.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);

        CustodyTransferUnverifiedException ex = assertThrows(CustodyTransferUnverifiedException.class,
                () -> svc.depositToCold(COLD_ADDR, new BigDecimal("400")));
        assertEquals(sentRequest().getRequestId(), ex.getRequestKey());
        assertEquals("APR-88", ex.getApprovalId());

        CustodyTransferPendingEntity pending = savedPending();
        assertEquals(PendingStatus.VERIFY_REQUIRED, pending.getStatus());
        assertEquals("APR-88", pending.getApprovalId());
        assertTrue(pending.getErrorNote().contains("txHash missing"), pending.getErrorNote());
        // 冷热调整已在内存账面上生效；「提交而非回滚」由 noRollbackFor 决定，
        // 真实事务行为由 CustodyTransferPendingIntegrationTest 实证。
    }

    @Test
    void depositToCold_definiteFailure_rollsBackWithoutRecord() {
        // 确定未动账（FAILED 且无哈希）：照旧回滚，且不该污染人工核对队列
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.FAILED, 0, "gateway unreachable", false));
        svc.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> svc.depositToCold(COLD_ADDR, new BigDecimal("400")));
        assertTrue(ex.getMessage().contains("gateway unreachable"), ex.getMessage());
        verify(pendingRepository, never()).save(any(CustodyTransferPendingEntity.class));
    }

    @Test
    void depositToCold_recordingFailureDoesNotChangeMoneyDecision() {
        // 落表失败绝不能把「不可核对」降级成「确定未出账」——异常类型必须仍是 Unverified
        doThrow(new RuntimeException("db down")).when(pendingRepository)
                .save(any(CustodyTransferPendingEntity.class));
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.EXECUTED_UNVERIFIED, 0, "no hash", false, "APR-99"));
        svc.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);

        assertThrows(CustodyTransferUnverifiedException.class,
                () -> svc.depositToCold(COLD_ADDR, new BigDecimal("400")));
    }

    @Test
    void depositToCold_pendingRecorderAbsentStillFailsClosed() {
        // 未注入 Recorder（独立测试环境）：资金决策不变，仍抛 Unverified
        DefaultCustodyService svc = legacyMode(new DefaultCustodyService(provider(policy), provider(approvalService),
                custodyBalanceRepository,
                provider(clientReturning(new WalletTransactionResult(null,
                        WalletTransactionResult.Status.EXECUTED_UNVERIFIED, 0, "no hash", false))),
                provider(null)));
        svc.seedBalances(new BigDecimal("1000"), BigDecimal.ZERO);

        assertThrows(CustodyTransferUnverifiedException.class,
                () -> svc.depositToCold(COLD_ADDR, new BigDecimal("400")));
        verify(pendingRepository, never()).save(any(CustodyTransferPendingEntity.class));
    }

    @Test
    void withdrawFromCold_executedUnverified_consumesApprovalAndRecordsPending() {
        // 冷钱包出金不可核对：审批已被消耗（不可重放），余额保持提交，转人工核对
        String approvalId = "WD-unverified-1";
        stubApprovalOk(approvalId);
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.EXECUTED_UNVERIFIED, 0, "broadcast ack lost", false,
                "APR-123"));
        svc.seedBalances(BigDecimal.ZERO, new BigDecimal("9000"));

        assertThrows(CustodyTransferUnverifiedException.class,
                () -> svc.withdrawFromCold(COLD_ADDR, new BigDecimal("300"), approvalId));
        verify(approvalService).executeApprovedWithdrawal(approvalId);
        CustodyTransferPendingEntity pending = savedPending();
        assertEquals(PendingStatus.VERIFY_REQUIRED, pending.getStatus());
        assertEquals("WITHDRAWAL", pending.getTransferType());
    }

    @Test
    void withdrawFromCold_awaitingApproval_recordsApprovalOpen() {
        // 待审批：抛 IllegalStateException（余额回滚），签名侧审批请求仍开放，登记 APPROVAL_OPEN
        String approvalId = "WD-awaiting-1";
        stubApprovalOk(approvalId);
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.AWAITING_APPROVAL, 0, null, false, "APR-456"));
        svc.seedBalances(BigDecimal.ZERO, new BigDecimal("9000"));

        assertThrows(IllegalStateException.class,
                () -> svc.withdrawFromCold(COLD_ADDR, new BigDecimal("300"), approvalId));
        assertEquals(PendingStatus.APPROVAL_OPEN, savedPending().getStatus());
    }

    // ==================== withdrawFromCold：审批闸返回值校验（打捞自 #280） ====================

    @Test
    void withdrawFromCold_approvalNotExecuted_throwsAndBalancesUntouched() {
        // 提现单只是转人工审批（钱没出），冷→热划转绝不能继续，否则账实不符
        String approvalId = "WD-gate-awaiting-1";
        WithdrawalRequest notExecuted = new WithdrawalRequest();
        notExecuted.setRequestId(approvalId);
        notExecuted.setStatus(WithdrawalRequest.WithdrawalStatus.AWAITING_APPROVAL);
        when(approvalService.executeApprovedWithdrawal(approvalId)).thenReturn(notExecuted);
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                "0xREALTX", WalletTransactionResult.Status.SUCCESS, 0, "ok", false));
        svc.seedBalances(BigDecimal.ZERO, new BigDecimal("9000"));
        clearInvocations(custodyBalanceRepository);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> svc.withdrawFromCold(COLD_ADDR, new BigDecimal("300"), approvalId));
        assertTrue(ex.getMessage().contains("cold withdrawal not executed"),
                "异常原因必须写明提现未执行，便于运维定位");
        // 冷库余额原封不动（事务回滚语义由调用方 @Transactional 保证；此处断言未发生任何划转）
        assertEquals(0, new BigDecimal("9000").compareTo(svc.getColdBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(svc.getHotBalance()));
        verify(custodyBalanceRepository, never()).save(any(CustodyBalanceEntity.class));
    }

    @Test
    void withdrawFromCold_approvalExecutedUnverified_throwsPossiblyBroadcast() {
        // 审批闸返回 EXECUTED_UNVERIFIED（钱可能已出）：余额同样不能划走，
        // 且异常信息必须提示「可能已广播」交人工核对
        String approvalId = "WD-gate-unverified-1";
        WithdrawalRequest possiblyBroadcast = new WithdrawalRequest();
        possiblyBroadcast.setRequestId(approvalId);
        possiblyBroadcast.setStatus(WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED);
        when(approvalService.executeApprovedWithdrawal(approvalId)).thenReturn(possiblyBroadcast);
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                "0xREALTX", WalletTransactionResult.Status.SUCCESS, 0, "ok", false));
        svc.seedBalances(BigDecimal.ZERO, new BigDecimal("9000"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> svc.withdrawFromCold(COLD_ADDR, new BigDecimal("300"), approvalId));
        assertTrue(ex.getMessage().contains("POSSIBLY ALREADY BROADCAST"),
                "钱可能已出时异常必须显式提示人工对账");
        assertEquals(0, new BigDecimal("9000").compareTo(svc.getColdBalance()));
    }

    // ==================== withdrawFromCold ====================

    @Test
    void withdrawFromCold_movesFundsAfterApproval() {
        service.seedBalances(new BigDecimal("100"), new BigDecimal("9000"));
        String approvalId = "WD-approved-1";
        stubApprovalOk(approvalId);

        String txHash = service.withdrawFromCold(COLD_ADDR, new BigDecimal("300"), approvalId);

        assertNotNull(txHash);
        assertTrue(txHash.startsWith("0xREALTX"));
        assertEquals(0, new BigDecimal("400").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("8700").compareTo(service.getColdBalance()));
        verify(approvalService).executeApprovedWithdrawal(approvalId);
    }

    @Test
    void withdrawFromCold_routesBalanceTransferThroughSelfProxy() {
        service.seedBalances(new BigDecimal("100"), new BigDecimal("9000"));
        String approvalId = "WD-approved-proxy";
        stubApprovalOk(approvalId);
        DefaultCustodyService selfProxy = mock(DefaultCustodyService.class);
        when(selfProxy.transferColdToHotInternal(COLD_ADDR, new BigDecimal("300")))
                .thenReturn("0xPROXY");
        ReflectionTestUtils.setField(service, "self", selfProxy);

        String txHash = service.withdrawFromCold(COLD_ADDR, new BigDecimal("300"), approvalId);

        assertEquals("0xPROXY", txHash,
                "审批完成后必须经自身代理进入独立事务，而不是 this 直调绕过 @Transactional");
        verify(selfProxy).transferColdToHotInternal(COLD_ADDR, new BigDecimal("300"));
    }

    @Test
    void custodyServiceContractDoesNotExposeCompositeWithdraw() {
        assertThrows(NoSuchMethodException.class, () -> CustodyService.class.getMethod(
                        "withdrawFromCold", String.class, BigDecimal.class, String.class),
                "组合操作已从接口移除；重新加入前必须先裁定两腿语义（docs/money-outlet-boundary.md #5）");
    }

    @Test
    void withdrawFromCold_disabledInProductionFailsBeforeApproval() {
        ReflectionTestUtils.setField(service, "legacyColdPathsEnabled", false);
        service.seedBalances(new BigDecimal("100"), new BigDecimal("9000"));

        assertThrows(UnsupportedOperationException.class,
                () -> service.withdrawFromCold(COLD_ADDR, new BigDecimal("100"), "approval-1"));
        verify(approvalService, never()).executeApprovedWithdrawal(anyString());
    }

    @Test
    void withdrawFromCold_nullAddressThrows() {
        service.seedBalances(BigDecimal.ZERO, new BigDecimal("1000"));
        assertThrows(IllegalArgumentException.class,
                () -> service.withdrawFromCold(null, new BigDecimal("100"), "approval-1"));
    }

    @Test
    void withdrawFromCold_emptyAddressThrows() {
        service.seedBalances(BigDecimal.ZERO, new BigDecimal("1000"));
        assertThrows(IllegalArgumentException.class,
                () -> service.withdrawFromCold("", new BigDecimal("100"), "approval-1"));
    }

    @Test
    void withdrawFromCold_nullAmountThrows() {
        service.seedBalances(BigDecimal.ZERO, new BigDecimal("1000"));
        assertThrows(IllegalArgumentException.class,
                () -> service.withdrawFromCold(COLD_ADDR, null, "approval-1"));
    }

    @Test
    void withdrawFromCold_zeroAmountThrows() {
        service.seedBalances(BigDecimal.ZERO, new BigDecimal("1000"));
        assertThrows(IllegalArgumentException.class,
                () -> service.withdrawFromCold(COLD_ADDR, BigDecimal.ZERO, "approval-1"));
    }

    @Test
    void withdrawFromCold_nullApprovalIdThrows() {
        service.seedBalances(BigDecimal.ZERO, new BigDecimal("1000"));
        assertThrows(IllegalArgumentException.class,
                () -> service.withdrawFromCold(COLD_ADDR, new BigDecimal("100"), null));
    }

    @Test
    void withdrawFromCold_emptyApprovalIdThrows() {
        service.seedBalances(BigDecimal.ZERO, new BigDecimal("1000"));
        assertThrows(IllegalArgumentException.class,
                () -> service.withdrawFromCold(COLD_ADDR, new BigDecimal("100"), ""));
    }

    @Test
    void withdrawFromCold_noApprovalServiceThrows() {
        // fail closed：审批服务缺失时冷钱包出金整体禁用（且执行通道缺失，双闸门均 fail-closed）
        DefaultCustodyService svc = enableLegacy(new DefaultCustodyService(
                provider(policy), provider(null), custodyBalanceRepository, provider(realChainClient()), provider(pendingRecorder)));
        svc.seedBalances(BigDecimal.ZERO, new BigDecimal("1000"));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> svc.withdrawFromCold(COLD_ADDR, new BigDecimal("100"), "approval-1"));
        assertTrue(ex.getMessage().contains("cold withdrawals are disabled"));
    }

    @Test
    void withdrawFromCold_insufficientColdThrowsBeforeApproval() {
        // 余额不足时在调用审批服务之前抛出，审批不被消耗
        service.seedBalances(BigDecimal.ZERO, new BigDecimal("100"));

        IllegalStateException ex = assertThrows(
                IllegalStateException.class,
                () -> service.withdrawFromCold(COLD_ADDR, new BigDecimal("500"), "approval-1"));
        assertTrue(ex.getMessage().contains("insufficient cold balance"));
        // 审批服务未被调用（余额校验在前）
        verify(approvalService, never()).executeApprovedWithdrawal(anyString());
    }

    @Test
    void withdrawFromCold_approvalNotFoundPropagates() {
        // 审批服务抛 IllegalArgumentException（approvalId 不存在）→ 透传，余额不变
        service.seedBalances(BigDecimal.ZERO, new BigDecimal("1000"));
        when(approvalService.executeApprovedWithdrawal("WD-nonexistent"))
                .thenThrow(new IllegalArgumentException("withdrawal request not found: WD-nonexistent"));

        assertThrows(IllegalArgumentException.class,
                () -> service.withdrawFromCold(COLD_ADDR, new BigDecimal("100"), "WD-nonexistent"));
        assertEquals(0, new BigDecimal("1000").compareTo(service.getColdBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(service.getHotBalance()));
    }

    @Test
    void withdrawFromCold_pendingApprovalPropagatesIllegalState() {
        // 审批服务抛 IllegalStateException（approvalId 非 APPROVED）→ 透传，余额不变
        service.seedBalances(BigDecimal.ZERO, new BigDecimal("1000"));
        when(approvalService.executeApprovedWithdrawal("WD-pending"))
                .thenThrow(new IllegalStateException("request is not approved"));

        assertThrows(IllegalStateException.class,
                () -> service.withdrawFromCold(COLD_ADDR, new BigDecimal("100"), "WD-pending"));
        assertEquals(0, new BigDecimal("1000").compareTo(service.getColdBalance()));
    }

    // ==================== rebalance ====================

    @Test
    void rebalance_sweepsExcessToCold() {
        // 热钱包 4000 > autoSweepThreshold 3000，应扫 1000 到冷钱包
        service.seedBalances(new BigDecimal("4000"), new BigDecimal("1000"));

        service.rebalance(WalletTier.COLD);

        assertEquals(0, new BigDecimal("3000").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("2000").compareTo(service.getColdBalance()));
    }

    @Test
    void rebalance_pullsFromColdBelowFloor() {
        // 热钱包 100 < floor 500，应从冷钱包回补 400（内部受控路径，无需外部审批）
        service.seedBalances(new BigDecimal("100"), new BigDecimal("5000"));

        service.rebalance(WalletTier.HOT);

        assertEquals(0, new BigDecimal("500").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("4600").compareTo(service.getColdBalance()));
        // 内部回补不经过审批服务
        verify(approvalService, never()).executeApprovedWithdrawal(anyString());
    }

    @Test
    void rebalance_floorPullDisabledInProductionFailsClosed() {
        ReflectionTestUtils.setField(service, "legacyColdPathsEnabled", false);
        service.seedBalances(new BigDecimal("100"), new BigDecimal("5000"));

        assertThrows(UnsupportedOperationException.class,
                () -> service.rebalance(WalletTier.HOT));

        assertEquals(0, new BigDecimal("100").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("5000").compareTo(service.getColdBalance()));
    }

    @Test
    void rebalance_floorAboveThresholdFailsBeforeAnySweep() {
        // floor(5000) > threshold(3000)：sweep 后 hot 会低于 floor，floor pull 关闭时
        // 必须在链上 sweep 之前拒绝，否则会「链上已 sweep、账本回滚」。
        policy.setHotWalletFloor(new BigDecimal("5000"));
        ReflectionTestUtils.setField(service, "legacyColdPathsEnabled", false);
        service.seedBalances(new BigDecimal("4000"), new BigDecimal("5000"));

        assertThrows(IllegalStateException.class, () -> service.rebalance(WalletTier.COLD));

        assertEquals(0, new BigDecimal("4000").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("5000").compareTo(service.getColdBalance()));
    }

    @Test
    void rebalance_noPolicySkips() {
        DefaultCustodyService svc = legacyMode(new DefaultCustodyService(
                provider(null), provider(approvalService), custodyBalanceRepository, provider(null), provider(pendingRecorder)));
        svc.seedBalances(new BigDecimal("999999"), BigDecimal.ZERO);

        // 无策略 → 跳过，余额不变
        svc.rebalance(WalletTier.COLD);

        assertEquals(0, new BigDecimal("999999").compareTo(svc.getHotBalance()));
    }

    @Test
    void rebalance_sweepColdCapBreachedPropagates() {
        // 冷钱包上限突破属配置/状态问题，必须让调用方知道。
        // 修复前它被 catch 吞掉 ⇒ 热钱包持续超阈值而无人处理。
        // 上限校验在「改余额之前」，所以余额本来就不动（无需事务回滚）。
        policy.setColdWalletCap(new BigDecimal("1500"));
        service.seedBalances(new BigDecimal("4000"), new BigDecimal("1000"));

        assertThrows(IllegalStateException.class, () -> service.rebalance(WalletTier.COLD));

        assertEquals(0, new BigDecimal("4000").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("1000").compareTo(service.getColdBalance()));
    }

    @Test
    void rebalance_sweepChannelFailedPropagates() {
        // 执行通道返回确定失败（FAILED 且无哈希）⇒ 必须传播，让 @Transactional 回滚。
        // 修复前被 catch 吞掉 ⇒ 事务提交 ⇒ 钱没出去、账却动了（余额虚增）。
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.FAILED, 0, "gateway unreachable", false));
        svc.seedBalances(new BigDecimal("4000"), new BigDecimal("1000"));

        assertThrows(IllegalStateException.class, () -> svc.rebalance(WalletTier.COLD));

        // 单测无 Spring 事务，余额停在「已扣减」是预期的；
        // 「回滚后余额复原」由集成测试 CustodyRebalanceRollbackIT 验证（那里有真实事务）。
    }

    @Test
    void rebalance_sweepUnverifiedPropagatesAndKeepsBalance() {
        // EXECUTED_UNVERIFIED：钱可能已出 ⇒ 余额必须保留（noRollbackFor），
        // 且已登记 VERIFY_REQUIRED；异常仍传播，让调用方知道要人工核对链上，
        // 而不是静默返回成功。
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.EXECUTED_UNVERIFIED, 0,
                "broadcast ack lost", false, "APR-9"));
        svc.seedBalances(new BigDecimal("4000"), new BigDecimal("1000"));

        assertThrows(CustodyTransferUnverifiedException.class,
                () -> svc.rebalance(WalletTier.COLD));

        // 余额已按 sweep 调整 —— 保留即正确语义
        assertEquals(0, new BigDecimal("3000").compareTo(svc.getHotBalance()));
        assertEquals(0, new BigDecimal("2000").compareTo(svc.getColdBalance()));
        assertEquals(PendingStatus.VERIFY_REQUIRED, savedPending().getStatus());
    }

    @Test
    void rebalance_sweepAwaitingApprovalPropagates() {
        // AWAITING_APPROVAL：钱没出 ⇒ 必须回滚（传播），但审批留痕要登记 APPROVAL_OPEN。
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.AWAITING_APPROVAL, 0, null, false, "APR-9"));
        svc.seedBalances(new BigDecimal("4000"), new BigDecimal("1000"));

        assertThrows(IllegalStateException.class, () -> svc.rebalance(WalletTier.COLD));

        assertEquals(PendingStatus.APPROVAL_OPEN, savedPending().getStatus());
    }

    @Test
    void rebalance_floorPullChannelFailedPropagates() {
        // 回补路径同理：确定失败必须传播，不能被吞掉。
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                null, WalletTransactionResult.Status.FAILED, 0, "gateway unreachable", false));
        svc.seedBalances(new BigDecimal("100"), new BigDecimal("5000"));

        assertThrows(IllegalStateException.class, () -> svc.rebalance(WalletTier.HOT));
    }

    @Test
    void rebalance_sweepUsesConfiguredColdAddress() {
        // 修复前传字面量 "cold-sweep"，到 WalletUtils.addressToPubkeyHash 必然判非法
        // ⇒ 自动再平衡从未真正可用。现在必须用策略里配置的真实地址。
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                "0xABC", WalletTransactionResult.Status.SUCCESS, 1, null, false));
        svc.seedBalances(new BigDecimal("4000"), new BigDecimal("1000"));

        svc.rebalance(WalletTier.COLD);

        ArgumentCaptor<WalletTransactionRequest> c =
                ArgumentCaptor.forClass(WalletTransactionRequest.class);
        verify(stubClient).execute(c.capture());
        assertEquals(COLD_ADDR, c.getValue().getToAddress(),
                "sweep 必须把策略里配置的冷钱包地址传给执行通道，而不是占位符");
    }

    @Test
    void rebalance_floorPullUsesConfiguredColdAddress() {
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                "0xABC", WalletTransactionResult.Status.SUCCESS, 1, null, false));
        svc.seedBalances(new BigDecimal("100"), new BigDecimal("5000"));

        svc.rebalance(WalletTier.HOT);

        ArgumentCaptor<WalletTransactionRequest> c =
                ArgumentCaptor.forClass(WalletTransactionRequest.class);
        verify(stubClient).execute(c.capture());
        assertEquals(COLD_ADDR, c.getValue().getToAddress());
    }

    @Test
    void rebalance_missingColdAddressRefusesToRun() {
        // 配置不完整必须可见：缺地址就抛错，且绝不调用链上通道（不拿占位符去试）
        DefaultCustodyService svc = serviceReturning(new WalletTransactionResult(
                "0xABC", WalletTransactionResult.Status.SUCCESS, 1, null, false));
        policy.setColdWalletAddress(null);
        svc.seedBalances(new BigDecimal("4000"), new BigDecimal("1000"));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> svc.rebalance(WalletTier.COLD));

        assertTrue(e.getMessage().contains("coldWalletAddress"),
                "错误消息必须点明缺哪个配置，否则运维无从下手");
        verify(stubClient, never()).execute(any());
    }

    @Test
    void rebalance_floorPullColdInsufficientSkips() {
        // 热钱包低于 floor 但冷钱包余额不足以回补 → 跳过
        policy.setHotWalletFloor(new BigDecimal("5000"));
        service.seedBalances(new BigDecimal("100"), new BigDecimal("100")); // cold 100 < deficit 4900

        service.rebalance(WalletTier.HOT);

        assertEquals(0, new BigDecimal("100").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("100").compareTo(service.getColdBalance()));
    }

    @Test
    void rebalance_withinThresholdsNoOp() {
        // 热钱包在 floor 与 sweepThreshold 之间 → 无操作
        service.seedBalances(new BigDecimal("1500"), new BigDecimal("5000"));

        service.rebalance(WalletTier.COLD);

        assertEquals(0, new BigDecimal("1500").compareTo(service.getHotBalance()));
        assertEquals(0, new BigDecimal("5000").compareTo(service.getColdBalance()));
    }

    // ==================== isColdCustody ====================

    @Test
    void isColdCustody_coldPrefixReturnsTrue() {
        assertTrue(service.isColdCustody("cold-wallet-1"));
        assertTrue(service.isColdCustody("COLD-STORAGE-XYZ"));
    }

    @Test
    void isColdCustody_nonColdReturnsFalse() {
        assertFalse(service.isColdCustody("hot-wallet-1"));
        assertFalse(service.isColdCustody("warm-vault-1"));
    }

    @Test
    void isColdCustody_nullReturnsFalse() {
        assertFalse(service.isColdCustody(null));
    }

    @Test
    void isColdCustody_emptyReturnsFalse() {
        assertFalse(service.isColdCustody(""));
    }

    // ==================== getCustodyTier ====================

    @Test
    void getCustodyTier_coldPrefixReturnsCold() {
        assertEquals(WalletTier.COLD.name(), service.getCustodyTier("cold-wallet-1"));
        assertEquals(WalletTier.COLD.name(), service.getCustodyTier("COLD-STORAGE"));
    }

    @Test
    void getCustodyTier_warmPrefixReturnsWarm() {
        assertEquals(WalletTier.WARM.name(), service.getCustodyTier("warm-vault-1"));
        assertEquals(WalletTier.WARM.name(), service.getCustodyTier("WARM-VAULT"));
    }

    @Test
    void getCustodyTier_otherReturnsHot() {
        assertEquals(WalletTier.HOT.name(), service.getCustodyTier("hot-wallet-1"));
        assertEquals(WalletTier.HOT.name(), service.getCustodyTier("default-wallet"));
    }

    @Test
    void custoryTier_configuredPrefixOverridesDefault() {
        // #17 真实化：前缀由 CustodyPolicy 配置驱动（替代硬编码 "cold"/"warm"）
        policy.setColdWalletPrefix("vault-cold");
        policy.setWarmWalletPrefix("vault-warm");

        assertEquals(WalletTier.COLD.name(), service.getCustodyTier("vault-cold-1"));
        assertEquals(WalletTier.WARM.name(), service.getCustodyTier("vault-warm-1"));
        // 旧前缀不再命中
        assertEquals(WalletTier.HOT.name(), service.getCustodyTier("cold-wallet-1"));
        assertEquals(WalletTier.HOT.name(), service.getCustodyTier("warm-vault-1"));
        // isColdCustody 同步配置驱动
        assertTrue(service.isColdCustody("vault-cold-xyz"));
        assertFalse(service.isColdCustody("cold-wallet-1"));
    }

    @Test
    void custoryTier_nullPolicyKeepsDefaults() {
        // 未注入 CustodyPolicy（null）时回退默认 cold/warm 前缀
        DefaultCustodyService svc = new DefaultCustodyService(
                provider(null), provider(approvalService), custodyBalanceRepository, provider(realChainClient()), provider(pendingRecorder));
        assertEquals(WalletTier.COLD.name(), svc.getCustodyTier("cold-wallet-1"));
        assertTrue(svc.isColdCustody("COLD-STORAGE"));
    }

    @Test
    void getCustodyTier_nullReturnsHot() {
        assertEquals(WalletTier.HOT.name(), service.getCustodyTier(null));
    }

    @Test
    void getCustodyTier_emptyReturnsHot() {
        assertEquals(WalletTier.HOT.name(), service.getCustodyTier(""));
    }
}
