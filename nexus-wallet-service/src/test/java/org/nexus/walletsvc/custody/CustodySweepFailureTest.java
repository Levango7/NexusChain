package org.nexus.walletsvc.custody;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodySweepIntentRepository;
import org.nexus.walletsvc.repository.CustodyTransferPendingRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 归集失败分支：用测试子类注入 postLedger/complete 失败，避免 spy 到
 * Spring 事务代理时 matcher 失效/污染其它用例。
 *
 * <p>验证两条最后防线：</p>
 * <ul>
 *   <li>过账异常 → 不广播、意图 FAILED、余额不变；</li>
 *   <li>链上成功后 complete 失败 → 分录保持 POSTED、意图 UNVERIFIED、绝不冲正。</li>
 * </ul>
 *
 * <p>执行通道走 {@code nexus.wallet.execution.sandbox=true} 的内置沙箱实现，
 * 成功返回带 SIMULATED 前缀的哈希，不触碰任何真实网络。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nexus_wallet_sweep_failure_it;DB_CLOSE_DELAY=-1;"
                + "DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL",
        "nexus.custody.ledger-mode=true",
        "nexus.custody.cold-wallet-cap=1000000",
        "nexus.wallet.execution.sandbox=true"
})
@ActiveProfiles("test")
class CustodySweepFailureTest {

    private static final String COLD_ADDR =
            org.nexus.sdk.wallet.WalletUtils.pubkeyHashToAddress(
                    "eeee6666deadbeefdeadbeefdeadbeefdeadbeef");
    private static final String OPERATOR = "ops-a";
    private static final String APPROVER = "ops-b";

    @Autowired
    private CustodySweepIntentRepository intentRepository;

    @Autowired
    private CustodyLedgerService ledgerService;

    @Autowired
    private DefaultCustodyService custodyService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectProvider<CustodyPolicy> custodyPolicyProvider;

    @Autowired
    private CustodyBalanceRepository balanceRepository;

    @Autowired
    private CustodyLedgerEntryRepository entryRepository;

    @Autowired
    private CustodyTransferPendingRepository pendingRepository;

    @Autowired
    private CustodyWithdrawalDebitRepository debitRepository;

    @BeforeEach
    void reset() {
        intentRepository.deleteAll();
        pendingRepository.deleteAll();
        debitRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "sweep-fail", OPERATOR, APPROVER);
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
    @DisplayName("过账异常：不广播、意图 FAILED、无分录、余额不变")
    void postLedgerFailureMarksFailedWithoutBroadcast() {
        CustodySweepService service = failingService(true, false);

        assertThrows(RuntimeException.class,
                () -> service.sweep("SW-FAIL-1", COLD_ADDR, new BigDecimal("300")));

        CustodySweepService.SweepView view = service.get("SW-FAIL-1").orElseThrow();
        assertEquals("FAILED", view.status());
        assertTrue(view.chainTxHash() == null || view.chainTxHash().isBlank(),
                "过账失败绝不应产生链上哈希");
        assertEquals(0, new BigDecimal("1000").compareTo(balance("HOT")));
        assertEquals(0, BigDecimal.ZERO.compareTo(balance("COLD")));
        assertTrue(entryRepository.findByEntryKey("SWEEP_OUT:SW-FAIL-1").isEmpty());
        assertEquals(0L, pendingRepository.count(), "未广播就不应有待处置记录");
    }

    @Test
    @DisplayName("链上成功后 complete 失败：UNVERIFIED、分录保持 POSTED、不冲正")
    void completionFailureKeepsLedgerPosted() {
        CustodySweepService service = failingService(false, true);

        assertThrows(RuntimeException.class,
                () -> service.sweep("SW-FAIL-2", COLD_ADDR, new BigDecimal("300")));

        CustodySweepService.SweepView view = service.get("SW-FAIL-2").orElseThrow();
        assertEquals("UNVERIFIED", view.status());
        assertNotNull(view.chainTxHash(), "链上已成功，必须保留已知哈希供人工核对");
        assertEquals(0, new BigDecimal("699.998").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("300").compareTo(balance("COLD")));
        assertEquals(CustodyLedgerStatus.POSTED, entryRepository
                .findByEntryKey("SWEEP_OUT:SW-FAIL-2").orElseThrow().getStatus());
        assertTrue(entryRepository.findByEntryKey("SWEEP_FEE:SW-FAIL-2").isPresent(),
                "链上手续费必须在广播前预扣并留有分录");
    }

    private CustodySweepService failingService(boolean failPostLedger, boolean failComplete) {
        CustodySweepService service = new CustodySweepService(
                intentRepository, ledgerService, custodyService, transactionManager,
                custodyPolicyProvider) {
            @Override
            protected CustodyLedgerService.SweepResult postLedger(
                    String requestId, BigDecimal amount, BigDecimal coldCap,
                    BigDecimal hotTarget, BigDecimal hotFloor, BigDecimal fee) {
                if (failPostLedger) {
                    throw new RuntimeException("simulated ledger posting failure");
                }
                return super.postLedger(requestId, amount, coldCap, hotTarget, hotFloor, fee);
            }

            @Override
            protected void complete(String requestId, String txHash, BigDecimal fee) {
                if (failComplete) {
                    throw new RuntimeException("simulated completion failure");
                }
                super.complete(requestId, txHash, fee);
            }
        };
        ReflectionTestUtils.setField(service, "custodyAsset", "NEX");
        ReflectionTestUtils.setField(service, "coldCapText", "1000000");
        ReflectionTestUtils.setField(service, "ledgerMode", true);
        return service;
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
