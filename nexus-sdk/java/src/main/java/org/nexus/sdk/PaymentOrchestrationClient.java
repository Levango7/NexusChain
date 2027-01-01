package org.nexus.sdk;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.nexus.sdk.v2.V2ApiException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

/**
 * NexusChain Payment Orchestration Client.
 * Provides a simple Java interface to the Gateway's orchestration API.
 *
 * Usage:
 *   var client = new PaymentOrchestrationClient("http://localhost:8080", "your-api-key");
 *   var result = client.createPayment("order-123-idem-key", 10000, "NEX", "Order #123");
 *   System.out.println(result.get("id"));
 */
public class PaymentOrchestrationClient {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String baseUrl;
    private final String apiKey;
    private final String signingSecret;
    private final HttpClient httpClient;

    public PaymentOrchestrationClient(String baseUrl, String apiKey) {
        this(baseUrl, apiKey, null);
    }

    public PaymentOrchestrationClient(String baseUrl, String apiKey, String signingSecret) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.signingSecret = signingSecret;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Create a payment through the orchestration engine.
     *
     * <p>{@code requestId} is the gateway's idempotency key ({@code request_id}, required since
     * 2026-11-24: missing/blank ⇒ 400, no order is created). Retry the same logical payment
     * with the same requestId; the gateway returns the existing payment instead of re-calling
     * the connector.</p>
     *
     * @param requestId idempotency key, 1..128 chars (required)
     * @param amount amount in smallest unit
     * @param currency e.g. "NEX", "USD"
     * @param description payment description
     * @return parsed JSON response as Map
     */
    public Map<String, Object> createPayment(String requestId, long amount, String currency, String description) {
        return createPayment(requestId, amount, currency, description, null, null, null);
    }

    /**
     * Create a payment with full options.
     *
     * @param requestId        idempotency key (required, see {@link #createPayment(String, long, String, String)})
     * @param payeeAddress     on-chain payee (required by chain/consortium connectors; the
     *                         connector fails closed with "invalid payee address" when absent)
     * @param preferredConnector optional routing hint
     * @param notifyUrl        optional webhook URL
     */
    public Map<String, Object> createPayment(String requestId, long amount, String currency, String description,
                                             String payeeAddress, String preferredConnector, String notifyUrl) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException(
                    "requestId is required: gateway rejects payments without request_id (idempotency key)");
        }
        if (requestId.length() > 128) {
            throw new IllegalArgumentException("requestId must be at most 128 characters");
        }
        StringBuilder json = new StringBuilder("{");
        json.append("\"request_id\":\"").append(escapeJson(requestId)).append("\",");
        json.append("\"amount\":").append(amount).append(",");
        json.append("\"currency\":\"").append(escapeJson(currency)).append("\",");
        json.append("\"description\":\"").append(escapeJson(description)).append("\"");
        if (payeeAddress != null) {
            json.append(",\"payee_address\":\"").append(escapeJson(payeeAddress)).append("\"");
        }
        if (preferredConnector != null) {
            json.append(",\"routing\":{\"preferred_connector\":\"")
                    .append(escapeJson(preferredConnector)).append("\"}");
        }
        if (notifyUrl != null) {
            json.append(",\"notify_url\":\"").append(escapeJson(notifyUrl)).append("\"");
        }
        json.append("}");

        HttpResponse<String> resp = post("/api/v1/payments", json.toString());
        return parseJson(resp.body());
    }

    /**
     * Query payment status.
     */
    public Map<String, Object> getPayment(String paymentId) {
        HttpResponse<String> resp = get("/api/v1/payments/" + paymentId);
        return parseJson(resp.body());
    }

    /**
     * Refresh payment status (poll connector for latest state).
     */
    public Map<String, Object> refreshPayment(String paymentId) {
        HttpResponse<String> resp = post("/api/v1/payments/" + paymentId + "/refresh", "{}");
        return parseJson(resp.body());
    }

    /**
     * List all registered connectors.
     */
    public Map<String, Object> listConnectors() {
        HttpResponse<String> resp = get("/api/v1/payments/connectors");
        return parseJson(resp.body());
    }

    /**
     * Check connector health.
     */
    public Map<String, Object> connectorHealth(String connectorId) {
        HttpResponse<String> resp = get("/api/v1/payments/connectors/" + connectorId + "/health");
        return parseJson(resp.body());
    }

    /**
     * List routing rules.
     */
    public Map<String, Object> listRoutingRules() {
        HttpResponse<String> resp = get("/api/v1/payments/routing-rules");
        return parseJson(resp.body());
    }

    // === HTTP helpers ===

    private HttpResponse<String> post(String path, String body) {
        return send("POST", path, body);
    }

    private HttpResponse<String> get(String path) {
        return send("GET", path, null);
    }

    private HttpResponse<String> send(String method, String path, String body) {
        try {
            String requestBody = body == null ? "" : body;
            String timestamp = String.valueOf(System.currentTimeMillis());
            String nonce = UUID.randomUUID().toString().replace("-", "");
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .header("X-NexusChain-Timestamp", timestamp)
                    .header("X-NexusChain-Nonce", nonce);
            if (apiKey != null && !apiKey.isBlank()) {
                builder.header("X-NexusChain-ApiKey", apiKey);
            }
            if (signingSecret != null && !signingSecret.isBlank()) {
                builder.header("X-NexusChain-Signature",
                        computeSignatureV2(timestamp, nonce, method, path, requestBody, signingSecret));
            }
            if ("GET".equals(method)) {
                builder.GET();
            } else {
                builder.POST(HttpRequest.BodyPublishers.ofString(requestBody));
            }
            HttpResponse<String> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 400) {
                throw V2ApiException.fromResponse(response.statusCode(), response.body());
            }
            return response;
        } catch (Exception e) {
            if (e instanceof V2ApiException apiException) {
                throw apiException;
            }
            throw new RuntimeException("NexusChain SDK: " + method + " " + path
                    + " failed: " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(String json) {
        try {
            return MAPPER.readValue(json == null ? "{}" : json, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            throw new RuntimeException("NexusChain SDK: failed to parse response JSON", e);
        }
    }

    static String computeSignatureV2(String timestamp, String nonce, String method,
                                     String path, String body, String secret) {
        try {
            StringBuilder canonical = new StringBuilder("NXC2|");
            appendField(canonical, timestamp);
            appendField(canonical, nonce);
            appendField(canonical, method);
            appendField(canonical, path);
            appendField(canonical, body);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "v2:" + HexFormat.of().formatHex(
                    mac.doFinal(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new RuntimeException("Signature computation failed", e);
        }
    }

    private static void appendField(StringBuilder builder, String value) {
        String field = value == null ? "" : value;
        builder.append(field.getBytes(StandardCharsets.UTF_8).length).append(':').append(field).append('|');
    }

    private String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }
}