package org.nexus.walletsvc.custody;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.entity.CustodySweepIntentEntity;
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

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自动 HOT→COLD 归集（D Phase 1c）业务判定测试。
 *
 * <p>只测 {@link CustodyAutoSweepService} 的决策与幂等边界；状态机本身
 * （过账顺序、失败/不明冲正）已由 {@code CustodySweepServiceTest} 覆盖。
 * 执行通道用 {@code nexus.wallet.execution.sandbox=true}，不触碰真实网络。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nexus_wallet_auto_sweep_it;DB_CLOSE_DELAY=-1;"
                + "DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL",
        "nexus.custody.ledger-mode=true",
        "nexus.custody.cold-wallet-cap=1000000",
        "nexus.custody.integrity-check-enabled=false",
        "nexus.wallet.execution.sandbox=true"
})
@ActiveProfiles("test")
class CustodyAutoSweepServiceTest {

    private static final String COLD_ADDR =
            org.nexus.sdk.wallet.WalletUtils.pubkeyHashToAddress(
                    "aaaa1111deadbeefdeadbeefdeadbeefdeadbeef");
    private static final String OPERATOR = "ops-a";
    private static final String APPROVER = "ops-b";

    @Autowired
    private CustodySweepService sweepService;

    @Autowired
    private CustodyService custodyService;

    @Autowired
    private CustodyLedgerService ledgerService;

    @Autowired
    private CustodySweepIntentRepository intentRepository;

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
    }

    @AfterEach
    void cleanup() {
        reset();
    }

    @Test
    @DisplayName("超过阈值：归集 excess 到冷钱包，COMPLETED + createdBy=auto-sweep")
    void sweepsExcessToCold() {
        bootstrap("HOT", "1500");
        CustodyAutoSweepService service = autoSweep("1000", null, "1000");

        CustodySweepService.SweepView view = service.runOnce().orElseThrow();

        assertEquals("COMPLETED", view.status());
        assertEquals(0, new BigDecimal("499.998").compareTo(view.amount()));
        assertTrue(view.requestId().matches("AUTO-SWEEP:NEX:\\d{10}"), view.requestId());
        assertEquals("auto-sweep", view.createdBy());
        assertEquals(0, new BigDecimal("1000").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("499.998").compareTo(balance("COLD")));
        assertEquals(CustodyLedgerStatus.POSTED, entryRepository
                .findByEntryKey("SWEEP_OUT:" + view.requestId()).orElseThrow().getStatus());
        assertTrue(entryRepository
                .findByEntryKey("SWEEP_FEE:" + view.requestId()).isPresent(),
                "自动归集必须把链上手续费单独入账");
    }

    @Test
    @DisplayName("默认关闭：runOnce 不建意图、不动余额")
    void disabledDoesNothing() {
        bootstrap("HOT", "1500");
        CustodyAutoSweepService service = autoSweep("1000", null, "1000");
        ReflectionTestUtils.setField(service, "enabled", false);

        assertTrue(service.runOnce().isEmpty());
        assertEquals(0L, intentRepository.count());
        assertEquals(0, new BigDecimal("1500").compareTo(balance("HOT")));
    }

    @Test
    @DisplayName("未超过阈值：不归集")
    void belowThresholdDoesNothing() {
        bootstrap("HOT", "800");
        CustodyAutoSweepService service = autoSweep("1000", null, "1000");

        assertTrue(service.runOnce().isEmpty());
        assertEquals(0L, intentRepository.count());
        assertEquals(0, new BigDecimal("800").compareTo(balance("HOT")));
    }

    @Test
    @DisplayName("冷钱包 cap 只剩部分空间：只归集 capRoom，不越界")
    void sweepsOnlyRemainingCapRoom() {
        bootstrap("COLD", "300");
        bootstrap("HOT", "1500");
        CustodyAutoSweepService service = autoSweep("1000", null, "400");

        CustodySweepService.SweepView view = service.runOnce().orElseThrow();

        assertEquals("COMPLETED", view.status());
        assertEquals(0, new BigDecimal("100").compareTo(view.amount()));
        assertEquals(0, new BigDecimal("1399.998").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("400").compareTo(balance("COLD")));
    }

    @Test
    @DisplayName("存在 UNVERIFIED 归集意图：自动归集停止（先人工核对）")
    void unresolvedIntentBlocksAutoSweep() {
        bootstrap("HOT", "1500");
        intentRepository.save(intent("MANUAL-UNVERIFIED",
                CustodySweepIntentEntity.SweepStatus.UNVERIFIED));
        CustodyAutoSweepService service = autoSweep("1000", null, "1000");

        assertTrue(service.runOnce().isEmpty());
        assertEquals(1L, intentRepository.count());
        assertEquals(0, new BigDecimal("1500").compareTo(balance("HOT")));
    }

    @Test
    @DisplayName("存在 EXECUTING 归集意图：自动归集同样停止")
    void executingIntentBlocksAutoSweep() {
        bootstrap("HOT", "1500");
        intentRepository.save(intent("MANUAL-EXECUTING",
                CustodySweepIntentEntity.SweepStatus.EXECUTING));
        CustodyAutoSweepService service = autoSweep("1000", null, "1000");

        assertTrue(service.runOnce().isEmpty());
        assertEquals(1L, intentRepository.count());
        assertEquals(0, new BigDecimal("1500").compareTo(balance("HOT")));
    }

    @Test
    @DisplayName("跨小时不同 requestId 的第二个副本：账本锁下拒绝二次归集")
    void crossHourReplicaCannotDoubleSweep() {
        bootstrap("HOT", "1500");
        CustodyAutoSweepService service = autoSweep("1000", null, "1000");
        assertEquals("COMPLETED", service.runOnce().orElseThrow().status());

        // 模拟另一副本在相邻小时桶、仍按旧余额算出 500 并尝试过账
        CustodySweepService.SweepView second = sweepService.sweep(
                "AUTO-SWEEP:NEX:0000000000", COLD_ADDR, new BigDecimal("500"),
                "auto-sweep", new BigDecimal("1000"), null);

        assertEquals("FAILED", second.status());
        assertTrue(second.reason().contains("threshold"), second.reason());
        assertEquals(0, new BigDecimal("1000").compareTo(balance("HOT")));
        assertEquals(0, new BigDecimal("499.998").compareTo(balance("COLD")));
    }

    @Test
    @DisplayName("同一小时桶第二次 tick：即使余额重新超阈值也直接短路")
    void sameHourSecondTickIsShortCircuited() {
        bootstrap("HOT", "1500");
        CustodyAutoSweepService service = autoSweep("1000", null, "1000");
        CustodySweepService.SweepView first = service.runOnce().orElseThrow();
        assertEquals("COMPLETED", first.status());
        long entriesAfterFirst = entryRepository.count();

        // 模拟同小时内的新入账：余额重新超阈值，但幂等键已存在
        setBalance("HOT", new BigDecimal("1300"));
        assertTrue(service.runOnce().isEmpty());
        assertEquals(1L, intentRepository.count());
        assertEquals(entriesAfterFirst, entryRepository.count(), "不得产生第二组归集分录");
        assertEquals(0, new BigDecimal("1300").compareTo(balance("HOT")));
    }

    @Test
    @DisplayName("启用校验：floor > threshold / cap 缺失或非正 / WARM 目标 / 热地址重合都 fail-fast")
    void validatesEnabledConfiguration() {
        CustodyAutoSweepService floorAboveThreshold = autoSweep("1000", "2000", "1000");
        IllegalStateException floorError = assertThrows(IllegalStateException.class,
                floorAboveThreshold::validateConfiguration);
        assertTrue(floorError.getMessage().contains("hot-wallet-floor"), floorError.getMessage());

        CustodyAutoSweepService noCap = autoSweep("1000", null, null);
        IllegalStateException capError = assertThrows(IllegalStateException.class,
                noCap::validateConfiguration);
        assertTrue(capError.getMessage().contains("cold wallet cap"), capError.getMessage());

        CustodyAutoSweepService zeroCap = autoSweep("1000", null, "0");
        IllegalStateException zeroCapError = assertThrows(IllegalStateException.class,
                zeroCap::validateConfiguration);
        assertTrue(zeroCapError.getMessage().contains("must be positive"),
                zeroCapError.getMessage());

        CustodyPolicy warmPolicy = policy("1000", null, "1000");
        warmPolicy.setSweepTarget(org.nexus.sdk.wallet.WalletTier.WARM);
        IllegalStateException targetError = assertThrows(IllegalStateException.class,
                autoSweep(warmPolicy)::validateConfiguration);
        assertTrue(targetError.getMessage().contains("sweep-target=COLD"),
                targetError.getMessage());

        CustodyAutoSweepService sameAsPlatform = autoSweep("1000", null, "1000");
        ReflectionTestUtils.setField(sameAsPlatform, "platformWalletAddress", COLD_ADDR);
        IllegalStateException addressError = assertThrows(IllegalStateException.class,
                sameAsPlatform::validateConfiguration);
        assertTrue(addressError.getMessage().contains("platform-address"),
                addressError.getMessage());

        CustodyAutoSweepService longAsset = autoSweep("1000", null, "1000");
        ReflectionTestUtils.setField(longAsset, "custodyAsset", "ABCDEFGHIJKLMNOPQ");
        IllegalStateException assetError = assertThrows(IllegalStateException.class,
                longAsset::validateConfiguration);
        assertTrue(assetError.getMessage().contains("asset"), assetError.getMessage());
    }

    private CustodyAutoSweepService autoSweep(String threshold, String floor, String cap) {
        return autoSweep(policy(threshold, floor, cap));
    }

    private CustodyPolicy policy(String threshold, String floor, String cap) {
        CustodyPolicy policy = new CustodyPolicy(null, null, new BigDecimal(threshold));
        policy.setHotWalletFloor(floor == null ? null : new BigDecimal(floor));
        policy.setColdWalletCap(cap == null ? null : new BigDecimal(cap));
        policy.setColdWalletAddress(COLD_ADDR);
        return policy;
    }

    private CustodyAutoSweepService autoSweep(CustodyPolicy policy) {
        CustodyAutoSweepService service = new CustodyAutoSweepService(
                sweepService, custodyService, intentRepository, providerOf(policy));
        ReflectionTestUtils.setField(service, "enabled", true);
        ReflectionTestUtils.setField(service, "ledgerMode", true);
        ReflectionTestUtils.setField(service, "custodyAsset", "NEX");
        ReflectionTestUtils.setField(service, "coldCapText", "");
        return service;
    }

    private static ObjectProvider<CustodyPolicy> providerOf(CustodyPolicy policy) {
        return new ObjectProvider<>() {
            @Override
            public CustodyPolicy getObject() {
                return policy;
            }

            @Override
            public CustodyPolicy getObject(Object... args) {
                return policy;
            }
        };
    }

    private CustodySweepIntentEntity intent(String requestId,
                                            CustodySweepIntentEntity.SweepStatus status) {
        CustodySweepIntentEntity intent = new CustodySweepIntentEntity();
        intent.setRequestId(requestId);
        intent.setColdAddress(COLD_ADDR);
        intent.setAmount(new BigDecimal("100"));
        intent.setAsset("NEX");
        intent.setStatus(status);
        intent.setCreatedBy("manual-test");
        return intent;
    }

    private void bootstrap(String tier, String amount) {
        ledgerService.bootstrap(tier, "NEX", new BigDecimal(amount),
                "auto-sweep-test", OPERATOR, APPROVER);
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
