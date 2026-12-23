package org.nexus.gateway.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebhookAlertNotifierTest {

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void sendsBearerTokenAndAlertPayloadToConfiguredWebhook() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            WebhookAlertNotifier notifier = new WebhookAlertNotifier(
                    RestClient.builder(), new ObjectMapper());
            setField(notifier, "webhookUrl",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
            setField(notifier, "bearerToken", "test-secret-token");
            AlertEvent event = new AlertEvent();
            event.setRuleName("recovery-test");
            event.setMetricName("nexus.recovery.clearing_processing");
            event.setCurrentValue(1);
            event.setThreshold(0);
            event.setSeverity(AlertRule.Severity.WARN);
            event.setMessage("test alert");
            event.setTimestamp(LocalDateTime.now());

            notifier.notify(event);

            assertEquals("Bearer test-secret-token", authorization.get());
            assertTrue(body.get().contains("\"ruleName\":\"recovery-test\""));
            assertTrue(body.get().contains("\"severity\":\"WARN\""));
        } finally {
            server.stop(0);
        }
    }
}
