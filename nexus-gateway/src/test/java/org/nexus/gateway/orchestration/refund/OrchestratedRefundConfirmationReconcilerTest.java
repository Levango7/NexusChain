package org.nexus.gateway.orchestration.refund;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.connector.ConnectorRefundResult;
import org.nexus.gateway.orchestration.connector.ConnectorRegistry;
import org.nexus.gateway.orchestration.connector.KeyedRefundConnector;
import org.nexus.gateway.orchestration.connector.PaymentConnector;
import org.nexus.gateway.orchestration.connector.RefundStatusQuery;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;

import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.*;

class OrchestratedRefundConfirmationReconcilerTest {

    interface TestRefundConnector extends PaymentConnector, RefundStatusQuery, KeyedRefundConnector {}

    private final OrchestratedRefundRepository refunds = mock(OrchestratedRefundRepository.class);
    private final OrchestratedPaymentRepository payments = mock(OrchestratedPaymentRepository.class);
    private final ConnectorRegistry registry = mock(ConnectorRegistry.class);
    private final OrchestratedRefundStateService state = mock(OrchestratedRefundStateService.class);
    private final OrchestratedRefundConfirmationReconciler reconciler =
            new OrchestratedRefundConfirmationReconciler(refunds, payments, registry, state);

    private OrchestratedRefund pendingRefund() {
        OrchestratedRefund r = new OrchestratedRefund();
        r.setId("rf_1");
        r.setPaymentId("pay_1");
        r.setConnectorId("wechat");
        r.setAmount(5000L);
        r.setCurrency("USD");
        r.setStatus(OrchestratedRefund.STATUS_PENDING_CONFIRMATION);
        return r;
    }

    private OrchestratedPayment payment() {
        OrchestratedPayment p = new OrchestratedPayment();
        p.setId("pay_1");
        p.setConnectorPaymentId("wx_pay_1");
        p.setAmount(5000L);
        return p;
    }

    private TestRefundConnector connectorWithResult(ConnectorRefundResult result) {
        TestRefundConnector connector = mock(TestRefundConnector.class);
        when(registry.get("wechat")).thenReturn(Optional.of(connector));
        when(payments.findById("pay_1")).thenReturn(Optional.of(payment()));
        when(connector.queryRefund("wx_pay_1", 5000L)).thenReturn(result);
        return connector;
    }

    @Test
    void successQueryFinalizesTheRefund() {
        when(refunds.findTop100ByStatusOrderByUpdatedAtAsc("PENDING_CONFIRMATION"))
                .thenReturn(List.of(pendingRefund()));
        connectorWithResult(ConnectorRefundResult.ok("wx_refund_1"));

        reconciler.reconcilePendingConfirmations();

        verify(state).succeed("rf_1", "wx_refund_1");
        verify(state, never()).fail(any(), any());
    }

    @Test
    void pendingOrNetworkUnknownResultIsRetriedNotFinalized() {
        when(refunds.findTop100ByStatusOrderByUpdatedAtAsc("PENDING_CONFIRMATION"))
                .thenReturn(List.of(pendingRefund()));
        connectorWithResult(ConnectorRefundResult.pending("wx_refund_proc", null));

        reconciler.reconcilePendingConfirmations();

        verify(state, never()).succeed(any(), any());
        verify(state, never()).fail(any(), any());
    }

    @Test
    void closedOrAbnormalQueryFailsTheRefund() {
        when(refunds.findTop100ByStatusOrderByUpdatedAtAsc("PENDING_CONFIRMATION"))
                .thenReturn(List.of(pendingRefund()));
        connectorWithResult(ConnectorRefundResult.fail("WeChat Pay refund status: CLOSED"));

        reconciler.reconcilePendingConfirmations();

        verify(state).fail("rf_1", "WeChat Pay refund status: CLOSED");
        verify(state, never()).succeed(any(), any());
    }

    @Test
    void connectorWithoutQueryCapabilityIsLeftPending() {
        when(refunds.findTop100ByStatusOrderByUpdatedAtAsc("PENDING_CONFIRMATION"))
                .thenReturn(List.of(pendingRefund()));
        when(registry.get("wechat")).thenReturn(Optional.of(mock(PaymentConnector.class)));

        reconciler.reconcilePendingConfirmations();

        verifyNoInteractions(state);
        verify(payments, never()).findById(any());
    }

    @Test
    void pendingApprovalIsAlsoAdvancedWhenQueryReturnsFinalSuccess() {
        OrchestratedRefund approval = pendingRefund();
        approval.setStatus(OrchestratedRefund.STATUS_PENDING_APPROVAL);
        when(refunds.findTop100ByStatusOrderByUpdatedAtAsc("PENDING_CONFIRMATION"))
                .thenReturn(List.of());
        when(refunds.findTop100ByStatusOrderByUpdatedAtAsc("PENDING_APPROVAL"))
                .thenReturn(List.of(approval));
        connectorWithResult(ConnectorRefundResult.ok("chain_refund_final"));

        reconciler.reconcilePendingConfirmations();

        verify(state).succeed("rf_1", "chain_refund_final");
    }

    @Test
    void partialRefundUsesKeyedQueryWithRefundId() {
        OrchestratedRefund partial = pendingRefund();
        partial.setAmount(1000L);
        when(refunds.findTop100ByStatusOrderByUpdatedAtAsc("PENDING_CONFIRMATION"))
                .thenReturn(List.of(partial));
        TestRefundConnector connector = mock(TestRefundConnector.class);
        when(registry.get("wechat")).thenReturn(Optional.of(connector));
        when(payments.findById("pay_1")).thenReturn(Optional.of(payment()));
        when(connector.queryRefundWithKey("wx_pay_1", 1000L, "rf_1"))
                .thenReturn(ConnectorRefundResult.ok("wx_partial_final"));

        reconciler.reconcilePendingConfirmations();

        verify(state).succeed("rf_1", "wx_partial_final");
        verify(connector, never()).queryRefund(anyString(), anyLong());
    }

    @Test
    void staleProcessingRefundIsQueriedAndAdvanced() {
        OrchestratedRefund stale = pendingRefund();
        stale.setStatus(OrchestratedRefund.STATUS_PROCESSING);
        when(refunds.findTop100ByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                eq(OrchestratedRefund.STATUS_PROCESSING), any()))
                .thenReturn(List.of(stale));
        connectorWithResult(ConnectorRefundResult.ok("wx_stale_final"));

        reconciler.reconcilePendingConfirmations();

        verify(state).succeed("rf_1", "wx_stale_final");
    }

    @Test
    void staleProcessingWhoseConnectorStillPendingIsNotFinalized() {
        OrchestratedRefund stale = pendingRefund();
        stale.setStatus(OrchestratedRefund.STATUS_PROCESSING);
        when(refunds.findTop100ByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                eq(OrchestratedRefund.STATUS_PROCESSING), any()))
                .thenReturn(List.of(stale));
        connectorWithResult(ConnectorRefundResult.pending("wx_still_pending", null));

        reconciler.reconcilePendingConfirmations();

        verify(state, never()).succeed(any(), any());
        verify(state, never()).fail(any(), any());
    }
}
