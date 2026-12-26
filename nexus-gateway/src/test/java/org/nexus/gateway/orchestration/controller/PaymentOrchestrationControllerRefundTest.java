package org.nexus.gateway.orchestration.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.connector.ConnectorConfigService;
import org.nexus.gateway.orchestration.connector.ConnectorRegistry;
import org.nexus.gateway.orchestration.connector.PspTargetPolicy;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundService;
import org.nexus.gateway.orchestration.routing.RoutingEngine;
import org.nexus.gateway.orchestration.service.OrchestrationService;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentOrchestrationControllerRefundTest {

    private final OrchestrationService orchestration = mock(OrchestrationService.class);
    private final OrchestratedRefundService refundService = mock(OrchestratedRefundService.class);
    private PaymentOrchestrationController controller;

    @BeforeEach
    void setUp() {
        controller = new PaymentOrchestrationController(
                orchestration, mock(ConnectorRegistry.class), mock(RoutingEngine.class),
                new MerchantOwnershipGuard(), mock(PspTargetPolicy.class), mock(ConnectorConfigService.class));
        controller.setRefundService(refundService);
    }

    private static MockHttpServletRequest request(long merchantId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(MerchantOwnershipGuard.MERCHANT_ID_ATTR, merchantId);
        return request;
    }

    @Test
    void missingRequestIdIsRejectedBeforeAnyRefundSideEffect() {
        ResponseEntity<Map<String, Object>> response =
                controller.refund("pay_1", Map.of("amount", 5000), request(100L));

        assertEquals(400, response.getStatusCode().value());
        verifyNoInteractions(orchestration, refundService);
    }

    @Test
    void successfulFullRefundReturns200WithRefundState() {
        OrchestratedPayment payment = new OrchestratedPayment();
        payment.setId("pay_1");
        payment.setMerchantId(100L);
        when(orchestration.getPayment("pay_1")).thenReturn(payment);
        OrchestratedRefund refund = new OrchestratedRefund();
        refund.setId("rf_1");
        refund.setPaymentId("pay_1");
        refund.setAmount(5000L);
        refund.setCurrency("USD");
        refund.setStatus(OrchestratedRefund.STATUS_SUCCEEDED);
        refund.setConnectorRefundId("wx_rf_1");
        refund.setCreatedAt(Instant.now());
        refund.setUpdatedAt(Instant.now());
        when(refundService.refund(100L, "pay_1", 5000L, "req-r1")).thenReturn(refund);

        ResponseEntity<Map<String, Object>> response =
                controller.refund("pay_1", Map.of("request_id", "req-r1", "amount", 5000), request(100L));

        assertEquals(200, response.getStatusCode().value());
        assertEquals("SUCCEEDED", response.getBody().get("status"));
        assertEquals("wx_rf_1", response.getBody().get("connector_refund_id"));
    }

    @Test
    void pendingOrProcessingRefundReturns202NotSuccess() {
        OrchestratedPayment payment = new OrchestratedPayment();
        payment.setId("pay_1");
        payment.setMerchantId(100L);
        when(orchestration.getPayment("pay_1")).thenReturn(payment);
        OrchestratedRefund pending = new OrchestratedRefund();
        pending.setId("rf_2");
        pending.setPaymentId("pay_1");
        pending.setStatus(OrchestratedRefund.STATUS_PENDING_APPROVAL);
        pending.setCreatedAt(Instant.now());
        pending.setUpdatedAt(Instant.now());
        when(refundService.refund(100L, "pay_1", 5000L, "req-r2")).thenReturn(pending);

        ResponseEntity<Map<String, Object>> response =
                controller.refund("pay_1", Map.of("request_id", "req-r2", "amount", 5000), request(100L));

        assertEquals(202, response.getStatusCode().value());
        assertEquals("PENDING_APPROVAL", response.getBody().get("status"));
    }
}
