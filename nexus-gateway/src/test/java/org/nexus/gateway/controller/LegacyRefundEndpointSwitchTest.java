package org.nexus.gateway.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.OrderService;
import org.nexus.gateway.refund.RefundApprovalService;
import org.nexus.gateway.refund.RefundRequest;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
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
        assertEquals("true", create.getHeaders().getFirst("Deprecation"));
        assertTrue(create.getHeaders().getFirst("Link").contains("successor-version"));
        verifyNoInteractions(approval, orders, guard);
    }

    @Test
    void enabledLegacyExecuteCarriesDeprecationHeaders() throws Exception {
        RefundApprovalService approval = mock(RefundApprovalService.class);
        RefundController controller = new RefundController(
                approval, mock(OrderService.class), mock(MerchantOwnershipGuard.class));
        RefundRequest refund = new RefundRequest();
        refund.setId(1L);
        when(approval.executeRefund(1L)).thenReturn(refund);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", null,
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        try {
            ResponseEntity<?> response = controller.executeRefund(1L, mock(HttpServletRequest.class));

            assertEquals(200, response.getStatusCode().value());
            assertEquals("true", response.getHeaders().getFirst("Deprecation"));
            assertTrue(response.getHeaders().getFirst("Link").contains("/api/v1/payments/{id}/refund"));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
