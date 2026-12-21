package org.nexus.gateway.recovery;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutbox;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxRepository;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository;
import org.nexus.settlement.clearing.ClearingOrder;
import org.nexus.settlement.clearing.ClearingOrderRepository;
import org.nexus.settlement.clearing.Ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecoveryDiagnosticsAndMetricsTest {

    private final OrchestratedRefundRepository refunds = mock(OrchestratedRefundRepository.class);
    private final PaymentCompletionOutboxRepository outbox = mock(PaymentCompletionOutboxRepository.class);
    private final ClearingOrderRepository clearing = mock(ClearingOrderRepository.class);
    private final Ledger ledger = mock(Ledger.class);
    private final RecoveryDiagnosticsService diagnostics =
            new RecoveryDiagnosticsService(refunds, outbox, clearing, ledger);

    @Test
    void countsAggregateRefundOutboxAndClearingStatuses() {
        when(refunds.countByStatus("PENDING_APPROVAL")).thenReturn(2L);
        when(refunds.countByStatus("PENDING_CONFIRMATION")).thenReturn(3L);
        when(outbox.countByStatus("FAILED")).thenReturn(4L);
        when(outbox.countByStatus("PENDING")).thenReturn(5L);
        when(clearing.countByStatus(ClearingOrder.OrderStatus.PROCESSING)).thenReturn(6L);
        when(refunds.countByStatusAndLedgerPostingStateIsNull(OrchestratedRefund.STATUS_SUCCEEDED))
                .thenReturn(7L);

        RecoveryDiagnosticsService.Counts counts = diagnostics.counts();

        assertEquals(new RecoveryDiagnosticsService.Counts(2, 3, 4, 5, 6, 7), counts);
    }

    @Test
    void pendingRefundListIsReadOnlyAndMapsBothPendingStatuses() {
        OrchestratedRefund r = new OrchestratedRefund();
        r.setId("rf_1");
        r.setPaymentId("pay_1");
        r.setMerchantId(7L);
        r.setAmount(100L);
        r.setCurrency("USD");
        r.setStatus("PENDING_CONFIRMATION");
        r.setConnectorId("wechat");
        r.setUpdatedAt(Instant.now());
        when(refunds.findTop100ByStatusOrderByUpdatedAtAsc("PENDING_APPROVAL")).thenReturn(List.of());
        when(refunds.findTop100ByStatusOrderByUpdatedAtAsc("PENDING_CONFIRMATION")).thenReturn(List.of(r));

        List<Map<String, Object>> rows = diagnostics.pendingRefunds();

        assertEquals(1, rows.size());
        assertEquals("rf_1", rows.get(0).get("id"));
        assertEquals("wechat", rows.get(0).get("connectorId"));
        verify(refunds, never()).save(any());
    }

    @Test
    void processingClearingExposesLedgerFlagsWithoutMutation() {
        ClearingOrder order = new ClearingOrder();
        order.setOrderId("clr_1");
        order.setMerchantId("7");
        order.setAmount(new BigDecimal("10"));
        order.setCurrency("USD");
        order.setStatus(ClearingOrder.OrderStatus.PROCESSING);
        when(clearing.findTop100ByStatusOrderByOrderIdAsc(ClearingOrder.OrderStatus.PROCESSING))
                .thenReturn(List.of(order));
        when(ledger.hasSettlementEntries("clr_1")).thenReturn(true);
        when(ledger.hasSettlementEntries("clr_1:REV")).thenReturn(false);

        List<Map<String, Object>> rows = diagnostics.processingClearing();

        assertEquals(true, rows.get(0).get("ledgerBooked"));
        assertEquals(false, rows.get(0).get("reversalExists"));
        verify(clearing, never()).save(any());
    }

    @Test
    void metricsRefreshSetsGaugeValuesFromDiagnostics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RecoveryDiagnosticsService source = mock(RecoveryDiagnosticsService.class);
        when(source.counts()).thenReturn(new RecoveryDiagnosticsService.Counts(2, 3, 4, 5, 6, 7));
        RecoveryMetrics metrics = new RecoveryMetrics(registry, source);

        metrics.refresh();

        assertEquals(2.0, registry.get("nexus.recovery.refund_pending_approval").gauge().value());
        assertEquals(3.0, registry.get("nexus.recovery.refund_pending_confirmation").gauge().value());
        assertEquals(4.0, registry.get("nexus.recovery.completion_outbox_failed").gauge().value());
        assertEquals(5.0, registry.get("nexus.recovery.completion_outbox_pending").gauge().value());
        assertEquals(6.0, registry.get("nexus.recovery.clearing_processing").gauge().value());
        assertEquals(7.0, registry.get("nexus.recovery.refund_ledger_pending").gauge().value());
    }
}
