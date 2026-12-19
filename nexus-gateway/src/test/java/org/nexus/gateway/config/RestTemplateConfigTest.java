package org.nexus.gateway.config;

import com.sun.net.httpserver.HttpServer;
import org.apache.hc.client5.http.DnsResolver;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

            // 测试服务器在 loopback；用宽松 resolver 只验证 redirect 行为。
            // 生产 resolver 的黑名单由 PublicOnlyDnsResolverTest 单独覆盖。
            RestTemplate restTemplate = new RestTemplateConfig()
                    .webhookRestTemplate(new PermissiveDnsResolver());
            ResponseEntity<String> response = restTemplate.exchange(
                    "http://127.0.0.1:" + port + "/redirect",
                    HttpMethod.GET, HttpEntity.EMPTY, String.class);

            assertEquals(302, response.getStatusCode().value());
            assertEquals(0, targetHits.get(), "webhook 客户端绝不能自动跟随到内网目标");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("生产 resolver: 建连目标是 loopback 时拒绝，服务器收不到任何请求")
    void productionResolverRejectsLoopbackAtConnectTime() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger hits = new AtomicInteger();
        try {
            int port = server.getAddress().getPort();
            server.createContext("/hook", exchange -> {
                hits.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            server.start();

            // 原型 Bean（PublicOnlyDnsResolver）：localhost 解析到 loopback 必须失败。
            // 若 resolver 没有被连接器实际使用，请求会成功打到本机服务器，hits != 0。
            RestTemplate restTemplate = new RestTemplateConfig().webhookRestTemplate();
            assertThrows(ResourceAccessException.class, () -> restTemplate.exchange(
                    "http://localhost:" + port + "/hook",
                    HttpMethod.POST, HttpEntity.EMPTY, String.class));
            assertEquals(0, hits.get(), "被拒绝的连接绝不能真正建立");
        } finally {
            server.stop(0);
        }
    }

    /** 允许 loopback 的测试 resolver（仅本测试使用，生产 Bean 永远用 PublicOnlyDnsResolver）。 */
    private static final class PermissiveDnsResolver implements DnsResolver {

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            return InetAddress.getAllByName(host);
        }

        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            return InetAddress.getByName(host).getCanonicalHostName();
        }
    }
}