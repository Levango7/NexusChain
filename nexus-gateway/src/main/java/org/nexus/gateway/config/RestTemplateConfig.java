package org.nexus.gateway.config;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.Timeout;
import org.nexus.gateway.webhook.PublicOnlyDnsResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

/**
 * RestTemplate 连接池配置（性能优化）。
 *
 * <p>统一为所有使用 RestTemplate 的客户端（ChainRpcClient、ConsortiumRpcClient、
 * HttpSigningServiceClient、HttpWalletMgmtClient、PaymentEventListener、
 * ChainNodeHealthIndicator、WebhookDeliveryService 等）提供共享的连接池化 RestTemplate，
 * 替代各处 {@code new RestTemplate()} 创建的无连接池实例。</p>
 *
 * <h3>实现方案</h3>
 * <p>通用共享 Bean 使用 JDK 内置的 {@link java.net.http.HttpClient}（Java 11+）
 * 作为底层 HTTP 引擎，通过 {@link JdkClientHttpRequestFactory} 适配到 RestTemplate。
 * JDK HttpClient 自带连接池（keep-alive 连接复用）。</p>
 *
 * <p>Webhook 专用 Bean 单独使用 Apache HttpClient 5：JDK HttpClient 不暴露自定义
 * {@code DnsResolver}，无法在 TCP 建连时把 DNS 解析结果钉死并逐 IP 校验；Apache
 * 客户端可以用 {@link PublicOnlyDnsResolver} 在连接期解析，解析结果直接用于建连，
 * 从而闭合「投递前校验公网 → 建连时重绑定到内网」的 TOCTOU 窗口。</p>
 *
 * <h3>性能收益</h3>
 * <ul>
 *   <li><b>连接复用</b>：JDK HttpClient 自动复用 keep-alive 连接，
 *       避免每次请求重新建立连接（TLS 握手 ~50ms + TCP 三次握手 ~10ms）。
 *       对链节点 RPC（每笔支付确认查询 1-2 次）和 Webhook 投递（每事件 1 次 POST）
 *       收益显著。</li>
 *   <li><b>超时控制</b>：连接超时 5s、读取超时 30s，避免线程长时间挂起。</li>
 *   <li><b>最小依赖</b>：共享 Bean 仅用 JDK 内置 HttpClient；第三方 Apache
 *       HttpClient 5 只服务 webhook 出站这一个安全敏感场景。</li>
 * </ul>
 *
 * <h3>使用方式</h3>
 * <pre>{@code
 * @Component
 * public class SomeClient {
 *     private final RestTemplate restTemplate;
 *
 *     public SomeClient(RestTemplate restTemplate) {  // 注入共享实例
 *         this.restTemplate = restTemplate;
 *     }
 * }
 * }</pre>
 *
 * <p>各客户端可继续保留无参构造器（测试用），生产构造器优先注入共享 RestTemplate。</p>
 *
 * @since 性能优化任务 #310
 */
@Configuration
public class RestTemplateConfig {

    private static final Logger log = LoggerFactory.getLogger(RestTemplateConfig.class);

    /** 连接建立超时（毫秒）。 */
    private static final int CONNECT_TIMEOUT_MS = 5000;

    /** 读取超时（毫秒）—— 通用上限，敏感调用方可更短。 */
    private static final int READ_TIMEOUT_MS = 30000;

    /**
     * 共享的连接池化 RestTemplate Bean。
     *
     * <p>使用 {@link JdkClientHttpRequestFactory} 包装 JDK {@link java.net.http.HttpClient}，
     * 启用连接池（keep-alive 复用）。Bean 名为 {@code restTemplate} 且 {@code @Primary}；
     * 测试需要 WireMock 时按该名称替换 Bean，不要依赖类型条件（与 webhook 专用 Bean 共存）。</p>
     *
     * @return 共享的 RestTemplate 实例（连接池化）
     */
    @Bean("restTemplate")
    @Primary
    public RestTemplate restTemplate(GatewayConfig gatewayConfig) {
        RestTemplate rt = new RestTemplate(buildPooledRequestFactory());
        rt.setInterceptors(List.of(coreRpcTokenInterceptor(gatewayConfig)));
        String token = gatewayConfig.getChain() == null ? null : gatewayConfig.getChain().getRpcToken();
        log.info("Pooled RestTemplate initialized with JDK HttpClient: connectTimeout={}ms, readTimeout={}ms, coreRpcToken={}",
                CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, token != null && !token.isBlank() ? "enabled" : "disabled");
        return rt;
    }

    /**
     * 给发往 core 链节点 RPC 的请求补 {@code token} 头（LocalRpcInterceptor，LOCALONLY=true）。
     *
     * <p>只对 URI 以 {@code nexus.chain.rpc-url} 为前缀的请求生效；token 为空时不加头
     * （dev/sandbox LOCALONLY=false 场景）。token 取 {@code NEXUS_RPC_TOKEN}，与 explorer
     * 同源：由 core 的 NEXUS_JWT_APP_ID/SECRET 签发的 HS256 JWT。</p>
     */
    static ClientHttpRequestInterceptor coreRpcTokenInterceptor(GatewayConfig gatewayConfig) {
        return (request, body, execution) -> {
            GatewayConfig.ChainConfig chain = gatewayConfig.getChain();
            String token = chain == null ? null : chain.getRpcToken();
            if (token != null && !token.isBlank() && isCoreRpcUri(request.getURI(), chain.getRpcUrl())) {
                request.getHeaders().set("token", token);
            }
            return execution.execute(request, body);
        };
    }

    private static boolean isCoreRpcUri(URI uri, String rpcUrl) {
        if (uri == null || rpcUrl == null || rpcUrl.isBlank()) {
            return false;
        }
        String base = rpcUrl.endsWith("/") ? rpcUrl.substring(0, rpcUrl.length() - 1) : rpcUrl;
        String target = uri.toString();
        return target.equals(base) || target.startsWith(base + "/");
    }

    /**
     * Webhook 专用 RestTemplate：<b>不跟随重定向</b>。
     *
     * <p>商户 notify_url 经过 SSRF 校验后仍可能返回 302/307 指向内网或云元数据；
     * 通用 RestTemplate 的 {@code Redirect.NORMAL} 会代替调用方跳转，绕过初始校验。
     * 这里改用独立 HttpClient，3xx 作为非 2xx 失败交给重试/死信，绝不自动跳转。</p>
     */
    @Bean("webhookRestTemplate")
    public RestTemplate webhookRestTemplate() {
        return webhookRestTemplate(new PublicOnlyDnsResolver());
    }

    /**
     * 测试可传入自定义 {@link DnsResolver}（例如允许 loopback 的本地 HttpServer），
     * 生产 Bean 永远使用 {@link PublicOnlyDnsResolver}。
     */
    RestTemplate webhookRestTemplate(DnsResolver dnsResolver) {
        var connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(dnsResolver)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(CONNECT_TIMEOUT_MS))
                        .build())
                .setDefaultSocketConfig(SocketConfig.custom()
                        .setSoTimeout(Timeout.ofMilliseconds(READ_TIMEOUT_MS))
                        .build())
                .build();
        CloseableHttpClient httpClient = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .disableRedirectHandling()
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setResponseTimeout(Timeout.ofMilliseconds(READ_TIMEOUT_MS))
                        .build())
                .build();
        // 超时全部由上面的 RequestConfig / SocketConfig 在 Apache 客户端内生效；
        // Spring Framework 7 的 HttpComponentsClientHttpRequestFactory 已不再提供
        // setConnectTimeout(Duration)，此处不得重复设置。
        HttpComponentsClientHttpRequestFactory factory =
                new HttpComponentsClientHttpRequestFactory(httpClient);
        log.info("Webhook RestTemplate initialized with redirects=NEVER and connect-time DNS filtering");
        return new RestTemplate(factory);
    }

    /**
     * 构建带连接池的 {@link ClientHttpRequestFactory}。
     *
     * <p>配置 JDK HttpClient：
     * <ul>
     *   <li>连接超时 5s、读取超时 30s</li>
     *   <li>HTTP/2 优先（同 host 多路复用，进一步降低连接数）</li>
     *   <li>keep-alive 连接复用（JDK HttpClient 内置连接池）</li>
     *   <li>重定向跟随（兼容 302/307 回调场景）</li>
     * </ul>
     * </p>
     */
    private ClientHttpRequestFactory buildPooledRequestFactory() {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MS))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofMillis(READ_TIMEOUT_MS));
        return factory;
    }
}
