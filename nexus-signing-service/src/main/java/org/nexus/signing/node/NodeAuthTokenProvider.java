package org.nexus.signing.node;

import io.jsonwebtoken.Jwts;
import jakarta.annotation.PostConstruct;
import jakarta.xml.bind.DatatypeConverter;
import java.util.Date;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 链节点 RPC 的 {@code token} 请求头提供器。
 *
 * <p><b>为什么需要</b>（2026-12-18 真实链联调）：nexus-core 默认
 * {@code nexus.localonly=true}，其 {@code LocalRpcInterceptor} 对除白名单外的
 * 所有路径要求 {@code token} 头，且用 core 的 {@code JWTUtil.parseJWT} 验签。
 * signing 的 {@code NodeController} 此前不发该头，按默认配置部署时
 * {@code /sendNonce}、{@code /sendTransaction}、{@code /transactionConfirmed}
 * 全部 401，提现无法上链。联调当时只能用 {@code --nexus.localonly=false} 绕过，
 * 那等于关掉 core 的本地防护；本类改为签发 token，保留该防护。</p>
 *
 * <p><b>算法必须与 core 的 {@code org.nexus.util.JWTUtil} 完全一致</b>：
 * 密钥 = Base64 解码(appId + appSecret) 并右侧补零到 32 字节，HS256；
 * claims 固定 id=1 / sub=JWTToken / iss=admin + iat/exp。因此这里刻意复用
 * core 同款的 {@link DatatypeConverter#parseBase64Binary}，而不是换成
 * {@code java.util.Base64}（两者对非字母表字符的宽容度不同，会导致签名对不上）。</p>
 *
 * <p><b>配置</b>：{@code nexus.node.auth.app-id} / {@code app-secret}，
 * 默认回落到环境变量 {@code NEXUS_JWT_APP_ID} / {@code NEXUS_JWT_APP_SECRET}
 * （与 core 用同一份密钥即可，无需额外注入）。两项都为空时保持旧行为
 * （不带 token，仅适用于 core 显式关闭 localonly 的环境），并在启动日志中告警。</p>
 */
@Component
public class NodeAuthTokenProvider {

    private static final Logger log = LoggerFactory.getLogger(NodeAuthTokenProvider.class);

    /** token 有效期：5 分钟。窗口过长会放大密钥轮换后的失效延迟。 */
    private static final long TTL_MS = 5 * 60 * 1000L;
    /** 提前 60s 换新，避免发出刚好在途过期的 token。 */
    private static final long REFRESH_AHEAD_MS = 60 * 1000L;

    /** 与 core JWTUtil 对齐的固定 claims。 */
    private static final String JWT_ID = "1";
    private static final String JWT_ISSUER = "admin";
    private static final String JWT_SUBJECT = "JWTToken";

    @Value("${nexus.node.auth.app-id:${NEXUS_JWT_APP_ID:}}")
    private String appId;

    @Value("${nexus.node.auth.app-secret:${NEXUS_JWT_APP_SECRET:}}")
    private String appSecret;

    private volatile String cachedToken;
    private volatile long cachedExpireAt;

    /** 启动时一次性说明当前模式，避免 401 时还要翻代码猜配置。 */
    @PostConstruct
    void reportMode() {
        if (enabled()) {
            log.info("NodeAuthTokenProvider 启用：signing→core 请求将携带 token（appId 长度={}）",
                    appId.length());
        } else {
            log.warn("NodeAuthTokenProvider 未配置（nexus.node.auth.app-id/app-secret 或 "
                    + "NEXUS_JWT_APP_ID/NEXUS_JWT_APP_SECRET）：请求不带 token，"
                    + "仅当 nexus-core 显式 nexus.localonly=false 时可用");
        }
    }

    /** 是否具备签发条件（两个配置项都非空）。 */
    public boolean enabled() {
        return appId != null && !appId.isEmpty() && appSecret != null && !appSecret.isEmpty();
    }

    /**
     * 返回可直接放进 {@code token} 请求头的 JWT。
     *
     * @return 未配置时返回 {@code null}（调用方按「不带该头」处理）
     */
    public String tokenOrNull() {
        if (!enabled()) {
            return null;
        }
        String cached = cachedToken;
        if (cached != null && System.currentTimeMillis() < cachedExpireAt - REFRESH_AHEAD_MS) {
            return cached;
        }
        synchronized (this) {
            long now = System.currentTimeMillis();
            if (cachedToken != null && now < cachedExpireAt - REFRESH_AHEAD_MS) {
                return cachedToken;
            }
            long expireAt = now + TTL_MS;
            cachedToken = mint(expireAt);
            cachedExpireAt = expireAt;
            return cachedToken;
        }
    }

    /**
     * 按 core JWTUtil 的算法签发。
     *
     * @param expireAtMillis 过期时间戳（毫秒）
     */
    String mint(long expireAtMillis) {
        byte[] keyBytes = DatatypeConverter.parseBase64Binary(appId + appSecret);
        if (keyBytes.length < 32) {
            byte[] padded = new byte[32];
            System.arraycopy(keyBytes, 0, padded, 0, keyBytes.length);
            keyBytes = padded;
        }
        SecretKey signingKey = new SecretKeySpec(keyBytes, "HmacSHA256");
        Date now = new Date();
        return Jwts.builder()
                .id(JWT_ID)
                .issuedAt(now)
                .subject(JWT_SUBJECT)
                .issuer(JWT_ISSUER)
                .expiration(new Date(expireAtMillis))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }
}
