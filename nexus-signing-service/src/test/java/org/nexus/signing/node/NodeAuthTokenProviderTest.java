package org.nexus.signing.node;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import jakarta.xml.bind.DatatypeConverter;
import java.lang.reflect.Field;
import java.util.Date;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link NodeAuthTokenProvider} 的契约测试。
 *
 * <p>核心断言：签出来的 token 必须能被 <b>core 同款算法</b>验签——
 * 密钥 = Base64(appId + appSecret) 补零到 32 字节 + HS256，claims 固定为
 * id=1 / sub=JWTToken / iss=admin。任何一处漂移都会让 core 的
 * {@code LocalRpcInterceptor} 回 401（提现静默失败），所以这里不测「自己签自己验」
 * 之外的实现细节。</p>
 */
class NodeAuthTokenProviderTest {

    private static final String APP_ID = "local-dev-app-id-not-for-production";
    private static final String APP_SECRET = "local-dev-app-secret-not-for-production";

    /** 直接构造并注入字段，避免为测试引入 Spring 上下文。 */
    private static NodeAuthTokenProvider provider(String appId, String appSecret) throws Exception {
        NodeAuthTokenProvider provider = new NodeAuthTokenProvider();
        setField(provider, "appId", appId);
        setField(provider, "appSecret", appSecret);
        return provider;
    }

    private static void setField(Object target, String name, String value) throws Exception {
        Field field = NodeAuthTokenProvider.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    @DisplayName("未配置 app-id/app-secret：不签发，返回 null（保持旧行为，不误加空 header）")
    void returnsNullWhenNotConfigured() throws Exception {
        assertNull(provider("", "").tokenOrNull());
        assertNull(provider(null, null).tokenOrNull());
        assertNull(provider(APP_ID, "").tokenOrNull());
    }

    @Test
    @DisplayName("签发的 JWT 可被 core 同款算法验签：claims 与 exp 均符合 LocalRpcInterceptor 预期")
    void tokenVerifiableWithCoreAlgorithm() throws Exception {
        NodeAuthTokenProvider provider = provider(APP_ID, APP_SECRET);

        String token = provider.tokenOrNull();
        assertNotNull(token);
        assertEquals(3, token.split("\\.").length);

        byte[] keyBytes = DatatypeConverter.parseBase64Binary(APP_ID + APP_SECRET);
        if (keyBytes.length < 32) {
            byte[] padded = new byte[32];
            System.arraycopy(keyBytes, 0, padded, 0, keyBytes.length);
            keyBytes = padded;
        }
        SecretKey key = new SecretKeySpec(keyBytes, "HmacSHA256");

        Claims claims = Jwts.parser().verifyWith(key).build()
                .parseSignedClaims(token).getPayload();

        assertEquals("1", claims.getId());
        assertEquals("JWTToken", claims.getSubject());
        assertEquals("admin", claims.getIssuer());
        assertTrue(claims.getExpiration().after(new Date()), "token 必须尚未过期");
        assertNotNull(claims.getIssuedAt());
    }

    @Test
    @DisplayName("缓存窗口内复用同一 token，避免每次 RPC 都重签")
    void reusesTokenWithinRefreshWindow() throws Exception {
        NodeAuthTokenProvider provider = provider(APP_ID, APP_SECRET);

        String first = provider.tokenOrNull();
        String second = provider.tokenOrNull();

        assertEquals(first, second);
    }
}
