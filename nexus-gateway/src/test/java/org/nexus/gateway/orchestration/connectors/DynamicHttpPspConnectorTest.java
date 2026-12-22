package org.nexus.gateway.orchestration.connectors;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.nexus.gateway.orchestration.connector.ConnectorPaymentRequest;
import org.nexus.gateway.orchestration.connector.ConnectorPaymentResult;
import org.nexus.gateway.orchestration.connector.ConnectorRefundResult;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamicHttpPspConnectorTest {

    @Test
    void createPaymentSendsIdempotencyHeaderAndReferenceToConfiguredPsp() throws Exception {
        AtomicReference<String> idempotencyKey = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/payments", exchange -> {
            idempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"id\":\"psp_1\",\"status\":\"succeeded\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            // PATH is guaranteed to exist in this environment and exercises the
            // real env-backed API-key resolver without adding a test hook.
            DynamicHttpPspConnector connector = new DynamicHttpPspConnector(
                    "dynamic_psp", "Dynamic PSP",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/",
                    "PATH", Set.of("USD"), 100);

            ConnectorPaymentResult result = connector.createPayment(
                    new ConnectorPaymentRequest("pay_dyn", 500L, "USD", "dynamic test"));

            assertTrue(result.isSuccess());
            assertEquals("psp_1", result.getConnectorPaymentId());
            assertEquals("pay_dyn", idempotencyKey.get());
            assertTrue(requestBody.get().contains("\"reference\":\"pay_dyn\""));
            assertTrue(authorization.get() != null && authorization.get().startsWith("Bearer "));

            ConnectorRefundResult refund = connector.refund("psp_1", 500L);
            assertTrue(refund.isSuccess());
            assertEquals("refund:psp_1:500", idempotencyKey.get());
        } finally {
            server.stop(0);
        }
    }
}
