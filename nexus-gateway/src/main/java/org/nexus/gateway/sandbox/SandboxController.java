package org.nexus.gateway.sandbox;

import jakarta.servlet.http.HttpServletRequest;
import org.nexus.gateway.MerchantService;
import org.nexus.gateway.model.PaymentOrder;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * REST controller for sandbox simulation endpoints.
 *
 * <p>Provides API endpoints for simulating payments, creating test merchants,
 * generating test data, resetting sandbox state, checking sandbox status,
 * and simulating webhook deliveries.</p>
 *
 * <p>R5 数据归属隔离：凡是以目标 merchantId 为参数的端点（simulate-payment、
 * generate-test-data、reset/{merchantId}）以及按 orderNo 操作的
 * simulate-webhook，非管理员调用方只能作用于自己名下的数据；越权抛
 * {@link org.nexus.gateway.security.MerchantOwnershipException}，由
 * GlobalExceptionHandler 映射为 403，且不会产生任何变更。</p>
 *
 * <p>Activated by @Profile("sandbox") — only available when the sandbox
 * profile is active. NOT for production use.</p>
 */
@RestController
@RequestMapping("/api/v1/sandbox")
@Profile("sandbox")
public class SandboxController {

    /** 管理员角色名（JwtAuthenticationFilter 以 ROLE_ 前缀填入 authorities）。 */
    private static final String ROLE_ADMIN = "ROLE_ADMIN";

    private final SandboxSimulationService sandboxSimulationService;
    private final MerchantOwnershipGuard ownershipGuard;

    /**
     * Constructor-based injection of the sandbox simulation service.
     *
     * @param sandboxSimulationService the sandbox simulation service
     * @param ownershipGuard           merchant ownership guard used to isolate sandbox data
     */
    public SandboxController(SandboxSimulationService sandboxSimulationService,
                             MerchantOwnershipGuard ownershipGuard) {
        this.sandboxSimulationService = sandboxSimulationService;
        this.ownershipGuard = ownershipGuard;
    }

    /**
     * Simulate a payment with a controlled outcome.
     *
     * <p>Request body: {@code {"merchantId": 1, "amount": 1000, "outcome": "SUCCESS"}}</p>
     *
     * <p>非管理员调用方的 merchantId 必须与请求体中的 merchantId 一致，否则 403。</p>
     *
     * @param request     simulation request containing merchantId, amount, and outcome
     * @param httpRequest HTTP request carrying the authenticated merchant context
     * @return the simulated PaymentOrder
     */
    @PostMapping("/simulate-payment")
    public PaymentOrder simulatePayment(@RequestBody SimulatePaymentRequest request,
                                        HttpServletRequest httpRequest) {
        requireSelfOrAdmin(httpRequest, request.merchantId());
        return sandboxSimulationService.simulatePayment(
                request.merchantId(), request.amount(), request.outcome());
    }

    /**
     * Create a test merchant with auto-generated API key.
     *
     * <p>Request body: {@code {"merchantName": "MyTestShop"}}</p>
     *
     * <p>R5：本端点不触碰任何既有商户的数据（总是新建），因此对所有已认证调用方开放，
     * 不做 merchantId 归属校验；其滥用防护不在 R5 范围内。</p>
     *
     * @param request creation request containing merchantName
     * @return the generated API key pair
     */
    @PostMapping("/create-test-merchant")
    public MerchantService.ApiKeyPair createTestMerchant(@RequestBody CreateTestMerchantRequest request) {
        return sandboxSimulationService.createTestMerchant(request.merchantName());
    }

    /**
     * Generate test transaction data for a merchant.
     *
     * <p>Request body: {@code {"merchantId": 1, "count": 10}}</p>
     *
     * <p>非管理员调用方的 merchantId 必须与请求体中的 merchantId 一致，否则 403
     * 且不生成任何订单。</p>
     *
     * @param request     generation request containing merchantId and count
     * @param httpRequest HTTP request carrying the authenticated merchant context
     * @return list of generated PaymentOrders
     */
    @PostMapping("/generate-test-data")
    public List<PaymentOrder> generateTestData(@RequestBody GenerateTestDataRequest request,
                                               HttpServletRequest httpRequest) {
        requireSelfOrAdmin(httpRequest, request.merchantId());
        return sandboxSimulationService.generateTestData(request.merchantId(), request.count());
    }

    /**
     * Reset sandbox data for a specific merchant.
     *
     * <p>Deletes all simulated orders (orderNo starting with "SIM-") for the
     * specified merchant. 非管理员只能重置自己的数据，否则 403 且不删除任何记录。</p>
     *
     * @param merchantId  target merchant ID
     * @param httpRequest HTTP request carrying the authenticated merchant context
     * @return 204 No Content on success
     */
    @DeleteMapping("/reset/{merchantId}")
    public ResponseEntity<Void> resetSandboxData(@PathVariable Long merchantId,
                                                 HttpServletRequest httpRequest) {
        requireSelfOrAdmin(httpRequest, merchantId);
        sandboxSimulationService.resetSandboxData(merchantId);
        return ResponseEntity.noContent().build();
    }

    /**
     * Get sandbox status information.
     *
     * @return a map containing sandbox status details
     */
    @GetMapping("/status")
    public Map<String, Object> getSandboxStatus() {
        return sandboxSimulationService.getSandboxStatus();
    }

    /**
     * Simulate webhook delivery for an order.
     *
     * <p>Request body: {@code {"orderNo": "SIM-123-abc", "eventType": "PAYMENT_SUCCESS"}}</p>
     *
     * <p>非管理员调用方只能对属于自己的订单触发 webhook，否则 403 且订单不变更。</p>
     *
     * @param request     webhook simulation request containing orderNo and eventType
     * @param httpRequest HTTP request carrying the authenticated merchant context
     * @return the updated PaymentOrder
     */
    @PostMapping("/simulate-webhook")
    public PaymentOrder simulateWebhookDelivery(@RequestBody SimulateWebhookRequest request,
                                                HttpServletRequest httpRequest) {
        // 管理员传入 null 表示跳过归属校验；非管理员传入调用方 merchantId 由服务层比对订单归属。
        Long callerMerchantId = isAdminCaller() ? null : ownershipGuard.requireMerchantId(httpRequest);
        return sandboxSimulationService.simulateWebhookDelivery(
                request.orderNo(), request.eventType(), callerMerchantId);
    }

    // --- 内部工具方法 ---

    /**
     * R5：非管理员调用方必须与目标商户一致，否则抛 MerchantOwnershipException（403）。
     *
     * @param request          HTTP request carrying the authenticated merchant context
     * @param targetMerchantId merchant the operation would touch
     */
    private void requireSelfOrAdmin(HttpServletRequest request, Long targetMerchantId) {
        if (isAdminCaller()) {
            return;
        }
        Long callerMerchantId = ownershipGuard.requireMerchantId(request);
        ownershipGuard.requireOwned(callerMerchantId, targetMerchantId,
                "sandbox merchant", targetMerchantId);
    }

    /**
     * 当前调用方是否为携带 ROLE_ADMIN 的管理员（来自 JWT 认证上下文）。
     */
    private boolean isAdminCaller() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getAuthorities() == null) {
            return false;
        }
        return auth.getAuthorities().stream()
                .anyMatch(a -> ROLE_ADMIN.equals(a.getAuthority()));
    }

    // --- Request DTOs (Java records) ---

    /**
     * Request body for simulate-payment endpoint.
     *
     * @param merchantId target merchant ID
     * @param amount     payment amount in smallest token unit
     * @param outcome    desired result: "SUCCESS", "FAILURE", or "PENDING"
     */
    public record SimulatePaymentRequest(Long merchantId, long amount, String outcome) {}

    /**
     * Request body for create-test-merchant endpoint.
     *
     * @param merchantName display name for the test merchant
     */
    public record CreateTestMerchantRequest(String merchantName) {}

    /**
     * Request body for generate-test-data endpoint.
     *
     * @param merchantId target merchant ID
     * @param count      number of test orders to generate
     */
    public record GenerateTestDataRequest(Long merchantId, int count) {}

    /**
     * Request body for simulate-webhook endpoint.
     *
     * @param orderNo   target order number
     * @param eventType webhook event type: "PAYMENT_SUCCESS", "PAYMENT_FAILURE", or "REFUND_COMPLETED"
     */
    public record SimulateWebhookRequest(String orderNo, String eventType) {}
}