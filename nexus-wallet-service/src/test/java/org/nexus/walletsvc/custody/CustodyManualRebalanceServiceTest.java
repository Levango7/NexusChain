package org.nexus.walletsvc.custody;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryType;
import org.nexus.walletsvc.entity.CustodyLedgerSource;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.entity.CustodyManualRebalanceEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyManualRebalanceRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 人工 cold→hot 调拨（2026-12-29）：双签不自动过账；必须回填真实 txHash 与证据后
 * 才写 COLD-/HOT+ 两条 REBALANCE 分录，且限额/过期/余额/地址变更均在服务端强制。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nexus_wallet_manual_rebalance_it;DB_CLOSE_DELAY=-1;"
                + "DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL",
        "nexus.custody.ledger-mode=true",
        "nexus.custody.integrity-check-enabled=false",
        "nexus.custody.manual-rebalance.enabled=true",
        "nexus.custody.manual-rebalance.max-single-amount=1000",
        "nexus.custody.manual-rebalance.max-daily-amount=1500",
        "nexus.custody.manual-rebalance.hot-floor=50",
        "nexus.custody.manual-rebalance.ttl-seconds=3600",
        "nexus.custody.manual-rebalance.check-initial-delay-ms=3600000",
        "nexus.custody.manual-rebalance.expiry-initial-delay-ms=3600000",
        "nexus.custody.cold-wallet-address=0xtestcoldwallet000000000000000000",
        "nexus.wallet.platform-address=0xtestplatformwallet00000000000000"
})
@ActiveProfiles("test")
class CustodyManualRebalanceServiceTest {

    private static final String OPERATOR = "operator-1";
    private static final String ADMIN_A = "admin-a";
    private static final String ADMIN_B = "admin-b";
    private static final String TX_HASH = "0xabc123def4567890";
    private static final String EVIDENCE = "cold-ceremony:2026-12-29:001";

    @Autowired
    private CustodyManualRebalanceService service;

    @Autowired
    private CustodyManualRebalanceRepository proposalRepository;

    @Autowired
    private CustodyLedgerService ledgerService;

    @Autowired
    private CustodyBalanceRepository balanceRepository;

    @Autowired
    private CustodyLedgerEntryRepository entryRepository;

    @BeforeEach
    void reset() {
        proposalRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
        ledgerService.bootstrap("COLD", "NEX", new BigDecimal("1000"),
                "manual-rebalance-test:cold", OPERATOR, ADMIN_A);
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("100"),
                "manual-rebalance-test:hot", OPERATOR, ADMIN_A);
    }

    @AfterEach
    void cleanup() {
        proposalRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
    }

    @Test
    @DisplayName("双签后不自动过账；回填真实 txHash/证据确认后才写两腿 REBALANCE")
    void happyPathRequiresConfirmWithTxHash() {
        CustodyManualRebalanceService.View proposed = service.propose(
                "MR-1", new BigDecimal("100"), "replenish hot floor", OPERATOR);
        assertEquals("PROPOSED", proposed.status());
        assertEquals("0xtestplatformwallet00000000000000", proposed.hotAddress());
        assertEquals("0xtestcoldwallet000000000000000000", proposed.coldAddress());

        assertEquals("APPROVED", service.approve("MR-1", ADMIN_A).status());
        assertEquals("APPROVED", service.approve("MR-1", ADMIN_B).status());
        assertTrue(entryRepository.findByEntryKey("REBALANCE:MR-1:COLD").isEmpty());
        assertTrue(entryRepository.findByEntryKey("REBALANCE:MR-1:HOT").isEmpty());
        assertEquals(0, new BigDecimal("1000").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
        assertEquals(0, new BigDecimal("100").compareTo(
                ledgerService.getBalance("HOT", "NEX")));

        CustodyManualRebalanceService.View posted =
                service.confirm("MR-1", TX_HASH, EVIDENCE, OPERATOR);
        assertEquals("POSTED", posted.status());
        assertEquals(TX_HASH, posted.txHash());
        assertEquals(EVIDENCE, posted.evidenceRef());
        assertEquals(OPERATOR, posted.confirmedBy());
        assertEquals("REBALANCE:MR-1", posted.ledgerEntryKey());

        assertEquals(0, new BigDecimal("900").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
        assertEquals(0, new BigDecimal("200").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("1100").compareTo(
                ledgerService.getBalance("COLD", "NEX")
                        .add(ledgerService.getBalance("HOT", "NEX"))));

        CustodyLedgerEntryEntity coldEntry =
                entryRepository.findByEntryKey("REBALANCE:MR-1:COLD").orElseThrow();
        CustodyLedgerEntryEntity hotEntry =
                entryRepository.findByEntryKey("REBALANCE:MR-1:HOT").orElseThrow();
        assertEquals(CustodyLedgerEntryType.REBALANCE, coldEntry.getEntryType());
        assertEquals(CustodyLedgerEntryType.REBALANCE, hotEntry.getEntryType());
        assertEquals(CustodyLedgerSource.CUSTODY_REBALANCE, coldEntry.getSource());
        assertEquals(CustodyLedgerSource.CUSTODY_REBALANCE, hotEntry.getSource());
        assertEquals(CustodyLedgerStatus.POSTED, coldEntry.getStatus());
        assertEquals(CustodyLedgerStatus.POSTED, hotEntry.getStatus());
        assertEquals("COLD", coldEntry.getTier());
        assertEquals("HOT", hotEntry.getTier());
        assertEquals(0, new BigDecimal("-100").compareTo(coldEntry.getAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(hotEntry.getAmount()));
        assertEquals(TX_HASH, coldEntry.getChainTxHash());
        assertEquals(TX_HASH, hotEntry.getChainTxHash());
        assertEquals(EVIDENCE, coldEntry.getEvidenceRef());
        assertEquals(OPERATOR, coldEntry.getCreatedBy());
        assertEquals(ADMIN_B, coldEntry.getApprovedBy());

        // 确认幂等；余额不重复变化
        assertEquals("POSTED", service.confirm("MR-1", TX_HASH, EVIDENCE, OPERATOR).status());
        assertEquals(0, new BigDecimal("900").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
        assertEquals(0, new BigDecimal("200").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
        // 同 requestId 提案全等重试返回原状态；异额 fail-closed
        assertEquals("POSTED", service.propose(
                "MR-1", new BigDecimal("100"), "replenish hot floor", OPERATOR).status());
        assertThrows(CustodyManualRebalanceConflictException.class, () -> service.propose(
                "MR-1", new BigDecimal("101"), "replenish hot floor", OPERATOR));
    }

    @Test
    @DisplayName("提案人不能审批；同一审批人不能签两次；确认前必须完成两名 ADMIN 双签")
    void approvalRulesAndConfirmGate() {
        service.propose("MR-2", new BigDecimal("100"), "replenish hot floor", ADMIN_A);
        assertThrows(CustodyManualRebalanceConflictException.class,
                () -> service.approve("MR-2", ADMIN_A));
        assertEquals("PROPOSED", service.get("MR-2").orElseThrow().status());

        service.approve("MR-2", ADMIN_B);
        assertThrows(CustodyManualRebalanceConflictException.class,
                () -> service.approve("MR-2", ADMIN_B));
        assertEquals("APPROVED", service.get("MR-2").orElseThrow().status());
        assertThrows(CustodyManualRebalanceConflictException.class,
                () -> service.confirm("MR-2", TX_HASH, EVIDENCE, OPERATOR));
        assertTrue(entryRepository.findByEntryKey("REBALANCE:MR-2:COLD").isEmpty());

        String secondAdmin = "admin-c";
        assertEquals("APPROVED", service.approve("MR-2", secondAdmin).status());
        assertThrows(CustodyManualRebalanceConflictException.class,
                () -> service.approve("MR-2", "admin-d"));

        service.propose("MR-3", new BigDecimal("100"), "replenish hot floor", OPERATOR);
        assertThrows(CustodyManualRebalanceConflictException.class,
                () -> service.confirm("MR-3", TX_HASH, EVIDENCE, OPERATOR));
        assertTrue(entryRepository.findByEntryKey("REBALANCE:MR-3:COLD").isEmpty());
    }

    @Test
    @DisplayName("拒绝后不可审批/确认")
    void rejectedProposalCannotProceed() {
        service.propose("MR-4", new BigDecimal("100"), "replenish hot floor", OPERATOR);
        assertEquals("REJECTED",
                service.reject("MR-4", ADMIN_A, "not justified").status());
        assertThrows(CustodyManualRebalanceConflictException.class,
                () -> service.approve("MR-4", ADMIN_B));
        assertThrows(CustodyManualRebalanceConflictException.class,
                () -> service.confirm("MR-4", TX_HASH, EVIDENCE, OPERATOR));
    }

    @Test
    @DisplayName("单笔上限在提案阶段拒绝；日累计上限按已 POSTED 的 COLD 腿统计")
    void limitsAreEnforced() {
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "MR-5", new BigDecimal("1000.000000001"), "too precise", OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "MR-5", new BigDecimal("1001"), "over single", OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "MR-5", BigDecimal.ZERO, "zero", OPERATOR));

        service.propose("MR-6", new BigDecimal("1000"), "max single", OPERATOR);
        service.approve("MR-6", ADMIN_A);
        service.approve("MR-6", ADMIN_B);
        service.confirm("MR-6", TX_HASH, EVIDENCE, OPERATOR);
        // 日累计只统计 COLD 腿：已过账 1000 后再提 400 应为 1400 ≤ 1500
        // （若两腿都被 sum(abs) 计入会是 2000+400 > 1500，被误拒）。
        assertEquals("PROPOSED", service.propose(
                "MR-7A", new BigDecimal("400"), "within daily", OPERATOR).status());
        assertThrows(IllegalArgumentException.class, () -> service.propose(
                "MR-7B", new BigDecimal("600"), "over daily", OPERATOR));
    }

    @Test
    @DisplayName("超时：审批或确认时落 EXPIRED，不写分录、不动余额")
    void expiredProposalIsNotPosted() {
        service.propose("MR-8", new BigDecimal("100"), "expire at approve", OPERATOR);
        CustodyManualRebalanceEntity p8 = proposalRepository.findById("MR-8").orElseThrow();
        p8.setExpiresAt(LocalDateTime.now().minusSeconds(1));
        proposalRepository.save(p8);
        assertEquals("EXPIRED", service.approve("MR-8", ADMIN_A).status());
        assertTrue(entryRepository.findByEntryKey("REBALANCE:MR-8:COLD").isEmpty());

        service.propose("MR-9", new BigDecimal("100"), "expire at confirm", OPERATOR);
        service.approve("MR-9", ADMIN_A);
        service.approve("MR-9", ADMIN_B);
        CustodyManualRebalanceEntity p9 = proposalRepository.findById("MR-9").orElseThrow();
        p9.setExpiresAt(LocalDateTime.now().minusSeconds(1));
        proposalRepository.save(p9);
        assertEquals("EXPIRED", service.confirm("MR-9", TX_HASH, EVIDENCE, OPERATOR).status());
        assertTrue(entryRepository.findByEntryKey("REBALANCE:MR-9:COLD").isEmpty());
        assertEquals(0, new BigDecimal("1000").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
    }

    @Test
    @DisplayName("COLD 不足：确认失败且余额/分录不变")
    void insufficientColdBalanceRejected() {
        service.propose("MR-10", new BigDecimal("900"), "too much", OPERATOR);
        service.approve("MR-10", ADMIN_A);
        service.approve("MR-10", ADMIN_B);
        setBalance("COLD", new BigDecimal("50"));

        assertThrows(CustodyManualRebalanceConflictException.class,
                () -> service.confirm("MR-10", TX_HASH, EVIDENCE, OPERATOR));
        assertTrue(entryRepository.findByEntryKey("REBALANCE:MR-10:COLD").isEmpty());
        assertEquals(0, new BigDecimal("50").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
        assertEquals("APPROVED", service.get("MR-10").orElseThrow().status());
    }

    @Test
    @DisplayName("确认必须带真实 txHash 与证据，不接受 SIMULATED/空白/非法字符")
    void confirmEvidenceIsValidated() {
        approve("MR-11");
        assertThrows(IllegalArgumentException.class,
                () -> service.confirm("MR-11", " ", EVIDENCE, OPERATOR));
        assertThrows(IllegalArgumentException.class,
                () -> service.confirm("MR-11", "SIMULATED-abc", EVIDENCE, OPERATOR));
        assertThrows(IllegalArgumentException.class,
                () -> service.confirm("MR-11", "bad hash with space", EVIDENCE, OPERATOR));
        assertThrows(IllegalArgumentException.class,
                () -> service.confirm("MR-11", TX_HASH, " ", OPERATOR));
        assertThrows(IllegalArgumentException.class,
                () -> service.confirm("MR-11", TX_HASH, EVIDENCE, " "));
        assertTrue(entryRepository.findByEntryKey("REBALANCE:MR-11:COLD").isEmpty());
        assertEquals("APPROVED", service.get("MR-11").orElseThrow().status());
    }

    @Test
    @DisplayName("提案后热/冷地址配置变化：确认拒绝，要求新建申请")
    void addressChangeAfterProposalRejected() {
        approve("MR-12");
        Object original = ReflectionTestUtils.getField(service, "hotWalletAddress");
        try {
            ReflectionTestUtils.setField(service, "hotWalletAddress",
                    "0xchangedplatformwallet00000000000");
            assertThrows(CustodyManualRebalanceConflictException.class,
                    () -> service.confirm("MR-12", TX_HASH, EVIDENCE, OPERATOR));
            assertTrue(entryRepository.findByEntryKey("REBALANCE:MR-12:COLD").isEmpty());
        } finally {
            ReflectionTestUtils.setField(service, "hotWalletAddress", original);
        }
    }

    @Test
    @DisplayName("HOT 低于 hot-floor：只告警检查，不改余额、不写分录")
    void lowHotFloorCheckIsReadOnly() {
        setBalance("HOT", new BigDecimal("10"));
        long entriesBefore = entryRepository.count();
        service.checkHotFloor();
        assertEquals(0, new BigDecimal("10").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("1000").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
        assertEquals(entriesBefore, entryRepository.count());
    }

    @Test
    @DisplayName("启用配置校验：缺限额/TTL/地址、ledger-mode=false、同地址均拒绝")
    void configurationValidationIsFailClosed() {
        assertFalse(candidate("false", "", "", "", true, "0xhotwallet000000000000000000",
                "0xcoldwallet00000000000000000").isEnabled());

        assertThrows(IllegalStateException.class,
                () -> candidate("yes", "1000", "1500", "3600", true,
                        "0xhotwallet000000000000000000",
                        "0xcoldwallet00000000000000000").validateConfiguration());
        CustodyManualRebalanceService missingLimit = candidate("true", "", "1500", "3600",
                true, "0xhotwallet000000000000000000", "0xcoldwallet00000000000000000");
        assertThrows(IllegalStateException.class, missingLimit::validateConfiguration);
        CustodyManualRebalanceService missingHotFloor = candidate("true", "1000", "1500",
                "3600", true, "0xhotwallet000000000000000000",
                "0xcoldwallet00000000000000000");
        ReflectionTestUtils.setField(missingHotFloor, "hotFloorText", "");
        assertThrows(IllegalStateException.class, missingHotFloor::validateConfiguration);
        CustodyManualRebalanceService dailyBelowSingle = candidate("true", "1000", "999",
                "3600", true, "0xhotwallet000000000000000000",
                "0xcoldwallet00000000000000000");
        assertThrows(IllegalStateException.class, dailyBelowSingle::validateConfiguration);
        CustodyManualRebalanceService badTtl = candidate("true", "1000", "1500", "0",
                true, "0xhotwallet000000000000000000", "0xcoldwallet00000000000000000");
        assertThrows(IllegalStateException.class, badTtl::validateConfiguration);
        CustodyManualRebalanceService noLedger = candidate("true", "1000", "1500", "3600",
                false, "0xhotwallet000000000000000000", "0xcoldwallet00000000000000000");
        assertThrows(IllegalStateException.class, noLedger::validateConfiguration);
        CustodyManualRebalanceService noAddress = candidate("true", "1000", "1500", "3600",
                true, "", "0xcoldwallet00000000000000000");
        assertThrows(IllegalStateException.class, noAddress::validateConfiguration);
        CustodyManualRebalanceService sameAddress = candidate("true", "1000", "1500", "3600",
                true, "0xsamewallet00000000000000000",
                "0xsamewallet00000000000000000");
        assertThrows(IllegalStateException.class, sameAddress::validateConfiguration);

        CustodyManualRebalanceService valid = candidate("true", "1000", "1500", "3600", true,
                "0xhotwallet000000000000000000", "0xcoldwallet00000000000000000");
        valid.validateConfiguration();
        assertTrue(valid.isEnabled());
    }

    private void approve(String requestId) {
        service.propose(requestId, new BigDecimal("100"), "replenish hot floor", OPERATOR);
        service.approve(requestId, ADMIN_A);
        service.approve(requestId, ADMIN_B);
    }

    private static CustodyManualRebalanceService candidate(String enabled, String maxSingle,
                                                           String maxDaily, String ttl,
                                                           boolean ledgerMode,
                                                           String hot, String cold) {
        CustodyManualRebalanceService s =
                new CustodyManualRebalanceService(null, null, null);
        ReflectionTestUtils.setField(s, "enabledText", enabled);
        ReflectionTestUtils.setField(s, "maxSingleAmountText", maxSingle);
        ReflectionTestUtils.setField(s, "maxDailyAmountText", maxDaily);
        ReflectionTestUtils.setField(s, "ttlSecondsText", ttl);
        ReflectionTestUtils.setField(s, "hotFloorText", "50");
        ReflectionTestUtils.setField(s, "ledgerMode", ledgerMode);
        ReflectionTestUtils.setField(s, "hotWalletAddress", hot);
        ReflectionTestUtils.setField(s, "coldWalletAddress", cold);
        return s;
    }

    private void setBalance(String tier, BigDecimal amount) {
        CustodyBalanceEntity row = balanceRepository.findByTier(tier).orElseGet(() -> {
            CustodyBalanceEntity created = new CustodyBalanceEntity();
            created.setTier(tier);
            return created;
        });
        row.setAsset("NEX");
        row.setBalance(amount);
        balanceRepository.save(row);
    }
}
