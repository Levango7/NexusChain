package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WalletTransactionRequest;
import org.nexus.sdk.wallet.WalletTransactionResult;
import org.nexus.walletsvc.custody.CustodyLedgerService;
import org.nexus.walletsvc.custody.CustodySweepService;
import org.nexus.walletsvc.custody.CustodyTransferAwaitingApprovalException;
import org.nexus.walletsvc.custody.CustodyTransferUnverifiedException;
import org.nexus.walletsvc.execution.OnChainExecutionClient;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodySweepIntentRepository;
import org.nexus.walletsvc.repository.CustodyTransferPendingRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 真 H2 + Mock 执行通道：D Phase 1b 手工 HOT→COLD 归集状态机。
 *
 * <p>独立 H2 库 + ledger-mode=true；执行通道用 {@link MockitoBean} 精确控制
 * SUCCESS / FAILED / EXECUTED_UNVERIFIED 三种结果，断言账本两腿与状态的一致性。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nexus_wallet_sweep_it;DB_CLOSE_DELAY=-1;"
                + "DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL",
        "nexus.custody.ledger-mode=true",
        "nexus.custody.cold-wallet-cap=1000000"
})
@ActiveProfiles("test")
class CustodySweepServiceTest {

    private static final String COLD_ADDR =
            org.nexus.sdk.wallet.WalletUtils.pubkeyHashToAddress(
                    "eeee6666deadbeefdeadbeefdeadbeefdeadbeef");
    private static final String OPERATOR = "ops-a";
    private static final String APPROVER = "ops-b";

    @Autowired
    private CustodySweepService sweepService;

    @Autowired
    private CustodyLedgerService ledgerService;

    @Autowired
    private CustodyBalanceRepository balanceRepository;

    @Autowired
    private CustodyLedgerEntryRepository entryRepository;

    @Autowired
    private CustodySweepIntentRepository intentRepository;

    @Autowired
    private CustodyTransferPendingRepository pendingRepository;

    @Autowired
    private CustodyWithdrawalDebitRepository debitRepository;

    @Autowired
    private org.nexus.walletsvc.controller.WalletController walletController;

    @MockitoBean
    private OnChainExecutionClient executionClient;

    @BeforeEach
    void reset() {
        intentRepository.deleteAll();
        pendingRepository.deleteAll();
        debitRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
    }

    @AfterEach
    void cleanup() {
        intentRepository.deleteAll();
        pendingRepository.deleteAll();
        debitRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
    }

    @Test
    @DisplayName("成功：COMPLETED + 两腿 POSTED + 哈希；同 requestId 重试不二次广播")
    void sweepCompletesAndRetryIsIdempotent() {
        bootstrapHot("1000");
        when(executionClient.execute(any(WalletTransactionRequest.class)))
                .thenReturn(new WalletTransactionResult(
                        "0xsweepSuccessHash", WalletTransactionResult.Status.SUCCESS,
                        0, null, false));

        CustodySweepService.SweepView view =
                sweepService.sweep("SW-IT-1", COLD_ADDR, new BigDecimal("300"));

        assertEquals("COMPLETED", view.status());
        assertEquals("0xsweepSuccessHash", view.chainTxHash());
        assertEquals(0, new BigDecimal("699.998").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("300").compareTo(balance("COLD")));
        assertEquals(CustodyLedgerStatus.POSTED, entryRepository
                .findByEntryKey("SWEEP_OUT:SW-IT-1").orElseThrow().getStatus());
        assertEquals("0xsweepSuccessHash", entryRepository
                .findByEntryKey("SWEEP_IN:SW-IT-1").orElseThrow().getChainTxHash());
        assertEquals(CustodyLedgerStatus.POSTED, entryRepository
                .findByEntryKey("SWEEP_FEE:SW-IT-1").orElseThrow().getStatus());

        CustodySweepService.SweepView retry =
                sweepService.sweep("SW-IT-1", COLD_ADDR, new BigDecimal("300"));
        assertEquals("COMPLETED", retry.status());
        assertEquals(0, new BigDecimal("699.998").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("300").compareTo(balance("COLD")));
        verify(executionClient, times(1)).execute(any(WalletTransactionRequest.class));
    }

    @Test
    @DisplayName("HOT 不足：FAILED、不落分录、不调用链上")
    void insufficientHotFailsBeforeBroadcast() {
        bootstrapHot("100");

        CustodySweepService.SweepView view =
                sweepService.sweep("SW-IT-2", COLD_ADDR, new BigDecimal("200"));

        assertEquals("FAILED", view.status());
        assertTrue(view.reason().contains("insufficient HOT"));
        assertEquals(0, new BigDecimal("100").compareTo(balance("HOT")));
        assertEquals(0, BigDecimal.ZERO.compareTo(balance("COLD")));
        assertTrue(entryRepository.findByEntryKey("SWEEP_OUT:SW-IT-2").isEmpty());
        verify(executionClient, never()).execute(any(WalletTransactionRequest.class));
    }

    @Test
    @DisplayName("链上确定失败（confirmedNotExecuted=true）：两腿 REVERSED、余额恢复、FAILED")
    void definiteChainFailureReversesLedger() {
        bootstrapHot("1000");
        WalletTransactionResult confirmedFailure = new WalletTransactionResult(
                null, WalletTransactionResult.Status.FAILED,
                0, "gateway unreachable", false);
        confirmedFailure.setConfirmedNotExecuted(true);
        when(executionClient.execute(any(WalletTransactionRequest.class)))
                .thenReturn(confirmedFailure);

        assertThrows(IllegalStateException.class,
                () -> sweepService.sweep("SW-IT-3", COLD_ADDR, new BigDecimal("300")));

        assertEquals("FAILED", sweepService.get("SW-IT-3").orElseThrow().status());
        assertEquals(0, new BigDecimal("1000").compareTo(balance("HOT")));
        assertEquals(0, BigDecimal.ZERO.compareTo(balance("COLD")));
        assertEquals(CustodyLedgerStatus.REVERSED, entryRepository
                .findByEntryKey("SWEEP_OUT:SW-IT-3").orElseThrow().getStatus());
        assertEquals(CustodyLedgerStatus.REVERSED, entryRepository
                .findByEntryKey("SWEEP_IN:SW-IT-3").orElseThrow().getStatus());
    }

    @Test
    @DisplayName("链上结果不明：分录保持 POSTED、状态 UNVERIFIED、重试不再广播")
    void unverifiedKeepsLedgerPostedAndDoesNotRebroadcast() {
        bootstrapHot("1000");
        when(executionClient.execute(any(WalletTransactionRequest.class)))
                .thenReturn(new WalletTransactionResult(
                        null, WalletTransactionResult.Status.EXECUTED_UNVERIFIED,
                        0, "broadcast ack lost", false, "APR-SW-1"));

        assertThrows(CustodyTransferUnverifiedException.class,
                () -> sweepService.sweep("SW-IT-4", COLD_ADDR, new BigDecimal("300")));

        CustodySweepService.SweepView view = sweepService.get("SW-IT-4").orElseThrow();
        assertEquals("UNVERIFIED", view.status());
        assertNotNull(view.reason());
        assertEquals(0, new BigDecimal("699.998").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("300").compareTo(balance("COLD")));
        assertEquals(CustodyLedgerStatus.POSTED, entryRepository
                .findByEntryKey("SWEEP_OUT:SW-IT-4").orElseThrow().getStatus());
        assertTrue(sweepService.listAnomalies().stream()
                .anyMatch(v -> "SW-IT-4".equals(v.requestId())));

        // 同一 requestId 重试：直接返回 UNVERIFIED，不二次广播
        assertEquals("UNVERIFIED",
                sweepService.sweep("SW-IT-4", COLD_ADDR, new BigDecimal("300")).status());
        verify(executionClient, times(1)).execute(any(WalletTransactionRequest.class));
    }

    @Test
    @DisplayName("AWAITING_APPROVAL：两腿保持 POSTED、状态 UNVERIFIED、审批 ID 留痕、不二次广播")
    void awaitingApprovalKeepsLedgerPosted() {
        bootstrapHot("1000");
        when(executionClient.execute(any(WalletTransactionRequest.class)))
                .thenReturn(new WalletTransactionResult(
                        null, WalletTransactionResult.Status.AWAITING_APPROVAL,
                        0, null, false, "APR-SW-2"));

        assertThrows(CustodyTransferAwaitingApprovalException.class,
                () -> sweepService.sweep("SW-IT-6", COLD_ADDR, new BigDecimal("300")));

        CustodySweepService.SweepView view = sweepService.get("SW-IT-6").orElseThrow();
        assertEquals("UNVERIFIED", view.status());
        assertTrue(view.reason().contains("APR-SW-2"), view.reason());
        assertEquals(0, new BigDecimal("699.998").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("300").compareTo(balance("COLD")));
        assertEquals(CustodyLedgerStatus.POSTED, entryRepository
                .findByEntryKey("SWEEP_OUT:SW-IT-6").orElseThrow().getStatus());
    }

    @Test
    @DisplayName("FAILED 但 confirmedNotExecuted=false：不得冲正，保持 POSTED → UNVERIFIED")
    void unconfirmedFailureKeepsLedgerPosted() {
        bootstrapHot("1000");
        when(executionClient.execute(any(WalletTransactionRequest.class)))
                .thenReturn(new WalletTransactionResult(
                        null, WalletTransactionResult.Status.FAILED,
                        0, "no confirmation", false));

        assertThrows(CustodyTransferUnverifiedException.class,
                () -> sweepService.sweep("SW-IT-7", COLD_ADDR, new BigDecimal("300")));

        assertEquals("UNVERIFIED",
                sweepService.get("SW-IT-7").orElseThrow().status());
        assertEquals(0, new BigDecimal("699.998").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("300").compareTo(balance("COLD")));
        assertEquals(CustodyLedgerStatus.POSTED, entryRepository
                .findByEntryKey("SWEEP_OUT:SW-IT-7").orElseThrow().getStatus());
    }

    @Test
    @DisplayName("冷钱包 cap 超限：FAILED、不动余额、不调用链上")
    void coldCapExceededFailsBeforeBroadcast() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("2000000"),
                "sweep-it", OPERATOR, APPROVER);

        CustodySweepService.SweepView view =
                sweepService.sweep("SW-IT-8", COLD_ADDR, new BigDecimal("1500000"));

        assertEquals("FAILED", view.status());
        assertTrue(view.reason().contains("cold wallet cap"), view.reason());
        assertEquals(0, new BigDecimal("2000000").compareTo(balance("HOT")));
        assertEquals(0, BigDecimal.ZERO.compareTo(balance("COLD")));
        assertTrue(entryRepository.findByEntryKey("SWEEP_OUT:SW-IT-8").isEmpty());
        verify(executionClient, never()).execute(any(WalletTransactionRequest.class));
    }

    @Test
    @DisplayName("并发同 requestId：只广播一次，最终 COMPLETED")
    void concurrentSameRequestIdBroadcastsOnce() throws Exception {
        bootstrapHot("1000");
        when(executionClient.execute(any(WalletTransactionRequest.class)))
                .thenReturn(new WalletTransactionResult(
                        "0xconcurrentHash", WalletTransactionResult.Status.SUCCESS,
                        0, null, false));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<CustodySweepService.SweepView> task = () -> {
            start.await(5, TimeUnit.SECONDS);
            return sweepService.sweep("SW-IT-11", COLD_ADDR, new BigDecimal("300"));
        };
        Future<CustodySweepService.SweepView> first = pool.submit(task);
        Future<CustodySweepService.SweepView> second = pool.submit(task);
        start.countDown();
        first.get(30, TimeUnit.SECONDS);
        second.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        verify(executionClient, times(1)).execute(any(WalletTransactionRequest.class));
        assertEquals("COMPLETED", sweepService.get("SW-IT-11").orElseThrow().status());
        assertEquals(0, new BigDecimal("699.998").compareTo(balance("HOT")));
    }

    @Test
    @DisplayName("输入校验：非法地址/零金额/超精度/空白 requestId 均拒绝")
    void invalidInputsRejected() {
        bootstrapHot("1000");

        assertThrows(IllegalArgumentException.class,
                () -> sweepService.sweep("SW-BAD-1", "not-an-address", new BigDecimal("100")));
        assertThrows(IllegalArgumentException.class,
                () -> sweepService.sweep("SW-BAD-2", COLD_ADDR, BigDecimal.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> sweepService.sweep("SW-BAD-3", COLD_ADDR,
                        new BigDecimal("0.1234567890123456789")));
        assertThrows(IllegalArgumentException.class,
                () -> sweepService.sweep(" SW-BAD-4", COLD_ADDR, new BigDecimal("100")));

        assertTrue(intentRepository.findById("SW-BAD-1").isEmpty());
        assertTrue(intentRepository.findById("SW-BAD-2").isEmpty());
        assertTrue(intentRepository.findById("SW-BAD-3").isEmpty());
        assertTrue(intentRepository.findById(" SW-BAD-4").isEmpty());
        verify(executionClient, never()).execute(any(WalletTransactionRequest.class));
    }

    @Test
    @DisplayName("同一 requestId 参数不一致：fail-closed")
    void requestIdParameterMismatchFails() {
        bootstrapHot("1000");
        when(executionClient.execute(any(WalletTransactionRequest.class)))
                .thenReturn(new WalletTransactionResult(
                        "0xsweepHash2", WalletTransactionResult.Status.SUCCESS,
                        0, null, false));
        sweepService.sweep("SW-IT-5", COLD_ADDR, new BigDecimal("100"));

        assertThrows(IllegalStateException.class,
                () -> sweepService.sweep("SW-IT-5", COLD_ADDR, new BigDecimal("101")));
    }

    @Test
    @org.springframework.security.test.context.support.WithMockUser(
            username = "it-admin", roles = {"ADMIN"})
    @DisplayName("控制器接线：发起/查询/404/异常列表 + ADMIN 角色注解")
    void controllerWiringAndRoleAnnotation() throws Exception {
        bootstrapHot("1000");
        when(executionClient.execute(any(WalletTransactionRequest.class)))
                .thenReturn(new WalletTransactionResult(
                        "0xsweepControllerHash", WalletTransactionResult.Status.SUCCESS,
                        0, null, false));

        CustodySweepService.SweepView completed =
                walletController.sweepToCold("SW-CTRL-1", COLD_ADDR, new BigDecimal("300"));
        assertEquals("COMPLETED", completed.status());
        assertEquals("it-admin", completed.createdBy(),
                "归集意图必须记录发起 ADMIN 的 JWT subject");
        assertEquals(200, walletController.sweepStatus("SW-CTRL-1").getStatusCode().value());
        assertEquals(404, walletController.sweepStatus("UNKNOWN").getStatusCode().value());
        assertTrue(walletController.sweepAnomalies().isEmpty());

        java.lang.reflect.Method method = org.nexus.walletsvc.controller.WalletController.class
                .getMethod("sweepToCold", String.class, String.class, BigDecimal.class);
        org.springframework.security.access.prepost.PreAuthorize annotation =
                method.getAnnotation(org.springframework.security.access.prepost.PreAuthorize.class);
        assertNotNull(annotation, "sweepToCold 必须带 @PreAuthorize");
        assertTrue(annotation.value().contains("ADMIN"),
                "资金调拨端点必须只允许 ADMIN，实得: " + annotation.value());
    }

    private void bootstrapHot(String amount) {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal(amount), "sweep-it", OPERATOR, APPROVER);
    }

    private BigDecimal balance(String tier) {
        return balanceRepository.findByTier(tier).orElseThrow().getBalance();
    }

    private void setBalance(String tier, BigDecimal amount) {
        CustodyBalanceEntity entity = balanceRepository.findByTier(tier)
                .orElseGet(() -> {
                    CustodyBalanceEntity created = new CustodyBalanceEntity();
                    created.setTier(tier);
                    return created;
                });
        entity.setAsset("NEX");
        entity.setBalance(amount);
        balanceRepository.save(entity);
    }
}
