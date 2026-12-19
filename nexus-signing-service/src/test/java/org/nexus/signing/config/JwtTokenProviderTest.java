package org.nexus.signing.config;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JwtTokenProvider} 单元测试（与 gateway 侧同型，批次⑤ P0 加固，2026-10-18）。
 *
 * <p>覆盖：签发→解析往返（subject/roles claim）、require-secret 启动守卫
 * （缺失/弱密钥启动期 fail-fast）、非守卫档位空密钥随机兜底可用。</p>
 */
class JwtTokenProviderTest {

    private JwtTokenProvider provider;
    private String secret;

    @BeforeEach
    void setUp() {
        provider = new JwtTokenProvider();
        // 运行时生成 ≥32 字节测试密钥，避免把任何凭据形态的字面量写入仓库
        secret = "test-" + UUID.randomUUID() + "-" + UUID.randomUUID();
        ReflectionTestUtils.setField(provider, "secret", secret);
        provider.init();
    }

    @Test
    void generateAndParse_shouldRoundTrip() {
        String token = provider.generateToken("gateway", List.of("SIGNING_SERVICE"));

        Claims claims = provider.parseClaims(token);
        assertEquals("gateway", claims.getSubject());
        assertEquals(List.of("SIGNING_SERVICE"), JwtTokenProvider.extractRoles(claims));
        assertEquals(JwtTokenProvider.TOKEN_ISSUER, claims.getIssuer());
        assertEquals(Set.of(JwtTokenProvider.TOKEN_AUDIENCE), claims.getAudience());
        assertTrue(provider.validateToken(token));
    }

    @Test
    void tokenWithoutExpectedIssuerOrAudience_shouldBeRejected() {
        var key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        String legacy = Jwts.builder()
                .subject("gateway")
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        String wrongIssuer = Jwts.builder()
                .subject("gateway")
                .issuer("another-issuer")
                .audience().add(JwtTokenProvider.TOKEN_AUDIENCE).and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        String adminAudience = Jwts.builder()
                .subject("gateway")
                .issuer(JwtTokenProvider.TOKEN_ISSUER)
                .audience().add("nexus-api").and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();

        assertFalse(provider.validateToken(legacy));
        assertFalse(provider.validateToken(wrongIssuer));
        assertFalse(provider.validateToken(adminAudience));
    }

    @Test
    void literalWireContractIsAccepted() {
        var key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        String token = Jwts.builder()
                .subject("nexus-gateway")
                .issuer("nexuschain")
                .audience().add("nexus-internal").and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();

        assertTrue(provider.validateToken(token));
    }

    // --- require-secret 启动守卫（批次⑤ P0 加固，2026-10-18） ---

    @Test
    void requireSecret_true_withoutSecret_failsFastOnInit() {
        JwtTokenProvider strict = new JwtTokenProvider();
        ReflectionTestUtils.setField(strict, "secret", "");
        ReflectionTestUtils.setField(strict, "requireSecret", true);

        IllegalStateException e = assertThrows(IllegalStateException.class, strict::init);
        assertTrue(e.getMessage().contains("require-secret"));
    }

    @Test
    void requireSecret_true_withShortSecret_failsFastOnInit() {
        JwtTokenProvider strict = new JwtTokenProvider();
        ReflectionTestUtils.setField(strict, "secret", "short-secret");
        ReflectionTestUtils.setField(strict, "requireSecret", true);

        IllegalStateException e = assertThrows(IllegalStateException.class, strict::init);
        assertTrue(e.getMessage().contains("32"));
    }

    @Test
    void requireSecret_false_withoutSecret_startsWithRandomKey() {
        // 默认档位（dev / 单测）保持既有行为：告警 + 进程内随机密钥，自签自验可用
        JwtTokenProvider lenientProvider = new JwtTokenProvider();
        ReflectionTestUtils.setField(lenientProvider, "secret", "");

        assertDoesNotThrow(lenientProvider::init);

        String token = lenientProvider.generateToken("svc", List.of("ADMIN"));
        assertTrue(lenientProvider.validateToken(token));
    }
}
