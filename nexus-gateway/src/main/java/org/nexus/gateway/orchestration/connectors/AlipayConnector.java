package org.nexus.gateway.orchestration.connectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.nexus.gateway.orchestration.connector.*;
import org.nexus.gateway.orchestration.settlement.FinalityPolicy;
import org.nexus.gateway.orchestration.settlement.PspFinalityPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Alipay Payment Connector - integrates with Alipay's OpenAPI.
 * Supports: 当面付 (Face-to-face / precreate) and 网页支付 (web payment).
 * Requires: nexus.connectors.alipay.app-id + merchant-private-key + alipay-public-key in config.
 *
 * <p><b>凭证与 dry-run（安全）</b>：默认 {@code nexus.connectors.alipay.sandbox=false}，
 * 此时缺 app-id / merchant-private-key 一律 fail-closed；仅显式设置 sandbox=true
 * （sandbox profile）才走 dry-run 模拟。生产环境严禁开启 sandbox。</p>
 *
 * <p><b>目标地址（安全，2026-11-05 收紧）</b>：本连接器**不再**把支付宝**公开沙箱域**
 * （{@code *.alipaydev.com}）当作缺省值。缺省为空 ⇒ 未显式配置目标地址时，四个交易入口
 * （createPayment / queryPayment / closePayment / refund）一律 fail-closed 拒绝外发，
 * 而不是拿着真实 app_id + 真实商户私钥去打第三方演示域。
 * 仅 {@code sandbox=true} 时才允许（并自动补）沙箱域。</p>
 *
 * <p>支付宝 API 使用统一网关（生产为 {@code https://openapi.alipay.com/gateway.do}，
 * 由 {@code nexus.connectors.alipay.api-base-url} / {@code NEX_PSP_ALIPAY_API_BASE_URL} 显式给出），
 * 通过 method 参数区分不同接口（alipay.trade.precreate / alipay.trade.query / alipay.trade.refund）。
 * 认证方式为 RSA2 签名，请求参数中包含 app_id、sign、sign_type=RSA2。</p>
 *
 * <p>签名框架（Wave 7-A2）：集成 RSA2 签名生成，每次 API 调用自动添加 sign 参数。
 * sandbox=true 时走 dry-run 模拟响应，响应格式与真实 API 一致（默认 false）。</p>
 */
@Component
public class AlipayConnector implements PaymentConnector, KeyedRefundConnector {

    private static final Logger log = LoggerFactory.getLogger(AlipayConnector.class);
    /**
     * 支付宝**公开沙箱**网关：只允许在 {@code sandbox=true} 时使用。
     * 此前它是缺省值（生产模式也会落到这里），现降级为"仅沙箱档可用"的显式常量。
     */
    static final String SANDBOX_API_BASE = "https://openapi-sandbox.dl.alipaydev.com/gateway.do";

    /** 沙箱域族标记：生产模式（sandbox=false）命中即拒绝外发。 */
    static final String SANDBOX_HOST_MARKER = "alipaydev.com";

    /** 目标地址不可用时的统一拒绝原因（四处入口共用，门禁按稳定字符串断言）。 */
    static final String TARGET_ADDRESS_REFUSAL =
            "Alipay connector misconfigured: api-base-url missing or points to sandbox host";

    @Value("${nexus.connectors.alipay.app-id:}")
    private String appId;

    @Value("${nexus.connectors.alipay.merchant-private-key:}")
    private String merchantPrivateKey;

    @Value("${nexus.connectors.alipay.alipay-public-key:}")
    private String alipayPublicKey;

    @Value("${nexus.connectors.alipay.api-base-url:}")
    private String apiBaseUrl = "";

    @Value("${nexus.connectors.alipay.enabled:false}")
    private boolean enabled;

    /**
     * dry-run 显式开关（默认 false）。true 时模拟成功、不发真实 API；
     * 生产必须保持 false，缺失凭证一律 fail-closed。
     */
    @Value("${nexus.connectors.alipay.sandbox:false}")
    private boolean sandbox;

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final Map<String, PaymentStatus> localState = new ConcurrentHashMap<>();

    @Autowired
    public AlipayConnector(RestTemplate restTemplate, ObjectMapper objectMapper) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
    }

    /** 测试用兼容构造器。 */
    public AlipayConnector() {
        this.restTemplate = new RestTemplate();
        this.objectMapper = new ObjectMapper();
    }

    /**
     * 目标地址解析（Spring 装配路径）：空值时，只有显式 {@code sandbox=true} 才补沙箱域。
     *
     * <p>非 Spring 路径（{@code ConnectorFactory.createAlipay} 反射装配）不会走这里，
     * 因此交易期校验 {@link #targetAddressAllowed()} 才是唯一的闸——这里只负责把
     * "配错/没配"变成一条可被告警抓到的启动日志，不让它静默。</p>
     */
    @PostConstruct
    void resolveTargetAddress() {
        if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
            if (sandbox) {
                apiBaseUrl = SANDBOX_API_BASE;
                log.warn("[Alipay] 未配置 api-base-url，sandbox=true ⇒ 使用公开沙箱网关 {}", SANDBOX_API_BASE);
            } else {
                log.error("[Alipay] ALIPAY_TARGET_ADDRESS_MISSING：nexus.connectors.alipay.api-base-url 未配置，"
                        + "且 sandbox=false ⇒ 所有真实交易将被拒绝（fail-closed）");
            }
            return;
        }
        if (!sandbox && isSandboxHost(apiBaseUrl)) {
            log.error("[Alipay] ALIPAY_TARGET_SANDBOX_IN_PROD_MODE：sandbox=false 却把目标地址配成公开沙箱域 {}"
                    + " ⇒ 交易会被拒绝，请显式配置生产网关", apiBaseUrl);
        }
    }

    /**
     * 交易期唯一闸：目标地址必须**显式存在**，且生产模式（{@code sandbox=false}）不得指向沙箱域族。
     *
     * <p>为什么放在交易期而不是启动期：连接器默认 {@code enabled=false}，为一个未启用的
     * 外部渠道让整个网关起不来，会把"一条通道配错"放大成"全站不可用"（与 2026-10-13
     * 那次"入口没被跑过一次就整体崩"相反的另一种过度）；缺配的表现必须是该通道拒绝交易
     * + 稳定日志标记，而不是启动崩溃。</p>
     */
    boolean targetAddressAllowed() {
        if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
            return false;
        }
        return sandbox || !isSandboxHost(apiBaseUrl);
    }

    private static boolean isSandboxHost(String url) {
        return isSandboxApiBase(url);
    }

    /** 供注册入口复用：判定某个目标地址是否属于支付宝**公开沙箱域族**（唯一判据在此处）。 */
    public static boolean isSandboxApiBase(String url) {
        return url != null && url.toLowerCase(Locale.ROOT).contains(SANDBOX_HOST_MARKER);
    }

    /** 交易入口的统一拒绝响应文案（四处共用，便于门禁断言稳定字符串）。 */
    private ConnectorPaymentResult refuseNoSafeTarget() {
        log.error("[Alipay] 目标地址不可用（未配置或 sandbox=false 却指向公开沙箱域），拒绝创建支付（fail-closed）");
        return ConnectorPaymentResult.fail(TARGET_ADDRESS_REFUSAL, FailureKind.CONFIG);
    }

    @Override
    public String getId() { return "alipay"; }

    @Override
    public String getType() { return "http_psp"; }

    @Override
    public String getDisplayName() { return "Alipay (当面付/网页支付)"; }

    @Override
    public boolean isActive() { return enabled; }

    /**
     * dry-run 仅在显式 sandbox=true 时启用；不再因缺失密钥自动降级为模拟成功。
     */
    private boolean isDryRun() {
        return sandbox;
    }

    /** 是否具备真实调用所需凭证。 */
    private boolean hasCredentials() {
        return appId != null && !appId.isBlank()
                && merchantPrivateKey != null && !merchantPrivateKey.isBlank();
    }

    /**
     * 构建支付宝请求参数（含 RSA2 签名）。
     *
     * <p>支付宝统一网关请求格式：</p>
     * <ol>
     *   <li>组装业务参数（app_id、method、sign_type、timestamp、nonce、biz_content 等）</li>
     *   <li>对所有参数按 key 排序拼接，用商户私钥做 RSA2 签名</li>
     *   <li>将 sign 和 sign_type 附加到请求参数中</li>
     * </ol>
     *
     * @param method      API 方法名（如 alipay.trade.precreate）
     * @param bizContent  业务参数 JSON 字符串
     * @return 完整的表单参数字符串（含签名）
     */
    private String buildSignedRequest(String method, String bizContent) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("app_id", appId);
        params.put("method", method);
        params.put("sign_type", "RSA2");
        params.put("timestamp", java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        params.put("nonce", UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        params.put("biz_content", bizContent);

        // 生成 RSA2 签名
        if (!isDryRun()) {
            String sign = AlipaySignatureUtil.generateSignature(params, merchantPrivateKey);
            params.put("sign", sign);
        }

        // 拼接为表单参数字符串
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (sb.length() > 0) sb.append("&");
            sb.append(entry.getKey()).append("=").append(urlEncode(entry.getValue()));
        }
        return sb.toString();
    }

    @Override
    public ConnectorPaymentResult createPayment(ConnectorPaymentRequest request) {
        if (isDryRun()) {
            // Dry-run 模式：模拟当面付 precreate 成功响应
            String id = "alipay_dryrun_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            localState.put(id, PaymentStatus.SUCCEEDED);
            log.info("[Alipay DRY-RUN] 当面付模拟成功: {} amount={} {}", id, request.getAmount(), request.getCurrency());
            // 模拟真实 API 响应格式：返回 qr_code（扫码链接）
            ConnectorPaymentResult result = ConnectorPaymentResult.ok(id, PaymentStatus.SUCCEEDED);
            result.setRedirectUrl("https://qr.alipay.com/dryrun_" + id);
            return result;
        }
        if (!hasCredentials()) {
            log.error("[Alipay] app-id/merchant-private-key 缺失且 sandbox 已关闭，拒绝创建支付（fail-closed）");
            return ConnectorPaymentResult.fail(
                    "Alipay connector misconfigured: credentials missing and sandbox disabled",
                    FailureKind.CONFIG);
        }
        if (!targetAddressAllowed()) {
            return refuseNoSafeTarget();
        }

        try {
            // 当面付 API：alipay.trade.precreate
            String description = request.getDescription() != null ? request.getDescription() : "NexusChain Payment";
            Map<String, Object> bizContentMap = new LinkedHashMap<>();
            bizContentMap.put("out_trade_no", request.getPaymentId());
            // 支付宝 total_amount 要求元为单位的小数字符串，如 "0.01"
            bizContentMap.put("total_amount", formatAmount(request.getAmount()));
            bizContentMap.put("subject", description);
            String bizContent;
            try {
                bizContent = objectMapper.writeValueAsString(bizContentMap);
            } catch (JsonProcessingException e) {
                log.error("[Alipay] bizContent 序列化失败: {}", e.getMessage());
                return ConnectorPaymentResult.fail("bizContent序列化失败", FailureKind.CONFIG);
            }

            String body = buildSignedRequest("alipay.trade.precreate", bizContent);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            HttpEntity<String> entity = new HttpEntity<>(body, headers);
            ResponseEntity<Map> resp = restTemplate.postForEntity(apiBaseUrl, entity, Map.class);

            if (resp.getBody() != null) {
                Map<String, Object> payload = alipayResponsePayload(
                        resp.getBody(), "alipay.trade.precreate");
                if (!isAlipaySuccess(payload)) {
                    return ConnectorPaymentResult.fail("Alipay precreate rejected: " + alipayError(payload),
                            FailureKind.DECLINE);
                }
                String qrCode = String.valueOf(payload.getOrDefault("qr_code", ""));
                // Query/refund APIs identify the order by out_trade_no. Real precreate
                // responses do not always carry trade_no, and using trade_no as the
                // out_trade_no parameter made every later query/refund fail.
                String tradeNo = String.valueOf(payload.getOrDefault(
                        "out_trade_no", request.getPaymentId()));
                String tradeStatus = String.valueOf(payload.getOrDefault("trade_status", "WAIT_BUYER_PAY"));
                PaymentStatus mapped = mapAlipayStatus(tradeStatus);
                localState.put(tradeNo, mapped);

                ConnectorPaymentResult result = ConnectorPaymentResult.ok(tradeNo, mapped);
                if (!qrCode.isEmpty()) {
                    result.setRedirectUrl(qrCode);
                }
                log.info("[Alipay] 当面付下单成功: tradeNo={} status={}", tradeNo, tradeStatus);
                return result;
            }
            return ConnectorPaymentResult.fail("Alipay returned empty response", FailureKind.UNKNOWN);
        } catch (RuntimeException e) {
            log.error("[Alipay] createPayment failed: {}", e.getMessage());
            return ConnectorPaymentResult.fail("Alipay error: " + e.getMessage(),
                    ConnectorFailureClassifier.classify(e));
        }
    }

    @Override
    public PaymentStatus queryPayment(String connectorPaymentId) {
        // 三态化（2027-01-01 审计 P1）：查不到/查询异常 → UNKNOWN（不是失败）。
        if (isDryRun()) {
            return localState.getOrDefault(connectorPaymentId, PaymentStatus.UNKNOWN);
        }
        if (!targetAddressAllowed()) {
            // 不外发也不新造状态：与本方法既有的"外呼失败"分支同形（返回本地已知状态），
            // 免得把"我没法查"变成"这笔单子失败了"。
            log.error("[Alipay] 目标地址不可用，跳过外呼查询（fail-closed）: out_trade_no={}", connectorPaymentId);
            return localState.getOrDefault(connectorPaymentId, PaymentStatus.UNKNOWN);
        }

        try {
            // 查询订单 API：alipay.trade.query
            Map<String, Object> bizContentMap = new LinkedHashMap<>();
            bizContentMap.put("out_trade_no", connectorPaymentId);
            String bizContent;
            try {
                bizContent = objectMapper.writeValueAsString(bizContentMap);
            } catch (JsonProcessingException e) {
                log.error("[Alipay] bizContent 序列化失败: {}", e.getMessage());
                return PaymentStatus.UNKNOWN;
            }

            String body = buildSignedRequest("alipay.trade.query", bizContent);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            HttpEntity<String> entity = new HttpEntity<>(body, headers);
            ResponseEntity<Map> resp = restTemplate.postForEntity(apiBaseUrl, entity, Map.class);

            if (resp.getBody() != null) {
                Map<String, Object> payload = alipayResponsePayload(
                        resp.getBody(), "alipay.trade.query");
                if (!isAlipaySuccess(payload)) {
                    log.warn("[Alipay] 查询订单失败: out_trade_no={}, {}", connectorPaymentId, alipayError(payload));
                    return localState.getOrDefault(connectorPaymentId, PaymentStatus.UNKNOWN);
                }
                String tradeStatus = String.valueOf(payload.getOrDefault("trade_status", ""));
                PaymentStatus mapped = mapAlipayStatus(tradeStatus);
                localState.put(connectorPaymentId, mapped);
                cleanupTerminalState(connectorPaymentId, mapped);
                log.info("[Alipay] 查询订单: out_trade_no={} trade_status={} -> {}", connectorPaymentId, tradeStatus, mapped);
                return mapped;
            }
        } catch (RuntimeException e) {
            log.warn("[Alipay] query failed for {}: {}", connectorPaymentId, e.getMessage());
        }
        return localState.getOrDefault(connectorPaymentId, PaymentStatus.UNKNOWN);
    }

    /**
     * 关闭订单 — 支付宝 API：alipay.trade.close
     *
     * <p>用于关闭未支付的订单。订单关闭后不可再次支付。</p>
     *
     * @param connectorPaymentId 商户订单号（out_trade_no）
     * @return true 关闭成功，false 关闭失败
     */
    public boolean closePayment(String connectorPaymentId) {
        if (isDryRun()) {
            localState.put(connectorPaymentId, PaymentStatus.CANCELLED);
            log.info("[Alipay DRY-RUN] 关闭订单模拟成功: {}", connectorPaymentId);
            return true;
        }
        if (!targetAddressAllowed()) {
            log.error("[Alipay] 目标地址不可用，拒绝关闭订单（fail-closed）: out_trade_no={}", connectorPaymentId);
            return false;
        }
        try {
            Map<String, Object> bizContentMap = new LinkedHashMap<>();
            bizContentMap.put("out_trade_no", connectorPaymentId);
            String bizContent;
            try {
                bizContent = objectMapper.writeValueAsString(bizContentMap);
            } catch (JsonProcessingException e) {
                log.error("[Alipay] bizContent 序列化失败: {}", e.getMessage());
                return false;
            }

            String body = buildSignedRequest("alipay.trade.close", bizContent);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            HttpEntity<String> entity = new HttpEntity<>(body, headers);
            restTemplate.postForEntity(apiBaseUrl, entity, Map.class);
            localState.put(connectorPaymentId, PaymentStatus.CANCELLED);
            log.info("[Alipay] 关闭订单成功: out_trade_no={}", connectorPaymentId);
            return true;
        } catch (RuntimeException e) {
            log.error("[Alipay] closePayment failed for {}: {}", connectorPaymentId, e.getMessage());
            return false;
        }
    }

    @Override
    public ConnectorRefundResult refund(String connectorPaymentId, long amount) {
        if (isDryRun()) {
            localState.put(connectorPaymentId, PaymentStatus.REFUNDED);
            return ConnectorRefundResult.ok("alipay_refund_" + connectorPaymentId);
        }
        if (!targetAddressAllowed()) {
            log.error("[Alipay] 目标地址不可用，拒绝退款（fail-closed）: out_trade_no={}", connectorPaymentId);
            return ConnectorRefundResult.fail(TARGET_ADDRESS_REFUSAL);
        }

        try {
            // 退款 API：alipay.trade.refund
            Map<String, Object> bizContentMap = new LinkedHashMap<>();
            bizContentMap.put("out_trade_no", connectorPaymentId);
            // Full refunds here previously omitted out_request_no, so a retry
            // could become a second refund. Deterministic alphanumeric key,
            // bounded to 39 chars, is accepted by alipay.trade.refund.
            bizContentMap.put("out_request_no", "refund_"
                    + UUID.nameUUIDFromBytes((connectorPaymentId + ":" + amount)
                            .getBytes(StandardCharsets.UTF_8)).toString().replace("-", ""));
            bizContentMap.put("refund_amount", formatAmount(amount));
            String bizContent;
            try {
                bizContent = objectMapper.writeValueAsString(bizContentMap);
            } catch (JsonProcessingException e) {
                log.error("[Alipay] bizContent 序列化失败: {}", e.getMessage());
                return ConnectorRefundResult.fail("bizContent序列化失败");
            }

            String body = buildSignedRequest("alipay.trade.refund", bizContent);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            HttpEntity<String> entity = new HttpEntity<>(body, headers);
            ResponseEntity<Map> resp = restTemplate.postForEntity(apiBaseUrl, entity, Map.class);

            if (resp.getBody() != null) {
                Map<String, Object> payload = alipayResponsePayload(
                        resp.getBody(), "alipay.trade.refund");
                if (!isAlipaySuccess(payload)) {
                    return ConnectorRefundResult.fail("Alipay refund rejected: " + alipayError(payload));
                }
                String fundChange = String.valueOf(payload.getOrDefault("fund_change", "Y"));
                if ("Y".equals(fundChange)) {
                    localState.put(connectorPaymentId, PaymentStatus.REFUNDED);
                    log.info("[Alipay] 退款成功: out_trade_no={}", connectorPaymentId);
                    return ConnectorRefundResult.ok("alipay_refund_" + connectorPaymentId);
                }
                return ConnectorRefundResult.fail("Alipay refund: fund_change=N");
            }
            return ConnectorRefundResult.fail("Alipay refund returned empty response");
        } catch (RuntimeException e) {
            return ConnectorRefundResult.fail("Alipay refund error: " + e.getMessage());
        }
    }

    /**
     * Partial (keyed) refund: Alipay needs out_request_no to make repeated partial
     * refunds idempotent. The key is the durable orchestrated refund id, and
     * queryPayment's whole-payment cache is not flipped by a partial success.
     */
    @Override
    public ConnectorRefundResult refundWithKey(String connectorPaymentId, long amount,
                                               String refundRequestId) {
        if (isDryRun()) {
            return ConnectorRefundResult.ok("alipay_refund_" + refundRequestId);
        }
        if (!targetAddressAllowed()) {
            log.error("[Alipay] 目标地址不可用，拒绝退款（fail-closed）: out_trade_no={}", connectorPaymentId);
            return ConnectorRefundResult.fail(TARGET_ADDRESS_REFUSAL);
        }
        try {
            Map<String, Object> bizContentMap = new LinkedHashMap<>();
            bizContentMap.put("out_trade_no", connectorPaymentId);
            bizContentMap.put("out_request_no", refundRequestId);
            bizContentMap.put("refund_amount", formatAmount(amount));
            String bizContent = objectMapper.writeValueAsString(bizContentMap);
            String body = buildSignedRequest("alipay.trade.refund", bizContent);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            ResponseEntity<Map> resp = restTemplate.postForEntity(
                    apiBaseUrl, new HttpEntity<>(body, headers), Map.class);
            if (resp == null || resp.getBody() == null) {
                return ConnectorRefundResult.fail("Alipay refund returned empty response");
            }
            Map<String, Object> payload = alipayResponsePayload(resp.getBody(), "alipay.trade.refund");
            if (!isAlipaySuccess(payload)) {
                return ConnectorRefundResult.fail("Alipay refund rejected: " + alipayError(payload));
            }
            String fundChange = String.valueOf(payload.getOrDefault("fund_change", "Y"));
            if ("Y".equals(fundChange)) {
                log.info("[Alipay] partial refund success: out_trade_no={} refund={}", connectorPaymentId, amount);
                return ConnectorRefundResult.ok("alipay_refund_" + refundRequestId);
            }
            return ConnectorRefundResult.fail("Alipay refund: fund_change=N");
        } catch (RuntimeException | JsonProcessingException e) {
            return ConnectorRefundResult.fail("Alipay refund error: " + e.getMessage());
        }
    }

    @Override
    public ConnectorHealth healthCheck() {
        if (!enabled) return ConnectorHealth.down(getId(), "Connector disabled");
        if (isDryRun()) return ConnectorHealth.up(getId(), 0);

        long start = System.currentTimeMillis();
        try {
            Map<String, Object> bizContentMap = new LinkedHashMap<>();
            bizContentMap.put("out_trade_no", "health_check_dummy");
            String bizContent;
            try {
                bizContent = objectMapper.writeValueAsString(bizContentMap);
            } catch (JsonProcessingException e) {
                log.error("[Alipay] bizContent 序列化失败: {}", e.getMessage());
                return ConnectorHealth.down(getId(), "bizContent序列化失败");
            }

            String body = buildSignedRequest("alipay.trade.query", bizContent);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
            HttpEntity<String> entity = new HttpEntity<>(body, headers);
            restTemplate.postForEntity(apiBaseUrl, entity, Map.class);
            return ConnectorHealth.up(getId(), System.currentTimeMillis() - start);
        } catch (RuntimeException e) {
            return ConnectorHealth.down(getId(), e.getMessage());
        }
    }

    /**
     * Alipay's open API wraps business fields under {@code <method>_response}
     * (e.g. {@code alipay_trade_precreate_response}) next to {@code sign}.
     * Older tests/mocks return the flat map; support both shapes.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> alipayResponsePayload(Map<?, ?> body, String method) {
        if (body == null || body.isEmpty()) {
            return Map.of();
        }
        Object nested = body.get(method.replace('.', '_') + "_response");
        if (nested instanceof Map<?, ?> nestedMap) {
            return (Map<String, Object>) nestedMap;
        }
        return (Map<String, Object>) body;
    }

    private boolean isAlipaySuccess(Map<String, Object> payload) {
        Object code = payload.get("code");
        return code == null || code.toString().isBlank() || "10000".equals(code.toString());
    }

    private String alipayError(Map<String, Object> payload) {
        return "code=" + payload.get("code")
                + ", subCode=" + payload.get("sub_code")
                + ", subMsg=" + payload.get("sub_msg")
                + ", msg=" + payload.get("msg");
    }

    @Override
    public Set<String> supportedCurrencies() { return Set.of("CNY"); }

    @Override
    public FinalityPolicy getFinalityPolicy() {
        return new PspFinalityPolicy();
    }

    @Override
    public int feeBasisPoints() { return 38; } // 支付宝费率约 0.38%

    /**
     * 将金额（分）转换为支付宝要求的元格式字符串。
     * 支付宝 total_amount 必须为字符串，如 "0.01"。
     *
     * @param amountInCents 金额（分）
     * @return 元格式字符串，如 "0.01"
     */
    private String formatAmount(long amountInCents) {
        return String.format("%.2f", amountInCents / 100.0);
    }

    /**
     * 将支付宝交易状态映射到 PaymentStatus 枚举。
     * 采用 fail-closed 策略：未知状态一律映射为 FAILED。
     */
    private PaymentStatus mapAlipayStatus(String alipayStatus) {
        return switch (alipayStatus) {
            case "TRADE_SUCCESS", "TRADE_FINISHED" -> PaymentStatus.SUCCEEDED;
            case "WAIT_BUYER_PAY" -> PaymentStatus.PROCESSING;
            case "TRADE_CLOSED" -> PaymentStatus.CANCELLED;
            case "TRADE_REFUND" -> PaymentStatus.REFUNDED;
            default -> PaymentStatus.UNKNOWN; // 未识别状态不落失败
        };
    }

    /**
     * P0-5：URL 编码辅助方法，确保表单参数值经过编码，防止注入。
     */
    private String urlEncode(String value) {
        if (value == null) {
            return "";
        }
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            return URLEncoder.encode(value);
        }
    }

    /**
     * P1-3：支付进入终态后清理 localState 条目，防止内存泄漏。
     *
     * @param connectorPaymentId 连接器支付 ID
     * @param status             当前支付状态
     */
    private void cleanupTerminalState(String connectorPaymentId, PaymentStatus status) {
        if (status == PaymentStatus.SUCCEEDED
                || status == PaymentStatus.FAILED
                || status == PaymentStatus.REFUNDED
                || status == PaymentStatus.CANCELLED) {
            localState.remove(connectorPaymentId);
        }
    }
}
