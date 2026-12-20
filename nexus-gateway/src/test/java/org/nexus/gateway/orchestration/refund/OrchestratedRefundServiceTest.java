package org.nexus.gateway.orchestration.refund;

import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.connector.ConnectorRefundResult;
import org.nexus.gateway.orchestration.connector.ConnectorRegistry;
import org.nexus.gateway.orchestration.connector.PaymentConnector;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrchestratedRefundServiceTest {

    private final OrchestratedRefundStateService state = mock(OrchestratedRefundStateService.class);
    private final ConnectorRegistry registry = mock(ConnectorRegistry.class);
    private final PaymentConnector connector = mock(PaymentConnector.class);
    private final OrchestratedRefundService service = new OrchestratedRefundService(state, registry);

    private static OrchestratedRefund processingRefund() {
        OrchestratedRefund r = new OrchestratedRefund();
        r.setId("rf_1");
        r.setMerchantId(100L);
        r.setPaymentId("pay_1");
        r.setRequestId("req-r1");
        r.setAmount(5000L);
        r.setCurrency("USD");
        r.setStatus(OrchestratedRefund.STATUS_PROCESSING);
        r.setConnectorId("wechat");
        r.setCreatedAt(Instant.now());
        r.setUpdatedAt(Instant.now());
        return r;
    }

    private OrchestratedRefundStateService.Claim claim(boolean created) {
        return new OrchestratedRefundStateService.Claim(processingRefund(), created, "wx_pay_1");
    }

    @Test
    void connectorSuccessMarksRefundSucceeded() {
        when(state.claim(100L, "pay_1", 5000L, "req-r1")).thenReturn(claim(true));
        when(registry.get("wechat")).thenReturn(Optional.of(connector));
        when(connector.refund("wx_pay_1", 5000L)).thenReturn(ConnectorRefundResult.ok("wx_refund_1"));
        OrchestratedRefund succeeded = processingRefund();
        succeeded.setStatus(OrchestratedRefund.STATUS_SUCCEEDED);
        when(state.succeed("rf_1", "wx_refund_1")).thenReturn(succeeded);

        OrchestratedRefund result = service.refund(100L, "pay_1", 5000L, "req-r1");

        assertEquals(OrchestratedRefund.STATUS_SUCCEEDED, result.getStatus());
        verify(connector).refund("wx_pay_1", 5000L);
        verify(state).succeed("rf_1", "wx_refund_1");
    }

    @Test
    void connectorPendingApprovalIsReturnedNotTreatedAsFailure() {
        when(state.claim(100L, "pay_1", 5000L, "req-r1")).thenReturn(claim(true));
        when(registry.get("wechat")).thenReturn(Optional.of(connector));
        when(connector.refund("wx_pay_1", 5000L))
                .thenReturn(ConnectorRefundResult.pending("wx_rf_1", "approval_1"));
        OrchestratedRefund pending = processingRefund();
        pending.setStatus(OrchestratedRefund.STATUS_PENDING_APPROVAL);
        when(state.pendingApproval("rf_1", "wx_rf_1", "approval_1")).thenReturn(pending);

        OrchestratedRefund result = service.refund(100L, "pay_1", 5000L, "req-r1");

        assertEquals(OrchestratedRefund.STATUS_PENDING_APPROVAL, result.getStatus());
        verify(state, never()).fail(any(), any());
    }

    @Test
    void connectorAsyncProcessingWithoutApprovalUsesPendingConfirmation() {
        when(state.claim(100L, "pay_1", 5000L, "req-r1")).thenReturn(claim(true));
        when(registry.get("wechat")).thenReturn(Optional.of(connector));
        when(connector.refund("wx_pay_1", 5000L))
                .thenReturn(ConnectorRefundResult.pending("wx_rf_proc", null));
        OrchestratedRefund pending = processingRefund();
        pending.setStatus(OrchestratedRefund.STATUS_PENDING_CONFIRMATION);
        when(state.pendingConfirmation("rf_1", "wx_rf_proc")).thenReturn(pending);

        OrchestratedRefund result = service.refund(100L, "pay_1", 5000L, "req-r1");

        assertEquals(OrchestratedRefund.STATUS_PENDING_CONFIRMATION, result.getStatus());
        verify(state).pendingConfirmation("rf_1", "wx_rf_proc");
        verify(state, never()).succeed(any(), any());
        verify(state, never()).fail(any(), any());
    }

    @Test
    void connectorRejectionAndExceptionAreRecordedAsFailed() {
        when(state.claim(100L, "pay_1", 5000L, "req-r1")).thenReturn(claim(true));
        when(registry.get("wechat")).thenReturn(Optional.of(connector));
        when(connector.refund("wx_pay_1", 5000L)).thenReturn(ConnectorRefundResult.fail("rejected"));
        OrchestratedRefund failed = processingRefund();
        failed.setStatus(OrchestratedRefund.STATUS_FAILED);
        when(state.fail("rf_1", "rejected")).thenReturn(failed);
        assertEquals(OrchestratedRefund.STATUS_FAILED,
                service.refund(100L, "pay_1", 5000L, "req-r1").getStatus());

        OrchestratedRefundStateService.Claim claim2 = claim(true);
        when(state.claim(100L, "pay_1", 5000L, "req-r2")).thenReturn(claim2);
        when(connector.refund("wx_pay_1", 5000L)).thenThrow(new RuntimeException("network down"));
        when(state.fail(eq("rf_1"), startsWith("connector refund error:"))).thenReturn(failed);
        service.refund(100L, "pay_1", 5000L, "req-r2");
        verify(state).fail(eq("rf_1"), startsWith("connector refund error:"));
    }

    @Test
    void sameRequestRetryDoesNotCallConnectorAgain() {
        when(state.claim(100L, "pay_1", 5000L, "req-r1")).thenReturn(claim(false));

        OrchestratedRefund result = service.refund(100L, "pay_1", 5000L, "req-r1");

        assertEquals(OrchestratedRefund.STATUS_PROCESSING, result.getStatus());
        verifyNoInteractions(registry, connector);
    }

    @Test
    void missingConnectorFailsTheRefund() {
        when(state.claim(100L, "pay_1", 5000L, "req-r1")).thenReturn(claim(true));
        when(registry.get("wechat")).thenReturn(Optional.empty());
        OrchestratedRefund failed = processingRefund();
        failed.setStatus(OrchestratedRefund.STATUS_FAILED);
        when(state.fail(eq("rf_1"), startsWith("connector not found"))).thenReturn(failed);

        assertEquals(OrchestratedRefund.STATUS_FAILED,
                service.refund(100L, "pay_1", 5000L, "req-r1").getStatus());
    }
}
