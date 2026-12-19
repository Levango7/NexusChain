package org.nexus.walletsvc.custody.observer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.nexus.sdk.wallet.NexAmounts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 通过 nexus-core 的 JSON-RPC 端点读取平台托管地址的原生 NEX 余额。
 *
 * <p>只调用 {@code POST /rpc} 的 {@code nexus_getBalance}：请求
 * {@code params=["<address>"]}，成功结果为 {@code {"balance":"<satoshi-long>"}}。
 * 返回前用 {@link NexAmounts#fromSatoshi(long)} 转成 NEX 金额（8 位小数），
 * 与账本口径一致。本类只读，不广播交易、不写账本。</p>
 */
@Component
public class JsonRpcCustodyChainBalanceClient implements CustodyChainBalanceClient {

    private static final Logger log = LoggerFactory.getLogger(JsonRpcCustodyChainBalanceClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 响应体硬上限：恶意/故障节点返回超大 JSON 不能拖垮 wallet-service JVM。 */
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final long MAX_CONNECT_TIMEOUT_MS = 10_000L;
    private static final long MAX_READ_TIMEOUT_MS = 30_000L;

    private final AtomicLong requestId = new AtomicLong();

    @Value("${nexus.custody.observer.rpc-url:}")
    private String rpcUrl;

    @Value("${nexus.custody.observer.connect-timeout-ms:3000}")
    private long connectTimeoutMs = 3000L;

    @Value("${nexus.custody.observer.read-timeout-ms:5000}")
    private long readTimeoutMs = 5000L;

    @Value("${nexus.custody.observer.allow-private-network:false}")
    private boolean allowPrivateNetwork = false;

    private volatile HttpClient httpClient;

    @PostConstruct
    void validateConfig() {
        if (rpcUrl == null || rpcUrl.isBlank()) {
            return;
        }
        if (connectTimeoutMs <= 0 || connectTimeoutMs > MAX_CONNECT_TIMEOUT_MS) {
            throw new IllegalStateException("nexus.custody.observer.connect-timeout-ms must be in"
                    + " (0, " + MAX_CONNECT_TIMEOUT_MS + "]");
        }
        if (readTimeoutMs <= 0 || readTimeoutMs > MAX_READ_TIMEOUT_MS) {
            throw new IllegalStateException("nexus.custody.observer.read-timeout-ms must be in"
                    + " (0, " + MAX_READ_TIMEOUT_MS + "]");
        }
    }

    @Override
    public BigDecimal nativeBalance(String address) {
        if (address == null || address.isBlank()) {
            throw new IllegalArgumentException("observer platform address is required");
        }
        if (rpcUrl == null || rpcUrl.isBlank()) {
            throw new IllegalStateException("nexus.custody.observer.rpc-url is required");
        }
        if (connectTimeoutMs <= 0 || connectTimeoutMs > MAX_CONNECT_TIMEOUT_MS
                || readTimeoutMs <= 0 || readTimeoutMs > MAX_READ_TIMEOUT_MS) {
            throw new IllegalStateException("observer RPC timeouts are outside the allowed range");
        }
        ObserverRpcTargetPolicy.validate(rpcUrl, allowPrivateNetwork);

        URI uri;
        try {
            uri = URI.create(rpcUrl.trim());
        } catch (IllegalArgumentException e) {
            // 不带 cause：原始 URI 可能内嵌 API key，不能进入异常链/日志。
            throw new IllegalStateException("observer RPC URL is not a valid URI");
        }
        String requestBody;
        try {
            requestBody = MAPPER.writeValueAsString(Map.of(
                    "jsonrpc", "2.0",
                    "id", requestId.incrementAndGet(),
                    "method", "nexus_getBalance",
                    "params", List.of(address)));
        } catch (IOException e) {
            throw new IllegalStateException("failed to serialize JSON-RPC request", e);
        }

        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(readTimeoutMs))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> response;
        try {
            response = httpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new IllegalStateException("JSON-RPC request failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("JSON-RPC request interrupted", e);
        }

        String responseBody;
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                log.warn("observer JSON-RPC non-200 status={}", response.statusCode());
                throw new IllegalStateException("JSON-RPC HTTP status " + response.statusCode());
            }
            byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) {
                throw new IllegalStateException("JSON-RPC response exceeds " + MAX_RESPONSE_BYTES + " bytes");
            }
            responseBody = new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("failed to read JSON-RPC response", e);
        }

        JsonNode root;
        try {
            root = MAPPER.readTree(responseBody);
        } catch (IOException e) {
            throw new IllegalStateException("JSON-RPC response is not valid JSON", e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalStateException("JSON-RPC response is not a JSON object");
        }
        JsonNode error = root.get("error");
        if (error != null && !error.isNull()) {
            throw new IllegalStateException("JSON-RPC error: "
                    + sanitizeRemoteText(error.path("message").asText("unknown")));
        }
        JsonNode balanceNode = root.path("result").path("balance");
        if (balanceNode.isMissingNode() || balanceNode.isNull()) {
            throw new IllegalStateException("JSON-RPC result.balance is missing");
        }
        long satoshi;
        try {
            satoshi = Long.parseLong(balanceNode.asText());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("JSON-RPC result.balance is not a satoshi long", e);
        }
        if (satoshi < 0) {
            throw new IllegalStateException("JSON-RPC result.balance is negative");
        }
        return NexAmounts.fromSatoshi(satoshi);
    }

    /** 远端错误文本可能含换行/控制字符：去掉控制字符并截断，避免日志注入。 */
    private static String sanitizeRemoteText(String text) {
        String cleaned = text.replaceAll("\\p{Cntrl}", " ").trim();
        if (cleaned.isEmpty()) {
            return "unknown";
        }
        return cleaned.length() <= 256 ? cleaned : cleaned.substring(0, 256) + "...";
    }

    private HttpClient httpClient() {
        HttpClient local = httpClient;
        if (local == null) {
            synchronized (this) {
                local = httpClient;
                if (local == null) {
                    local = HttpClient.newBuilder()
                            .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .build();
                    httpClient = local;
                }
            }
        }
        return local;
    }
}
