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
    @DisplayName("非配置资产 fail-closed，不产生分录")
    void unsupportedAssetRejected() {
        assertThrows(IllegalStateException.class, () -> ledgerService.bootstrap(
                "HOT", "USDT", BigDecimal.TEN, "snap", OPERATOR, APPROVER));
        assertThrows(IllegalStateException.class, () -> ledgerService.recordWithdrawalDebit(
                "WD-LEDGER-3", BigDecimal.TEN, "USDT"));
    }
}