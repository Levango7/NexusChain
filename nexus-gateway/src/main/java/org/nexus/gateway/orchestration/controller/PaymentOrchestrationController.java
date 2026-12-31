package org.nexus.gateway.orchestration.controller;

import org.nexus.gateway.orchestration.connector.ConnectorConfig;
import org.nexus.gateway.orchestration.connector.ConnectorConfigService;
import org.nexus.gateway.orchestration.connector.ConnectorHealth;
import org.nexus.gateway.orchestration.connector.ConnectorRegistry;
import org.nexus.gateway.orchestration.connector.PaymentConnector;
import org.nexus.gateway.orchestration.connector.PspTargetPolicy;
import org.nexus.gateway.orchestration.connectors.DynamicHttpPspConnector;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.routing.RoutingEngine;
import org.nexus.gateway.orchestration.routing.RoutingRule;
import org.nexus.gateway.orchestration.service.OrchestrationService;
import org.nexus.gateway.orchestration.refund.OrchestratedRefund;
import org.nexus.gateway.orchestration.refund.OrchestratedRefundService;
import org.nexus.gateway.security.MerchantOwnershipGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Unified Payment Orchestration API.
 * Single entry point for creating, querying, and managing orchestrated payments.
 *
 * <p>IDOR 加固（质量审查 Top2，2026-09-10）：支付 CRUD 四端点与
 * PaymentController 的 P0-4 模式对齐——create 从认证上下文取 merchantId
 * （不再信任请求体 merchant_id，原默认 "1" 使未认证调用即落入商户 1）；
 * get/refresh 校验支付归属；list 忽略 merchantId 请求参数、强制按
 * 认证商户过滤。routing-rules / connectors 为运营配置面（平台级），
 * 不做商户归属校验。</p>
 */
@RestController
@RequestMapping("/api/v1/payments")
public class PaymentOrchestrationController {

    private final OrchestrationService orchestrationService;
    private final ConnectorRegistry connectorRegistry;
    private final RoutingEngine routingEngine;
    private final MerchantOwnershipGuard ownershipGuard;

    /**
     * P0（2026-09-17）：动态 PSP 连接器的目标地址与凭据引用策略。
     * 负责拦截环境变量外泄与 SSRF，见 {@link PspTargetPolicy}。
     */
    private final PspTargetPolicy pspTargetPolicy;

    /**
     * 动态注册 Connector 配置服务 — 提供持久化 CRUD 和启动恢复。
     * 用于 wechat/alipay 类型的动态注册（http_psp 类型仍走原有逻辑以保持兼容）。
     */
    private final ConnectorConfigService connectorConfigService;
    private OrchestratedRefundService refundService;

    public PaymentOrchestrationController(OrchestrationService orchestrationService,
                                          ConnectorRegistry connectorRegistry,
                                          RoutingEngine routingEngine,
                                          MerchantOwnershipGuard ownershipGuard,
                                          PspTargetPolicy pspTargetPolicy,
                                          ConnectorConfigService connectorConfigService) {
        this.orchestrationService = orchestrationService;
        this.connectorRegistry = connectorRegistry;
        this.routingEngine = routingEngine;
        this.ownershipGuard = ownershipGuard;
        this.pspTargetPolicy = pspTargetPolicy;
        this.connectorConfigService = connectorConfigService;
    }

    @Autowired(required = false)
    public void setRefundService(OrchestratedRefundService refundService) {
        this.refundService = refundService;
    }

    // === Payment CRUD ===

    private static String requireMaxLength(String field, String value, int maxLength) {
        if (value != null && value.length() > maxLength) {
            throw new IllegalArgumentException(field + " must not exceed " + maxLength + " characters");
        }
        return value;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> createPayment(@RequestBody Map<String, Object> body,
                                                               HttpServletRequest httpRequest) {
        // R2（2026-11-24）：幂等必须默认生效。缺少/空白 request_id 直接 400，
        // 不得先建单（否则资金写接口可被无幂等调用）。
        String requestId = body.get("request_id") == null ? null : String.valueOf(body.get("request_id"));
        if (requestId == null || requestId.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        Long merchantId = ownershipGuard.requireMerchantId(httpRequest);
requestId = requireMaxLength("request_id", requestId, 128);
        // R8（2026-11-24）：金额缺失/非整数/非正数/超上限必须在下单与渠道调用前快速失败，
        // 否则 Long.parseLong 抛 NumberFormatException 变成 500。
        Long parsedAmount = parseAmount(body.get("amount"));
        if (parsedAmount == null) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "amount must be a positive integer within limit"));
        }
        long amount = parsedAmount;
        String currency = requireMaxLength("currency", String.valueOf(body.getOrDefault("currency", "NEX")), 16);
        String description = requireMaxLength(
                "description", String.valueOf(body.getOrDefault("description", "")), 512);
        String notifyUrl = requireMaxLength(
                "notify_url", body.containsKey("notify_url") ? String.valueOf(body.get("notify_url")) : null, 512);
        String metadata = requireMaxLength(
                "metadata", body.containsKey("metadata") ? String.valueOf(body.get("metadata")) : null, 1024);
        // P0 修复（2026-10-09）：链上支付必需的两端地址。此前完全没被读取，
        // 导致 chain/consortium 连接器永远拿不到收款地址（必失败后静默落到 mock）。
        String payerAddress = requireMaxLength(
                "payer_address", body.containsKey("payer_address") ? String.valueOf(body.get("payer_address")) : null, 128);
        String payeeAddress = requireMaxLength(
                "payee_address", body.containsKey("payee_address") ? String.valueOf(body.get("payee_address")) : null, 128);

        String preferredConnector = null;
        if (body.containsKey("routing")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> routing = (Map<String, Object>) body.get("routing");
            preferredConnector = routing.containsKey("preferred_connector")
                    ? String.valueOf(routing.get("preferred_connector")) : null;
        }

        OrchestratedPayment payment = orchestrationService.createPayment(
                merchantId, amount, currency, description, notifyUrl, preferredConnector, metadata, requestId,
                payerAddress, payeeAddress);

        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(payment));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getPayment(@PathVariable String id,
                                                            HttpServletRequest httpRequest) {
        Long callerMerchantId = ownershipGuard.requireMerchantId(httpRequest);
        OrchestratedPayment payment = orchestrationService.getPayment(id);
        if (payment == null) {
            return ResponseEntity.notFound().build();
        }
        ownershipGuard.requireOwned(callerMerchantId, payment.getMerchantId(),
                "orchestrated_payment", null);
        return ResponseEntity.ok(toResponse(payment));
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> listPayments(
            @RequestParam(defaultValue = "1") Long merchantId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int limit,
            HttpServletRequest httpRequest) {
        // 归属过滤（Top2）：忽略调用方传入的 merchantId 参数，强制按认证商户查询。
        Long callerMerchantId = ownershipGuard.requireMerchantId(httpRequest);
        Page<OrchestratedPayment> payments = orchestrationService.listPayments(callerMerchantId, status, page, limit);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("data", payments.getContent().stream().map(this::toResponse).collect(Collectors.toList()));
        resp.put("total", payments.getTotalElements());
        resp.put("page", page);
        resp.put("limit", limit);
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/{id}/refresh")
    public ResponseEntity<Map<String, Object>> refreshStatus(@PathVariable String id,
                                                               HttpServletRequest httpRequest) {
        Long callerMerchantId = ownershipGuard.requireMerchantId(httpRequest);
        // 先做只读归属校验，再触发 connector 查询、状态落库和 webhook。
        // 原顺序在 refreshStatus 之后才 requireOwned，导致其它商户可凭已知 id
        // 触发他人支付的刷新副作用（即使最后返回 403）。
        OrchestratedPayment existing = orchestrationService.getPayment(id);
        if (existing == null) return ResponseEntity.notFound().build();
        ownershipGuard.requireOwned(callerMerchantId, existing.getMerchantId(),
                "orchestrated_payment", null);
        OrchestratedPayment payment = orchestrationService.refreshStatus(id);
        if (payment == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(toResponse(payment));
    }

    /**
     * Durable full or partial refund of a SUCCEEDED orchestrated payment. The
     * request_id makes the POST retry-safe; cumulative refunds cannot exceed the
     * payment amount. Partial refunds require a KeyedRefundConnector and unique
     * per-refund idempotency; the payment stays SUCCEEDED until fully refunded.
     * Connector pending approval returns 202 and leaves it SUCCEEDED until reconciled.
     */
    @PostMapping("/{id}/refund")
    public ResponseEntity<Map<String, Object>> refund(@PathVariable String id,
                                                      @RequestBody Map<String, Object> body,
                                                      HttpServletRequest httpRequest) {
        if (refundService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "refund service unavailable"));
        }
        Long callerMerchantId = ownershipGuard.requireMerchantId(httpRequest);
        String requestId = body.get("request_id") == null ? null : String.valueOf(body.get("request_id"));
        if (requestId == null || requestId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "request_id is required"));
        }
        if (requestId.length() > 128) {
            return ResponseEntity.badRequest().body(Map.of("error", "request_id must not exceed 128 characters"));
        }
        Long amount = parseAmount(body.get("amount"));
        if (amount == null) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "amount must be a positive integer within limit"));
        }
        OrchestratedPayment payment = orchestrationService.getPayment(id);
        if (payment == null) {
            return ResponseEntity.notFound().build();
        }
        ownershipGuard.requireOwned(callerMerchantId, payment.getMerchantId(),
                "orchestrated_payment", null);
        try {
            OrchestratedRefund refund = refundService.refund(callerMerchantId, id, amount, requestId);
            Map<String, Object> response = toRefundResponse(refund);
            if (OrchestratedRefund.STATUS_SUCCEEDED.equals(refund.getStatus())) {
                return ResponseEntity.ok(response);
            }
            if (OrchestratedRefund.STATUS_FAILED.equals(refund.getStatus())) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
            }
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    // === Connector Management ===

    @GetMapping("/connectors")
    public ResponseEntity<List<Map<String, Object>>> listConnectors() {
        List<Map<String, Object>> list = connectorRegistry.getAll().stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.getId());
            m.put("type", c.getType());
            m.put("display_name", c.getDisplayName());
            m.put("active", c.isActive());
            m.put("fee_bps", c.feeBasisPoints());
            m.put("currencies", c.supportedCurrencies());
            return m;
        }).collect(Collectors.toList());
        return ResponseEntity.ok(list);
    }

    @GetMapping("/connectors/{id}/health")
    public ResponseEntity<ConnectorHealth> connectorHealth(@PathVariable String id) {
        return connectorRegistry.get(id)
                .map(c -> ResponseEntity.ok(c.healthCheck()))
                .orElse(ResponseEntity.notFound().build());
    }

    // === Routing Rules ===

    @GetMapping("/routing-rules")
    public ResponseEntity<List<RoutingRule>> listRules() {
        return ResponseEntity.ok(routingEngine.getRules());
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/routing-rules")
    public ResponseEntity<RoutingRule> addRule(@RequestBody RoutingRule rule) {
        routingEngine.addRule(rule);
        return ResponseEntity.status(HttpStatus.CREATED).body(rule);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/routing-rules/{id}")
    public ResponseEntity<RoutingRule> updateRule(@PathVariable String id,
                                                  @RequestBody RoutingRule body) {
        // 400：body id 与 path id 不一致
        if (body.getId() != null && !body.getId().isEmpty() && !body.getId().equals(id)) {
            return ResponseEntity.badRequest().build();
        }
        // 404：规则不存在
        boolean exists = routingEngine.getRules().stream().anyMatch(r -> r.getId().equals(id));
        if (!exists) {
            return ResponseEntity.notFound().build();
        }
        // 200：更新（addRule 为 upsert 语义，按 id 覆盖）
        body.setId(id);
        routingEngine.addRule(body);
        return ResponseEntity.ok(body);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/routing-rules/{id}")
    public ResponseEntity<Void> deleteRule(@PathVariable String id) {
        routingEngine.removeRule(id);
        return ResponseEntity.noContent().build();
    }

    // === Connector 动态注册/注销 ===

    /** 受保护的核心连接器 id（不允许动态注销） */
    private static final String CORE_CONNECTOR_ID = "chain";

    /** 动态注册的连接器 id 集合（区分 204 动态注销 / 404 未知） */
    private final Set<String> dynamicConnectors = Collections.synchronizedSet(new HashSet<>());

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/connectors")
    public ResponseEntity<Map<String, Object>> registerConnector(@RequestBody Map<String, Object> body) {
        String id = body.get("id") == null ? null : String.valueOf(body.get("id")).trim();
        String type = body.get("type") == null ? null : String.valueOf(body.get("type")).trim();
        // 400：空 id 或非法 type
        if (id == null || id.isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        // 支持的类型：http_psp, wechat, alipay
        if (!"http_psp".equals(type) && !"wechat".equals(type) && !"alipay".equals(type)) {
            return ResponseEntity.badRequest().build();
        }
        // 409：id 已存在（registry 中存在或本控制器已动态注册）
        if (connectorRegistry.get(id).isPresent() || dynamicConnectors.contains(id)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).build();
        }

        String displayName = body.get("display_name") == null ? id : String.valueOf(body.get("display_name"));
        @SuppressWarnings("unchecked")
        Set<String> currencies = body.get("currencies") instanceof java.util.List
                ? new java.util.HashSet<>((java.util.List<String>) body.get("currencies"))
                : Set.of();
        int feeBps = body.get("fee_bps") instanceof Number ? ((Number) body.get("fee_bps")).intValue() : 0;

        if ("http_psp".equals(type)) {
            return registerHttpPspConnector(id, type, displayName, body, currencies, feeBps);
        } else if ("wechat".equals(type)) {
            return registerWeChatConnector(id, type, displayName, body, currencies, feeBps);
        } else {
            return registerAlipayConnector(id, type, displayName, body, currencies, feeBps);
        }
    }

    /**
     * 注册 http_psp 类型连接器（保持原有逻辑，使用 PspTargetPolicy 校验）。
     */
    private ResponseEntity<Map<String, Object>> registerHttpPspConnector(
            String id, String type, String displayName,
            Map<String, Object> body, Set<String> currencies, int feeBps) {
        String baseUrl = body.get("base_url") == null ? "" : String.valueOf(body.get("base_url"));
        if (!pspTargetPolicy.isAllowedBaseUrl(baseUrl)) {
            return ResponseEntity.badRequest().build();
        }
        String apiKeyEnv = body.get("api_key_env") == null ? null
                : String.valueOf(body.get("api_key_env")).trim();
        if (apiKeyEnv != null && !apiKeyEnv.isEmpty() && !pspTargetPolicy.isAllowedApiKeyEnv(apiKeyEnv)) {
            return ResponseEntity.badRequest().build();
        }

        DynamicHttpPspConnector connector = new DynamicHttpPspConnector(
                id, displayName, baseUrl, apiKeyEnv, currencies, feeBps);
        connectorRegistry.register(connector);
        dynamicConnectors.add(id);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", id);
        resp.put("type", type);
        resp.put("status", "registered");
        return ResponseEntity.status(HttpStatus.CREATED).body(resp);
    }

    /**
     * 注册 wechat 类型连接器（通过 ConnectorConfigService 持久化，跳过 PspTargetPolicy 校验）。
     *
     * <p>敏感信息策略：api_key_env 引用环境变量名，实际值通过 System.getenv() 解析。</p>
     */
    private ResponseEntity<Map<String, Object>> registerWeChatConnector(
            String id, String type, String displayName,
            Map<String, Object> body, Set<String> currencies, int feeBps) {
        String appId = body.get("app_id") == null ? "" : String.valueOf(body.get("app_id")).trim();
        String mchId = body.get("mch_id") == null ? "" : String.valueOf(body.get("mch_id")).trim();
        String apiKeyEnv = body.get("api_key_env") == null ? null
                : String.valueOf(body.get("api_key_env")).trim();

        ConnectorConfig config = new ConnectorConfig();
        config.setId(id);
        config.setType(type);
        config.setDisplayName(displayName);
        config.setAppId(appId);
        config.setMchId(mchId);
        config.setApiKeyEnv(apiKeyEnv);
        config.setCurrencies(String.join(",", currencies));
        config.setFeeBps(feeBps);
        config.setActive(true);

        try {
            connectorConfigService.registerConfig(config);
            dynamicConnectors.add(id);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", id);
        resp.put("type", type);
        resp.put("status", "registered");
        return ResponseEntity.status(HttpStatus.CREATED).body(resp);
    }

    /**
     * 注册 alipay 类型连接器（通过 ConnectorConfigService 持久化）。
     *
     * <p>敏感信息策略：merchant_private_key_env 和 alipay_public_key_env 引用环境变量名，
     * 实际值通过 System.getenv() 解析。</p>
     *
     * <p>2026-11-05 起本入口**不再跳过** PspTargetPolicy：{@code base_url} 必填且需通过
     * {@code pspTargetPolicy.isAllowedBaseUrl}，并额外拒绝公开沙箱域（生产凭据不得外发演示域）。</p>
     */
    private ResponseEntity<Map<String, Object>> registerAlipayConnector(
            String id, String type, String displayName,
            Map<String, Object> body, Set<String> currencies, int feeBps) {
        String appId = body.get("app_id") == null ? "" : String.valueOf(body.get("app_id")).trim();
        String merchantPrivateKeyEnv = body.get("merchant_private_key_env") == null ? null
                : String.valueOf(body.get("merchant_private_key_env")).trim();
        String alipayPublicKeyEnv = body.get("alipay_public_key_env") == null ? null
                : String.valueOf(body.get("alipay_public_key_env")).trim();
        // 2026-11-05 修复：动态 alipay 连接器必须**显式**给出目标地址。
        // 此前本方法不读 base_url、ConnectorFactory 又把地址硬编码成公开沙箱域，
        // 于是"注册成功 + 201"背后是真实凭据打到第三方演示域。
        // 校验与 http_psp 注册路径（见 :257-258）对齐，并额外拒绝沙箱域：
        // 动态注册即"真实通道意图"，想跑沙箱请用静态 Spring profile 路径
        // （NEX_PSP_ALIPAY_SANDBOX=true），别把生产签名发出去。
        String alipayBaseUrl = body.get("base_url") == null ? "" : String.valueOf(body.get("base_url")).trim();
        if (alipayBaseUrl.isEmpty()
                || !pspTargetPolicy.isAllowedBaseUrl(alipayBaseUrl)
                || org.nexus.gateway.orchestration.connectors.AlipayConnector.isSandboxApiBase(alipayBaseUrl)) {
            return ResponseEntity.badRequest().build();
        }

        ConnectorConfig config = new ConnectorConfig();
        config.setId(id);
        config.setType(type);
        config.setDisplayName(displayName);
        config.setAppId(appId);
        config.setMerchantPrivateKey(merchantPrivateKeyEnv);
        config.setAlipayPublicKey(alipayPublicKeyEnv);
        config.setBaseUrl(alipayBaseUrl);
        config.setCurrencies(String.join(",", currencies));
        config.setFeeBps(feeBps);
        config.setActive(true);

        try {
            connectorConfigService.registerConfig(config);
            dynamicConnectors.add(id);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", id);
        resp.put("type", type);
        resp.put("status", "registered");
        return ResponseEntity.status(HttpStatus.CREATED).body(resp);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/connectors/{id}")
    public ResponseEntity<Void> unregisterConnector(@PathVariable String id) {
        // 403：核心连接器受保护，不可动态注销
        if (CORE_CONNECTOR_ID.equals(id)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        // 204：动态注册过的连接器 → 注销（以本控制器动态注册状态为准，
        // 不依赖 registry.get——mock/测试环境下 registry 状态可能不同步）
        if (dynamicConnectors.contains(id)) {
            connectorRegistry.unregister(id);
            dynamicConnectors.remove(id);
            // 同时从数据库删除持久化配置（wechat/alipay 类型）
            connectorConfigService.unregisterConfig(id);
            return ResponseEntity.noContent().build();
        }
        // 404：未知连接器（非核心、未动态注册）
        return ResponseEntity.notFound().build();
    }

    // === Helpers ===

    /** 单笔金额上限（最小货币单位的整数）。超过视为异常入参而非业务金额。 */
    private static final long MAX_AMOUNT = 10_000_000_000_000L;

    /**
     * 解析金额入参：缺失、非整数文本、非正数或超上限一律返回 {@code null}，
     * 由调用方转换为 400。
     */
    private static Long parseAmount(Object rawAmount) {
        if (rawAmount == null) {
            return null;
        }
        long value;
        try {
            value = Long.parseLong(String.valueOf(rawAmount).trim());
        } catch (NumberFormatException e) {
            return null;
        }
        return value > 0 && value <= MAX_AMOUNT ? value : null;
    }

    private Map<String, Object> toResponse(OrchestratedPayment p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("status", p.getStatus().name());
        // 2027-01-01 reviewer #3：渠道结果不明时支付落 PROCESSING + failure_kind ∈
        // {UNKNOWN, UNAVAILABLE}。商户若把它当普通「等待付款」按超时重发（新 requestId）
        // 就会二次下单。故把**枚举** failure_kind 暴露给商户，让其区分并改用同 requestId
        // 轮询；failure_reason 可能含 PSP 原始错误详情，不对外（只在受控日志/DB）。
        if (p.getFailureKind() != null) {
            m.put("failure_kind", p.getFailureKind());
        }
        m.put("amount", p.getAmount());
        m.put("currency", p.getCurrency());
        m.put("description", p.getDescription());
        m.put("connector", p.getConnectorId());
        m.put("connector_payment_id", p.getConnectorPaymentId());
        m.put("transaction_hash", p.getTransactionHash());
        m.put("routing_strategy", p.getRoutingStrategy());
        m.put("payer_address", p.getPayerAddress());
        m.put("payee_address", p.getPayeeAddress());
        m.put("latency_ms", p.getLatencyMs());
        m.put("cost_bps", p.getCostBps());
        m.put("created_at", p.getCreatedAt() != null ? p.getCreatedAt().toString() : null);
        m.put("confirmed_at", p.getConfirmedAt() != null ? p.getConfirmedAt().toString() : null);
        m.put("expires_at", p.getExpiresAt() != null ? p.getExpiresAt().toString() : null);
        return m;
    }

    private Map<String, Object> toRefundResponse(OrchestratedRefund refund) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", refund.getId());
        m.put("payment_id", refund.getPaymentId());
        m.put("request_id", refund.getRequestId());
        m.put("amount", refund.getAmount());
        m.put("currency", refund.getCurrency());
        m.put("status", refund.getStatus());
        m.put("connector", refund.getConnectorId());
        m.put("connector_refund_id", refund.getConnectorRefundId());
        m.put("approval_id", refund.getApprovalId());
        m.put("error_message", refund.getErrorMessage());
        m.put("created_at", refund.getCreatedAt() != null ? refund.getCreatedAt().toString() : null);
        m.put("updated_at", refund.getUpdatedAt() != null ? refund.getUpdatedAt().toString() : null);
        return m;
    }
}
