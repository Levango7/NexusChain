package org.nexus.gateway.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.gateway.OrderService;
import org.nexus.gateway.PaymentService;
import org.nexus.gateway.config.GlobalExceptionHandler;
import org.nexus.gateway.model.PaymentOrder;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link PaymentController} 退款金额入参校验（I-AMOUNT@1）测试。
 */
@ExtendWith(MockitoExtension.class)
class PaymentControllerRefundAmountTest {

    private static final String MERCHANT_ATTR = MerchantOwnershipGuard.MERCHANT_ID_ATTR;

    @Mock private OrderService orderService;
    @Mock private PaymentService paymentService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        PaymentController controller =
                new PaymentController(orderService, paymentService, new MerchantOwnershipGuard());
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        PaymentOrder order = new PaymentOrder();
        order.setId(1L);
        order.setOrderNo("NEX-AMT-001");
        order.setMerchantId(100L);
        order.setAmount(new BigDecimal("1000000"));
        order.setStatus(PaymentOrder.OrderStatus.PAID);
        when(orderService.findById(1L)).thenReturn(Optional.of(order));
    }

    @Test
    @DisplayName("退款金额缺失：400 且不调用 refund")
    void refund_missingAmount_badRequest() throws Exception {
        mockMvc.perform(post("/api/v1/orders/1/refund")
                        .requestAttr(MERCHANT_ATTR, 100L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"user request\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("refund amount must be positive"));

        verify(paymentService, never()).refund(any(), any(), any());
    }

    @Test
    @DisplayName("退款金额为 0：400 且不调用 refund")
    void refund_zeroAmount_badRequest() throws Exception {
        mockMvc.perform(post("/api/v1/orders/1/refund")
                        .requestAttr(MERCHANT_ATTR, 100L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":0,\"reason\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("refund amount must be positive"));

        verify(paymentService, never()).refund(any(), any(), any());
    }

    @Test
    @DisplayName("退款金额为负：400 且不调用 refund")
    void refund_negativeAmount_badRequest() throws Exception {
        mockMvc.perform(post("/api/v1/orders/1/refund")
                        .requestAttr(MERCHANT_ATTR, 100L)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":-100,\"reason\":\"x\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("refund amount must be positive"));

        verify(paymentService, never()).refund(any(), any(), any());
    }
}