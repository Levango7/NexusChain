package org.nexus.gateway.apiversion;

import org.junit.jupiter.api.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.nexus.gateway.OrderService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import io.micrometer.tracing.Tracer;
import org.nexus.gateway.integration.SignedRequests;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * v2 API 集成测试（P4-T7）。
 *
 * <p>覆盖：</p>
 * <ul>
 *   <li>v1 端点响应包含 Deprecation/Sunset/Link 头</li>
 *   <li>v2 端点响应不包含弃用头</li>
 *   <li>v2 订单创建 + 游标分页列表 + 字段筛选</li>
 *   <li>v2 批量支付</li>
 *   <li>v2 统一错误响应格式</li>
 *   <li>版本协商头</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("sandbox")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@WithMockUser(username = "admin", roles = {"ADMIN", "OPERATOR"})
@Tag("integration")
@DisplayName("v2 API 集成测试")
class V2ApiIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OrderService orderService;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxRepository completionOutboxRepository;

    @Autowired
    private org.nexus.gateway.orchestration.idempotency.PaymentRequestClaimRepository paymentRequestClaimRepository;

    @Autowired
    private org.nexus.gateway.orchestration.refund.OrchestratedRefundRepository orchestratedRefundRepository;

    // Spring Boot 4.0.8 升级修复：测试上下文未启用 tracing autoconfigure，
    // PaymentServiceImpl 等构造函数需要 Tracer bean，用 @MockitoBean 提供 mock。
    @MockitoBean
    private Tracer tracer;

    private static String apiKey;
    private static String apiSecret;
    private static Long merchantId;
    private static Long order1Id;
    private static Long order2Id;

    @Test
    @Order(1)
    @DisplayName("v1 端点响应包含 Deprecation/Sunset/Link 头")
    void v1Endpoint_hasDeprecationHeaders() throws Exception {
        mockMvc.perform(post("/api/v1/merchants/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantName\":\"V2TestShop\",\"email\":\"v2@test.com\","
                                + "\"settlementAddress\":\"1V2Addr000000000000000000000000000000\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Deprecation"))
                .andExpect(header().string("Deprecation", "2026-08-09"))
                .andExpect(header().exists("Sunset"))
                .andExpect(header().string("Sunset", "2027-02-09"))
                .andExpect(header().exists("Link"))
                .andDo(result -> {
                    String link = result.getResponse().getHeader("Link");
                    assertNotNull(link);
                    assertTrue(link.contains("deprecation"));
                });
    }

    @Test
    @Order(2)
    @DisplayName("v1 端点响应包含 X-NexusChain-API-Version=1 头")
    void v1Endpoint_hasVersionHeader() throws Exception {
        mockMvc.perform(get("/api/v1/merchants/1"))
                .andExpect(header().string("X-NexusChain-API-Version", "1"));
    }

    @Test
    @Order(3)
    @DisplayName("v2 端点响应不包含 Deprecation 头")
    void v2Endpoint_noDeprecationHeaders() throws Exception {
        mockMvc.perform(post("/api/v2/merchants/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantName\":\"V2TestShop2\",\"email\":\"v2b@test.com\","
                                + "\"settlementAddress\":\"1V2BAddr00000000000000000000000000000\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Deprecation"))
                .andExpect(header().doesNotExist("Sunset"))
                .andExpect(header().string("X-NexusChain-API-Version", "2"));
    }

    @Test
    @Order(4)
    @DisplayName("v2 商户注册 + 验证 + 生成 API Key")
    void v2MerchantRegisterAndKey() throws Exception {
        // 注册
        MvcResult result = mockMvc.perform(post("/api/v2/merchants/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantName\":\"V2FlowShop\",\"email\":\"v2flow@test.com\","
                                + "\"settlementAddress\":\"1V2FlowAddr000000000000000000000000000\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String json = result.getResponse().getContentAsString();
        merchantId = Long.parseLong(json.replaceAll(".*\"id\":(\\d+).*", "$1"));

        // 验证（S1 修复后需 ADMIN：.with(user(...)) 显式注入——类级 @WithMockUser
        // 在此 MockMvc 自定义安全链下不桥接，与 v1 测试 GatewayCoreIntegrationTest 同款做法）
        mockMvc.perform(post("/api/v2/merchants/" + merchantId + "/verify")
                        .with(user("admin").roles("ADMIN", "OPERATOR"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"VERIFIED\"}"))
                .andExpect(status().isOk());

        // 生成 API Key（同上，ADMIN-only）
        MvcResult keyResult = mockMvc.perform(post("/api/v2/merchants/" + merchantId + "/api-keys")
                        .with(user("admin").roles("ADMIN", "OPERATOR")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.apiKey").exists())
                .andReturn();
        JsonNode keyJson = objectMapper.readTree(keyResult.getResponse().getContentAsString());
        apiKey = keyJson.get("apiKey").asText();
        apiSecret = keyJson.get("secret").asText();
        assertNotNull(apiKey);
        assertNotNull(apiSecret);
    }

    @Test
    @Order(5)
    @DisplayName("v2 创建订单（带 API Key）")
    void v2CreateOrder() throws Exception {
        String body = "{\"merchantId\":\"" + merchantId + "\",\"amount\":100000,"
                + "\"description\":\"v2 test order 1\",\"notifyUrl\":\"http://cb.test\"}";
        MvcResult result = mockMvc.perform(post("/api/v2/orders")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.orderNo").exists())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn();
        order1Id = Long.parseLong(result.getResponse().getContentAsString()
                .replaceAll(".*\"id\":(\\d+).*", "$1"));

        // 再创建一个订单用于分页测试
        String body2 = "{\"merchantId\":\"" + merchantId + "\",\"amount\":200000,"
                + "\"description\":\"v2 test order 2\",\"notifyUrl\":\"http://cb.test\"}";
        MvcResult r2 = mockMvc.perform(post("/api/v2/orders")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body2))
                .andExpect(status().isCreated())
                .andReturn();
        order2Id = Long.parseLong(r2.getResponse().getContentAsString()
                .replaceAll(".*\"id\":(\\d+).*", "$1"));
    }

    @Test
    @Order(6)
    @DisplayName("v2 查询订单详情（字段筛选 fields=id,amount,status）")
    void v2GetOrderWithFields() throws Exception {
        mockMvc.perform(get("/api/v2/orders/" + order1Id + "?fields=id,amount,status")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").exists())
                .andExpect(jsonPath("$.amount").exists())
                .andExpect(jsonPath("$.status").exists())
                .andExpect(jsonPath("$.description").doesNotExist())
                .andExpect(jsonPath("$.orderNo").doesNotExist());
    }

    @Test
    @Order(7)
    @DisplayName("v2 查询订单详情 - 未知字段 → 400 + INVALID_FIELDS")
    void v2GetOrderWithInvalidFields() throws Exception {
        mockMvc.perform(get("/api/v2/orders/" + order1Id + "?fields=id,nonexistent")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_FIELDS"))
                .andExpect(jsonPath("$.error.message").exists())
                .andExpect(jsonPath("$.error.traceId").exists());
    }

    @Test
    @Order(8)
    @DisplayName("v2 订单不存在 → 404 + ORDER_NOT_FOUND + 统一错误格式")
    void v2OrderNotFound() throws Exception {
        mockMvc.perform(get("/api/v2/orders/999999")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("ORDER_NOT_FOUND"))
                .andExpect(jsonPath("$.error.message").exists())
                .andExpect(jsonPath("$.error.details.orderId").value(999999))
                .andExpect(jsonPath("$.error.traceId").exists());
    }

    @Test
    @Order(9)
    @DisplayName("v2 订单列表（游标分页首页）")
    void v2ListOrdersFirstPage() throws Exception {
        mockMvc.perform(get("/api/v2/orders?pageSize=10")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.hasMore").exists())
                .andExpect(jsonPath("$.count").exists())
                .andExpect(jsonPath("$.pageSize").value(10));
    }

    @Test
    @Order(10)
    @DisplayName("v2 订单列表（字段筛选 + 商户过滤）")
    void v2ListOrdersWithFieldsAndMerchant() throws Exception {
        mockMvc.perform(get("/api/v2/orders?fields=id,status&merchantId=" + merchantId + "&pageSize=10")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data[0].id").exists())
                .andExpect(jsonPath("$.data[0].status").exists())
                .andExpect(jsonPath("$.data[0].amount").doesNotExist());
    }

    @Test
    @Order(11)
    @DisplayName("v2 订单列表 - 无效游标 → 400 + INVALID_CURSOR")
    void v2ListOrdersInvalidCursor() throws Exception {
        mockMvc.perform(get("/api/v2/orders?cursor=!!!invalid!!!")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_CURSOR"));
    }

    @Test
    @Order(12)
    @DisplayName("v2 批量创建支付（ALL_OR_NOTHING 全部成功）")
    void v2BatchCreatePaymentsAllSuccess() throws Exception {
        String body = "{\"payments\":["
                + "{\"merchantId\":" + merchantId + ",\"amount\":10000,\"notifyUrl\":\"http://cb.test\"},"
                + "{\"merchantId\":" + merchantId + ",\"amount\":20000,\"notifyUrl\":\"http://cb.test\"}"
                + "],\"onFailure\":\"ALL_OR_NOTHING\"}";
        mockMvc.perform(post("/api/v2/payments/batch")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.succeeded").isArray())
                .andExpect(jsonPath("$.succeeded.length()").value(2))
                .andExpect(jsonPath("$.failed.length()").value(0))
                .andExpect(jsonPath("$.totalCount").value(2))
                .andExpect(jsonPath("$.succeededCount").value(2));
    }

    @Test
    @Order(13)
    @DisplayName("v2 批量创建支付 - 空列表 → 400")
    void v2BatchCreatePaymentsEmptyList() throws Exception {
        mockMvc.perform(post("/api/v2/payments/batch")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payments\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").exists());
    }

    @Test
    @Order(14)
    @DisplayName("v2 Header 版本协商 - X-NexusChain-API-Version=2")
    void v2HeaderVersionNegotiation() throws Exception {
        // 即使路径是 /api/v2/*，显式发送 Header 也应一致
        mockMvc.perform(get("/api/v2/merchants/" + merchantId)
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey)
                        .header("X-NexusChain-API-Version", "2"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-NexusChain-API-Version", "2"));
    }

    @Test
    @Order(15)
    @DisplayName("v2 无 API Key → 401（除公开端点外）")
    void v2NoApiKey_unauthorized() throws Exception {
        mockMvc.perform(get("/api/v2/orders"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @Order(16)
    @DisplayName("v2 商户端点公开（无需 API Key）")
    void v2MerchantEndpointPublic() throws Exception {
        mockMvc.perform(post("/api/v2/merchants/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantName\":\"V2PublicShop\",\"email\":\"v2pub@test.com\","
                                + "\"settlementAddress\":\"1V2PubAddr000000000000000000000000000\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    @Order(17)
    @DisplayName("v2 批量创建支付 - merchantId 以认证上下文为准，忽略伪造值且允许省略")
    void v2BatchCreatePaymentsDerivesMerchantFromApiKey() throws Exception {
        long forgedMerchantId = merchantId + 900_000;
        String body = "{\"payments\":["
                + "{\"merchantId\":" + forgedMerchantId + ",\"amount\":10000,"
                + "\"notifyUrl\":\"http://cb.test\"},"
                + "{\"amount\":20000,\"notifyUrl\":\"http://cb.test\"}"
                + "],\"onFailure\":\"ALL_OR_NOTHING\"}";

        MvcResult result = mockMvc.perform(post("/api/v2/payments/batch")
                        .with(SignedRequests.sandbox())
                        .header("X-NexusChain-ApiKey", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.succeeded.length()").value(2))
                .andReturn();

        JsonNode json = objectMapper.readTree(result.getResponse().getContentAsString());
        for (JsonNode created : json.get("succeeded")) {
            long orderId = created.get("id").asLong();
            var order = orderService.findById(orderId).orElseThrow();
            assertEquals(merchantId, order.getMerchantId(),
                    "batch item must belong to the authenticated merchant, not the request body");
            assertNotEquals(forgedMerchantId, order.getMerchantId());
        }
    }

    @Test
    @Order(18)
    @DisplayName("v2 退款金额入参 - 缺失/0/负数 → 400，不进入退款服务")
    void v2RefundRejectsMissingOrNonPositiveAmount() throws Exception {
        for (String body : new String[]{
                "{\"reason\":\"missing amount\"}",
                "{\"amount\":0,\"reason\":\"zero\"}",
                "{\"amount\":-1,\"reason\":\"negative\"}"
        }) {
            mockMvc.perform(post("/api/v2/orders/" + order1Id + "/refund")
                            .with(SignedRequests.sandbox())
                            .header("X-NexusChain-ApiKey", apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("BAD_REQUEST"))
                    .andExpect(jsonPath("$.error.details.field").value("amount"));
        }
    }

    @Test
    @Order(19)
    @DisplayName("BFF 凭据校验端点 - 正确 API key/secret → 204，错误 secret/缺 key → 401")
    void merchantCredentialVerificationForBff() throws Exception {
        mockMvc.perform(post("/api/v1/auth/merchant/verify")
                        .header("X-NexusChain-ApiKey", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiSecret\":\"" + apiSecret + "\"}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/v1/auth/merchant/verify")
                        .header("X-NexusChain-ApiKey", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiSecret\":\"wrong-secret\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/auth/merchant/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiSecret\":\"" + apiSecret + "\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @Order(20)
    @DisplayName("支付完成 Outbox 表可持久化，重复入队被唯一键幂等忽略")
    @org.springframework.transaction.annotation.Transactional
    void paymentCompletionOutboxInsertIsIdempotent() {
        String paymentId = "it_outbox_" + System.nanoTime();
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        int first = completionOutboxRepository.insertIgnore(paymentId, "PAYMENT_COMPLETED",
                "{}", "SENT", now, now);
        int second = completionOutboxRepository.insertIgnore(paymentId, "PAYMENT_COMPLETED",
                "{}", "SENT", now, now);
        var row = completionOutboxRepository.findByPaymentIdAndEventType(paymentId, "PAYMENT_COMPLETED");
        assertTrue(row.isPresent());
        assertEquals(1, first);
        assertEquals(0, second);
        completionOutboxRepository.deleteById(row.get().getId());
    }

    @Test
    @Order(21)
    @DisplayName("持久幂等占位表按商户+requestId 唯一，重复并发占位只有一个成功")
    @org.springframework.transaction.annotation.Transactional
    void paymentRequestClaimIsUniquePerMerchantAndRequest() {
        String requestId = "it_claim_" + System.nanoTime();
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        int first = paymentRequestClaimRepository.insertIgnore(9001L, requestId,
                "pay_it_claim", now, now.plusMinutes(20));
        int second = paymentRequestClaimRepository.insertIgnore(9001L, requestId,
                "pay_it_claim_loser", now, now.plusMinutes(20));
        var row = paymentRequestClaimRepository.findByMerchantIdAndRequestId(9001L, requestId);
        assertTrue(row.isPresent());
        assertEquals("pay_it_claim", row.get().getPaymentId());
        assertEquals(1, first);
        assertEquals(0, second);
        paymentRequestClaimRepository.deleteById(row.get().getId());
    }

    @Test
    @Order(22)
    @DisplayName("编排支付退款表可持久化，request_id 按商户唯一")
    @org.springframework.transaction.annotation.Transactional
    void orchestratedRefundPersistsAndRejectsDuplicateMerchantRequest() {
        java.time.Instant now = java.time.Instant.now();
        org.nexus.gateway.orchestration.refund.OrchestratedRefund refund =
                new org.nexus.gateway.orchestration.refund.OrchestratedRefund();
        refund.setId("rf_it_1");
        refund.setMerchantId(9001L);
        refund.setPaymentId("pay_it_1");
        refund.setRequestId("it_refund_req");
        refund.setAmount(5000L);
        refund.setCurrency("USD");
        refund.setStatus("PROCESSING");
        refund.setConnectorId("wechat");
        refund.setCreatedAt(now);
        refund.setUpdatedAt(now);
        orchestratedRefundRepository.saveAndFlush(refund);
        assertTrue(orchestratedRefundRepository.findByMerchantIdAndRequestId(9001L, "it_refund_req").isPresent());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> {
            org.nexus.gateway.orchestration.refund.OrchestratedRefund duplicate =
                    new org.nexus.gateway.orchestration.refund.OrchestratedRefund();
            duplicate.setId("rf_it_2");
            duplicate.setMerchantId(9001L);
            duplicate.setPaymentId("pay_it_1");
            duplicate.setRequestId("it_refund_req");
            duplicate.setAmount(5000L);
            duplicate.setCurrency("USD");
            duplicate.setStatus("PROCESSING");
            duplicate.setCreatedAt(now);
            duplicate.setUpdatedAt(now);
            orchestratedRefundRepository.saveAndFlush(duplicate);
        });
    }
}
