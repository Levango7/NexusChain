package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.walletsvc.custody.CustodyLedgerIntegrityMonitor;
import org.nexus.walletsvc.custody.CustodyLedgerService;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 H2 测试：账本完整性监控（balance = sum(POSTED entries)）。
 *
 * <p>独立 H2 库 + ledger-mode=true，避免 legacy 用例的直写余额产生假漂移。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nexus_wallet_ledger_integrity_it;DB_CLOSE_DELAY=-1;"
                + "DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL",
        "nexus.custody.ledger-mode=true",
        "nexus.custody.integrity-check-initial-delay-ms=3600000"
})
@ActiveProfiles("test")
class CustodyLedgerIntegrityMonitorTest {

    private static final String CREATOR = "ops-a";
    private static final String APPROVER = "ops-b";

    @Autowired
    private CustodyLedgerIntegrityMonitor monitor;

    @Autowired
    private CustodyLedgerService ledgerService;

    @Autowired
    private CustodyBalanceRepository balanceRepository;

    @Autowired
    private CustodyLedgerEntryRepository entryRepository;

    @Autowired
    private CustodyWithdrawalDebitRepository debitRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void reset() {
        debitRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
    }

    @AfterEach
    void cleanup() {
        debitRepository.deleteAll();
        entryRepository.deleteAll();
        setBalance("HOT", BigDecimal.ZERO);
        setBalance("COLD", BigDecimal.ZERO);
    }

    @Test
    @DisplayName("余额没有 POSTED 分录支撑：必须报漂移")
    void balanceWithoutLedger_isMismatch() {
        setBalance("HOT", new BigDecimal("1000"));

        List<CustodyLedgerIntegrityMonitor.Mismatch> mismatches = monitor.findMismatches();

        assertEquals(1, mismatches.size());
        CustodyLedgerIntegrityMonitor.Mismatch mismatch = mismatches.get(0);
        assertEquals("HOT", mismatch.tier());
        assertEquals(0, new BigDecimal("1000").compareTo(mismatch.projectedBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(mismatch.ledgerSum()));
        assertEquals(0, new BigDecimal("1000").compareTo(mismatch.delta()));
        assertEquals(CustodyLedgerIntegrityMonitor.Mismatch.BALANCE_DRIFT, mismatch.reason());
    }

    @Test
    @DisplayName("GENESIS 支撑的余额：闭合，无漂移")
    void genesisBackedBalance_isClean() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", CREATOR, APPROVER);

        assertTrue(monitor.findMismatches().isEmpty());
    }

    @Test
    @DisplayName("余额被手工改动：必须报出差额")
    void balanceDrift_isDetected() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", CREATOR, APPROVER);
        setBalance("HOT", new BigDecimal("990"));

        List<CustodyLedgerIntegrityMonitor.Mismatch> mismatches = monitor.findMismatches();

        assertEquals(1, mismatches.size());
        assertEquals(0, new BigDecimal("-10").compareTo(mismatches.get(0).delta()));
    }

    @Test
    @DisplayName("静态余额：0=0，不产生漂移")
    void zeroBalances_areClean() {
        assertTrue(monitor.findMismatches().isEmpty());
    }

    @Test
    @DisplayName("提现扣账事务提交后：余额与分录仍闭合")
    void debitKeepsInvariant() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"), "snap", CREATOR, APPROVER);

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> assertEquals(
                CustodyLedgerService.WithdrawalDebitResult.POSTED,
                ledgerService.recordWithdrawalDebit(
                        "WD-INTEGRITY-1", new BigDecimal("100"), "NEX")));

        assertTrue(monitor.findMismatches().isEmpty());
        assertEquals(0, new BigDecimal("900").compareTo(
                balanceRepository.findByTier("HOT").orElseThrow().getBalance()));
    }

    @Test
    @DisplayName("投影行缺失但仍有 POSTED 分录：必须报漂移，不能当干净")
    void missingBalanceRowWithEntries_isMismatch() {
        ledgerService.bootstrap("COLD", "NEX", new BigDecimal("100"), "snap", CREATOR, APPROVER);
        balanceRepository.findByTier("COLD").ifPresent(balanceRepository::delete);

        List<CustodyLedgerIntegrityMonitor.Mismatch> mismatches = monitor.findMismatches();

        assertTrue(mismatches.stream().anyMatch(m -> "COLD".equals(m.tier())
                        && m.projectedBalance().signum() == 0
                        && new BigDecimal("100").compareTo(m.ledgerSum()) == 0
                        && CustodyLedgerIntegrityMonitor.Mismatch.MISSING_ROW.equals(m.reason())),
                "缺行+有分录必须显式报告，实得: " + mismatches);
    }

    @Test
    @DisplayName("余额行 asset 不是配置资产：必须报告数据异常")
    void nonConfiguredAssetRow_isReported() {
        setBalance("COLD", "USDT", new BigDecimal("5"));

        List<CustodyLedgerIntegrityMonitor.Mismatch> mismatches = monitor.findMismatches();

        assertTrue(mismatches.stream().anyMatch(m -> "COLD".equals(m.tier())
                        && "USDT".equals(m.asset())
                        && CustodyLedgerIntegrityMonitor.Mismatch.UNEXPECTED_ASSET
                        .equals(m.reason())),
                "Phase 1 单资产下的异资产行必须可见，实得: " + mismatches);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    @DisplayName("findMismatches 必须脱离外层事务调用（per-tier 独立事务契约）")
    void findMismatchesRejectsOuterTransaction() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> monitor.findMismatches(),
                "外层事务会让 per-tier 模板 join，锁后快照保证失效");
    }

    private void setBalance(String tier, BigDecimal amount) {
        setBalance(tier, "NEX", amount);
    }

    private void setBalance(String tier, String asset, BigDecimal amount) {
        CustodyBalanceEntity balance = balanceRepository.findByTier(tier)
                .orElseGet(() -> {
                    CustodyBalanceEntity created = new CustodyBalanceEntity();
                    created.setTier(tier);
                    return created;
                });
        balance.setAsset(asset);
        balance.setBalance(amount);
        balanceRepository.save(balance);
    }
}
