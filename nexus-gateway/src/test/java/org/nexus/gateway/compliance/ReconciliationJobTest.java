package org.nexus.gateway.compliance;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.nexus.gateway.audit.AuditLogService;
import org.nexus.gateway.model.PaymentOrder;
import org.nexus.gateway.repository.PaymentOrderRepository;
import org.nexus.settlement.reconciliation.ChainRecordSource;
import org.nexus.settlement.reconciliation.SettlementRecord;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * {@link ReconciliationJob} 单元测试：数据源缺失跳过、缺失订单审计、全部匹配不审计、
 * 只扫描配置窗口内的 PAID 订单。
 */
class ReconciliationJobTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<ChainRecordSource> providerOf(ChainRecordSource source) {
        ObjectProvider<ChainRecordSource> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(source);
        return provider;
    }

    private static PaymentOrder paidOrder(long id, String orderNo, String chainTxHash) {
        PaymentOrder order = new PaymentOrder();
        order.setId(id);
        order.setOrderNo(orderNo);
        order.setChainTxHash(chainTxHash);
        return order;
    }

    @Test
    @DisplayName("reconcile: 未提供 ChainRecordSource 时 WARN 跳过，不抛异常也不审计")
    void reconcile_missingSource_skips() {
        AuditLogService auditLog = mock(AuditLogService.class);
        ReconciliationJob job = new ReconciliationJob(auditLog);

        job.reconcile();

        verify(auditLog, never()).recordPayment(any(), any(), any(), any());
    }

    @Test
    @DisplayName("reconcile: 本地 PAID+txHash 订单在链上缺失 → 记录 MISSING_ON_CHAIN 审计")
    void reconcile_missingOnChain_recordsAudit() {
        AuditLogService auditLog = mock(AuditLogService.class);
        PaymentOrderRepository repository = mock(PaymentOrderRepository.class);
        ChainRecordSource source = mock(ChainRecordSource.class);

        when(repository.findByStatusAndCreatedAtAfter(
                eq(PaymentOrder.OrderStatus.PAID), any(LocalDateTime.class))).thenReturn(List.of(
                paidOrder(1L, "ORD-1", "0xaaa"),
                paidOrder(2L, "ORD-2", "0xbbb"),
                paidOrder(3L, "ORD-3", null)));
        when(source.fetchChainRecords()).thenReturn(List.of(
                new SettlementRecord("1", SettlementRecord.SOURCE_CHAIN,
                        BigDecimal.ONE, "NEX", Instant.now())));

        ReconciliationJob job = new ReconciliationJob(auditLog, providerOf(source));
        job.setPaymentOrderRepository(repository);
        job.reconcile();

        verify(auditLog).recordPayment(null, "RECON_CHAIN", "MISSING_ON_CHAIN:1", "internal");
    }

    @Test
    @DisplayName("reconcile: 全部本地订单在链上可见 → 不写审计")
    void reconcile_allMatched_noAudit() {
        AuditLogService auditLog = mock(AuditLogService.class);
        PaymentOrderRepository repository = mock(PaymentOrderRepository.class);
        ChainRecordSource source = mock(ChainRecordSource.class);

        when(repository.findByStatusAndCreatedAtAfter(
                eq(PaymentOrder.OrderStatus.PAID), any(LocalDateTime.class))).thenReturn(List.of(
                paidOrder(1L, "ORD-1", "0xaaa")));
        when(source.fetchChainRecords()).thenReturn(List.of(
                new SettlementRecord("1", SettlementRecord.SOURCE_CHAIN,
                        BigDecimal.ONE, "NEX", Instant.now())));

        ReconciliationJob job = new ReconciliationJob(auditLog, providerOf(source));
        job.setPaymentOrderRepository(repository);
        job.reconcile();

        verify(auditLog, never()).recordPayment(any(), any(), any(), any());
    }

    @Test
    @DisplayName("reconcile: 只按窗口查询 PAID 订单（cutoff = now - window-days），不再全表扫描")
    void reconcile_scansOnlyConfiguredWindow() {
        AuditLogService auditLog = mock(AuditLogService.class);
        PaymentOrderRepository repository = mock(PaymentOrderRepository.class);
        ChainRecordSource source = mock(ChainRecordSource.class);
        when(source.fetchChainRecords()).thenReturn(List.of());
        when(repository.findByStatusAndCreatedAtAfter(
                eq(PaymentOrder.OrderStatus.PAID), any(LocalDateTime.class))).thenReturn(List.of());

        ReconciliationJob job = new ReconciliationJob(auditLog, providerOf(source));
        job.setPaymentOrderRepository(repository);
        ReflectionTestUtils.setField(job, "windowDays", 3);

        LocalDateTime earliest = LocalDateTime.now().minusDays(3);
        job.reconcile();
        LocalDateTime latest = LocalDateTime.now().minusDays(3);

        ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).findByStatusAndCreatedAtAfter(
                eq(PaymentOrder.OrderStatus.PAID), cutoff.capture());
        assertFalse(cutoff.getValue().isBefore(earliest));
        assertFalse(cutoff.getValue().isAfter(latest));
        verify(repository, never()).findByStatus(any(PaymentOrder.OrderStatus.class));
    }
}