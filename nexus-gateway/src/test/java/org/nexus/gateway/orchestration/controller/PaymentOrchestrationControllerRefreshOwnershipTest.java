package org.nexus.gateway.orchestration.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.connector.ConnectorConfigService;
import org.nexus.gateway.orchestration.connector.ConnectorRegistry;
import org.nexus.gateway.orchestration.connector.PspTargetPolicy;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.routing.RoutingEngine;
import org.nexus.gateway.orchestration.service.OrchestrationService;
import org.nexus.gateway.security.MerchantOwnershipException;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * refresh 端点的归属校验必须发生在任何 connector / 状态写入副作用之前。
 */
class PaymentOrchestrationControllerRefreshOwnershipTest {

    private OrchestrationService orchestrationService;
    private PaymentOrchestrationController controller;

    @BeforeEach
    void setUp() {
        orchestrationService = mock(OrchestrationService.class);
        controller = new PaymentOrchestrationController(
                orchestrationService,
                mock(ConnectorRegistry.class),
                mock(RoutingEngine.class),
                new MerchantOwnershipGuard(),
                mock(PspTargetPolicy.class),
                mock(ConnectorConfigService.class));
    }

    @Test
    @DisplayName("refresh 他人支付：403，且不调用会改状态/发 webhook 的 refreshStatus")
    void refreshStatus_otherMerchant_deniedBeforeSideEffects() {
        OrchestratedPayment payment = payment("pay-1", 1L);
        when(orchestrationService.getPayment("pay-1")).thenReturn(payment);

        assertThrows(MerchantOwnershipException.class,
                () -> controller.refreshStatus("pay-1", authenticatedAs(2L)));

        verify(orchestrationService).getPayment("pay-1");
        verify(orchestrationService, never()).refreshStatus("pay-1");
    }

    @Test
    @DisplayName("refresh 本人支付：先校验归属，再调用 refreshStatus 并返回 200")
    void refreshStatus_owner_allowed() {
        OrchestratedPayment payment = payment("pay-1", 1L);
        when(orchestrationService.getPayment("pay-1")).thenReturn(payment);
        when(orchestrationService.refreshStatus("pay-1")).thenReturn(payment);

        ResponseEntity<Map<String, Object>> response =
                controller.refreshStatus("pay-1", authenticatedAs(1L));

        assertEquals(200, response.getStatusCode().value());
        verify(orchestrationService).refreshStatus("pay-1");
    }

    @Test
    @DisplayName("refresh 不存在支付：404，且不调用 refreshStatus")
    void refreshStatus_missing_notFound() {
        when(orchestrationService.getPayment("pay-missing")).thenReturn(null);

        ResponseEntity<Map<String, Object>> response =
                controller.refreshStatus("pay-missing", authenticatedAs(1L));

        assertEquals(404, response.getStatusCode().value());
        verify(orchestrationService, never()).refreshStatus("pay-missing");
    }

    private static OrchestratedPayment payment(String id, Long merchantId) {
        OrchestratedPayment payment = new OrchestratedPayment();
        payment.setId(id);
        payment.setMerchantId(merchantId);
        payment.setAmount(100);
        payment.setCurrency("NEX");
        payment.setStatus(OrchPaymentStatus.SUCCEEDED);
        return payment;
    }

    private static MockHttpServletRequest authenticatedAs(Long merchantId) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(MerchantOwnershipGuard.MERCHANT_ID_ATTR, merchantId);
        return request;
    }
}
