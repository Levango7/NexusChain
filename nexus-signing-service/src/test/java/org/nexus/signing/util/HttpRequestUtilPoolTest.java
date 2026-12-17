package org.nexus.signing.util;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HttpRequestUtil} 连接池改造（评估报告 §6.3-5）回归测试。
 *
 * <p>原 {@link NodeControllerTest} 仅覆盖连接失败路径，无法验证成功路径的
 * 方法/请求体/查询串是否被正确投递。本测试用 JDK 内置
 * {@link HttpServer} 起一个真实本地端点，断言：
 * <ul>
 *   <li>{@code sendPost} 以 POST 投递原始表单体，并返回响应体；</li>
 *   <li>{@code sendGet} 以 GET 投递 query string；</li>
 *   <li>多次调用（连接复用）均可用；</li>
 *   <li>连接失败时仍返回统一错误 JSON（契约不变）。</li>
 * </ul></p>
 */
class HttpRequestUtilPoolTest {

    private static HttpServer server;
    private static int port;

    private static final AtomicReference<String> LAST_METHOD = new AtomicReference<>();
    private static final AtomicReference<String> LAST_BODY = new AtomicReference<>();
    private static final AtomicReference<String> LAST_QUERY = new AtomicReference<>();
    private static final AtomicReference<String> LAST_CONTENT_TYPE = new AtomicReference<>();
    private static final AtomicReference<String> LAST_TOKEN = new AtomicReference<>();

    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/sendNonce", exchange -> {
            LAST_METHOD.set(exchange.getRequestMethod());
            LAST_QUERY.set(exchange.getRequestURI().getQuery());
            LAST_CONTENT_TYPE.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            LAST_TOKEN.set(exchange.getRequestHeaders().getFirst("token"));
            byte[] body;
            try (InputStream in = exchange.getRequestBody()) {
                body = in.readAllBytes();
            }
            LAST_BODY.set(new String(body, StandardCharsets.UTF_8));
            byte[] resp = ("{\"echo\":\"" + LAST_BODY.get() + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("sendPost：POST 投递原始表单体并返回响应体（复用连接）")
    void sendPost_deliversRawBody_andReturnsResponse() {
        String url = "http://127.0.0.1:" + port + "/sendNonce";
        String first = HttpRequestUtil.sendPost(url, "pubkeyhash=abc");
        String second = HttpRequestUtil.sendPost(url, "pubkeyhash=def");
        assertEquals("POST", LAST_METHOD.get());
        assertEquals("pubkeyhash=def", LAST_BODY.get());
        assertTrue(first.contains("pubkeyhash=abc"), "首次响应应回显请求体");
        assertTrue(second.contains("pubkeyhash=def"), "复用连接后响应应回显请求体");
    }

    /**
     * 2026-12-18 真实链联调回归：URLConnection → HttpClient 重构后丢掉了 JDK 隐式的
     * 表单 Content-Type，节点 {@code @RequestParam} 直接回「Missing parameter」，
     * 表现为提现永远 nonce_fetch_failed。此断言钉死该请求头，防止再次静默丢失。
     */
    @Test
    @DisplayName("sendPost：必须带 application/x-www-form-urlencoded（节点 @RequestParam 依赖）")
    void sendPost_sendsFormContentType() {
        String url = "http://127.0.0.1:" + port + "/sendNonce";
        HttpRequestUtil.sendPost(url, "pubkeyhash=abc");

        String ct = LAST_CONTENT_TYPE.get();
        assertNotNull(ct, "缺少 Content-Type 时节点会回 Missing parameter");
        assertTrue(ct.startsWith("application/x-www-form-urlencoded"),
                "Content-Type 必须是表单类型，实际为: " + ct);
        assertTrue(ct.toLowerCase().contains("charset=utf-8"),
                "需显式 UTF-8，避免节点按容器默认编码解析: " + ct);
    }

    /**
     * B6（2026-12-18）：core 默认 nexus.localonly=true 时，/sendNonce、
     * /sendTransaction、/transactionConfirmed 都要求 token 头。带 token 的重载
     * 必须把 token 原样放进请求头，POST/GET 两条路都要覆盖。
     */
    @Test
    @DisplayName("带 token 的重载：POST 与 GET 都把 token 放进请求头")
    void carriesNodeTokenHeader() {
        String postUrl = "http://127.0.0.1:" + port + "/sendNonce";
        HttpRequestUtil.sendPost(postUrl, "pubkeyhash=abc", "jwt-post");
        assertEquals("jwt-post", LAST_TOKEN.get());

        String getUrl = "http://127.0.0.1:" + port + "/sendNonce";
        HttpRequestUtil.sendGet(getUrl, "txHash=deadbeef", "jwt-get");
        assertEquals("jwt-get", LAST_TOKEN.get());
    }

    @Test
    @DisplayName("旧重载不带 token：不发该头，localonly=false 的部署行为不变")
    void omitsTokenHeaderWhenAbsent() {
        LAST_TOKEN.set(null);
        String url = "http://127.0.0.1:" + port + "/sendNonce";
        HttpRequestUtil.sendPost(url, "pubkeyhash=abc");
        assertNull(LAST_TOKEN.get(), "未配置 token 时不应凭空发一个空/占位头");
    }

    @Test
    @DisplayName("sendGet：GET 以 query string 投递并返回响应体")
    void sendGet_appendsQuery_andReturnsResponse() {
        String url = "http://127.0.0.1:" + port + "/sendNonce";
        String out = HttpRequestUtil.sendGet(url, "txHash=0xdead");
        assertEquals("GET", LAST_METHOD.get());
        assertEquals("txHash=0xdead", LAST_QUERY.get());
        assertNotNull(out);
    }

    @Test
    @DisplayName("连接失败：返回统一错误 JSON（契约不变）")
    void connectionFailure_returnsErrorJson() {
        String out = HttpRequestUtil.sendPost("http://127.0.0.1:1/sendNonce", "x=1");
        assertTrue(out.contains("\"code\":\"5000\""), "失败时应返回 code=5000 错误 JSON");
    }
}
