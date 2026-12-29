package org.nexus.walletsvc.custody;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryType;
import org.nexus.walletsvc.entity.CustodyLedgerSource;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 人工 cold→hot 调拨的账本两腿、幂等、限额、余额与过期不变量。 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class CustodyManualRebalanceLedgerTest {

    private static final String OPERATOR = "ops-a";
    private static final String APPROVER = "ops-b";
    private static final String TX_HASH = "0xabc123def4567890";
    private static final String EVIDENCE = "cold-ceremony:ledger-test";

    @Autowired
    private CustodyLedgerService ledgerService;

    @Autowired
    private CustodyBalanceRepository balanceRepository;

    @Autowired
    private CustodyLedgerEntryRepository entryRepository;

    @BeforeEach
    void reset() {
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
        ledgerService.bootstrap("COLD", "NEX", new BigDecimal("1000"),
                "ledger-test:cold", OPERATOR, APPROVER);
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("100"),
                "ledger-test:hot", OPERATOR, APPROVER);
    }

    @Test
    @DisplayName("COLD 负腿 + HOT 正腿同事务 POSTED；全等重试幂等，异额 fail-closed")
    void postsTwoLeggedPairAndIsIdempotent() {
        CustodyLedgerService.ManualRebalanceResult result = post("LR-1",
                new BigDecimal("100"), new BigDecimal("1000"), new BigDecimal("1500"),
                LocalDateTime.now().plusHours(1));

        assertEquals(CustodyLedgerService.ManualRebalanceResult.POSTED, result);
        assertEquals(0, new BigDecimal("900").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
        assertEquals(0, new BigDecimal("200").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("1100").compareTo(
                ledgerService.sumPosted("COLD", "NEX")
                        .add(ledgerService.sumPosted("HOT", "NEX"))));

        CustodyLedgerEntryEntity cold = entryRepository
                .findByEntryKey("REBALANCE:LR-1:COLD").orElseThrow();
        CustodyLedgerEntryEntity hot = entryRepository
                .findByEntryKey("REBALANCE:LR-1:HOT").orElseThrow();
        assertEquals(CustodyLedgerEntryType.REBALANCE, cold.getEntryType());
        assertEquals(CustodyLedgerSource.CUSTODY_REBALANCE, cold.getSource());
        assertEquals(CustodyLedgerStatus.POSTED, cold.getStatus());
        assertEquals(0, new BigDecimal("-100").compareTo(cold.getAmount()));
        assertEquals(0, new BigDecimal("100").compareTo(hot.getAmount()));
        assertEquals(txHashFor("LR-1"), cold.getChainTxHash());
        assertEquals(EVIDENCE, cold.getEvidenceRef());
        assertEquals(OPERATOR, cold.getCreatedBy());
        assertEquals(APPROVER, cold.getApprovedBy());

        assertEquals(CustodyLedgerService.ManualRebalanceResult.ALREADY_POSTED,
                post("LR-1", new BigDecimal("100"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().plusHours(1)));
        assertEquals(0, new BigDecimal("900").compareTo(
                ledgerService.getBalance("COLD", "NEX")));

        assertThrows(IllegalStateException.class, () -> post("LR-1", new BigDecimal("101"),
                new BigDecimal("1000"), new BigDecimal("1500"),
                LocalDateTime.now().plusHours(1)));
    }

    @Test
    @DisplayName("同一 chainTxHash 不得支撑第二笔调拨（防重复记账）")
    void duplicateTxHashIsRejected() {
        assertEquals(CustodyLedgerService.ManualRebalanceResult.POSTED,
                postWithTxHash("LR-D1", new BigDecimal("100"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().plusHours(1), TX_HASH));
        BigDecimal hotBefore = ledgerService.getBalance("HOT", "NEX");
        BigDecimal coldBefore = ledgerService.getBalance("COLD", "NEX");

        assertEquals(CustodyLedgerService.ManualRebalanceResult.DUPLICATE_TX_HASH,
                postWithTxHash("LR-D2", new BigDecimal("50"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().plusHours(1), TX_HASH));
        assertTrue(entryRepository.findByEntryKey("REBALANCE:LR-D2:COLD").isEmpty());
        assertTrue(entryRepository.findByEntryKey("REBALANCE:LR-D2:HOT").isEmpty());
        assertEquals(0, hotBefore.compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, coldBefore.compareTo(ledgerService.getBalance("COLD", "NEX")));
    }

    @Test
    @DisplayName("0x 十六进制 txHash 大小写归一后再查重")
    void hexTxHashCaseIsNormalizedForDuplicateCheck() {
        assertEquals(CustodyLedgerService.ManualRebalanceResult.POSTED,
                postWithTxHash("LR-HEX1", new BigDecimal("100"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().plusHours(1),
                        "0xABCDEF1234"));
        assertEquals("0xabcdef1234", entryRepository
                .findByEntryKey("REBALANCE:LR-HEX1:COLD").orElseThrow().getChainTxHash());
        assertEquals(CustodyLedgerService.ManualRebalanceResult.DUPLICATE_TX_HASH,
                postWithTxHash("LR-HEX2", new BigDecimal("50"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().plusHours(1),
                        "0xabcdef1234"));
        assertTrue(entryRepository.findByEntryKey("REBALANCE:LR-HEX2:COLD").isEmpty());
    }

    @Test
    @DisplayName("两腿只存在一条时 fail-closed，不补写另一条")
    void partialPairFailsClosed() {
        CustodyLedgerEntryEntity partial = new CustodyLedgerEntryEntity();
        partial.setEntryKey("REBALANCE:LR-PART:COLD");
        partial.setTier("COLD");
        partial.setAsset("NEX");
        partial.setAmount(new BigDecimal("-100"));
        partial.setEntryType(CustodyLedgerEntryType.REBALANCE);
        partial.setSource(CustodyLedgerSource.CUSTODY_REBALANCE);
        partial.setStatus(CustodyLedgerStatus.POSTED);
        partial.setChainTxHash(TX_HASH);
        partial.setEvidenceRef(EVIDENCE);
        partial.setReason("partial");
        partial.setCreatedBy(OPERATOR);
        partial.setApprovedBy(APPROVER);
        partial.setPostedAt(LocalDateTime.now());
        entryRepository.saveAndFlush(partial);

        assertThrows(IllegalStateException.class, () -> post("LR-PART",
                new BigDecimal("100"), new BigDecimal("1000"), new BigDecimal("1500"),
                LocalDateTime.now().plusHours(1)));
        assertTrue(entryRepository.findByEntryKey("REBALANCE:LR-PART:HOT").isEmpty());
        assertEquals(0, new BigDecimal("1000").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
    }

    @Test
    @DisplayName("单笔/日累计限额与 COLD 余额不足均不写分录")
    void limitsAndBalanceAreEnforcedUnderLock() {
        assertEquals(CustodyLedgerService.ManualRebalanceResult.SINGLE_LIMIT_EXCEEDED,
                post("LR-2", new BigDecimal("1001"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().plusHours(1)));
        setBalance("COLD", new BigDecimal("500"));
        assertEquals(CustodyLedgerService.ManualRebalanceResult.INSUFFICIENT_COLD,
                post("LR-3", new BigDecimal("900"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().plusHours(1)));
        assertTrue(entryRepository.findByEntryKey("REBALANCE:LR-2:COLD").isEmpty());
        assertTrue(entryRepository.findByEntryKey("REBALANCE:LR-3:COLD").isEmpty());
        setBalance("COLD", new BigDecimal("1000"));

        assertEquals(CustodyLedgerService.ManualRebalanceResult.POSTED,
                post("LR-4", new BigDecimal("1000"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().plusHours(1)));
        assertEquals(CustodyLedgerService.ManualRebalanceResult.DAILY_LIMIT_EXCEEDED,
                post("LR-5", new BigDecimal("600"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().plusHours(1)));
        assertEquals(0, new BigDecimal("0").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
        assertEquals(0, new BigDecimal("1100").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
    }

    @Test
    @DisplayName("过期与非法输入不写分录")
    void expiryAndInputValidationAreFailClosed() {
        assertEquals(CustodyLedgerService.ManualRebalanceResult.EXPIRED,
                post("LR-6", new BigDecimal("100"), new BigDecimal("1000"),
                        new BigDecimal("1500"), LocalDateTime.now().minusSeconds(1)));
        assertTrue(entryRepository.findByEntryKey("REBALANCE:LR-6:COLD").isEmpty());

        assertThrows(IllegalArgumentException.class, () -> ledgerService
                .postManualColdToHotRebalance("LR-7", new BigDecimal("100"), "NEX",
                        new BigDecimal("1000"), new BigDecimal("1500"),
                        LocalDate.now().atStartOfDay(), LocalDateTime.now().plusHours(1),
                        "SIMULATED-abc", EVIDENCE, "reason", OPERATOR, APPROVER));
        assertThrows(IllegalArgumentException.class, () -> ledgerService
                .postManualColdToHotRebalance("LR-8", new BigDecimal("100"), "NEX",
                        new BigDecimal("1000"), new BigDecimal("1500"),
                        LocalDate.now().atStartOfDay(), LocalDateTime.now().plusHours(1),
                        TX_HASH, EVIDENCE, "reason", OPERATOR, OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> ledgerService
                .postManualColdToHotRebalance("LR-9", new BigDecimal("0.000000001"), "NEX",
                        new BigDecimal("1000"), new BigDecimal("1500"),
                        LocalDate.now().atStartOfDay(), LocalDateTime.now().plusHours(1),
                        TX_HASH, EVIDENCE, "reason", OPERATOR, APPROVER));
        assertThrows(IllegalArgumentException.class, () -> ledgerService
                .postManualColdToHotRebalance("LR-10", new BigDecimal("100"), "NEX",
                        new BigDecimal("1000"), new BigDecimal("1500"),
                        LocalDate.now().atStartOfDay(), LocalDateTime.now().plusHours(1),
                        TX_HASH, " ", "reason", OPERATOR, APPROVER));
    }

    private CustodyLedgerService.ManualRebalanceResult post(String requestId,
                                                             BigDecimal amount,
                                                             BigDecimal single,
                                                             BigDecimal daily,
                                                             LocalDateTime expiresAt) {
        return postWithTxHash(requestId, amount, single, daily, expiresAt,
                txHashFor(requestId));
    }

    private CustodyLedgerService.ManualRebalanceResult postWithTxHash(
            String requestId, BigDecimal amount, BigDecimal single, BigDecimal daily,
            LocalDateTime expiresAt, String txHash) {
        return ledgerService.postManualColdToHotRebalance(requestId, amount, "NEX",
                single, daily, LocalDate.now().atStartOfDay(), expiresAt,
                txHash, EVIDENCE, "manual cold->hot rebalance", OPERATOR, APPROVER);
    }

    private static String txHashFor(String requestId) {
        return "0x" + requestId.replace("-", "") + "abcdef";
    }

    private void setBalance(String tier, BigDecimal amount) {
        CustodyBalanceEntity balance = balanceRepository.findByTier(tier)
                .orElseGet(() -> {
                    CustodyBalanceEntity created = new CustodyBalanceEntity();
                    created.setTier(tier);
                    return created;
                });
        balance.setAsset("NEX");
        balance.setBalance(amount);
        balanceRepository.save(balance);
    }
}
