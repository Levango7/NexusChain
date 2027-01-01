package org.nexus.sdk;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.nexus.sdk.v2.V2ApiException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PaymentOrchestrationClient 单元测试。
 *
 * p.验证构造、JSON 转义与网络不可达时的异常行为。
 */
class PaymentOrchestrationClientTest {

    @Test
    void createPayment_sendsApiKeyAndV2Signature_andParsesJson() throws Exception {
        AtomicReference<String> apiKey = new AtomicReference<>();
        AtomicReference<String> signature = new AtomicReference<>();
        AtomicReference<String> timestamp = new AtomicReference<>();
        AtomicReference<String> nonce = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/payments", exchange -> {
            apiKey.set(exchange.getRequestHeaders().getFirst("X-NexusChain-ApiKey"));
            signature.set(exchange.getRequestHeaders().getFirst("X-NexusChain-Signature"));
            timestamp.set(exchange.getRequestHeaders().getFirst("X-NexusChain-Timestamp"));
            nonce.set(exchange.getRequestHeaders().getFirst("X-NexusChain-Nonce"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"id\":\"pay_1\",\"status\":\"PROCESSING\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            PaymentOrchestrationClient client = new PaymentOrchestrationClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "api-key", "signing-secret");

            Map<String, Object> result = client.createPayment(
                    "sdk-test-req-1", 100, "NEX", "quote \" slash \\ line\n");

            assertEquals("api-key", apiKey.get());
            assertTrue(signature.get().startsWith("v2:"));
            assertNotNull(timestamp.get());
            assertTrue(nonce.get().length() >= 16);
            String expectedSignature = PaymentOrchestrationClient.computeSignatureV2(
                    timestamp.get(), nonce.get(), "POST", "/api/v1/payments", requestBody.get(), "signing-secret");
            assertEquals(expectedSignature, signature.get());
            assertEquals("pay_1", result.get("id"));
            assertEquals("PROCESSING", result.get("status"));
            assertTrue(requestBody.get().contains("quote \\\" slash \\\\ line\\n"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void httpErrorStatusThrowsInsteadOfReturningErrorBodyAsMap() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/payments/pay_1", exchange -> {
            byte[] response = "{\"code\":40101,\"message\":\"Missing request signature\",\"data\":null}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            PaymentOrchestrationClient client = new PaymentOrchestrationClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "api-key", "signing-secret");

            V2ApiException error = assertThrows(V2ApiException.class, () -> client.getPayment("pay_1"));

            assertEquals(401, error.httpStatus());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void signatureV2MatchesKnownVector() {
        assertEquals("v2:205b1c670f7e7c125816a0d349d3fa7bf9600cc4d21b37a98ef112a4a183c6c5",
                PaymentOrchestrationClient.computeSignatureV2(
                        "123", "nonce-12345678", "POST", "/api/v1/payments", "{}", "secret"));
    }

    @Test
    void constructor_withTrailingSlash_shouldStripIt() {
        // 构造不应抛异常
        new PaymentOrchestrationClient("http://localhost:8080/", "api-key");
    }

    @Test
    void constructor_withoutTrailingSlash_shouldWork() {
        new PaymentOrchestrationClient("http://localhost:8080", "api-key");
    }

    @Test
    void createPayment_unreachable_shouldThrowRuntimeException() {
        PaymentOrchestrationClient client = new PaymentOrchestrationClient("http://localhost:9999", "key");

        // 连接失败应抛 RuntimeException
        assertThrows(RuntimeException.class, () ->
                client.createPayment("req-1", 100, "NEX", "test"));
    }

    @Test
    void createPayment_withFullOptions_unreachable_shouldThrow() {
        PaymentOrchestrationClient client = new PaymentOrchestrationClient("http://localhost:9999", "key");

        assertThrows(RuntimeException.class, () ->
                client.createPayment("req-2", 100, "NEX", "test", null, "connector-1", "http://notify"));
    }

    @Test
    void getPayment_unreachable_shouldThrowRuntimeException() {
        PaymentOrchestrationClient client = new PaymentOrchestrationClient("http://localhost:9999", "key");

        assertThrows(RuntimeException.class, () -> client.getPayment("pay-1"));
    }

    @Test
    void refreshPayment_unreachable_shouldThrowRuntimeException() {
        PaymentOrchestrationClient client = new PaymentOrchestrationClient("http://localhost:9999", "key");

        assertThrows(RuntimeException.class, () -> client.refreshPayment("pay-1"));
    }

    @Test
    void listConnectors_unreachable_shouldThrowRuntimeException() {
        PaymentOrchestrationClient client = new PaymentOrchestrationClient("http://localhost:9999", "key");

        assertThrows(RuntimeException.class, client::listConnectors);
    }

    @Test
    void connectorHealth_unreachable_shouldThrowRuntimeException() {
        PaymentOrchestrationClient client = new PaymentOrchestrationClient("http://localhost:9999", "key");

        assertThrows(RuntimeException.class, () -> client.connectorHealth("conn-1"));
    }

    @Test
    void listRoutingRules_unreachable_shouldThrowRuntimeException() {
        PaymentOrchestrationClient client = new PaymentOrchestrationClient("http://localhost:9999", "key");

        assertThrows(RuntimeException.class, client::listRoutingRules);
    }
}