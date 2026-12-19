package org.nexus.walletsvc.custody;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryEntity;
import org.nexus.walletsvc.entity.CustodyLedgerEntryType;
import org.nexus.walletsvc.entity.CustodyLedgerSource;
import org.nexus.walletsvc.entity.CustodyLedgerStatus;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 提现出款 HOT 扣账：幂等、余额不足留 PENDING、币种/金额不匹配 fail-closed。 */
@SpringBootTest
@ActiveProfiles("test")
class WithdrawalDebitServiceTest {

    @Autowired
    private WithdrawalDebitService service;

    @Autowired
    private CustodyBalanceRepository balanceRepository;

    @Autowired
    private CustodyWithdrawalDebitRepository debitRepository;

    @Autowired
    private CustodyLedgerEntryRepository ledgerEntryRepository;

    @BeforeEach
    void resetState() {
        debitRepository.deleteAll();
        ledgerEntryRepository.deleteAll();
        CustodyBalanceEntity hot = balanceRepository.findByTier("HOT").orElseGet(() -> {
            CustodyBalanceEntity created = new CustodyBalanceEntity();
            created.setTier("HOT");
            return created;
        });
        hot.setBalance(new BigDecimal("1000"));
        balanceRepository.save(hot);
    }

    @Test
    @DisplayName("同一 requestId 重复调用只扣一次")
    void debitsOnlyOncePerRequest() {
        assertEquals(CustodyWithdrawalDebitEntity.STATUS_DEBITED,
                service.recordAndDebit("WD-DEBIT-1", new BigDecimal("100"), "NEX"));
        assertEquals(0, new BigDecimal("899.998").compareTo(service.getHotBalance()));

        assertEquals(CustodyWithdrawalDebitEntity.STATUS_DEBITED,
                service.recordAndDebit("WD-DEBIT-1", new BigDecimal("100"), "NEX"));
        assertEquals(0, new BigDecimal("899.998").compareTo(service.getHotBalance()));

        CustodyWithdrawalDebitEntity row = debitRepository.findById("WD-DEBIT-1").orElseThrow();
        assertEquals(CustodyWithdrawalDebitEntity.STATUS_DEBITED, row.getStatus());
        assertTrue(row.isLedgerEntryRequired(), "新 debit intent 必须要求 ledger 分录");
        assertTrue(ledgerEntryRepository.findByEntryKey("WITHDRAWAL:WD-DEBIT-1").isPresent(),
                "扣账必须同时写入不可变分录");
    }

    @Test
    @DisplayName("一致性扫描：required=true 的 DEBITED 无分录才命中，legacy 行不命中")
    void detectsOnlyRequiredDebitedRowsWithoutLedger() {
        CustodyWithdrawalDebitEntity missing = new CustodyWithdrawalDebitEntity();
        missing.setRequestId("WD-LEDGER-MISSING");
        missing.setAmount(new BigDecimal("10"));
        missing.setCurrency("NEX");
        missing.setStatus(CustodyWithdrawalDebitEntity.STATUS_DEBITED);
        missing.setLedgerEntryRequired(true);
        debitRepository.save(missing);

        CustodyWithdrawalDebitEntity legacy = new CustodyWithdrawalDebitEntity();
        legacy.setRequestId("WD-LEDGER-LEGACY");
        legacy.setAmount(new BigDecimal("20"));
        legacy.setCurrency("NEX");
        legacy.setStatus(CustodyWithdrawalDebitEntity.STATUS_DEBITED);
        legacy.setLedgerEntryRequired(false);
        debitRepository.save(legacy);

        List<CustodyWithdrawalDebitEntity> rows = debitRepository.findDebitedWithoutLedger(
                CustodyWithdrawalDebitEntity.STATUS_DEBITED, PageRequest.of(0, 10));
        assertEquals(1, rows.size());
        assertEquals("WD-LEDGER-MISSING", rows.get(0).getRequestId());
        assertTrue(debitRepository.findDebitedWithLedgerButMissingFee(
                CustodyWithdrawalDebitEntity.STATUS_DEBITED, PageRequest.of(0, 10)).isEmpty(),
                "本金分录缺失的行不得进入 fee 补记扫描");
    }

    @Test
    @DisplayName("余额不足：留 PENDING 且不扣成负数；补足后重试成功")
    void insufficientBalanceLeavesPendingUntilRetry() {
        CustodyBalanceEntity hot = balanceRepository.findByTier("HOT").orElseThrow();
        hot.setBalance(new BigDecimal("10"));
        balanceRepository.save(hot);

        assertEquals(CustodyWithdrawalDebitEntity.STATUS_PENDING,
                service.recordAndDebit("WD-DEBIT-2", new BigDecimal("100"), "NEX"));
        assertEquals(0, new BigDecimal("10").compareTo(service.getHotBalance()));
        assertEquals(CustodyWithdrawalDebitEntity.STATUS_PENDING,
                debitRepository.findById("WD-DEBIT-2").orElseThrow().getStatus());

        hot = balanceRepository.findByTier("HOT").orElseThrow();
        hot.setBalance(new BigDecimal("500"));
        balanceRepository.save(hot);

        service.retryPendingDebits();

        assertEquals(0, new BigDecimal("399.998").compareTo(service.getHotBalance()));
        assertEquals(CustodyWithdrawalDebitEntity.STATUS_DEBITED,
                debitRepository.findById("WD-DEBIT-2").orElseThrow().getStatus());
    }

    @Test
    @DisplayName("非托管币种 fail-closed，不写意图、不扣余额")
    void unsupportedCurrencyIsRejected() {
        assertThrows(IllegalStateException.class,
                () -> service.recordAndDebit("WD-DEBIT-3", new BigDecimal("100"), "USDT"));
        assertEquals(0, new BigDecimal("1000").compareTo(service.getHotBalance()));
        assertTrue(debitRepository.findById("WD-DEBIT-3").isEmpty());
    }

    @Test
    @DisplayName("同一 requestId 金额不一致 fail-closed，绝不复用幂等键扣另一笔钱")
    void amountMismatchOnSameRequestIsRejected() {
        service.recordAndDebit("WD-DEBIT-4", new BigDecimal("100"), "NEX");

        assertThrows(IllegalStateException.class,
                () -> service.recordAndDebit("WD-DEBIT-4", new BigDecimal("101"), "NEX"));
        assertEquals(0, new BigDecimal("899.998").compareTo(service.getHotBalance()));
    }

    @Test
    @DisplayName("同一 requestId 并发调用只扣一次")
    void concurrentSameRequestDebitsOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return service.recordAndDebit("WD-DEBIT-CONC", new BigDecimal("100"), "NEX");
                }));
            }
            start.countDown();
            for (Future<String> future : futures) {
                assertEquals(CustodyWithdrawalDebitEntity.STATUS_DEBITED,
                        future.get(15, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(0, new BigDecimal("899.998").compareTo(service.getHotBalance()));
        assertEquals(CustodyWithdrawalDebitEntity.STATUS_DEBITED,
                debitRepository.findById("WD-DEBIT-CONC").orElseThrow().getStatus());
    }

    @Test
    @DisplayName("历史 DEBITED 缺 fee：定时补记只补 fee，不重复扣本金")
    void backfillsMissingFeeWithoutReDebitingPrincipal() {
        CustodyBalanceEntity hot = balanceRepository.findByTier("HOT").orElseThrow();
        hot.setBalance(new BigDecimal("900"));
        balanceRepository.save(hot);

        CustodyLedgerEntryEntity principal = new CustodyLedgerEntryEntity();
        principal.setEntryKey("WITHDRAWAL:WD-FEE-BACKFILL");
        principal.setTier("HOT");
        principal.setAsset("NEX");
        principal.setAmount(new BigDecimal("-100"));
        principal.setEntryType(CustodyLedgerEntryType.WITHDRAWAL_DEBIT);
        principal.setSource(CustodyLedgerSource.WITHDRAWAL);
        principal.setStatus(CustodyLedgerStatus.POSTED);
        principal.setCreatedBy("wallet-service");
        principal.setApprovedBy("withdrawal-execution");
        principal.setPostedAt(LocalDateTime.now());
        ledgerEntryRepository.save(principal);

        CustodyWithdrawalDebitEntity debit = new CustodyWithdrawalDebitEntity();
        debit.setRequestId("WD-FEE-BACKFILL");
        debit.setAmount(new BigDecimal("100"));
        debit.setCurrency("NEX");
        debit.setStatus(CustodyWithdrawalDebitEntity.STATUS_DEBITED);
        debit.setLedgerEntryRequired(true);
        debitRepository.save(debit);

        service.backfillMissingFees();

        CustodyLedgerEntryEntity fee = ledgerEntryRepository
                .findByEntryKey("WITHDRAWAL_FEE:WD-FEE-BACKFILL").orElseThrow();
        assertEquals(CustodyLedgerEntryType.FEE, fee.getEntryType());
        assertEquals(0, new BigDecimal("-0.002").compareTo(fee.getAmount()));
        assertEquals(0, new BigDecimal("899.998").compareTo(service.getHotBalance()));

        // 第二轮不得再扣一次
        service.backfillMissingFees();
        assertEquals(0, new BigDecimal("899.998").compareTo(service.getHotBalance()));
    }
}
