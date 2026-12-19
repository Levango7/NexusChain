package org.nexus.walletsvc.config;

import feign.RequestTemplate;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** wallet 出向 Feign token 必须带 wires 契约的 iss/aud，signing 侧才可接受。 */
class FeignJwtRequestInterceptorTest {

    @Test
    void issuedTokenCarriesIssuerAudienceSubjectAndRoles() {
        String secret = "test-" + UUID.randomUUID() + "-" + UUID.randomUUID();

        FeignJwtRequestInterceptor interceptor = new FeignJwtRequestInterceptor();
        ReflectionTestUtils.setField(interceptor, "secret", secret);
        ReflectionTestUtils.setField(interceptor, "serviceSubject", "nexus-wallet-service");
        ReflectionTestUtils.setField(interceptor, "serviceRoles", "SIGNING_SERVICE");
        ReflectionTestUtils.setField(interceptor, "ttlMillis", 300_000L);
        interceptor.init();

        RequestTemplate template = new RequestTemplate();
        interceptor.apply(template);

        Collection<String> authorization =
                template.headers().get(FeignJwtRequestInterceptor.AUTHORIZATION_HEADER);
        assertEquals(1, authorization.size());
        String token = authorization.iterator().next()
                .substring(FeignJwtRequestInterceptor.BEARER_PREFIX.length());

        // 用 signing-service 的强制校验语义复现解析：iss/aud 任一不匹配都会抛异常
        Claims claims = Jwts.parser()
                .verifyWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)))
                .requireIssuer("nexuschain")
                .requireAudience("nexus-internal")
                .build()
                .parseSignedClaims(token)
                .getPayload();

        assertEquals("nexus-wallet-service", claims.getSubject());
        assertTrue(Arrays.asList(String.valueOf(claims.get("roles")).split(","))
                .contains("SIGNING_SERVICE"));
    }
}
