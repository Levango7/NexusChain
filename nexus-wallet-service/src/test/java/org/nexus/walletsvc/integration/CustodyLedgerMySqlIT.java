package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.nexus.walletsvc.custody.CustodyLedgerService;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.CustodyLedgerEntryRepository;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 真实 MySQL 沙箱：V10 迁移 + JPA/ledger 读写。
 * 默认跳过；运行：
 * <pre>
 * MYSQL_SANDBOX_PASSWORD=<sandbox-password> MYSQL_LIVE_IT=true ./gradlew :nexus-wallet-service:test \
 *   --tests '*CustodyLedgerMySqlIT' --no-daemon
 * </pre>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:3307/nexus_wallet?useUnicode=true&characterEncoding=utf-8&useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
        "spring.datasource.username=nexus_wallet",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.MySQLDialect",
        "seata.enabled=false"
})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "MYSQL_LIVE_IT", matches = "true")
class CustodyLedgerMySqlIT {

    @org.springframework.test.context.DynamicPropertySource
    static void mysqlCredentials(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("MYSQL_SANDBOX_PASSWORD", ""));
    }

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
        CustodyBalanceEntity hot = balanceRepository.findByTier("HOT").orElseThrow();
        hot.setAsset("NEX");
        hot.setBalance(BigDecimal.ZERO);
        balanceRepository.save(hot);
    }

    @Test
    @Transactional
    @DisplayName("MySQL：GENESIS + 提现扣账投影闭合")
    void genesisAndDebitOnMySql() {
        ledgerService.bootstrap("HOT", "NEX", new BigDecimal("1000"),
                "mysql-live-snapshot", "ops-a", "ops-b");
        assertEquals(0, new BigDecimal("1000").compareTo(ledgerService.getBalance("HOT", "NEX")));

        assertEquals(CustodyLedgerService.WithdrawalDebitResult.POSTED,
                ledgerService.recordWithdrawalDebit("WD-MYSQL-LEDGER-1", new BigDecimal("100"), "NEX"));
        assertEquals(0, new BigDecimal("900").compareTo(ledgerService.getBalance("HOT", "NEX")));
        assertEquals(0, new BigDecimal("900").compareTo(ledgerService.sumPosted("HOT", "NEX")));
    }

    @Test
    @Transactional
    @DisplayName("MySQL：required DEBITED 无分录可被 JPQL 对账查询命中")
    void detectsMissingLedgerEntryOnMySql() {
        CustodyWithdrawalDebitEntity debit = new CustodyWithdrawalDebitEntity();
        debit.setRequestId("WD-MYSQL-MISSING");
        debit.setAmount(new BigDecimal("50"));
        debit.setCurrency("NEX");
        debit.setStatus(CustodyWithdrawalDebitEntity.STATUS_DEBITED);
        debit.setLedgerEntryRequired(true);
        debitRepository.save(debit);

        assertEquals(1, debitRepository.findDebitedWithoutLedger(
                CustodyWithdrawalDebitEntity.STATUS_DEBITED, PageRequest.of(0, 10)).size());
    }
}