package org.nexus.gateway.orchestration.connectors;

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

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adyen Payment Connector - integrates with Adyen's /payments API.
 * Requires: nexus.connectors.adyen.api-key + merchant-account in config.
 *
 * <p><b>凭证与 dry-run（安全）</b>：默认 {@code nexus.connectors.adyen.dry-run=false}，
 * 缺失 api-key 一律 fail-closed；仅显式开启 dry-run（sandbox profile）时才允许模拟成功。</p>
 *
 * <p>性能优化（任务 #310）：注入共享的连接池化 RestTemplate。</p>
 */
@Component
public class AdyenConnector implements PaymentConnector {

    private static final Logger log = LoggerFactory.getLogger(AdyenConnector.class);
    private static final String ADYEN_API_BASE = "https://checkout-test.adyen.com/v71";
    private static final String CREDENTIALS_MISSING =
            "Adyen connector misconfigured: api-key missing and dry-run disabled";

    @Value("${nexus.connectors.adyen.api-key:}")
    private String apiKey;

    @Value("${nexus.connectors.adyen.merchant-account:}")
    private String merchantAccount;

    @Value("${nexus.connectors.adyen.enabled:false}")
    private boolean enabled;

    /**
     * dry-run 显式开关（默认 false）。仅当显式开启时，缺失 api-key 才允许模拟成功；
     * 生产必须保持 false，缺失凭证一律 fail-closed。
     */
    @Value("${nexus.connectors.adyen.dry-run:false}")
    private boolean dryRun;

    private final RestTemplate restTemplate;
    private final Map<String, PaymentStatus> localState = new ConcurrentHashMap<>();

    @Autowired
    public AdyenConnector(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    /** 测试用兼容构造器。 */
    public AdyenConnector() {
        this.restTemplate = new RestTemplate();
    }

    @Override
    public String getId() { return "adyen"; }

    @Override
    public String getType() { return "http_psp"; }

    @Override
    public String getDisplayName() { return "Adyen (Global Acquiring)"; }

    @Override
    public boolean isActive() { return enabled; }

    @Override
    public ConnectorPaymentResult createPayment(ConnectorPaymentRequest request) {
        if (isDryRun()) {
            String id = "adyen_dryrun_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            localState.put(id, PaymentStatus.SUCCEEDED);
            log.info("[Adyen DRY-RUN] Payment created: {} amount={} {}", id, request.getAmount(), request.getCurrency());
            return ConnectorPaymentResult.ok(id, PaymentStatus.SUCCEEDED);
        }
        if (!hasCredentials()) {
            log.error("[Adyen] api-key 缺失且 dry-run 已关闭，拒绝创建支付（fail-closed）");
            return ConnectorPaymentResult.fail(CREDENTIALS_MISSING, FailureKind.CONFIG);
        }

        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-API-Key", apiKey);
            headers.setContentType(MediaType.APPLICATION_JSON);
            if (request.getPaymentId() != null && !request.getPaymentId().isBlank()) {
                headers.set("Idempotency-Key", request.getPaymentId());
            }

            String json = String.format(
                "{\"amount\":{\"value\":%d,\"currency\":\"%s\"},\"reference\":\"%s\",\"merchantAccount\":\"%s\"}",
                request.getAmount(), request.getCurrency(), request.getPaymentId(), merchantAccount);

            HttpEntity<String> entity = new HttpEntity<>(json, headers);
            ResponseEntity<Map> resp = restTemplate.postForEntity(ADYEN_API_BASE + "/payments", entity, Map.class);

            if (resp.getBody() != null) {
                String pspRef = String.valueOf(resp.getBody().getOrDefault("pspReference", "unknown"));
                String resultCode = String.valueOf(resp.getBody().getOrDefault("resultCode", "Error"));
                PaymentStatus mapped = mapAdyenResult(resultCode);
                localState.put(pspRef, mapped);
                log.info("[Adyen] Payment created: pspRef={} resultCode={}", pspRef, resultCode);
                return ConnectorPaymentResult.ok(pspRef, mapped);
            }
            return ConnectorPaymentResult.fail("Adyen returned empty response", FailureKind.UNKNOWN);
        } catch (RuntimeException e) {
            log.error("[Adyen] createPayment failed: {}", e.getMessage());
            return ConnectorPaymentResult.fail("Adyen error: " + e.getMessage(),
                    ConnectorFailureClassifier.classify(e));
        }
    }

    @Override
    public PaymentStatus queryPayment(String connectorPaymentId) {
        // 三态化（2027-01-01 审计 P1）：本地无记录 → UNKNOWN（不是失败）。Adyen 目前
        // 没有真实查询外呼（审计点名），本地状态仅来自本进程 createPayment 的回执。
        return localState.getOrDefault(connectorPaymentId, PaymentStatus.UNKNOWN);
    }

    @Override
    public ConnectorRefundResult refund(String connectorPaymentId, long amount) {
        if (isDryRun()) {
            localState.put(connectorPaymentId, PaymentStatus.REFUNDED);
            return ConnectorRefundResult.ok("adyen_refund_" + connectorPaymentId);
        }
        if (!hasCredentials()) {
            log.error("[Adyen] api-key 缺失且 dry-run 已关闭，拒绝退款（fail-closed）");
            return ConnectorRefundResult.fail(CREDENTIALS_MISSING);
        }
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-API-Key", apiKey);
            headers.setContentType(MediaType.APPLICATION_JSON);
            // Full refunds only; stable key makes an orchestrator retry replay-safe.
            headers.set("Idempotency-Key", "refund:" + connectorPaymentId + ":" + amount);
            String json = String.format(
                "{\"amount\":{\"value\":%d,\"currency\":\"NEX\"},\"merchantAccount\":\"%s\"}", amount, merchantAccount);
            HttpEntity<String> entity = new HttpEntity<>(json, headers);
            ResponseEntity<Map> resp = restTemplate.postForEntity(
                ADYEN_API_BASE + "/payments/" + connectorPaymentId + "/refunds", entity, Map.class);
            if (resp.getBody() != null) {
                localState.put(connectorPaymentId, PaymentStatus.REFUNDED);
                return ConnectorRefundResult.ok(String.valueOf(resp.getBody().getOrDefault("pspReference", connectorPaymentId)));
            }
            return ConnectorRefundResult.fail("Adyen refund empty response");
        } catch (RuntimeException e) {
            return ConnectorRefundResult.fail("Adyen refund error: " + e.getMessage());
        }
    }

    @Override
    public ConnectorHealth healthCheck() {
        if (!enabled) return ConnectorHealth.down(getId(), "Connector disabled");
        if (isDryRun()) return ConnectorHealth.up(getId(), 0);
        if (!hasCredentials()) return ConnectorHealth.down(getId(), "misconfigured: api-key missing and dry-run disabled");
        long start = System.currentTimeMillis();
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-API-Key", apiKey);
            HttpEntity<Void> entity = new HttpEntity<>(headers);
            restTemplate.exchange(ADYEN_API_BASE + "/paymentMethods", HttpMethod.POST,
                new HttpEntity<>("{\"merchantAccount\":\"" + merchantAccount + "\"}", headers), Map.class);
            return ConnectorHealth.up(getId(), System.currentTimeMillis() - start);
        } catch (RuntimeException e) {
            return ConnectorHealth.down(getId(), e.getMessage());
        }
    }

    @Override
    public Set<String> supportedCurrencies() { return Set.of(); }

    @Override
    public FinalityPolicy getFinalityPolicy() {
        return new PspFinalityPolicy();
    }

    @Override
    public int feeBasisPoints() { return 250; } // ~2.5% + fixed

    /** dry-run 是否被显式开启。 */
    private boolean isDryRun() {
        return dryRun;
    }

    /** 是否具备真实调用所需凭证。 */
    private boolean hasCredentials() {
        return apiKey != null && !apiKey.isBlank();
    }

    private PaymentStatus mapAdyenResult(String resultCode) {
        return switch (resultCode) {
            case "Authorised", "Received" -> PaymentStatus.SUCCEEDED;
            case "Pending", "RedirectShopper", "IdentifyShopper", "ChallengeShopper" -> PaymentStatus.PROCESSING;
            case "Cancelled" -> PaymentStatus.CANCELLED;
            case "Refused", "Error" -> PaymentStatus.FAILED; // 明确失败
            default -> PaymentStatus.UNKNOWN; // 未识别状态不落失败
        };
    }
}
