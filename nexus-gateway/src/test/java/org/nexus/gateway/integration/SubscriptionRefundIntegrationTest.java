package org.nexus.gateway.integration;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import io.micrometer.tracing.Tracer;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.sdk.client.feign.WalletMgmtFeignClient;
import org.nexus.gateway.model.Subscription;
import org.nexus.gateway.repository.SubscriptionRepository;
import org.nexus.gateway.service.WalletAddressHelper;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

import java.time.LocalDateTime;

/**
 * Subscription + Refund flow integration test.
 * Tests: create subscription → charge → cancel → refund via order API.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("sandbox")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@WithMockUser(username = "admin", roles = {"ADMIN", "OPERATOR"})
@Tag("integration")
class SubscriptionRefundIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SubscriptionRepository subscriptionRepository;

    // Spring Boot 4.0.8 升级修复：测试上下文未启用 tracing autoconfigure，
    // PaymentServiceImpl 等构造函数需要 Tracer bean，用 @MockitoBean 提供 mock。
    @MockitoBean
    private Tracer tracer;

    // SubscriptionServiceImpl 与 PaymentServiceImpl 直接注入 Feign 客户端，
    // gateway-only 集成测试中签名/钱包服务不可达，需 mock 让订阅扣款与退款
    // 流程在无远程服务环境下正常工作（与 GatewayCoreIntegrationTest 对齐）。
    @MockitoBean
    private SigningServiceFeignClient signingServiceFeignClient;

    @MockitoBean
    private WalletMgmtFeignClient walletMgmtFeignClient;

    @MockitoBean
    private WalletAddressHelper walletAddressHelper;

    @BeforeEach
    void stubWalletSign() {
        // WalletUtils.addressToPubkeyHash 通过 WalletAddressHelper bean 包装，
        // 用 @MockitoBean 替换避免 MockedStatic 在 @SpringBootTest 中的 classloader 隔离问题。
        when(walletAddressHelper.addressToPubkeyHash(anyString()))
                .thenReturn("aabbccddeeff00112233445566778899aabbccdd");
        // 订阅扣款 / 退款签名委托给签名服务（平台热钱包密钥库，不传私钥）。
        when(signingServiceFeignClient.signTransfer(anyString(), anyString(),
                org.mockito.ArgumentMatchers.any(java.math.BigDecimal.class))).thenReturn(okResp("0xSubTxHash1234567890abcdef1234567890abcdef"));
    }

    private static String apiKey;
    private static Long merchantId;
    private static Long subscriptionId;
    private static Long orderId;

    @Test
    @org.junit.jupiter.api.Order(1)
    @DisplayName("Setup merchant for subscription tests")
    void setupMerchant() throws Exception {
        MvcResult reg = mockMvc.perform(post("/api/v1/merchants/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"merchantName\":\"Sub Service Inc\",\"email\":\"sub@test.io\",\"settlementAddress\":\"1SubAddr00000000000000000000000000000\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        merchantId = Long.parseLong(reg.getResponse().getContentAsString().replaceAll(".*\"id\":(\\d+).*", "$1"));

        mockMvc.perform(post("/api/v1/merchants/" + merchantId + "/verify")
                .with(user("admin").roles("ADMIN", "OPERATOR"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"VERIFIED\"}"))
                .andExpect(status().isOk());

        MvcResult keyRes = mockMvc.perform(post("/api/v1/merchants/" + merchantId + "/api-keys")
                .with(user("admin").roles("ADMIN", "OPERATOR"))
                .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isCreated())
                .andReturn();
        apiKey = keyRes.getResponse().getContentAsString().replaceAll(".*\"apiKey\":\"([^\"]+)\".*", "$1");
    }

    @Test
    @org.junit.jupiter.api.Order(2)
    @DisplayName("Create subscription")
    void createSubscription() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/subscriptions")
                .header("X-NexusChain-ApiKey", apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"merchantId\":" + merchantId + ",\"payerAddress\":\"1PayerAddr000000000000000000000000000\",\"payeeAddress\":\"1PayeeAddr000000000000000000000000000\",\"amount\":99.00,\"cycleDays\":30}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andReturn();
        subscriptionId = Long.parseLong(res.getResponse().getContentAsString().replaceAll(".*\"id\":(\\d+).*", "$1"));

        // P0-4 审计修复后 charge() 使用 claimCharge 条件 UPDATE（nextChargeAt <= now），
        // 创建时 nextChargeAt = now + cycleDays（未来），手动 charge 会被拒（409）。
        // 测试需将 nextChargeAt 回拨到过去，使手动 charge 能通过认领检查。
        Subscription sub = subscriptionRepository.findById(subscriptionId).orElseThrow();
        sub.setNextChargeAt(LocalDateTime.now().minusDays(1));
        subscriptionRepository.save(sub);
    }

    @Test
    @org.junit.jupiter.api.Order(3)
    @DisplayName("Charge subscription")
    void chargeSubscription() throws Exception {
        mockMvc.perform(post("/api/v1/subscriptions/" + subscriptionId + "/charge")
                .header("X-NexusChain-ApiKey", apiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chainTxHash").exists());
    }

    @Test
    @org.junit.jupiter.api.Order(4)
    @DisplayName("Cancel subscription")
    void cancelSubscription() throws Exception {
        mockMvc.perform(post("/api/v1/subscriptions/" + subscriptionId + "/cancel")
                .header("X-NexusChain-ApiKey", apiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
    }

    @Test
    @org.junit.jupiter.api.Order(5)
    @DisplayName("Reject charge after cancellation")
    void rejectChargeAfterCancel() throws Exception {
        mockMvc.perform(post("/api/v1/subscriptions/" + subscriptionId + "/charge")
                .header("X-NexusChain-ApiKey", apiKey))
                .andExpect(status().isConflict());
    }

    @Test
    @org.junit.jupiter.api.Order(6)
    @DisplayName("Create order and refund it")
    void createOrderAndRefund() throws Exception {
        // Create order
        MvcResult orderRes = mockMvc.perform(post("/api/v1/orders")
                .header("X-NexusChain-ApiKey", apiKey)
                .with(SignedRequests.sandbox())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"merchantId\":\"" + merchantId + "\",\"amount\":50000,\"description\":\"Refund test order\",\"notifyUrl\":\"http://localhost:9999/cb\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        orderId = Long.parseLong(orderRes.getResponse().getContentAsString().replaceAll(".*\"id\":(\\d+).*", "$1"));

        // Pay the order
        mockMvc.perform(post("/api/v1/orders/" + orderId + "/pay")
                .header("X-NexusChain-ApiKey", apiKey)
                .with(SignedRequests.sandbox())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"payerAddress\":\"1PayerAddr000000000000000000000000000\"}"))
                .andExpect(status().isOk());

        // Confirm payment
        mockMvc.perform(post("/api/v1/orders/" + orderId + "/confirm")
                .header("X-NexusChain-ApiKey", apiKey)
                .with(SignedRequests.sandbox())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"chainTxHash\":\"abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"));

        // Refund
        mockMvc.perform(post("/api/v1/orders/" + orderId + "/refund")
                .header("X-NexusChain-ApiKey", apiKey)
                .with(SignedRequests.sandbox())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":50000,\"reason\":\"Customer request\"}"))
                .andExpect(status().isCreated());
    }

    /** 契约修正（2026-09-10）：signTransfer 真实响应形状 {statusCode, data, message} 的成功响应构造器。 */
    private static java.util.Map<String, Object> okResp(String txHash) {
        return java.util.Map.of("statusCode", 2000, "data", txHash);
    }
}