package org.nexus.gateway.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.OrderService;
import org.nexus.gateway.refund.RefundApprovalService;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Field;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class LegacyRefundEndpointSwitchTest {

    @Test
    void disabledLegacyRefundEndpointsReturnGoneWithReplacementPointer() throws Exception {
        RefundApprovalService approval = mock(RefundApprovalService.class);
        OrderService orders = mock(OrderService.class);
        MerchantOwnershipGuard guard = mock(MerchantOwnershipGuard.class);
        RefundController controller = new RefundController(approval, orders, guard);
        Field enabled = RefundController.class.getDeclaredField("legacyRefundEnabled");
        enabled.setAccessible(true);
        enabled.setBoolean(controller, false);
        HttpServletRequest request = mock(HttpServletRequest.class);

        ResponseEntity<?> create = controller.requestRefund(Map.of(), request);
        ResponseEntity<?> approve = controller.approveRefund(Map.of(), request);
        ResponseEntity<?> execute = controller.executeRefund(1L, request);

        assertEquals(410, create.getStatusCode().value());
        assertEquals(410, approve.getStatusCode().value());
        assertEquals(410, execute.getStatusCode().value());
        assertTrue(String.valueOf(create.getBody()).contains("/api/v1/payments/{id}/refund"));
        verifyNoInteractions(approval, orders, guard);
    }
}
