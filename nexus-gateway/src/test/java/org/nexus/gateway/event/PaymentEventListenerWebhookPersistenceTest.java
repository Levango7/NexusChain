package org.nexus.gateway.event;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.gateway.config.GatewayConfig;
import org.nexus.gateway.model.FinalityStatus;
import org.nexus.gateway.model.PaymentOrder;
import org.nexus.gateway.orchestration.webhook.WebhookDeliveryService;
import org.nexus.gateway.repository.PaymentOrderRepository;
import org.nexus.gateway.webhook.WebhookUrlValidator;
import org.springframework.web.client.RestTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * R9 守护测试：订单/退款通知必须交给 {@link WebhookDeliveryService} 做持久化投递，
 * {@code PaymentEventListener} 自身不得再发起 HTTP 调用或内存递归重试。
 */
@ExtendWith(MockitoExtension.class)
class PaymentEventListenerWebhookPersistenceTest {

    private static final Long ORDER_ID = 1001L;
    private static final Long MERCHANT_ID = 42L;
    private static final String ORDER_NO = "ORD-1001";
    private static final String MERCHANT_NOTIFY_URL = "https://merchant.example.com/webhook";
    private static final String FALLBACK_CALLBACK_URL = "https://ops.example.com/fallback";

    @Mock
    private WebhookDeliveryService webhookDeliveryService;
    @Mock
    private PaymentOrderRepository orderRepository;
    @Mock
    private WebhookUrlValidator urlValidator;

    private GatewayConfig gatewayConfig;

    @BeforeEach
    void setUp() {
        gatewayConfig = new GatewayConfig();
        gatewayConfig.getWebhook().setCallbackUrl(FALLBACK_CALLBACK_URL);
    }

    private PaymentEventListener listener(String finalityThreshold) {
        return new PaymentEventListener(gatewayConfig, orderRepository, urlValidator,
                null, null, finalityThreshold, webhookDeliveryService);
    }

    private void givenOrderNotifyUrl() {
        PaymentOrder order = new PaymentOrder();
        order.setNotifyUrl(MERCHANT_NOTIFY_URL);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));
    }

    @Test
    @DisplayName("支付确认：委托 deliver 投递，paymentId 取 orderId，不再自行发起 HTTP")
    @SuppressWarnings("unchecked")
    void paymentConfirmedDelegatesToPersistentDelivery() {
        givenOrderNotifyUrl();
        PaymentEventListener listener = listener("OPTIMISTIC");

        listener.onPaymentConfirmed(new PaymentConfirmedEvent(
                this, ORDER_ID, ORDER_NO, MERCHANT_ID,
                "0xabc", "0xpayer", "12.5", FinalityStatus.OPTIMISTIC));

        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(webhookDeliveryService).enqueue(
                eq(String.valueOf(ORDER_ID)), eq(MERCHANT_ID), eq(MERCHANT_NOTIFY_URL),
                payloadCaptor.capture(), eq("PAYMENT_CONFIRMED"));


        Map<String, Object> payload = payloadCaptor.getValue();
        assertThat(payload.get("orderNo")).isEqualTo(ORDER_NO);
        assertThat(payload.get("finalityStatus")).isEqualTo("OPTIMISTIC");
    }

    @Test
    @DisplayName("退款完成：paymentId 取 refundNo")
    void refundCompletedUsesRefundNoAsPaymentId() {
        givenOrderNotifyUrl();
        PaymentEventListener listener = listener("OPTIMISTIC");

        listener.onRefundCompleted(new RefundCompletedEvent(
                this, ORDER_ID, ORDER_NO, MERCHANT_ID, "RF-9001", "5.0", "0xdef"));

        verify(webhookDeliveryService).enqueue(
                eq("RF-9001"), eq(MERCHANT_ID), eq(MERCHANT_NOTIFY_URL), any(), eq("REFUND_COMPLETED"));
    }

    @Test
    @DisplayName("退款完成：refundNo 为空时回退 orderId 字符串")
    void refundCompletedFallsBackToOrderIdWhenRefundNoMissing() {
        givenOrderNotifyUrl();
        PaymentEventListener listener = listener("OPTIMISTIC");

        listener.onRefundCompleted(new RefundCompletedEvent(
                this, ORDER_ID, ORDER_NO, MERCHANT_ID, null, "5.0", "0xdef"));

        verify(webhookDeliveryService).enqueue(
                eq(String.valueOf(ORDER_ID)), eq(MERCHANT_ID), eq(MERCHANT_NOTIFY_URL),
                any(), eq("REFUND_COMPLETED"));
    }

    @Test
    @DisplayName("finality 低于阈值：抑制投递，不调用 deliver")
    void finalityBelowThresholdSkipsDelivery() {

        PaymentEventListener listener = listener("FINALIZED");

        listener.onPaymentConfirmed(new PaymentConfirmedEvent(
                this, ORDER_ID, ORDER_NO, MERCHANT_ID,
                "0xabc", "0xpayer", "12.5", FinalityStatus.OPTIMISTIC));

        verifyNoInteractions(webhookDeliveryService);
    }

    @Test
    @DisplayName("兼容构造器（三参）可用：无订单 notifyUrl 时回退配置的 callback-url")
    void legacyConstructorUsesConfiguredCallbackUrl() {
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty());
        PaymentEventListener listener = new PaymentEventListener(gatewayConfig, orderRepository,
                webhookDeliveryService);

        listener.onRefundCompleted(new RefundCompletedEvent(
                this, ORDER_ID, ORDER_NO, MERCHANT_ID, "RF-9002", "5.0", "0xdef"));

        verify(webhookDeliveryService).enqueue(
                eq("RF-9002"), eq(MERCHANT_ID), eq(FALLBACK_CALLBACK_URL), any(), eq("REFUND_COMPLETED"));
    }

    @Test
    @DisplayName("不再保留内存递归重试：无 retryWebhook/签名方法，且不持有 RestTemplate")
    void noInMemoryRecursiveRetryRemains() {
        String[] removedMethods = {"retryWebhook", "computeSignature", "canonicalV2",
                "appendField", "canonicalize"};
        for (String name : removedMethods) {
            assertThat(Arrays.stream(PaymentEventListener.class.getDeclaredMethods())
                    .map(Method::getName))
                    .as("PaymentEventListener 不应再包含 %s（HTTP/签名/重试已下沉到 WebhookDeliveryService）", name)
                    .doesNotContain(name);
        }

        assertThat(Arrays.stream(PaymentEventListener.class.getDeclaredFields())
                .map(Field::getType))
                .as("PaymentEventListener 不应再持有 RestTemplate（不得自行发起 HTTP 调用）")
                .doesNotContain(RestTemplate.class);
    }
}