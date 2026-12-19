package org.nexus.walletsvc.custody.observer;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JSON-RPC 客户端契约测试：钉住请求方法/参数形状与 satoshi→NEX 解析。
 * 用本机临时 HTTP server，不依赖真实节点；这不证明真实节点可用。
 */
class JsonRpcCustodyChainBalanceClientTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("nexus_getBalance 请求形状与 satoshi 解析")
    void parsesSatoshiBalance() throws IOException {
        AtomicReference<String> requestBody = new AtomicReference<>();
        startServer(200, "{\"jsonrpc\":\"2.0\",\"id\":1,"
                + "\"result\":{\"balance\":\"123456789\"}}", requestBody);

        JsonRpcCustodyChainBalanceClient client = client(server.getAddress().getPort());
        BigDecimal balance = client.nativeBalance("NEXabcdefghijklmnop");

        assertEquals(new BigDecimal("1.23456789"), balance);
        String body = requestBody.get();
        assertTrue(body.contains("\"method\":\"nexus_getBalance\""), body);
        assertTrue(body.contains("\"params\":[\"NEXabcdefghijklmnop\"]"), body);
        assertTrue(body.contains("\"jsonrpc\":\"2.0\""), body);
    }

    @Test
    @DisplayName("JSON-RPC error 信封：抛错，不把 error 当余额")
    void jsonRpcErrorThrows() throws IOException {
        startServer(200, "{\"jsonrpc\":\"2.0\",\"id\":1,"
                + "\"error\":{\"code\":-32602,\"message\":\"invalid address\"}}", new AtomicReference<>());

        JsonRpcCustodyChainBalanceClient client = client(server.getAddress().getPort());

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> client.nativeBalance("NEXabcdefghijklmnop"));
        assertTrue(error.getMessage().contains("invalid address"), error.getMessage());
    }

    @Test
    @DisplayName("非 200：抛错，不解析 body")
    void non200Throws() throws IOException {
        startServer(503, "{}", new AtomicReference<>());

        JsonRpcCustodyChainBalanceClient client = client(server.getAddress().getPort());

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> client.nativeBalance("NEXabcdefghijklmnop"));
        assertTrue(error.getMessage().contains("503"), error.getMessage());
    }

    @Test
    @DisplayName("客户端层默认拒绝回环地址（不依赖 observer 启动校验）")
    void clientRejectsLoopbackByDefault() {
        JsonRpcCustodyChainBalanceClient client = new JsonRpcCustodyChainBalanceClient();
        ReflectionTestUtils.setField(client, "rpcUrl", "https://127.0.0.1:19585/rpc");
        ReflectionTestUtils.setField(client, "connectTimeoutMs", 2_000L);
        ReflectionTestUtils.setField(client, "readTimeoutMs", 2_000L);
        ReflectionTestUtils.setField(client, "allowPrivateNetwork", false);

        assertThrows(IllegalStateException.class,
                () -> client.nativeBalance("NEXabcdefghijklmnop"));
    }

    @Test
    @DisplayName("超时配置超过上限：启动校验 fail-fast")
    void oversizedTimeoutFailsConfigValidation() {
        JsonRpcCustodyChainBalanceClient client = new JsonRpcCustodyChainBalanceClient();
        ReflectionTestUtils.setField(client, "rpcUrl", "https://node.example/rpc");
        ReflectionTestUtils.setField(client, "connectTimeoutMs", 2_000L);
        ReflectionTestUtils.setField(client, "readTimeoutMs", 60_000L);

        assertThrows(IllegalStateException.class, client::validateConfig);
    }

    private void startServer(int status, String responseBody, AtomicReference<String> requestBody)
            throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rpc", exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    private static JsonRpcCustodyChainBalanceClient client(int port) {
        JsonRpcCustodyChainBalanceClient client = new JsonRpcCustodyChainBalanceClient();
        ReflectionTestUtils.setField(client, "rpcUrl", "http://127.0.0.1:" + port + "/rpc");
        ReflectionTestUtils.setField(client, "connectTimeoutMs", 2_000L);
        ReflectionTestUtils.setField(client, "readTimeoutMs", 2_000L);
        // 本机 HttpServer 是回环地址：显式信任，否则安全策略会先拒绝。
        ReflectionTestUtils.setField(client, "allowPrivateNetwork", true);
        return client;
    }
}
