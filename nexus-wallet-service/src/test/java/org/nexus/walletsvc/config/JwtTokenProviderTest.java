package org.nexus.walletsvc.config;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** wallet-service JWT 签发/校验：强制 issuer + audience，旧 token 与跨域 token 拒绝。 */
class JwtTokenProviderTest {

    private String secret;

    private JwtTokenProvider provider;

    @BeforeEach
    void setUp() {
        // 运行时生成 ≥32 字节测试密钥，避免把任何凭据形态的字面量写入仓库
        secret = "test-" + UUID.randomUUID() + "-" + UUID.randomUUID();
        provider = new JwtTokenProvider();
        ReflectionTestUtils.setField(provider, "secret", secret);
        provider.init();
    }

    @Test
    void roundTripCarriesIssuerAudienceAndRoles() {
        String token = provider.generateToken("nexus-gateway", List.of("SIGNER"));

        Claims claims = provider.parseClaims(token);
        assertEquals("nexus-gateway", claims.getSubject());
        assertEquals(JwtTokenProvider.TOKEN_ISSUER, claims.getIssuer());
        assertEquals(Set.of(JwtTokenProvider.TOKEN_AUDIENCE), claims.getAudience());
        assertEquals(List.of("SIGNER"), JwtTokenProvider.extractRoles(claims));
        assertTrue(provider.validateToken(token));
    }

    @Test
    void legacyOrCrossAudienceTokenIsRejected() {
        var key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        String legacy = Jwts.builder()
                .subject("nexus-gateway")
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        String wrongAudience = Jwts.builder()
                .subject("nexus-gateway")
                .issuer(JwtTokenProvider.TOKEN_ISSUER)
                .audience().add("other-service").and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        String adminAudience = Jwts.builder()
                .subject("nexus-gateway")
                .issuer(JwtTokenProvider.TOKEN_ISSUER)
                .audience().add("nexus-api").and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        String wrongIssuer = Jwts.builder()
                .subject("nexus-gateway")
                .issuer("another-issuer")
                .audience().add(JwtTokenProvider.TOKEN_AUDIENCE).and()
                .signWith(key, Jwts.SIG.HS256)
                .compact();

        assertFalse(provider.validateToken(legacy));
        assertFalse(provider.validateToken(wrongAudience));
        assertFalse(provider.validateToken(adminAudience));
        assertFalse(provider.validateToken(wrongIssuer));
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

    @Test
    void requireSecretTrueWithoutSecretFailsFast() {
        JwtTokenProvider strict = new JwtTokenProvider();
        ReflectionTestUtils.setField(strict, "secret", "");
        ReflectionTestUtils.setField(strict, "requireSecret", true);

        IllegalStateException e = assertThrows(IllegalStateException.class, strict::init);
        assertTrue(e.getMessage().contains("require-secret"));
    }

    @Test
    void requireSecretTrueWithShortSecretFailsFast() {
        JwtTokenProvider strict = new JwtTokenProvider();
        ReflectionTestUtils.setField(strict, "secret", "short-secret");
        ReflectionTestUtils.setField(strict, "requireSecret", true);

        IllegalStateException e = assertThrows(IllegalStateException.class, strict::init);
        assertTrue(e.getMessage().contains("32"));
    }

    @Test
    void requireSecretFalseWithoutSecretStartsWithRandomKey() {
        JwtTokenProvider lenientProvider = new JwtTokenProvider();
        ReflectionTestUtils.setField(lenientProvider, "secret", "");

        lenientProvider.init();
        String token = lenientProvider.generateToken("svc", List.of("ADMIN"));
        assertTrue(lenientProvider.validateToken(token));
    }
}
