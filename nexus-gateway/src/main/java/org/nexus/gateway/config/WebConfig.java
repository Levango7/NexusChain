package org.nexus.gateway.config;

import org.nexus.gateway.interceptor.ApiKeyInterceptor;
import org.nexus.gateway.config.ApiVersionInterceptor;
import org.nexus.gateway.ratelimit.RateLimiter;
import org.nexus.gateway.security.RequestSignatureInterceptor;
import org.nexus.gateway.tenant.TenantApiKeyInterceptor;
import org.nexus.gateway.tenant.TenantRateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Web MVC configuration: CORS, API key authentication interceptor, rate limiting.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private static final Logger log = LoggerFactory.getLogger(WebConfig.class);

    private final ApiKeyInterceptor apiKeyInterceptor;
    private final RateLimiter rateLimiter;
    private final ApiVersionInterceptor apiVersionInterceptor;
    private final RequestSignatureInterceptor requestSignatureInterceptor;
    private final TenantApiKeyInterceptor tenantApiKeyInterceptor;
    private final TenantRateLimiter tenantRateLimiter;

    /**
     * CORS allowed origins, externalized via {@code nexus.cors.allowed-origins} property
     * (REQ-15 安全加固：禁止硬编码 "*"，避免任意跨域请求)。
     * Comma-separated list of origins; default to the production explorer domain so
     * that an unset property does not silently open CORS to everyone.
     */
    @Value("${nexus.cors.allowed-origins:https://explorer.nexuschain.io}")
    private String[] corsAllowedOrigins;

    // RateLimiter (Redis-backed, prod profile) is optional: when no profile supplies one
    // (e.g. plain dev run without Redis), rate limiting is disabled rather than failing
    // startup. Ensure the Redis-backed rate limiter is wired in every profile that
    // needs throttling.
    public WebConfig(ApiKeyInterceptor apiKeyInterceptor, RateLimiter rateLimiter,
                     ApiVersionInterceptor apiVersionInterceptor,
                     RequestSignatureInterceptor requestSignatureInterceptor,
                     TenantApiKeyInterceptor tenantApiKeyInterceptor,
                     TenantRateLimiter tenantRateLimiter) {
        this.apiKeyInterceptor = apiKeyInterceptor;
        this.rateLimiter = rateLimiter;
        this.apiVersionInterceptor = apiVersionInterceptor;
        this.requestSignatureInterceptor = requestSignatureInterceptor;
        this.tenantApiKeyInterceptor = tenantApiKeyInterceptor;
        this.tenantRateLimiter = tenantRateLimiter;
        if (rateLimiter == null) {
            log.warn("No RateLimiter bean present - API rate limiting is DISABLED. "
                    + "Wire the Redis-backed RateLimiter (prod profile) to enable throttling.");
        }
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOrigins(corsAllowedOrigins)
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*");
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // API version negotiation (first in chain) — ApiVersionFilter 已在 Filter 链最早期
        // 完成版本解析与 Deprecation 头注入；保留旧 Interceptor 以兼容既有调用方
        registry.addInterceptor(apiVersionInterceptor)
                .addPathPatterns("/api/**");

        // Rate limiting applies to all API paths. Backed by the Redis RateLimiter
        // (the single rate-limiting implementation); falls through when absent.
        if (rateLimiter != null) {
            registry.addInterceptor(new RateLimitAdapter(rateLimiter))
                    // /api/reconciliation/** 是既定保留的非 v1 路径（JWT 鉴权，
                    // 见 README「不动项」），此前完全不在限流范围内；
                    // 补上以对齐"所有 API 路径限流"的设计意图
                    //（限流键取 API Key 头，缺失时回退来源 IP）。
                    .addPathPatterns("/api/v1/**", "/api/v2/**", "/api/reconciliation/**");
        }

        registry.addInterceptor(apiKeyInterceptor)
                .addPathPatterns("/api/v1/**", "/api/v2/**")
                // Public paths: no auth required
                // P0-1 安全加固：移除 /api/v{1,2}/merchants/** 排除，商户管理端点
                // 必须受 API key 拦截器保护；写端点另加 @PreAuthorize("hasRole('ADMIN')")
                // 例外：register 是入驻入口，保留公开（否则首个商户无法引导）；
                // verify / api-keys 等管理端点由 @PreAuthorize("hasRole('ADMIN')") 鉴权，
                // 不应受商户 API Key 拦截器保护（管理员无商户 API Key）。
                .excludePathPatterns(
                        "/api/v1/checkout/**",       // Cashier page APIs (payer-facing)
                        // 支付渠道异步回调由控制器内的渠道签名/解密校验保护（微信 RSA+APIv3、
                        // 支付宝 RSA2），不能要求商户 API Key；此前遗漏导致真实回调恒 401。
                        "/api/v1/callbacks/**",
                        // 扫码支付的公开两段：解析二维码内容、付款人发起 PAY。
                        // /generate 与 /collect 是商户动作，仍留在此拦截器保护下。
                        "/api/v1/qr/parse",
                        "/api/v1/qr/pay",
                        // 仅链事件接收端点（POST /api/v1/webhooks/chain-events，验签保护）公开；
                        // 投递管理端点已迁至 /api/v1/webhook-admin/**（Top3 鉴权修正
                        // 2026-09-10），随 /api/v1/** 模式进入 ApiKeyInterceptor。
                        "/api/v1/webhooks/**",
                        "/api/v1/merchants/register",// Merchant onboarding (public)
                        "/api/v2/merchants/register",// Merchant onboarding (public, v2)
                        "/api/v1/merchants/*/verify",   // Admin-only: @PreAuthorize("hasRole('ADMIN')")
                        "/api/v1/merchants/*/api-keys", // Admin-only: @PreAuthorize("hasRole('ADMIN')")
                        "/api/v2/merchants/*/verify",   // Admin-only: @PreAuthorize("hasRole('ADMIN')")
                        "/api/v2/merchants/*/api-keys", // Admin-only: @PreAuthorize("hasRole('ADMIN')")
                        // 风控联动 + 大额审核（同上面 admin-only 的形状）：这些是**管理员动作**，
                        // 鉴权靠 JWT + 方法级 hasRole('ADMIN')。此前未排除，于是被两头卡死：
                        //   · 管理员只有 JWT、没有商户 API Key ⇒ ApiKeyInterceptor 直接 401
                        //     （实测 /freeze 与 /interceptions/{id}/approve 都回
                        //      {"code":40100,"message":"Missing API key} ⇒ approve/reject 恒不可用）；
                        //   · 能带商户 API Key 进来的是商户自己，而类级只要求 ADMIN 或 MERCHANT，
                        //     控制器又把目标商户取自调用方 Key ⇒ 商户可对自己的账户走
                        //     freeze/unfreeze/status-change（executeUnfreeze 是真动钱 FROZEN→BALANCE）。
                        // 只读端点 GET /interceptions 仍留在拦截器内，商户照常只看自己那份。
                        "/api/v1/risk/link/freeze",
                        "/api/v1/risk/link/unfreeze",
                        "/api/v1/risk/link/status-change",
                        "/api/v1/risk/link/interceptions/*/approve",
                        "/api/v1/risk/link/interceptions/*/reject",
                        // 签名审批决策（#50 收口）：运维用离线签发的 JWT 调用，没有商户
                        // API Key。鉴权在两层：网关方法级 hasRole('ADMIN') + 下游
                        // signing-service 的角色与审批人白名单，故此处只放行进 JWT 链。
                        "/api/v1/signing/approvals/**",
                        // R1 退款管理员通道：管理员只有 JWT、没有商户 API Key，
                        // 审批/执行端点必须放行到 Spring Security 的 ROLE_ADMIN 判定。
                        // 商户路径仍经商户拦截器（本排除仅针对方法体自行判定身份的
                        // 两条管理员入口；发起退款 POST /api/v1/refunds 不变）。
                        "/api/v1/refunds/approve",
                        "/api/v1/refunds/*/execute",
                        // 服务间链上执行入口：调用方是 wallet-service（共享 JWT），
                        // 没有商户 API Key。鉴权在方法安全层 ROLE_SERVICE/ROLE_ADMIN，
                        // 绝不能因商户 API Key 放行而把平台热钱包执行能力暴露给商户。
                        "/api/v1/execution/**",
                        // Webhook 投递管理/重放是跨租户运维面，只允许 ROLE_ADMIN JWT；
                        // 不能因商户 API Key 放行而泄露其他商户回调记录/伪造平台签名。
                        "/api/v1/webhook-admin/**",
                        // 清分人工恢复是跨租户运维动作：只允许 ROLE_ADMIN JWT，
                        // 端点内还有 confirmed+reason+仅 PROCESSING 且已记账的约束。
                        "/api/v1/recovery-admin/**"
                );

        // A2: payment orchestration now requires BOTH merchant API-key auth (above)
        // and a valid HMAC-SHA256 request signature (below).
        // P1-3 安全加固：HMAC 签名拦截器扩展到退款与订单确认端点，防止未签名请求
        // 篡改退款审批或订单状态。
        registry.addInterceptor(requestSignatureInterceptor)
                .addPathPatterns(
                        // v1 资金端点
                        "/api/v1/payments/**", "/api/v1/refunds/**", "/api/v1/orders/**",
                        // 安全修复（2026-10-05）：v2 资金端点此前仅过 ApiKey，缺 HMAC
                        // 签名与防重放。/api/v2/payments/batch（批量建单）与
                        // /api/v2/orders/**（建单 / pay / refund）均为资金写操作，
                        // 必须与 v1 同等要求请求签名。
                        "/api/v2/payments/**", "/api/v2/orders/**")
                // R1：管理员退款审批/执行只带 JWT，无法提供商户 HMAC 签名，
                // 故两条管理员入口从签名链排除（商户路径仍要求签名）。
                .excludePathPatterns(
                        "/api/v1/refunds/approve",
                        "/api/v1/refunds/*/execute");

        // === P4-T6 多租户改造：租户 API Key 鉴权 + 租户级限流 ===
        // 顺序：先鉴权（填充 TenantContext），再限流（按租户配额判定）
        // 排除租户管理 API（admin 鉴权层保护，避免鸡生蛋问题）和公开端点
        registry.addInterceptor(tenantApiKeyInterceptor)
                .addPathPatterns("/api/v1/**", "/api/v2/**")
                .excludePathPatterns(
                        "/api/v1/checkout/**",
                        "/api/v1/callbacks/**",
                        "/api/v1/qr/parse",
                        "/api/v1/qr/pay",
                        "/api/v1/webhooks/**",
                        "/api/v1/merchants/**",
                        "/api/v2/merchants/**",
                        "/api/v2/tenants/**",       // 租户管理 API（admin 鉴权）
                        "/api/v1/execution/**",     // 服务间执行入口（JWT ROLE_SERVICE）
                        "/api/v1/webhook-admin/**"  // 运维投递管理（JWT ROLE_ADMIN）
                );

        registry.addInterceptor(tenantRateLimiter)
                .addPathPatterns("/api/v1/**", "/api/v2/**")
                .excludePathPatterns(
                        "/api/v1/checkout/**",
                        "/api/v1/webhooks/**",
                        "/api/v1/merchants/**",
                        "/api/v2/merchants/**",
                        "/api/v2/tenants/**"
                );
    }

    /**
     * Adapter that routes the Spring interceptor contract to the RateLimiter interface.
     */
    private static class RateLimitAdapter implements org.springframework.web.servlet.HandlerInterceptor {
        private final RateLimiter rateLimiter;

        RateLimitAdapter(RateLimiter rateLimiter) {
            this.rateLimiter = rateLimiter;
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
            // 预检不是业务调用，不消耗配额，也不能因缺少 API Key 被限流挡住。
            if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
                return true;
            }
            String key = request.getHeader("X-NexusChain-ApiKey");
            if (key == null || key.isEmpty()) {
                key = request.getRemoteAddr();
            }
            if (!rateLimiter.tryAcquire(key)) {
                response.setStatus(429);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":42900,\"message\":\"Rate limit exceeded\",\"data\":null}");
                return false;
            }
            return true;
        }
    }
}
