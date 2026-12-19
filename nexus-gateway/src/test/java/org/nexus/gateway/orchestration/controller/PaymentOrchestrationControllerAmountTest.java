package org.nexus.gateway.orchestration.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.connector.ConnectorConfigService;
import org.nexus.gateway.orchestration.connector.ConnectorRegistry;
import org.nexus.gateway.orchestration.connector.PspTargetPolicy;
import org.nexus.gateway.orchestration.routing.RoutingEngine;
import org.nexus.gateway.orchestration.service.OrchestrationService;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link PaymentOrchestrationController} 编排建单金额入参校验（I-AMOUNT@1）测试。
 */
class PaymentOrchestrationControllerAmountTest {

    private static final String ERROR_MESSAGE = "amount must be a positive integer within limit";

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
    @DisplayName("金额缺失：400 且不调用 createPayment")
    void createPayment_missingAmount_badRequest() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", "req-missing-amount");

        ResponseEntity<Map<String, Object>> response = controller.createPayment(body, authenticatedRequest());

        assertBadRequest(response);
        verifyNoInteractions(orchestrationService);
    }

    @Test
    @DisplayName("金额非整数：400 且不调用 createPayment")
    void createPayment_nonIntegerAmount_badRequest() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", "req-non-integer-amount");
        body.put("amount", "12.5");

        ResponseEntity<Map<String, Object>> response = controller.createPayment(body, authenticatedRequest());

        assertBadRequest(response);
        verifyNoInteractions(orchestrationService);
    }

    @Test
    @DisplayName("金额为 0：400 且不调用 createPayment")
    void createPayment_zeroAmount_badRequest() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", "req-zero-amount");
        body.put("amount", 0);

        ResponseEntity<Map<String, Object>> response = controller.createPayment(body, authenticatedRequest());

        assertBadRequest(response);
        verifyNoInteractions(orchestrationService);
    }

    @Test
    @DisplayName("金额超上限（>1e13）：400 且不调用 createPayment")
    void createPayment_amountOverLimit_badRequest() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("request_id", "req-over-limit-amount");
        body.put("amount", 10_000_000_000_001L);

        ResponseEntity<Map<String, Object>> response = controller.createPayment(body, authenticatedRequest());

        assertBadRequest(response);
        verifyNoInteractions(orchestrationService);
    }

    private static MockHttpServletRequest authenticatedRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(MerchantOwnershipGuard.MERCHANT_ID_ATTR, 100L);
        return request;
    }

    private static void assertBadRequest(ResponseEntity<Map<String, Object>> response) {
        assertEquals(400, response.getStatusCode().value());
        assertNotNull(response.getBody());
        assertEquals(ERROR_MESSAGE, response.getBody().get("error"));
    }
}