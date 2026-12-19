package org.nexus.gateway.security;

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
 * {@link JwtTokenProvider} 单元测试。
 *
 * <p>覆盖：签发→解析往返（subject/roles claim）、过期拒绝、篡改拒绝、
 * 非法格式拒绝、角色提取（含空白项清理）、require-secret 启动守卫（批次⑤ P0 加固）。</p>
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
        String token = provider.generateToken("admin-op", List.of("ADMIN", "OPERATOR"));

        Claims claims = provider.parseClaims(token);

        assertEquals("admin-op", claims.getSubject());
        assertEquals(List.of("ADMIN", "OPERATOR"), JwtTokenProvider.extractRoles(claims));
        assertEquals(JwtTokenProvider.TOKEN_ISSUER, claims.getIssuer());
        assertEquals(Set.of(JwtTokenProvider.TOKEN_AUDIENCE), claims.getAudience());
        assertTrue(provider.validateToken(token));
    }

    @Test
    void tokenWithoutExpectedIssuerOrAudience_shouldBeRejected() {
        // 同一共享密钥签出的旧 token / 跨域 token 也必须被拒绝
        var key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        String legacy = Jwts.builder()
                .subject("admin-op")
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        String wrongAudience = Jwts.builder()
                .subject("admin-op")
                .issuer(JwtTokenProvider.TOKEN_ISSUER)
                .audience().add("other-service").and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        String wrongIssuer = Jwts.builder()
                .subject("admin-op")
                .issuer("another-issuer")
                .audience().add(JwtTokenProvider.TOKEN_AUDIENCE).and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();

        assertFalse(provider.validateToken(legacy));
        assertFalse(provider.validateToken(wrongAudience));
        assertFalse(provider.validateToken(wrongIssuer));
    }

    @Test
    void internalServiceAudienceIsAcceptedForServiceCalls() {
        // wallet 的执行入口调用使用 aud=nexus-internal；gateway 作为服务入口必须接受
        var key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        String token = Jwts.builder()
                .subject("wallet-service")
                .issuer(JwtTokenProvider.TOKEN_ISSUER)
                .audience().add(JwtTokenProvider.INTERNAL_AUDIENCE).and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();

        assertTrue(provider.validateToken(token));
    }

    @Test
    void literalWireContractIsAccepted() {
        // 钉死跨服务 wire 契约字面量，防止本模块常量漂移后"自签自验"仍假绿
        var key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        String token = Jwts.builder()
                .subject("admin-op")
                .issuer("nexuschain")
                .audience().add("nexus-api").and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        String internal = Jwts.builder()
                .subject("wallet-service")
                .issuer("nexuschain")
                .audience().add("nexus-internal").and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();

        assertTrue(provider.validateToken(token));
        assertTrue(provider.validateToken(internal));
    }

    @Test
    void expiredToken_shouldBeRejected() throws InterruptedException {
        // TTL 极短：签发后立即过期
        String token = provider.generateToken("admin-op", List.of("ADMIN"), 1L);
        Thread.sleep(50L);

        assertFalse(provider.validateToken(token));
        assertThrows(io.jsonwebtoken.ExpiredJwtException.class,
                () -> provider.parseClaims(token));
    }

    @Test
    void tamperedToken_shouldBeRejected() {
        String token = provider.generateToken("admin-op", List.of("ADMIN"));

        // 篡改 payload（伪造角色）
        String[] parts = token.split("\\.");
        String forged = parts[0] + "." + "tamperedPayload" + "." + parts[2];

        assertFalse(provider.validateToken(forged));
    }

    @Test
    void malformedToken_shouldBeRejected() {
        assertFalse(provider.validateToken("not-a-jwt"));
        // jjwt 对非 JWT 结构抛 JwtException 子类（MalformedJwtException 等）
        assertThrows(io.jsonwebtoken.JwtException.class,
                () -> provider.parseClaims("not-a-jwt"));
    }

    @Test
    void extractRoles_shouldHandleBlankAndNulls() {
        Claims claims = provider.parseClaims(
                provider.generateToken("s", List.of(" A ", "", "B")));

        assertEquals(List.of("A", "B"), JwtTokenProvider.extractRoles(claims));
    }

    @Test
    void extractRoles_emptyRolesClaim_shouldReturnEmpty() {
        // 空 roles 列表 → roles claim 为空串 → 提取为空列表
        String token = provider.generateToken("s", List.of());
        Claims claims = provider.parseClaims(token);

        assertTrue(JwtTokenProvider.extractRoles(claims).isEmpty());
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