package org.nexus.walletsvc.integration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.client.feign.SigningServiceFeignClient;
import org.nexus.sdk.wallet.WalletUtils;
import org.nexus.walletsvc.entity.CustodyBalanceEntity;
import org.nexus.walletsvc.entity.WhitelistEntryEntity;
import org.nexus.walletsvc.repository.CustodyBalanceRepository;
import org.nexus.walletsvc.repository.WhitelistEntryRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link org.nexus.walletsvc.controller.WalletController} 集成测试
 * （Phase 4 任务 #74，设计文档 §4.6.2）。
 *
 * <p>使用 {@code @SpringBootTest} + {@code @AutoConfigureMockMvc} + H2 内存数据库，
 * 通过 MockMvc 调用 REST 端点验证控制器 → Service → Repository → 数据库的完整链路。</p>
 *
 * <p>验证的端点：
 * <ul>
 *   <li>{@code GET /api/v1/wallet/health}：健康检查</li>
 *   <li>{@code GET /api/v1/wallet/whitelist/check}：白名单查询</li>
 *   <li>{@code POST /api/v1/wallet/whitelist/add}：加入白名单</li>
 *   <li>{@code POST /api/v1/wallet/whitelist/remove}：移出白名单</li>
 *   <li>{@code POST /api/v1/wallet/withdrawal/request}：发起提现</li>
 *   <li>{@code POST /api/v1/wallet/withdrawal/approve}：审批提现</li>
 *   <li>{@code POST /api/v1/wallet/withdrawal/execute}：执行提现</li>
 *   <li>{@code GET /api/v1/wallet/custody/balance}：托管余额查询</li>
 * </ul>
 * </p>
 *
 * <p>{@link SigningServiceFeignClient} 通过 {@code @MockitoBean} 模拟。</p>
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
// 测试体系中期建设（2026-08-30）：解除历史排除后补认证。
// wallet-service 主 SecurityConfig 为 anyRequest().authenticated() + JWT
// 过滤器链（stateless）——spring-security-test 的 TestSecurityContextHolder
// 桥接（@WithMockUser 与 user() post-processor 均实测）在该自定义链下
// 不生效：诊断用例显示请求到达时 authInContext=null → AuthorizationFilter
// 403（Spring Security 已知组合行为）。
// 处置：addFilters=false 绕过 servlet filter chain（JWT 过滤器不再清空/拦截
// 上下文），@WithMockUser 提供方法安全（@PreAuthorize，由 AOP 承担不走
// filter）所需 Authentication。本测试聚焦 HTTP 契约（状态码/JSON 结构/仓储
// 副作用），鉴权链语义由 SecurityConfig/JwtAuthenticationFilter 单测覆盖。
@WithMockUser(username = "it-admin", roles = {"ADMIN", "OPERATOR", "APPROVER"})
class WalletControllerIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WhitelistEntryRepository whitelistEntryRepository;

    @Autowired
    private CustodyBalanceRepository custodyBalanceRepository;

    @MockitoBean
    private SigningServiceFeignClient signingServiceClient;

    private static final String WHITELISTED_ADDR =
            WalletUtils.pubkeyHashToAddress("bbbb3332deadbeefdeadbeefdeadbeefdeadbeef");

    @BeforeEach
    void setupWhitelist() {
        // 出款前置检查要求 HOT 账本余额充足（payout 腿扣账）。
        CustodyBalanceEntity hot = custodyBalanceRepository.findByTier("HOT")
                .orElseGet(() -> {
                    CustodyBalanceEntity created = new CustodyBalanceEntity();
                    created.setTier("HOT");
                    return created;
                });
        hot.setBalance(new BigDecimal("1000000"));
        custodyBalanceRepository.save(hot);

        if (!whitelistEntryRepository.existsByAddress(WHITELISTED_ADDR)) {
            WhitelistEntryEntity entry = new WhitelistEntryEntity();
            entry.setAddress(WHITELISTED_ADDR);
            entry.setMerchantId("merchant-controller-it");
            entry.setAddedAt(LocalDateTime.now());
            entry.setFirstWithdrawalAvailableAt(LocalDateTime.now().plusHours(24));
            entry.setActive(true);
            whitelistEntryRepository.save(entry);
        }
    }

    @Test
    @DisplayName("GET /health: 返回服务状态")
    void health_returnsServiceStatus() throws Exception {
        mockMvc.perform(get("/api/v1/wallet/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.service").value("nexus-wallet-service"))
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    @DisplayName("GET /whitelist/check: 已加白地址返回 whitelisted=true")
    void checkWhitelist_whitelistedAddressReturnsTrue() throws Exception {
        mockMvc.perform(get("/api/v1/wallet/whitelist/check").param("address", WHITELISTED_ADDR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.address").value(WHITELISTED_ADDR))
                .andExpect(jsonPath("$.whitelisted").value(true));
    }

    @Test
    @DisplayName("GET /whitelist/check: 未加白地址返回 whitelisted=false")
    void checkWhitelist_nonWhitelistedReturnsFalse() throws Exception {
        mockMvc.perform(get("/api/v1/wallet/whitelist/check").param("address", "0xnonWhitelistedController12345"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.whitelisted").value(false));
    }

    @Test
    @DisplayName("POST /whitelist/add: 加入白名单成功")
    void addWhitelist_success() throws Exception {
        mockMvc.perform(post("/api/v1/wallet/whitelist/add")
                        .param("address", "0xnewControllerWhitelist12345678901")
                        .param("label", "Controller IT")
                        .param("merchantId", "merchant-controller-add")
                        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.address").value("0xnewControllerWhitelist12345678901"))
                .andExpect(jsonPath("$.merchantId").value("merchant-controller-add"));
    }

    @Test
    @DisplayName("POST /whitelist/remove: 软删除白名单")
    void removeWhitelist_softDelete() throws Exception {
        // 先添加
        mockMvc.perform(post("/api/v1/wallet/whitelist/add")
                        .param("address", "0xremoveControllerTest12345678901234")
                        .param("merchantId", "merchant-controller-remove")
                        )
                .andExpect(status().isOk());

        // 再移除
        mockMvc.perform(post("/api/v1/wallet/whitelist/remove")
                        .param("address", "0xremoveControllerTest12345678901234")
                        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.removed").value(true));

        // 验证已移除
        mockMvc.perform(get("/api/v1/wallet/whitelist/check").param("address", "0xremoveControllerTest12345678901234"))
                .andExpect(jsonPath("$.whitelisted").value(false));
    }

    @Test
    @DisplayName("POST /withdrawal/request → /approve → /execute 完整流程")
    void withdrawalFullFlow_requestApproveExecute() throws Exception {
        when(signingServiceClient.signTransfer(anyString(), anyString(), any(BigDecimal.class))).thenReturn(okResp("0xcontrollerTxHash1234567890abcdef"));

        // 1. request
        String requestId = mockMvc.perform(post("/api/v1/wallet/withdrawal/request")
                        .param("to", WHITELISTED_ADDR)
                        .param("amount", "500")
                        .param("currency", "NEX")
                        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString()
                .replaceAll(".*\"requestId\":\"([^\"]+)\".*", "$1");

        // 2. approve
        mockMvc.perform(post("/api/v1/wallet/withdrawal/approve")
                        .param("approvalId", requestId)
                        .param("approverId", "approver-controller-1")
                        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        // 3. execute
        mockMvc.perform(post("/api/v1/wallet/withdrawal/execute")
                        .param("approvalId", requestId)
                        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXECUTED"))
                .andExpect(jsonPath("$.chainTxHash").value("0xcontrollerTxHash1234567890abcdef"));
    }

    @Test
    @DisplayName("GET /custody/balance: 返回 HOT/COLD 余额")
    void custodyBalance_returnsBalances() throws Exception {
        mockMvc.perform(get("/api/v1/wallet/custody/balance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hot").exists())
                .andExpect(jsonPath("$.cold").exists());
    }

    @Test
    @DisplayName("GET /withdrawal/pending: 返回待审批列表，含新建的 PENDING 提现")
    void listPendingWithdrawals_returnsPendingRequests() throws Exception {
        // 造一笔 PENDING 提现（到已加白地址，与完整流程用例同一前置）
        String requestId = mockMvc.perform(post("/api/v1/wallet/withdrawal/request")
                        .param("to", WHITELISTED_ADDR)
                        .param("amount", "500")
                        .param("currency", "NEX")
                        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn().getResponse().getContentAsString()
                .replaceAll(".*\"requestId\":\"([^\"]+)\".*", "$1");

        mockMvc.perform(get("/api/v1/wallet/withdrawal/pending"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$[0].requestId").value(requestId))
                .andExpect(jsonPath("$[0].status").value("PENDING"))
                .andExpect(jsonPath("$[0].toAddress").value(WHITELISTED_ADDR))
                .andExpect(jsonPath("$[0].currency").value("NEX"))
                .andExpect(jsonPath("$[0].amount").value(500))
                // createdAt 是 LocalDateTime：Jackson 3 (tools.jackson) 默认 ISO-8601 字符串。
                // 这条断言同时把该契约钉住——若哪天改成时间戳数组，前端立刻会红。
                .andExpect(jsonPath("$[0].createdAt").isString());
    }

    @Test
    @DisplayName("GET /withdrawal/anomalies: 只读报告结构（三类列表 + 参数回显）")
    void withdrawalAnomalies_returnsReadOnlyReportShape() throws Exception {
        mockMvc.perform(get("/api/v1/wallet/withdrawal/anomalies")
                        .param("staleMinutes", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.staleMinutes").value(10))
                .andExpect(jsonPath("$.limit").value(100))
                .andExpect(jsonPath("$.executedUnverifiedTruncated").isBoolean())
                .andExpect(jsonPath("$.staleExecutingTruncated").isBoolean())
                .andExpect(jsonPath("$.missingDebitTruncated").isBoolean())
                .andExpect(jsonPath("$.executedUnverified").isArray())
                .andExpect(jsonPath("$.staleExecuting").isArray())
                .andExpect(jsonPath("$.missingDebit").isArray());
    }

    @Test
    @WithMockUser(username = "it-approver", roles = {"APPROVER"})
    @DisplayName("GET /withdrawal/anomalies: APPROVER 无权限 → 403（不是 500）")
    void withdrawalAnomalies_forbiddenForApprover() throws Exception {
        mockMvc.perform(get("/api/v1/wallet/withdrawal/anomalies"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithAnonymousUser
    @DisplayName("GET /withdrawal/anomalies: 匿名 → 403")
    void withdrawalAnomalies_forbiddenForAnonymous() throws Exception {
        mockMvc.perform(get("/api/v1/wallet/withdrawal/anomalies"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("GET /whitelist: 按商户返回生效中的白名单条目")
    void listWhitelist_returnsActiveEntriesForMerchant() throws Exception {
        mockMvc.perform(get("/api/v1/wallet/whitelist")
                        .param("merchantId", "merchant-controller-it"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$[0].address").value(WHITELISTED_ADDR))
                .andExpect(jsonPath("$[0].merchantId").value("merchant-controller-it"))
                .andExpect(jsonPath("$[0].active").value(true));
    }

    @Test
    @DisplayName("GET /whitelist: merchantId 为空时返回空列表而非报错")
    void listWhitelist_blankMerchantIdReturnsEmptyList() throws Exception {
        mockMvc.perform(get("/api/v1/wallet/whitelist")
                        .param("merchantId", "   "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$[0]").doesNotExist());
    }

    /** 契约修正（2026-09-10）：signTransfer 真实响应形状 {statusCode, data, message} 的成功响应构造器。 */
    private static java.util.Map<String, Object> okResp(String txHash) {
        return java.util.Map.of("statusCode", 2000, "data", txHash);
    }
}
