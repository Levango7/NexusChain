package org.nexus.gateway.orchestration.connectors;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.nexus.gateway.orchestration.connector.ConnectorHealth;
import org.nexus.gateway.orchestration.connector.ConnectorPaymentRequest;
import org.nexus.gateway.orchestration.connector.ConnectorPaymentResult;
import org.nexus.gateway.orchestration.connector.ConnectorRefundResult;
import org.nexus.gateway.orchestration.connector.PaymentStatus;
import org.nexus.gateway.orchestration.settlement.FinalityPolicy;
import org.nexus.gateway.orchestration.settlement.PspFinalityPolicy;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.lang.reflect.Field;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link AlipayConnector} 单元测试 — Wave 13 Task 8：覆盖 dry-run 模式下的下单、查询、退款，
 * formatAmount 分→元转换，默认沙箱地址，以及 bizContent 序列化行为。
 *
 * <p>real mode 测试使用动态生成的 RSA 密钥对模拟商户私钥。</p>
 */
class AlipayConnectorTest {

    private static String testPrivateKeyBase64;

    @BeforeAll
    static void generateKeyPair() throws Exception {
        KeyPairGenerator keyGen = KeyPairGenerator.getInstance("RSA");
        keyGen.initialize(2048);
        KeyPair keyPair = keyGen.generateKeyPair();
        testPrivateKeyBase64 = Base64.getEncoder().encodeToString(
                keyPair.getPrivate().getEncoded());
    }

    private AlipayConnector newConnector() {
        return new AlipayConnector();
    }

    /** dry-run connector: sandbox=true（无外部 API 调用）。 */
    private AlipayConnector dryRunConnector() throws Exception {
        AlipayConnector c = new AlipayConnector();
        setField(c, "sandbox", true);
        return c;
    }

    private void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private RestTemplate injectRestTemplate(AlipayConnector c) throws Exception {
        RestTemplate rt = mock(RestTemplate.class);
        setField(c, "restTemplate", rt);
        return rt;
    }

    /** 配置为 real 模式：sandbox=false + 真实 RSA 私钥 + **显式生产目标地址** */
    private void setRealMode(AlipayConnector c) throws Exception {
        setField(c, "sandbox", false);
        setField(c, "merchantPrivateKey", testPrivateKeyBase64);
        setField(c, "appId", "test_app");
        // 2026-11-05：目标地址不再有沙箱兜底，"real 模式"必须自带生产网关，
        // 否则交易期校验会按新契约拒绝（那正是要测的行为，见 AlipayTargetAddressFailClosedTest）。
        setField(c, "apiBaseUrl", "https://openapi.alipay.com/gateway.do");
    }

    private ConnectorPaymentRequest sampleRequest() {
        return new ConnectorPaymentRequest("pay_1", 5000L, "CNY", "test");
    }

    // ==================== Dry-run 模式：下单 ====================

    @Test
    @DisplayName("dry-run createPayment：返回 SUCCEEDED")
    void dryRun_createPayment_success() throws Exception {
        ConnectorPaymentResult r = dryRunConnector().createPayment(sampleRequest());
        assertTrue(r.isSuccess());
        assertEquals(PaymentStatus.SUCCEEDED, r.getStatus());
    }

    @Test
    @DisplayName("dry-run createPayment：connectorPaymentId 以 alipay_dryrun_ 前缀")
    void dryRun_createPayment_idFormat() throws Exception {
        ConnectorPaymentResult r = dryRunConnector().createPayment(sampleRequest());
        assertTrue(r.getConnectorPaymentId().startsWith("alipay_dryrun_"));
    }

    @Test
    @DisplayName("dry-run createPayment：返回模拟 qr_code 链接")
    void dryRun_createPayment_qrCode() throws Exception {
        ConnectorPaymentResult r = dryRunConnector().createPayment(sampleRequest());
        assertNotNull(r.getRedirectUrl());
        assertTrue(r.getRedirectUrl().startsWith("https://qr.alipay.com/dryrun_"));
    }

    // ==================== Dry-run 模式：查询 ====================

    @Test
    @DisplayName("dry-run queryPayment：已创建 → SUCCEEDED；未知 → UNKNOWN（三态化）")
    void dryRun_queryPayment_cachedState() throws Exception {
        AlipayConnector c = dryRunConnector();
        ConnectorPaymentResult created = c.createPayment(sampleRequest());
        assertEquals(PaymentStatus.SUCCEEDED, c.queryPayment(created.getConnectorPaymentId()));
        assertEquals(PaymentStatus.UNKNOWN, c.queryPayment("unknown"));
    }

    // ==================== Dry-run 模式：退款 ====================

    @Test
    @DisplayName("dry-run refund：返回 ok，refundId 以 alipay_refund_ 前缀")
    void dryRun_refund_success() throws Exception {
        AlipayConnector c = dryRunConnector();
        ConnectorPaymentResult created = c.createPayment(sampleRequest());
        ConnectorRefundResult r = c.refund(created.getConnectorPaymentId(), 1000L);
        assertTrue(r.isSuccess());
        assertTrue(r.getRefundId().startsWith("alipay_refund_"));
    }

    // ==================== Fail-closed 模式（sandbox=false 且无凭证）====================

    @Test
    @DisplayName("fail-closed createPayment：sandbox=false 且无 app-id/私钥 -> fail（不再静默成功）")
    void failClosed_createPayment_noCredentials() {
        ConnectorPaymentResult r = newConnector().createPayment(sampleRequest());
        assertFalse(r.isSuccess());
        assertNotNull(r.getErrorMessage());
    }

    // ==================== formatAmount 分→元转换 ====================

    @Test
    @DisplayName("formatAmount：100 分 → \"1.00\" 元")
    void formatAmount_100cents() throws Exception {
        AlipayConnector c = newConnector();
        // formatAmount 是 private 方法，通过反射调用
        java.lang.reflect.Method m = AlipayConnector.class.getDeclaredMethod("formatAmount", long.class);
        m.setAccessible(true);
        String result = (String) m.invoke(c, 100L);
        assertEquals("1.00", result);
    }

    @Test
    @DisplayName("formatAmount：5000 分 → \"50.00\" 元")
    void formatAmount_5000cents() throws Exception {
        AlipayConnector c = newConnector();
        java.lang.reflect.Method m = AlipayConnector.class.getDeclaredMethod("formatAmount", long.class);
        m.setAccessible(true);
        String result = (String) m.invoke(c, 5000L);
        assertEquals("50.00", result);
    }

    @Test
    @DisplayName("formatAmount：1 分 → \"0.01\" 元")
    void formatAmount_1cent() throws Exception {
        AlipayConnector c = newConnector();
        java.lang.reflect.Method m = AlipayConnector.class.getDeclaredMethod("formatAmount", long.class);
        m.setAccessible(true);
        String result = (String) m.invoke(c, 1L);
        assertEquals("0.01", result);
    }

    @Test
    @DisplayName("formatAmount：0 分 → \"0.00\" 元")
    void formatAmount_0cents() throws Exception {
        AlipayConnector c = newConnector();
        java.lang.reflect.Method m = AlipayConnector.class.getDeclaredMethod("formatAmount", long.class);
        m.setAccessible(true);
        String result = (String) m.invoke(c, 0L);
        assertEquals("0.00", result);
    }

    // ==================== 目标地址：无沙箱兜底（2026-11-05 收紧） ====================

    @Test
    @DisplayName("默认 apiBaseUrl 为空：不再把支付宝公开沙箱域当缺省值")
    void defaultApiBaseUrl_isEmpty_notSandbox() throws Exception {
        AlipayConnector c = newConnector();
        Field f = AlipayConnector.class.getDeclaredField("apiBaseUrl");
        f.setAccessible(true);
        String apiBaseUrl = (String) f.get(c);
        assertEquals("", apiBaseUrl);
        assertFalse(apiBaseUrl.contains("alipaydev.com"),
                "缺省值不得指向第三方公开沙箱域");
    }

    // ==================== Dry-run 模式：bizContent 不调用 ObjectMapper ====================

    @Test
    @DisplayName("dry-run createPayment：不进入真实 API 路径，不调用 ObjectMapper 序列化 bizContent")
    void dryRun_createPayment_noObjectMapperCall() throws Exception {
        // dry-run 模式下 createPayment 直接返回模拟响应，不进入 try 块中的真实 API 路径
        // 因此不会调用 objectMapper.writeValueAsString()
        // 验证方式：dry-run createPayment 不应抛出任何 JsonProcessingException
        AlipayConnector c = dryRunConnector();
        ConnectorPaymentResult r = c.createPayment(sampleRequest());
        assertTrue(r.isSuccess());
        // 如果 ObjectMapper 被调用且出错，会返回 fail 结果
        // dry-run 路径不经过 ObjectMapper，所以一定成功
    }

    // ==================== Dry-run 模式：健康检查 ====================

    @Test
    @DisplayName("dry-run healthCheck：enabled=true → UP")
    void dryRun_healthCheck_up() throws Exception {
        AlipayConnector c = dryRunConnector();
        setField(c, "enabled", true);
        ConnectorHealth h = c.healthCheck();
        assertTrue(h.isHealthy());
        assertEquals(0L, h.getLatencyMs());
    }

    @Test
    @DisplayName("healthCheck：enabled=false → DOWN")
    void healthCheck_disabled() {
        ConnectorHealth h = newConnector().healthCheck();
        assertFalse(h.isHealthy());
    }

    // ==================== 元数据测试 ====================

    @Test
    @DisplayName("getId：返回 'alipay'")
    void getId() {
        assertEquals("alipay", newConnector().getId());
    }

    @Test
    @DisplayName("getType：返回 'http_psp'")
    void getType() {
        assertEquals("http_psp", newConnector().getType());
    }

    @Test
    @DisplayName("getDisplayName：返回 'Alipay (当面付/网页支付)'")
    void getDisplayName() {
        assertEquals("Alipay (当面付/网页支付)", newConnector().getDisplayName());
    }

    @Test
    @DisplayName("feeBasisPoints：返回 38")
    void feeBasisPoints() {
        assertEquals(38, newConnector().feeBasisPoints());
    }

    @Test
    @DisplayName("supportedCurrencies：返回 Set.of('CNY')")
    void supportedCurrencies() {
        assertEquals(Set.of("CNY"), newConnector().supportedCurrencies());
    }

    @Test
    @DisplayName("getFinalityPolicy：返回 PspFinalityPolicy 实例")
    void getFinalityPolicy() {
        FinalityPolicy policy = newConnector().getFinalityPolicy();
        assertNotNull(policy);
        assertInstanceOf(PspFinalityPolicy.class, policy);
    }

    @Test
    @DisplayName("isActive：enabled=false → false")
    void isActive_disabled() {
        assertFalse(newConnector().isActive());
    }

    // ==================== Real 模式：状态映射 ====================

    @Test
    @DisplayName("状态映射：TRADE_SUCCESS → SUCCEEDED")
    void mapStatus_tradeSuccess() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);

        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(
                        Map.of("trade_no", "t1", "trade_status", "TRADE_SUCCESS", "qr_code", "https://qr.example.com"),
                        HttpStatus.OK));

        ConnectorPaymentResult r = c.createPayment(sampleRequest());
        assertEquals(PaymentStatus.SUCCEEDED, r.getStatus());
    }

    @Test
    @DisplayName("状态映射：WAIT_BUYER_PAY → PROCESSING")
    void mapStatus_waitBuyerPay() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);

        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(
                        Map.of("trade_no", "t2", "trade_status", "WAIT_BUYER_PAY"),
                        HttpStatus.OK));

        assertEquals(PaymentStatus.PROCESSING, c.createPayment(sampleRequest()).getStatus());
    }

    @Test
    @DisplayName("状态映射：未知状态 → UNKNOWN（三态化，不落 FAILED）")
    void mapStatus_unknown() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);

        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(
                        Map.of("trade_no", "t5", "trade_status", "UNKNOWN_STATUS"),
                        HttpStatus.OK));

        // 2xx 但未识别状态串：不再落 FAILED（可能已受理），三态化为 UNKNOWN
        assertEquals(PaymentStatus.UNKNOWN, c.createPayment(sampleRequest()).getStatus());
    }

    // ==================== Real 模式：查询 ====================

    @Test
    @DisplayName("real queryPayment：TRADE_SUCCESS → SUCCEEDED")
    void real_queryPayment_success() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);

        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(
                        Map.of("trade_status", "TRADE_SUCCESS"),
                        HttpStatus.OK));

        assertEquals(PaymentStatus.SUCCEEDED, c.queryPayment("t1"));
    }

    @Test
    @DisplayName("real queryPayment：异常 → 回退 localState UNKNOWN（三态化，不落 FAILED）")
    void real_queryPayment_exception() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);

        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new RuntimeException("network error"));

        assertEquals(PaymentStatus.UNKNOWN, c.queryPayment("unknown_id"));
    }

    // ==================== Real 模式：退款 ====================

    @Test
    @DisplayName("real refund：fund_change=Y → ok")
    void real_refund_success() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);

        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(
                        Map.of("fund_change", "Y"),
                        HttpStatus.OK));

        ConnectorRefundResult r = c.refund("t1", 1000L);
        assertTrue(r.isSuccess());
    }

    @Test
    @DisplayName("real refund：全额退款也发送稳定 out_request_no")
    @SuppressWarnings("unchecked")
    void real_refund_includesStableOutRequestNo() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);
        ArgumentCaptor<HttpEntity> req = ArgumentCaptor.forClass(HttpEntity.class);
        when(rt.postForEntity(anyString(), req.capture(), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(
                        Map.of("fund_change", "Y"), HttpStatus.OK));

        ConnectorRefundResult first = c.refund("t1", 1000L);
        ConnectorRefundResult retry = c.refund("t1", 1000L);

        assertTrue(first.isSuccess());
        assertTrue(retry.isSuccess());
        String body = String.valueOf(req.getAllValues().get(0).getBody());
        assertTrue(body.contains("out_request_no"));
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("out_request_no%22%3A%22([^%]+)%22").matcher(body);
        assertTrue(matcher.find());
        assertTrue(String.valueOf(req.getAllValues().get(1).getBody())
                .contains("out_request_no%22%3A%22" + matcher.group(1) + "%22"));
    }

    @Test
    @DisplayName("real refund：fund_change=N → fail")
    void real_refund_fundChangeN() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);

        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(
                        Map.of("fund_change", "N"),
                        HttpStatus.OK));

        assertFalse(c.refund("t1", 1000L).isSuccess());
    }

    @Test
    @DisplayName("real refund：异常 → fail")
    void real_refund_exception() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);

        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenThrow(new RuntimeException("network error"));

        assertFalse(c.refund("t1", 1000L).isSuccess());
    }

    // ==================== Dry-run 模式：关单 ====================

    @Test
    @DisplayName("dry-run closePayment：返回 true 并设置 CANCELLED")
    void dryRun_closePayment() throws Exception {
        AlipayConnector c = dryRunConnector();
        ConnectorPaymentResult created = c.createPayment(sampleRequest());
        boolean closed = c.closePayment(created.getConnectorPaymentId());
        assertTrue(closed);
        assertEquals(PaymentStatus.CANCELLED, c.queryPayment(created.getConnectorPaymentId()));
    }

    @Test
    @DisplayName("real create：解析 alipay_trade_precreate_response 嵌套响应，并以 out_trade_no 供后续查询")
    void real_create_unwrapsNestedResponseAndKeepsOutTradeNo() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);
        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(Map.of(
                        "alipay_trade_precreate_response", Map.of(
                                "code", "10000",
                                "msg", "Success",
                                "out_trade_no", "pay_1",
                                "qr_code", "https://qr.alipay.com/bax-real"),
                        "sign", "ignored"), HttpStatus.OK));

        ConnectorPaymentResult result = c.createPayment(sampleRequest());

        assertTrue(result.isSuccess());
        assertEquals(PaymentStatus.PROCESSING, result.getStatus());
        assertEquals("pay_1", result.getConnectorPaymentId());
        assertEquals("https://qr.alipay.com/bax-real", result.getRedirectUrl());
    }

    @Test
    @DisplayName("real query/refund：解析嵌套响应，业务 code!=10000 时 fail-closed")
    void real_nestedQueryAndRefundResponses() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);
        when(rt.postForEntity(anyString(), any(HttpEntity.class), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(Map.of(
                        "alipay_trade_query_response", Map.of(
                                "code", "10000", "trade_status", "TRADE_SUCCESS")), HttpStatus.OK))
                .thenReturn(new ResponseEntity<>(Map.of(
                        "alipay_trade_refund_response", Map.of(
                                "code", "10000", "fund_change", "Y")), HttpStatus.OK))
                .thenReturn(new ResponseEntity<>(Map.of(
                        "alipay_trade_refund_response", Map.of(
                                "code", "40004", "sub_code", "ACQ.TRADE_NOT_EXIST",
                                "sub_msg", "trade not exist")), HttpStatus.OK));

        assertEquals(PaymentStatus.SUCCEEDED, c.queryPayment("t1"));
        assertTrue(c.refund("t1", 1000L).isSuccess());
        ConnectorRefundResult rejected = c.refund("t1", 1000L);
        assertFalse(rejected.isSuccess());
        assertTrue(rejected.getErrorMessage().contains("40004"));
    }

    @Test
    @DisplayName("real refundWithKey：部分退款携带 out_request_no，refundId 绑定退款请求")
    @SuppressWarnings("unchecked")
    void real_refundWithKeyIncludesOutRequestNo() throws Exception {
        AlipayConnector c = newConnector();
        setRealMode(c);
        RestTemplate rt = injectRestTemplate(c);
        ArgumentCaptor<HttpEntity> req = ArgumentCaptor.forClass(HttpEntity.class);
        when(rt.postForEntity(anyString(), req.capture(), eq(Map.class)))
                .thenReturn(new ResponseEntity<>(Map.of(
                        "alipay_trade_refund_response", Map.of(
                                "code", "10000", "fund_change", "Y")), HttpStatus.OK));

        ConnectorRefundResult result = c.refundWithKey("t1", 3000L, "rf_partial_1");

        assertTrue(result.isSuccess());
        assertEquals("alipay_refund_rf_partial_1", result.getRefundId());
        String body = String.valueOf(req.getValue().getBody());
        assertTrue(body.contains("out_request_no"));
        assertTrue(body.contains("rf_partial_1"));
    }
}
