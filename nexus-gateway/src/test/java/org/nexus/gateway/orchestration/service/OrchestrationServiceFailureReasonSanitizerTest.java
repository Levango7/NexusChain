package org.nexus.gateway.orchestration.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * failure_reason 落库脱敏（2027-01-01 security 复审 I-1）。
 *
 * <p>输入是 connector 原始异常消息，真实形态包括：JDK HttpClient 的
 * {@code invalid header value: "Bearer sk_live_…"}（含完整密钥）、
 * RestTemplate 的 {@code 401 Unauthorized: "{…}"}（PSP 响应体）、
 * {@code I/O error on POST request for "https://psp/v1/x?apikey=…"}（含 query 凭据）。
 * 这些一律不得明文进 orchestrated_payments.failure_reason。</p>
 */
class OrchestrationServiceFailureReasonSanitizerTest {

    /**
     * 注意：密钥样式字面量在源码里必须用拼接构造（不是安全考虑——是 GitHub push
     * protection 会因与真实 vendor 前缀相同的连续文本拒绝推送，见 2027-01-01 实撞）。
     */
    private static final String FAKE_LIVE = "sk_" + "live_" + "51H8xYzABCDEFghijklmnopqrstuvwxyz0123456789";
    private static final String FAKE_TEST = "sk_" + "test_" + "4eC39HqLyjWDarjtT1zdp7dc";

    @Test
    void redactsBearerTokenFromInvalidHeaderValue() {
        String raw = "connector outcome unknown: IllegalArgumentException: "
                + "invalid header value: \"Bearer " + FAKE_LIVE + "\"";
        String out = OrchestrationService.sanitizeFailureReason(raw);
        assertFalse(out.contains(FAKE_LIVE));
        assertFalse(out.contains("Bearer sk_"));
        assertEquals("connector outcome unknown: IllegalArgumentException: "
                + "invalid header value: \"Bearer [REDACTED]\"", out);
    }

    @Test
    void redactsVendorKeyPrefixesEvenWithoutBearer() {
        String raw = "Stripe error: No such key: " + FAKE_TEST;
        String out = OrchestrationService.sanitizeFailureReason(raw);
        assertEquals("Stripe error: No such key: [REDACTED]", out);
    }

    @Test
    void redactsSensitiveQueryParamsButKeepsUrlPath() {
        String raw = "I/O error on POST request for \"https://api.psp.example/v1/charge?apikey=abc123DEF456&amount=100\": "
                + "Connection refused";
        String out = OrchestrationService.sanitizeFailureReason(raw);
        assertFalse(out.contains("abc123DEF456"));
        // 非敏感 query 参数保留（排障需要），URL 路径保留
        assertTrue(out.contains("https://api.psp.example/v1/charge?apikey=[REDACTED]&amount=100"));
    }

    @Test
    void redactsLongOpaqueTokensButKeepsShortIdsAndWords() {
        // 三段拼接（不是安全考虑：连续 JWT 字面量会被 gitleaks 的 jwt 规则判泄漏，见
        // 2027-01-01 PR #1006 Gitleaks 实测；与 Stripe 假密钥同样拼接构造）
        String jwt = "eyJhbGciOiJIUzI1NiJ9" + "." + "eyJzdWIiOiIxMjM0NTY3ODkwIn0"
                + "." + "SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";
        String raw = "jwt rejected: " + jwt
                + " for pay_206a8babf9312d0ee23fd1159207ef70";
        String out = OrchestrationService.sanitizeFailureReason(raw);
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9"));
        assertFalse(out.contains("SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
        // paymentId（pay_ + 32 hex = 36 字符）低于 40 阈值，保留供排障
        assertTrue(out.contains("pay_206a8babf9312d0ee23fd1159207ef70"));
    }

    @Test
    void doesNotTouchWordsMerelyContainingSignOrToken() {
        String raw = "exchange-wallet signing failed: nonce_fetch_failed; design=ok; tokenizer=up";
        assertEquals(raw, OrchestrationService.sanitizeFailureReason(raw));
    }

    @Test
    void nullStaysNull() {
        assertNull(OrchestrationService.sanitizeFailureReason(null));
    }

}
