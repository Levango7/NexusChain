package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.wallet.WithdrawalRequest;
import org.nexus.walletsvc.approval.WithdrawalAnomalyReportService;
import org.nexus.walletsvc.entity.CustodyWithdrawalDebitEntity;
import org.nexus.walletsvc.entity.WithdrawalRequestEntity;
import org.nexus.walletsvc.repository.CustodyWithdrawalDebitRepository;
import org.nexus.walletsvc.repository.WithdrawalRequestRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 H2 测试：提现异常只读报告的三类分类与阈值夹紧。
 *
 * <p>独立 H2 库，避免与共享测试库里的历史行互相干扰；报告本身无写入，
 * 测试只验证查询归类。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:nexus_wallet_anomaly_it;DB_CLOSE_DELAY=-1;"
                + "DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL"
})
@ActiveProfiles("test")
class WithdrawalAnomalyReportServiceTest {

    @Autowired
    private WithdrawalAnomalyReportService anomalyReportService;

    @Autowired
    private WithdrawalRequestRepository withdrawalRequestRepository;

    @Autowired
    private CustodyWithdrawalDebitRepository debitRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void clean() {
        debitRepository.deleteAll();
        withdrawalRequestRepository.deleteAll();
    }

    @AfterEach
    void cleanup() {
        debitRepository.deleteAll();
        withdrawalRequestRepository.deleteAll();
    }

    @Test
    @DisplayName("三类异常分别归类：UNVERIFIED / stale EXECUTING / 缺扣账")
    void reportClassifiesAnomalies() {
        insert("WD-AN-UV", WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED, LocalDateTime.now());
        jdbcTemplate.update("UPDATE withdrawal_requests SET chain_tx_hash = ? WHERE request_id = ?",
                "0xanomalyChainHash", "WD-AN-UV");
        insert("WD-AN-EX", WithdrawalRequest.WithdrawalStatus.EXECUTING,
                LocalDateTime.now().minusMinutes(30));
        LocalDateTime attemptedAt = LocalDateTime.now().minusMinutes(20).withNano(0);
        jdbcTemplate.update(
                "UPDATE withdrawal_requests SET signing_execution_attempted_at = ?"
                        + " WHERE request_id = ?",
                Timestamp.valueOf(attemptedAt), "WD-AN-EX");
        insert("WD-AN-EX-RECENT", WithdrawalRequest.WithdrawalStatus.EXECUTING, LocalDateTime.now());
        insert("WD-AN-MD", WithdrawalRequest.WithdrawalStatus.EXECUTED, LocalDateTime.now());
        insert("WD-AN-OK", WithdrawalRequest.WithdrawalStatus.EXECUTED, LocalDateTime.now());
        saveDebit("WD-AN-OK");

        WithdrawalAnomalyReportService.Report report = anomalyReportService.report(10);

        assertEquals(10, report.staleMinutes());
        assertEquals(WithdrawalAnomalyReportService.MAX_ITEMS, report.limit());
        assertFalse(report.executedUnverifiedTruncated());
        assertFalse(report.staleExecutingTruncated());
        assertFalse(report.missingDebitTruncated());
        assertEquals(List.of("WD-AN-UV"), ids(report.executedUnverified()));
        assertEquals(List.of("WD-AN-EX"), ids(report.staleExecuting()),
                "阈值内的近期 EXECUTING 不得被当作残留");
        assertEquals(attemptedAt, report.staleExecuting().get(0).signingExecutionAttemptedAt(),
                "stale 行必须带回 marker，供运维判断能否安全重试");
        assertEquals("0xanomalyChainHash", report.executedUnverified().get(0).chainTxHash());
        assertEquals(java.util.Set.of("WD-AN-MD", "WD-AN-UV"),
                new java.util.HashSet<>(ids(report.missingDebit())),
                "缺扣账列表必须精确包含无 debit 行的 EXECUTED/UNVERIFIED");
    }

    @Test
    @DisplayName("空库：三类列表均为空、截断标志为 false")
    void emptyDatabaseReturnsEmptyBuckets() {
        WithdrawalAnomalyReportService.Report report = anomalyReportService.report(10);

        assertTrue(report.executedUnverified().isEmpty());
        assertTrue(report.staleExecuting().isEmpty());
        assertTrue(report.missingDebit().isEmpty());
        assertFalse(report.executedUnverifiedTruncated());
        assertFalse(report.staleExecutingTruncated());
        assertFalse(report.missingDebitTruncated());
    }

    @Test
    @DisplayName("staleMinutes 夹紧到 [1, 1440]")
    void staleMinutesIsClamped() {
        assertEquals(1, anomalyReportService.report(-1).staleMinutes());
        assertEquals(1, anomalyReportService.report(0).staleMinutes());
        assertEquals(1440, anomalyReportService.report(99_999).staleMinutes());
    }

    @Test
    @DisplayName("超过 100 条：返回最旧 100 条并置 truncated=true")
    void unverifiedBacklogIsTruncatedOldestFirst() {
        LocalDateTime base = LocalDateTime.now().minusHours(3);
        for (int i = 0; i < 101; i++) {
            String requestId = String.format("WD-AN-BULK-%03d", i);
            insert(requestId, WithdrawalRequest.WithdrawalStatus.EXECUTED_UNVERIFIED,
                    LocalDateTime.now());
            jdbcTemplate.update(
                    "UPDATE withdrawal_requests SET created_at = ? WHERE request_id = ?",
                    Timestamp.valueOf(base.plusMinutes(i)), requestId);
        }

        WithdrawalAnomalyReportService.Report report = anomalyReportService.report(10);

        assertTrue(report.executedUnverifiedTruncated());
        assertEquals(WithdrawalAnomalyReportService.MAX_ITEMS, report.executedUnverified().size());
        assertEquals("WD-AN-BULK-000", report.executedUnverified().get(0).requestId(),
                "最旧优先：被截断时不能丢掉最老、最可能被遗忘的记录");
        assertEquals("WD-AN-BULK-099", report.executedUnverified().get(99).requestId());
    }

    private String insert(String requestId, WithdrawalRequest.WithdrawalStatus status,
                          LocalDateTime updatedAt) {
        WithdrawalRequestEntity entity = new WithdrawalRequestEntity();
        entity.setRequestId(requestId);
        entity.setToAddress("0xanomalyReportTarget1234567890");
        entity.setAmount(new BigDecimal("12.500"));
        entity.setCurrency("NEX");
        entity.setStatus(status);
        entity.setRequiredApprovers(1);
        entity.setApprovedCount(1);
        withdrawalRequestRepository.save(entity);
        jdbcTemplate.update(
                "UPDATE withdrawal_requests SET updated_at = ? WHERE request_id = ?",
                Timestamp.valueOf(updatedAt), requestId);
        return requestId;
    }

    private void saveDebit(String requestId) {
        CustodyWithdrawalDebitEntity debit = new CustodyWithdrawalDebitEntity();
        debit.setRequestId(requestId);
        debit.setAmount(new BigDecimal("12.500"));
        debit.setCurrency("NEX");
        debit.setStatus(CustodyWithdrawalDebitEntity.STATUS_DEBITED);
        debitRepository.save(debit);
    }

    private static List<String> ids(List<WithdrawalAnomalyReportService.Item> items) {
        return items.stream().map(WithdrawalAnomalyReportService.Item::requestId).toList();
    }
}
