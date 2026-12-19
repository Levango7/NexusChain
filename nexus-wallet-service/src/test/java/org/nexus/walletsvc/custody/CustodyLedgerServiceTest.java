package org.nexus.walletsvc.custody;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryType;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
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

/** 托管账本：GENESIS、幂等、投影闭合、余额不足不落分录。 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class CustodyLedgerServiceTest {

    private static final String OPERATOR = "ops-a";
    private static final String APPROVER = "ops-b";

    @Autowired
    private CustodyLedgerService ledgerService;

    @Autowired
    private CustodyBalanceRepository balanceRepository;

    @Autowired
    private CustodyLedgerEntryRepository entryRepository;

    @Autowired
    private CustodyWithdrawalDebitRepository debitRepository;

    @BeforeEach
    void reset() {
        debitRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
    }

    private void setBalance(String tier, BigDecimal amount) {
        CustodyBalanceEntity balance = balanceRepository.findByTier(tier)
                .orElseGet(() -> {
                    CustodyBalanceEntity created = new CustodyBalanceEntity();
                    created.setTier(tier);
                    created.setAsset("NEX");
                    return created;
                });
        balance.setAsset("NEX");
        balance.setBalance(amount);
        balanceRepository.save(balance);
    }

    @Test
    @DisplayName("GENESIS：写入分录与投影，重复同额幂等，异额 fail-closed")
    void bootstrapIsIdempotentAndClosed() {
        CustodyLedgerEntryEntity entry = ledgerService.bootstrap(
                "HOT", "NEX", new BigDecimal("1000"), "chain-snapshot:abc", OPERATOR, APPROVER);

        assertEquals(CustodyLedgerEntryType.GENESIS, entry.getEntryType());
        assertEquals(CustodyLedgerStatus.POSTED, entry.getStatus());
        assertEquals(0, new BigDecimal("1000").compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("1000").compareTo(ledgerService.sumPosted("HOT", "NEX")));

        CustodyLedgerEntryEntity replay = ledgerService.bootstrap(
                "HOT", "NEX", new BigDecimal("1000"), "chain-snapshot:abc", OPERATOR, APPROVER);
        assertEquals(entry.getEntryKey(), replay.getEntryKey());
        assertEquals(0, new BigDecimal("1000").compareTo(ledgerService.getBalance("HOT", "NEX")));

        assertThrows(IllegalStateException.class, () -> ledgerService.bootstrap(
                "HOT", "NEX", new BigDecimal("999"), "chain-snapshot:abc", OPERATOR, APPROVER));
    }

    @Test
    @DisplayName("GENESIS：已存在分录或非零余额时拒绝，不得覆盖")
    void bootstrapRejectsExistingLedgerOrBalance() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);
        assertThrows(IllegalStateException.class, () -> ledgerService.bootstrap(
                "HOT", "NEX", new BigDecimal("1000"), "snap-2", OPERATOR, APPROVER));

        setBalance("COLD", new BigDecimal("5"));
        assertThrows(IllegalStateException.class, () -> ledgerService.bootstrap(
                "COLD", "NEX", new BigDecimal("5"), "snap", OPERATOR, APPROVER));
    }

    @Test
    @DisplayName("GENESIS：存在 PENDING 扣账意图时拒绝，防期初与重试双计")
    void bootstrapRejectsPendingWithdrawalIntent() {
        CustodyWithdrawalDebitEntity pending = new CustodyWithdrawalDebitEntity();
        pending.setRequestId("WD-PENDING-BOOTSTRAP");
        pending.setAmount(BigDecimal.TEN);
        pending.setCurrency("NEX");
        pending.setStatus(CustodyWithdrawalDebitEntity.STATUS_PENDING);
        debitRepository.save(pending);

        assertThrows(IllegalStateException.class, () -> ledgerService.bootstrap(
                "HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER));
    }

    @Test
    @DisplayName("GENESIS：创建人/审批人必须不同且证据必填")
    void bootstrapRequiresDualControl() {
        assertThrows(IllegalArgumentException.class, () -> ledgerService.bootstrap(
                "HOT", "NEX", BigDecimal.TEN, "", OPERATOR, APPROVER));
        assertThrows(IllegalArgumentException.class, () -> ledgerService.bootstrap(
                "HOT", "NEX", BigDecimal.TEN, "snap", OPERATOR, OPERATOR));
    }

    @Test
    @DisplayName("提现扣账：POSTED 分录 + 扣余额；重复幂等；余额不足不落分录")
    void withdrawalDebitPostsAndIsIdempotent() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);

        assertEquals(CustodyLedgerService.WithdrawalDebitResult.POSTED,
                ledgerService.recordWithdrawalDebit(
                        "WD-LEDGER-1", new BigDecimal("100"), "NEX", "0xchainhash"));
        assertEquals(0, new BigDecimal("900").compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("900").compareTo(ledgerService.sumPosted("HOT", "NEX")));
        assertEquals("0xchainhash", entryRepository.findByEntryKey("WITHDRAWAL:WD-LEDGER-1")
                .orElseThrow().getChainTxHash());

        assertEquals(CustodyLedgerService.WithdrawalDebitResult.ALREADY_POSTED,
                ledgerService.recordWithdrawalDebit("WD-LEDGER-1", new BigDecimal("100"), "NEX"));
        assertEquals(0, new BigDecimal("900").compareTo(ledgerService.getBalance("HOT", "NEX")));

        assertEquals(CustodyLedgerService.WithdrawalDebitResult.INSUFFICIENT_BALANCE,
                ledgerService.recordWithdrawalDebit("WD-LEDGER-2", new BigDecimal("1000"), "NEX"));
        assertEquals(0, new BigDecimal("900").compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertTrue(entryRepository.findByEntryKey("WITHDRAWAL:WD-LEDGER-2").isEmpty());
    }

    @Test
    @DisplayName("提现扣账含链上手续费：本金+费用两条 POSTED，幂等且不足不落分录")
    void withdrawalDebitIncludesChainFee() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);

        assertEquals(CustodyLedgerService.WithdrawalDebitResult.POSTED,
                ledgerService.recordWithdrawalDebit("WD-FEE-1", new BigDecimal("100"),
                        new BigDecimal("0.002"), "NEX", "0xfeehash"));
        assertEquals(0, new BigDecimal("899.998").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("-100").compareTo(entryRepository
                .findByEntryKey("WITHDRAWAL:WD-FEE-1").orElseThrow().getAmount()));
        CustodyLedgerEntryEntity fee = entryRepository
                .findByEntryKey("WITHDRAWAL_FEE:WD-FEE-1").orElseThrow();
        assertEquals(CustodyLedgerEntryType.FEE, fee.getEntryType());
        assertEquals(0, new BigDecimal("-0.002").compareTo(fee.getAmount()));
        assertEquals("0xfeehash", fee.getChainTxHash());

        assertEquals(CustodyLedgerService.WithdrawalDebitResult.ALREADY_POSTED,
                ledgerService.recordWithdrawalDebit("WD-FEE-1", new BigDecimal("100"),
                        new BigDecimal("0.002"), "NEX", null));
        assertEquals(0, new BigDecimal("899.998").compareTo(
                ledgerService.getBalance("HOT", "NEX")));

        assertThrows(IllegalStateException.class,
                () -> ledgerService.recordWithdrawalDebit("WD-FEE-1", new BigDecimal("100"),
                        new BigDecimal("0.003"), "NEX", null));

        assertEquals(CustodyLedgerService.WithdrawalDebitResult.INSUFFICIENT_BALANCE,
                ledgerService.recordWithdrawalDebit("WD-FEE-2", new BigDecimal("899.999"),
                        new BigDecimal("0.002"), "NEX", null));
        assertTrue(entryRepository.findByEntryKey("WITHDRAWAL:WD-FEE-2").isEmpty());
        assertTrue(entryRepository.findByEntryKey("WITHDRAWAL_FEE:WD-FEE-2").isEmpty());
    }

    @Test
    @DisplayName("归集含手续费：预扣 amount+fee；冲正把 fee 腿一起恢复")
    void sweepIncludesFeeAndReversalRestoresIt() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);

        assertEquals(CustodyLedgerService.SweepResult.POSTED,
                ledgerService.postHotToColdSweep("SW-FEE-1", new BigDecimal("300"), "NEX",
                        null, null, null, new BigDecimal("0.002")));
        assertEquals(0, new BigDecimal("699.998").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("300").compareTo(
                ledgerService.getBalance("COLD", "NEX")));
        assertEquals(CustodyLedgerEntryType.FEE, entryRepository
                .findByEntryKey("SWEEP_FEE:SW-FEE-1").orElseThrow().getEntryType());

        assertEquals(CustodyLedgerService.SweepResult.ALREADY_POSTED,
                ledgerService.postHotToColdSweep("SW-FEE-1", new BigDecimal("300"), "NEX",
                        null, null, null, new BigDecimal("0.002")));

        assertEquals(CustodyLedgerService.SweepReversalResult.REVERSED,
                ledgerService.reverseHotToColdSweep("SW-FEE-1", "chain rejected"));
        assertEquals(0, new BigDecimal("1000").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, BigDecimal.ZERO.compareTo(ledgerService.getBalance("COLD", "NEX")));
        assertEquals(CustodyLedgerStatus.REVERSED,
                entryRepository.findByEntryKey("SWEEP_FEE:SW-FEE-1").orElseThrow().getStatus());
    }

    @Test
    @DisplayName("NEX 精度：9 位小数在 bootstrap/提现/归集入口都 fail-closed")
    void rejectsSubSatoshiAmounts() {
        assertThrows(IllegalArgumentException.class, () -> ledgerService.bootstrap(
                "HOT", "NEX", new BigDecimal("0.000000001"), "snap", OPERATOR, APPROVER));
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);
        assertThrows(IllegalArgumentException.class, () -> ledgerService.recordWithdrawalDebit(
                "WD-PREC-1", new BigDecimal("0.000000001"), "NEX"));
        assertThrows(IllegalArgumentException.class, () -> ledgerService.postHotToColdSweep(
                "SW-PREC-1", new BigDecimal("0.000000001"), "NEX", null));
    }

    @Test
    @DisplayName("归集：两腿 POSTED、HOT-/COLD+；重复幂等；异额 fail-closed")
    void sweepPostsBothLegsAndIsIdempotent() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);

        assertEquals(CustodyLedgerService.SweepResult.POSTED,
                ledgerService.postHotToColdSweep("SW-1", new BigDecimal("300"), "NEX", null));
        assertEquals(0, new BigDecimal("700").compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("300").compareTo(ledgerService.getBalance("COLD", "NEX")));

        CustodyLedgerEntryEntity out = entryRepository.findByEntryKey("SWEEP_OUT:SW-1").orElseThrow();
        CustodyLedgerEntryEntity in = entryRepository.findByEntryKey("SWEEP_IN:SW-1").orElseThrow();
        assertEquals(CustodyLedgerStatus.POSTED, out.getStatus());
        assertEquals(CustodyLedgerStatus.POSTED, in.getStatus());
        assertEquals(CustodyLedgerEntryType.SWEEP, out.getEntryType());
        assertEquals(0, new BigDecimal("-300").compareTo(out.getAmount()));
        assertEquals(0, new BigDecimal("300").compareTo(in.getAmount()));

        assertEquals(CustodyLedgerService.SweepResult.ALREADY_POSTED,
                ledgerService.postHotToColdSweep("SW-1", new BigDecimal("300"), "NEX", null));
        assertThrows(IllegalStateException.class, () -> ledgerService.postHotToColdSweep(
                "SW-1", new BigDecimal("301"), "NEX", null));
    }

    @Test
    @DisplayName("归集：HOT 不足 / 冷钱包 cap 超限时不动余额、不落分录")
    void sweepRejectsInsufficientOrCapped() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("100"), "snap", OPERATOR, APPROVER);

        assertEquals(CustodyLedgerService.SweepResult.INSUFFICIENT_BALANCE,
                ledgerService.postHotToColdSweep("SW-2", new BigDecimal("200"), "NEX", null));
        assertEquals(CustodyLedgerService.SweepResult.COLD_CAP_EXCEEDED,
                ledgerService.postHotToColdSweep("SW-3", new BigDecimal("50"), "NEX",
                        new BigDecimal("40")));

        assertEquals(0, new BigDecimal("100").compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, BigDecimal.ZERO.compareTo(ledgerService.getBalance("COLD", "NEX")));
        assertTrue(entryRepository.findByEntryKey("SWEEP_OUT:SW-2").isEmpty());
        assertTrue(entryRepository.findByEntryKey("SWEEP_OUT:SW-3").isEmpty());
    }

    @Test
    @DisplayName("自动归集护栏：HOT 已不高于阈值 / 过账会跌破阈值或 floor 时不动账")
    void sweepRejectsWhenHotTargetOrFloorWouldBreach() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1200"), "snap", OPERATOR, APPROVER);

        assertEquals(CustodyLedgerService.SweepResult.HOT_TARGET_NOT_EXCEEDED,
                ledgerService.postHotToColdSweep("SW-6", new BigDecimal("100"), "NEX", null,
                        new BigDecimal("1200"), null));
        assertEquals(CustodyLedgerService.SweepResult.HOT_MARGIN_INSUFFICIENT,
                ledgerService.postHotToColdSweep("SW-7", new BigDecimal("500"), "NEX", null,
                        new BigDecimal("1000"), null));
        assertEquals(CustodyLedgerService.SweepResult.HOT_MARGIN_INSUFFICIENT,
                ledgerService.postHotToColdSweep("SW-8", new BigDecimal("500"), "NEX", null,
                        null, new BigDecimal("800")));

        assertEquals(0, new BigDecimal("1200").compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, BigDecimal.ZERO.compareTo(ledgerService.getBalance("COLD", "NEX")));
        assertTrue(entryRepository.findByEntryKey("SWEEP_OUT:SW-6").isEmpty());
        assertTrue(entryRepository.findByEntryKey("SWEEP_OUT:SW-7").isEmpty());
        assertTrue(entryRepository.findByEntryKey("SWEEP_OUT:SW-8").isEmpty());

        // 边界：过账后恰好等于阈值/floor 是允许的
        assertEquals(CustodyLedgerService.SweepResult.POSTED,
                ledgerService.postHotToColdSweep("SW-9", new BigDecimal("200"), "NEX", null,
                        new BigDecimal("1000"), new BigDecimal("1000")));
        assertEquals(0, new BigDecimal("1000").compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("200").compareTo(ledgerService.getBalance("COLD", "NEX")));
    }

    @Test
    @DisplayName("归集冲正：两腿 REVERSED、余额恢复；重复幂等")
    void sweepReversalRestoresBalances() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);
        ledgerService.postHotToColdSweep("SW-4", new BigDecimal("300"), "NEX", null);
        ledgerService.attachSweepTxHash("SW-4", "0xsweep-reversed");

        assertEquals(CustodyLedgerService.SweepReversalResult.REVERSED,
                ledgerService.reverseHotToColdSweep("SW-4", "chain rejected"));
        assertEquals(0, new BigDecimal("1000").compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, BigDecimal.ZERO.compareTo(ledgerService.getBalance("COLD", "NEX")));
        assertEquals(CustodyLedgerStatus.REVERSED,
                entryRepository.findByEntryKey("SWEEP_OUT:SW-4").orElseThrow().getStatus());
        assertEquals(CustodyLedgerStatus.REVERSED,
                entryRepository.findByEntryKey("SWEEP_IN:SW-4").orElseThrow().getStatus());
        assertEquals(CustodyLedgerService.SweepReversalResult.ALREADY_REVERSED,
                ledgerService.reverseHotToColdSweep("SW-4", "again"));
    }

    @Test
    @DisplayName("归集成功后回填两腿哈希")
    void sweepAttachesTxHash() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);
        ledgerService.postHotToColdSweep("SW-5", new BigDecimal("300"), "NEX", null);

        ledgerService.attachSweepTxHash("SW-5", "0xsweep-hash");

        assertEquals("0xsweep-hash",
                entryRepository.findByEntryKey("SWEEP_OUT:SW-5").orElseThrow().getChainTxHash());
        assertEquals("0xsweep-hash",
                entryRepository.findByEntryKey("SWEEP_IN:SW-5").orElseThrow().getChainTxHash());
    }

    @Test
    @DisplayName("非配置资产 fail-closed，不产生分录")
    void unsupportedAssetRejected() {
        assertThrows(IllegalStateException.class, () -> ledgerService.bootstrap(
                "HOT", "USDT", BigDecimal.TEN, "snap", OPERATOR, APPROVER));
        assertThrows(IllegalStateException.class, () -> ledgerService.recordWithdrawalDebit(
                "WD-LEDGER-3", BigDecimal.TEN, "USDT"));
    }

    @Test
    @DisplayName("ADJUSTMENT 过账：当前单笔上限低于已批金额时拒绝，不落分录")
    void adjustmentRechecksSingleLimitAtPosting() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);

        assertEquals(CustodyLedgerService.AdjustmentResult.SINGLE_LIMIT_EXCEEDED,
                ledgerService.postAdjustment("ADJ-SINGLE", "HOT", "NEX",
                        new BigDecimal("-100"), new BigDecimal("1000"),
                        new BigDecimal("50"), new BigDecimal("1000"),
                        LocalDate.now().atStartOfDay(), LocalDateTime.now().plusHours(1),
                        "MANUAL_CORRECTION", "ticket-single", OPERATOR, APPROVER));
        assertTrue(entryRepository.findByEntryKey("ADJUSTMENT:ADJ-SINGLE").isEmpty());
        assertEquals(0, new BigDecimal("1000").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
    }

    @Test
    @DisplayName("ADJUSTMENT 过账：行锁下重算日累计，超限拒绝")
    void adjustmentRechecksDailyLimitAtPosting() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);

        assertEquals(CustodyLedgerService.AdjustmentResult.POSTED,
                ledgerService.postAdjustment("ADJ-DAILY-1", "HOT", "NEX",
                        new BigDecimal("-100"), new BigDecimal("1000"),
                        new BigDecimal("1000"), new BigDecimal("150"),
                        LocalDate.now().atStartOfDay(), LocalDateTime.now().plusHours(1),
                        "MANUAL_CORRECTION", "ticket-daily-1", OPERATOR, APPROVER));
        assertEquals(CustodyLedgerService.AdjustmentResult.DAILY_LIMIT_EXCEEDED,
                ledgerService.postAdjustment("ADJ-DAILY-2", "HOT", "NEX",
                        new BigDecimal("-100"), new BigDecimal("900"),
                        new BigDecimal("1000"), new BigDecimal("150"),
                        LocalDate.now().atStartOfDay(), LocalDateTime.now().plusHours(1),
                        "MANUAL_CORRECTION", "ticket-daily-2", OPERATOR, APPROVER));
        assertTrue(entryRepository.findByEntryKey("ADJUSTMENT:ADJ-DAILY-2").isEmpty());
        assertEquals(0, new BigDecimal("900").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
    }

    @Test
    @DisplayName("ADJUSTMENT 过账：正向非 CHAIN_RECON / 提案人自批在账本层拒绝")
    void adjustmentLedgerRejectsUnsafeShapes() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", OPERATOR, APPROVER);

        assertThrows(IllegalArgumentException.class, () -> ledgerService.postAdjustment(
                "ADJ-BAD-POS", "HOT", "NEX", new BigDecimal("100"),
                new BigDecimal("1000"), new BigDecimal("1000"), new BigDecimal("1000"),
                LocalDate.now().atStartOfDay(), LocalDateTime.now().plusHours(1),
                "MANUAL_CORRECTION", "ticket-bad-pos", OPERATOR, APPROVER));
        assertThrows(IllegalArgumentException.class, () -> ledgerService.postAdjustment(
                "ADJ-BAD-SELF", "HOT", "NEX", new BigDecimal("-100"),
                new BigDecimal("1000"), new BigDecimal("1000"), new BigDecimal("1000"),
                LocalDate.now().atStartOfDay(), LocalDateTime.now().plusHours(1),
                "MANUAL_CORRECTION", "ticket-bad-self", OPERATOR, OPERATOR));
        assertEquals(0, new BigDecimal("1000").compareTo(
                ledgerService.getBalance("HOT", "NEX")));
    }
}