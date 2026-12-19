package org.nexus.gateway.event;

import org.nexus.gateway.account.AccountService;
import org.nexus.gateway.config.GatewayConfig;
import org.nexus.gateway.model.PaymentOrder;
import org.nexus.gateway.orchestration.settlement.FinalityLevelUtils;
import org.nexus.gateway.orchestration.webhook.WebhookDeliveryService;
import org.nexus.gateway.repository.PaymentOrderRepository;
import org.nexus.gateway.webhook.WebhookUrlValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

/**
 * Listens for payment lifecycle events and notifies merchants.
 * Runs asynchronously to avoid blocking the payment confirmation flow.
 *
 * <p>A1 修复（2026-08-31 交付前审计）：投递目标优先取订单持久化的
 * notifyUrl（商户下单时提供的真实回调地址）；无订单级地址时回退配置的
 * callback-url（原行为，内部链事件回环），保持向后兼容。</p>
 *
 * <p>R9（2026-11-24）：回调投递改为委托 {@link WebhookDeliveryService} ——
 * 落库驱动、可重试可重放；本类不再自行发起 HTTP 和内存递归重试。</p>
 */
@Component
public class PaymentEventListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentEventListener.class);

    private final GatewayConfig gatewayConfig;
    private final PaymentOrderRepository orderRepository;
    /**
     * P1（2026-09-17 修复）：商户 notifyUrl 的出站 SSRF 校验器。
     *
     * <p>商户下单时可填任意 notifyUrl，网关会直接对其发起出站请求，
     * 构成 SSRF（探测内网 / 云元数据 169.254.169.254 / 触发内网写操作）。</p>
     */
    private final WebhookUrlValidator urlValidator;
    /** Step 3：Webhook 投递最终性阈值，默认 OPTIMISTIC（向后兼容）。 */
    private final String finalityThreshold;

    /**
     * Wave 10：账户服务 — 支付确认联动余额增加，退款联动余额减少。
     *
     * <p>注入 {@link AccountService}，在监听到 {@link PaymentConfirmedEvent} 时
     * 调用 {@code creditOnPayment()} 增加商户余额，在监听到 {@link RefundCompletedEvent}
     * 时调用 {@code debitOnRefund()} 扣减商户余额。</p>
     */
    private final AccountService accountService;

    /**
     * H-10 修复：事件发布器，用于在账户联动失败时发布 {@link AccountLinkageFailedEvent} 告警事件。
     *
     * <p>联动失败不阻断 webhook 投递，但通过发布告警事件使运维/补偿系统能自动感知
     * 并处理账户联动异常，确保资金账务最终一致。</p>
     */
    private final ApplicationEventPublisher eventPublisher;

    /**
     * R9：Webhook 持久化投递服务。落库 + 重试 + 死信由该服务统一负责，
     * 本类只做事件到投递请求的映射。
     */
    private final WebhookDeliveryService webhookDeliveryService;

    @Autowired
    public PaymentEventListener(GatewayConfig gatewayConfig,
                                PaymentOrderRepository orderRepository,
                                WebhookUrlValidator urlValidator,
                                AccountService accountService,
                                ApplicationEventPublisher eventPublisher,
                                @Value("${nexus.webhook.finality-threshold:OPTIMISTIC}") String finalityThreshold,
                                WebhookDeliveryService webhookDeliveryService) {
        this.gatewayConfig = gatewayConfig;
        this.orderRepository = orderRepository;
        this.urlValidator = urlValidator;
        this.accountService = accountService;
        this.eventPublisher = eventPublisher;
        this.finalityThreshold = finalityThreshold;
        this.webhookDeliveryService = webhookDeliveryService;
    }

    /** 测试用兼容构造器：finalityThreshold 默认 OPTIMISTIC。 */
    public PaymentEventListener(GatewayConfig gatewayConfig, PaymentOrderRepository orderRepository,
                                WebhookDeliveryService webhookDeliveryService) {
        this(gatewayConfig, orderRepository, new WebhookUrlValidator(), null, null, "OPTIMISTIC",
                webhookDeliveryService);
    }

    /**
     * 支付确认：事务提交后再异步投递（2026-10-27 一致性修复）。
     *
     * <p>此前是 {@code @EventListener}（仅异步）：{@code PaymentServiceImpl} 在
     * 事务内发布事件，异步线程可能在**订单尚未提交**时就开始处理 ——
     * 此时 {@code resolveCallbackUrl} 查不到该订单（另一事务不可见），
     * 会回退到运维配置的 callback-url，商户永远收不到自己 notifyUrl 的通知；
     * 若事务随后回滚，webhook 与余额联动还会基于不存在的支付发生。</p>
     *
     * <p>改为 {@code @TransactionalEventListener(AFTER_COMMIT)}：提交后才投递，
     * 回滚则不投递；{@code fallbackExecution = true} 保证无事务上下文时
     * （定时补偿、测试直接发布）行为不变。</p>
     */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPaymentConfirmed(PaymentConfirmedEvent event) {
        log.info("Event received: {} order={}", event.getEventType(), event.getOrderNo());

        // Wave 10：支付确认联动商户余额增加
        try {
            if (accountService != null && event.getAmount() != null) {
                BigDecimal amount = new BigDecimal(event.getAmount());
                accountService.creditOnPayment(event.getMerchantId(), amount, event.getOrderNo());
            }
        } catch (Exception e) {
            log.error("支付确认联动余额增加失败: orderNo={}, merchantId={}, error={}",
                    event.getOrderNo(), event.getMerchantId(), e.getMessage(), e);
            // H-10 修复：发布账户联动失败告警事件，供告警/补偿系统消费
            publishLinkageFailedEvent(event.getMerchantId(), event.getOrderNo(),
                    event.getAmount(), e.getMessage(),
                    AccountLinkageFailedEvent.LinkageType.CREDIT_ON_PAYMENT);
        }

        Map<String, Object> payload = new HashMap<>();
        payload.put("eventType", event.getEventType());
        payload.put("orderId", event.getOrderId());
        payload.put("orderNo", event.getOrderNo());
        payload.put("chainTxHash", event.getChainTxHash());
        payload.put("payerAddress", event.getPayerAddress());
        payload.put("amount", event.getAmount());
        payload.put("finalityStatus", event.getFinalityStatus() != null
                ? event.getFinalityStatus().name() : "UNKNOWN");
        payload.put("timestamp", System.currentTimeMillis());

        sendWebhook(event.getMerchantId(), payload, String.valueOf(event.getOrderId()));
    }

    /**
     * 退款完成：同样改为事务提交后异步投递（同 {@link #onPaymentConfirmed}）。
     */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRefundCompleted(RefundCompletedEvent event) {
        log.info("Event received: {} order={} refund={}", event.getEventType(), event.getOrderNo(), event.getRefundNo());

        // Wave 10：退款联动商户余额扣减
        try {
            if (accountService != null && event.getAmount() != null) {
                BigDecimal amount = new BigDecimal(event.getAmount());
                accountService.debitOnRefund(event.getMerchantId(), amount, event.getRefundNo());
            }
        } catch (Exception e) {
            log.error("退款联动余额扣减失败: refundNo={}, merchantId={}, error={}",
                    event.getRefundNo(), event.getMerchantId(), e.getMessage(), e);
            // H-10 修复：发布账户联动失败告警事件，供告警/补偿系统消费
            publishLinkageFailedEvent(event.getMerchantId(), event.getRefundNo(),
                    event.getAmount(), e.getMessage(),
                    AccountLinkageFailedEvent.LinkageType.DEBIT_ON_REFUND);
        }

        Map<String, Object> payload = new HashMap<>();
        payload.put("eventType", event.getEventType());
        payload.put("orderId", event.getOrderId());
        payload.put("orderNo", event.getOrderNo());
        payload.put("refundNo", event.getRefundNo());
        payload.put("amount", event.getAmount());
        payload.put("chainTxHash", event.getChainTxHash());
        payload.put("timestamp", System.currentTimeMillis());

        String paymentId = event.getRefundNo() != null && !event.getRefundNo().isBlank()
                ? event.getRefundNo()
                : String.valueOf(event.getOrderId());
        sendWebhook(event.getMerchantId(), payload, paymentId);
    }

    /**
     * H-10 修复：发布账户联动失败告警事件。
     *
     * <p>当 accountService 联动调用抛异常时，除了 log.error 外还发布
     * {@link AccountLinkageFailedEvent}，供告警/补偿系统消费。联动失败不阻断
     * webhook 投递，但必须留下告警痕迹以确保资金账务最终一致。</p>
     *
     * @param merchantId       商户 ID
     * @param businessReference 业务凭证（orderNo 或 refundNo）
     * @param amount           联动金额
     * @param failureReason    失败原因
     * @param linkageType      联动类型（CREDIT_ON_PAYMENT / DEBIT_ON_REFUND）
     */
    private void publishLinkageFailedEvent(Long merchantId, String businessReference,
                                            String amount, String failureReason,
                                            AccountLinkageFailedEvent.LinkageType linkageType) {
        if (eventPublisher == null) {
            log.warn("ApplicationEventPublisher not available, cannot publish AccountLinkageFailedEvent: "
                    + "merchantId={}, businessReference={}, linkageType={}",
                    merchantId, businessReference, linkageType);
            return;
        }
        try {
            AccountLinkageFailedEvent alertEvent = new AccountLinkageFailedEvent(
                    this, merchantId, businessReference, amount, failureReason, linkageType);
            eventPublisher.publishEvent(alertEvent);
            log.warn("Published AccountLinkageFailedEvent: merchantId={}, businessReference={}, "
                    + "linkageType={}, failureReason={}",
                    merchantId, businessReference, linkageType, failureReason);
        } catch (Exception publishEx) {
            log.error("Failed to publish AccountLinkageFailedEvent: merchantId={}, "
                    + "businessReference={}, linkageType={}, publishError={}",
                    merchantId, businessReference, linkageType, publishEx.getMessage(), publishEx);
        }
    }

    /**
     * A1 修复：解析本事件应投递的回调地址。
     *
     * <p>优先取订单持久化的 notifyUrl（商户下单时提供的地址）；订单未带地址
     * 或查询失败时回退配置的 callback-url（原行为）。两路都空则不投递。</p>
     */
    private String resolveCallbackUrl(Long orderId) {
        if (orderId != null && orderRepository != null) {
            try {
                String notifyUrl = orderRepository.findById(orderId)
                        .map(PaymentOrder::getNotifyUrl)
                        .orElse(null);
                if (notifyUrl != null && !notifyUrl.isBlank()) {
                    // P1（2026-09-17 修复）：notifyUrl 完全由商户提供，投递前必须做
                    // SSRF 校验。非法（内网 / 保留地址 / 非 http(s)）时不投递到该地址，
                    // 回退到运维配置的 callback-url —— 该地址受信，且失败会记录 WARN 便于发现。
                    try {
                        urlValidator.validate(notifyUrl);
                        return notifyUrl;
                    } catch (IllegalArgumentException e) {
                        log.warn("Rejected merchant notifyUrl for webhook delivery, orderId={}, "
                                + "reason={} — falling back to configured callback-url",
                                orderId, e.getMessage());
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Failed to load order notifyUrl for webhook delivery, orderId={}, "
                        + "falling back to configured callback-url: {}", orderId, e.getMessage());
            }
        }
        return gatewayConfig.getWebhook().getCallbackUrl();
    }

    /**
     * 把事件映射为一次 Webhook 入队请求（R11）。
     *
     * <p>签名、状态落库由 {@link WebhookDeliveryService#enqueue} 负责，HTTP 投递与
     * 退避重试由独立调度器推进 —— 本方法只落一条 {@code PENDING} 记录，不阻塞事件线程。
     * {@code enqueue} 返回 null 表示「无 URL / finality 抑制 / 去重命中」，
     * 属于成功跳过而非失败。</p>
     *
     * @param merchantId 商户 ID
     * @param payload    投递 payload
     * @param paymentId  投递去重键（支付取 orderId 字符串，退款取 refundNo）
     */
    private void sendWebhook(Long merchantId, Map<String, Object> payload, String paymentId) {
        // Step 3：投递前检查 finalityStatus 是否达到阈值
        String finalityStatusStr = (String) payload.get("finalityStatus");
        if (finalityStatusStr != null && shouldSuppressByFinality(finalityStatusStr)) {
            log.info("Webhook skipped: finalityStatus={} below threshold={} for merchant={}",
                    finalityStatusStr, finalityThreshold, merchantId);
            return;
        }

        String callbackUrl = resolveCallbackUrl((Long) payload.get("orderId"));
        if (callbackUrl == null || callbackUrl.isEmpty()) {
            log.debug("No webhook callback URL configured, skipping notification");
            return;
        }

        if (webhookDeliveryService == null) {
            log.warn("WebhookDeliveryService not available, skipping webhook delivery: "
                    + "merchant={}, paymentId={}", merchantId, paymentId);
            return;
        }

        String eventType = (String) payload.get("eventType");
        webhookDeliveryService.enqueue(paymentId, merchantId, callbackUrl, payload, eventType);
    }

    // ─── Step 3：FinalityStatus 阈值检查（委托 FinalityLevelUtils） ─────────

    /**
     * 判断给定 finalityStatus 字符串是否应抑制 Webhook 投递。
     * fail-open 原则：未知状态不抑制（避免阻断合法通知）。
     */
    private boolean shouldSuppressByFinality(String finalityStatusStr) {
        return FinalityLevelUtils.shouldSuppress(finalityStatusStr, finalityThreshold);
    }
}