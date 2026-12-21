package org.nexus.gateway.reconciliation.compensation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;

import java.lang.reflect.Field;
import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * 渠道原路退回服务门禁测试（长款渠道退款 3/3，P0 修复 2026-10-11）。
 *
 * <p>只覆盖**不发起网络请求**的分支：dry-run、渠道缺失、交易号缺失、
 * 支付宝未接入。真实微信 V3 请求路径由「缺 channelType → 抛错」与上层
 * AutoCompensationRealExecTest 的 mock 覆盖，不在单测里发真实请求。</p>
 */
class ChannelRefundServiceTest {

    private ChannelRefundService newService(boolean sandbox) throws Exception {
        ChannelRefundService svc = new ChannelRefundService(mock(RestTemplate.class));
        set(svc, "sandbox", sandbox);
        set(svc, "merchantPrivateKey", sandbox ? "" : "dummy");
        return svc;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    @Test
    @DisplayName("dry-run：不发起真实请求，返回模拟退款单号（可联调）")
    void dryRun_returnsSimulatedRefund() throws Exception {
        ChannelRefundService svc = newService(true);
        String ref = svc.refundByChannelTransaction("WECHAT", "WX_TX_1",
                new BigDecimal("100.00"), new BigDecimal("100.00"), "AUTO_REFUND_1");
        assertEquals("wechat_dryrun_refund_AUTO_REFUND_1", ref);
    }

    @Test
    @DisplayName("fail-closed：渠道归属缺失 → 抛错（不可猜渠道退款）")
    void missingChannelType_failsClosed() throws Exception {
        ChannelRefundService svc = newService(false);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                svc.refundByChannelTransaction(null, "WX_TX_1",
                        new BigDecimal("100.00"), new BigDecimal("100.00"), "R1"));
        assertTrue(ex.getMessage().contains("缺渠道归属"), ex.getMessage());
    }

    @Test
    @DisplayName("fail-closed：渠道交易号缺失 → 抛错（无可退对象）")
    void missingTxId_failsClosed() throws Exception {
        ChannelRefundService svc = newService(false);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                svc.refundByChannelTransaction("WECHAT", "  ",
                        new BigDecimal("100.00"), new BigDecimal("100.00"), "R1"));
        assertTrue(ex.getMessage().contains("渠道交易号"), ex.getMessage());
    }

    @Test
    @DisplayName("fail-closed：支付宝无商户私钥 → 明确报错（不发起未签名请求）")
    void alipayNoPrivateKey_failsClosed() throws Exception {
        ChannelRefundService svc = newService(false);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                svc.refundByChannelTransaction("ALIPAY", "ALI_TX_1",
                        new BigDecimal("100.00"), new BigDecimal("100.00"), "R1"));
        assertTrue(ex.getMessage().contains("私钥"), ex.getMessage());
    }

    @Test
    @DisplayName("支付宝：未配置商户私钥 → fail-closed（不发起未签名请求）")
    void alipay_noPrivateKey_failsClosed() throws Exception {
        ChannelRefundService svc = newService(false);
        // alipayPrivateKey 未设置（默认空）
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                svc.refundByChannelTransaction("ALIPAY", "ALI_TX_1",
                        new BigDecimal("100.00"), new BigDecimal("100.00"), "R1"));
        assertTrue(ex.getMessage().contains("私钥未配置"), ex.getMessage());
    }

    @Test
    @DisplayName("支付宝：渠道大小写不敏感（alipay/ALIPAY 同一路径）")
    void alipay_caseInsensitive() throws Exception {
        ChannelRefundService svc = newService(false);
        // 小写 alipay 应同样走到支付宝分支（同样因缺私钥 fail-closed，但错误信息证明分支命中）
        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                svc.refundByChannelTransaction("alipay", "ALI_TX_1",
                        new BigDecimal("100.00"), new BigDecimal("100.00"), "R1"));
        assertTrue(ex.getMessage().contains("私钥"), ex.getMessage());
    }

    @Test
    @DisplayName("fail-closed：未知渠道类型 → 抛错")
    void unknownChannel_failsClosed() throws Exception {
        ChannelRefundService svc = newService(false);
        assertThrows(IllegalStateException.class, () ->
                svc.refundByChannelTransaction("STRIPE", "S1",
                        new BigDecimal("100.00"), new BigDecimal("100.00"), "R1"));
    }

    // === 微信退款状态解析（V3 契约，2026-12-17 修复 fail-open）===

    @Test
    @DisplayName("微信 V3：status=SUCCESS/PROCESSING 是成功状态")
    void wechatStatus_successAndProcessing() {
        assertEquals("SUCCESS", ChannelRefundService.resolveWechatRefundStatus(
                java.util.Map.of("status", "SUCCESS")));
        assertEquals("PROCESSING", ChannelRefundService.resolveWechatRefundStatus(
                java.util.Map.of("status", "PROCESSING")));
    }

    @Test
    @DisplayName("微信 V3：CLOSED/ABNORMAL 原样返回（由调用方判非成功）")
    void wechatStatus_closedReturnedAsIs() {
        assertEquals("CLOSED", ChannelRefundService.resolveWechatRefundStatus(
                java.util.Map.of("status", "CLOSED")));
        assertEquals("ABNORMAL", ChannelRefundService.resolveWechatRefundStatus(
                java.util.Map.of("status", "ABNORMAL")));
    }

    @Test
    @DisplayName("微信：兼容历史 refund_status 字段；两字段并存时以 V3 status 为准")
    void wechatStatus_legacyFieldCompat() {
        assertEquals("SUCCESS", ChannelRefundService.resolveWechatRefundStatus(
                java.util.Map.of("refund_status", "SUCCESS")));
        assertEquals("CLOSED", ChannelRefundService.resolveWechatRefundStatus(
                java.util.Map.of("status", "CLOSED", "refund_status", "SUCCESS")));
    }

    @Test
    @DisplayName("微信：缺状态字段 → fail-closed（不再默认 SUCCESS）")
    void wechatStatus_missing_failsClosed() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ChannelRefundService.resolveWechatRefundStatus(
                        java.util.Map.of("refund_id", "R-1")));
        assertTrue(ex.getMessage().contains("status"), ex.getMessage());
    }
}
