package org.nexus.gateway.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.OrderService;
import org.nexus.gateway.model.PaymentOrder;
import org.nexus.gateway.qr.QrCodeService;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CheckoutController 契约测试：收银台页面依赖的 /info、/status、/qr 字段必须稳定。
 */
class CheckoutControllerTest {

    private static final String TOKEN = "checkout-token-abc";

    private MockMvc mockMvc;
    private OrderService orderService;
    private QrCodeService qrCodeService;

    @BeforeEach
    void setUp() {
        orderService = mock(OrderService.class);
        qrCodeService = mock(QrCodeService.class);
        CheckoutController controller = new CheckoutController(orderService, qrCodeService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("/info 返回收银台所需字段，且不向前端暴露 qrCodeToken")
    void infoReturnsContractFields() throws Exception {
        when(orderService.findByCheckoutToken(TOKEN)).thenReturn(Optional.of(order()));

        mockMvc.perform(get("/api/v1/checkout/info").param("token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1001))
                .andExpect(jsonPath("$.orderNo").value("ORD-1001"))
                .andExpect(jsonPath("$.amount").isNumber())
                .andExpect(jsonPath("$.tokenSymbol").value("NEX"))
                .andExpect(jsonPath("$.payeeAddress").value("0xpayee"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.expiresAt").exists())
                .andExpect(jsonPath("$.qrCodeToken").doesNotExist());
    }

    @Test
    @DisplayName("/info 订单不存在 -> 404")
    void infoMissingOrderReturns404() throws Exception {
        when(orderService.findByCheckoutToken(TOKEN)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/v1/checkout/info").param("token", TOKEN))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("/status 返回订单状态与链上交易哈希")
    void statusReturnsPollingFields() throws Exception {
        when(orderService.findByCheckoutToken(TOKEN)).thenReturn(Optional.of(order()));

        mockMvc.perform(get("/api/v1/checkout/status").param("token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderNo").value("ORD-1001"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.chainTxHash").doesNotExist());
    }

    @Test
    @DisplayName("/qr 由后端生成二维码，前端无需 qrCodeToken")
    void qrReturnsServerGeneratedImage() throws Exception {
        when(orderService.findByCheckoutToken(TOKEN)).thenReturn(Optional.of(order()));
        when(qrCodeService.generatePaymentQrCode(1001L)).thenReturn("nexus:pay?orderId=1001&token=qr-token");
        when(qrCodeService.generateQrCodeImage(eq("nexus:pay?orderId=1001&token=qr-token"), eq(300)))
                .thenReturn("base64-png");

        mockMvc.perform(get("/api/v1/checkout/qr").param("token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.qrImage").value("base64-png"))
                .andExpect(jsonPath("$.qrContent").value("nexus:pay?orderId=1001&token=qr-token"));
    }

    @Test
    @DisplayName("/qr 订单缺少 qrCodeToken -> 404")
    void qrWithoutQrTokenReturns404() throws Exception {
        when(orderService.findByCheckoutToken(TOKEN)).thenReturn(Optional.of(order()));
        when(qrCodeService.generatePaymentQrCode(anyLong())).thenReturn(null);

        mockMvc.perform(get("/api/v1/checkout/qr").param("token", TOKEN))
                .andExpect(status().isNotFound());

        verify(qrCodeService, never()).generateQrCodeImage(anyString(), anyInt());
    }

    private PaymentOrder order() {
        PaymentOrder order = new PaymentOrder();
        order.setId(1001L);
        order.setOrderNo("ORD-1001");
        order.setAmount(new BigDecimal("500.00"));
        order.setTokenSymbol("NEX");
        order.setPayeeAddress("0xpayee");
        order.setStatus(PaymentOrder.OrderStatus.PENDING);
        order.setExpiresAt(LocalDateTime.now().plusMinutes(30));
        order.setQrCodeToken("qr-token");
        return order;
    }
}
