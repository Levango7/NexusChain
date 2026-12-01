package org.nexus.gateway.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Webhook 专用 RestTemplate 不得跟随 3xx 重定向（SSRF 旁路）。 */
class RestTemplateConfigTest {

    @Test
    @DisplayName("webhookRestTemplate: 302 原样返回，不请求 Location 目标")
    void webhookRestTemplateDoesNotFollowRedirect() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger targetHits = new AtomicInteger();
        try {
            int port = server.getAddress().getPort();
            server.createContext("/redirect", exchange -> {
                exchange.getResponseHeaders().add("Location",
                        "http://127.0.0.1:" + port + "/target");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            server.createContext("/target", exchange -> {
                targetHits.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();

            RestTemplate restTemplate = new RestTemplateConfig().webhookRestTemplate();
            ResponseEntity<String> response = restTemplate.exchange(
                    "http://127.0.0.1:" + port + "/redirect",
                    HttpMethod.GET, HttpEntity.EMPTY, String.class);

            assertEquals(302, response.getStatusCode().value());
            assertEquals(0, targetHits.get(), "webhook 客户端绝不能自动跟随到内网目标");
        } finally {
            server.stop(0);
        }
    }
}