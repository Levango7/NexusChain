package org.nexus.gateway.orchestration.webhook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.nexus.gateway.orchestration.settlement.FinalityLevelUtils;
import org.nexus.gateway.model.FinalityStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.nexus.gateway.webhook.WebhookUrlValidator;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Webhook 投递服务（P4-T5 / A3 长事务修复 2026-09-03）。
 *
 * <p>核心投递流程：
 * <ol>
 *   <li>创建投递记录（PENDING）</li>
 *   <li>计算 HMAC-SHA256 签名</li>
 *   <li>发起 HTTP POST 投递（携带 {@code X-NexusChain-Signature} 头）</li>
 *   <li>失败时按指数退避 + 抖动重试（最多 8 次）</li>
 *   <li>重试耗尽后转入死信队列（Kafka DLQ topic）</li>
 *   <li>全程更新投递记录状态（PENDING → RETRYING → DELIVERED/DEAD_LETTER）</li>
 * </ol>
 *
 * <h3>事务边界（A3 修复）</h3>
 * <p>本服务所有方法<b>不持有</b>方法级 {@code @Transactional}：
 * <ul>
 *   <li>每次状态更新（{@code repository.save}）由 JpaRepository 的
 *       {@code SimpleJpaRepository.save} 自带事务独立提交（短事务，毫秒级）</li>
 *   <li>HTTP 投递与指数退避等待（{@code WebhookRetryService.awaitRetry}，
 *       最长 8 次退避可达数十秒）在<b>事务外</b>执行，不再占用数据库连接</li>
 * </ul>
 * 修复前：方法级事务将「PENDING 落库 + 9 次 HTTP + 8 次退避 + 多次状态更新」
 * 包在同一长事务里，高峰期会拖垮连接池（连接被投递等待独占数秒到数十秒）。
 * 修复后：投递全程仅按需获取连接（每次 save 短暂借用即归还），连接持有时间
 * 与投递时长解耦。</p>
 * <p>原子性取舍：PENDING 创建与首次投递不再同事务——若进程在两者之间崩溃，
 * 会残留 PENDING 记录（无投递发生），由 {@code replay}（死信重投）或
 * 运维查询发现；换取的是连接池健康。SSRF 校验（validate 抛异常）仍在
 * save 之前，非法 URL 不落库的语义保持不变。</p>
 *
 * <p>设计要点：
 * <ul>
 *   <li>幂等（Wave 8-A5 增强）：同一支付 + 同一状态事件只投递一次（通过 deliveryId + eventId 去重）</li>
 *   <li>At-least-once 投递保证（Wave 8-A5）：投递前检查是否已成功投递，避免重复投递；投递失败自动触发重试</li>
 *   <li>可观测：每次投递/重试/死信都更新数据库记录，便于查询</li>
 *   <li>解耦：{@link WebhookRetryService}（重试策略）、{@link WebhookSignatureService}（签名）、
 *       {@link DeadLetterSender}（死信队列）均可独立替换</li>
 *   <li>测试友好：构造器注入所有依赖，便于 Mock</li>
 * </ul>
 *
 * @since Phase 4 - P4-T5 Webhook 重试与死信队列增强 / Wave 8-A5 幂等校验增强
 */
@Service
public class WebhookDeliveryService {

    private static final Logger log = LoggerFactory.getLogger(WebhookDeliveryService.class);


    private final WebhookDeliveryRepository repository;
    private final WebhookRetryService retryService;
    private final WebhookSignatureService signatureService;
    private final DeadLetterSender deadLetterSender;
    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final String signingSecret;
    /**
     * 出站 URL 校验器（SSRF 防护，P1 审计项 2026-08-29）。
     * 无状态组件，通过构造器注入以便测试可 mock（避免 DNS 解析的环境依赖）。
     */
    private final WebhookUrlValidator urlValidator;
    /** Step 3：Webhook 投递最终性阈值，默认 OPTIMISTIC（向后兼容）。 */
    private final String finalityThreshold;

    /**
     * 业务指标（2026-11-07 接线）。
     *
     * <p>setter 注入且可选：本类有两个构造器（容器用 + 测试用），加构造参数
     * 会同时改动两处并波及全部既有测试；指标是纯旁路观测，不该改变依赖契约。</p>
     */
    private org.nexus.gateway.observability.PaymentMetrics paymentMetrics;

    @Autowired(required = false)
    public void setPaymentMetrics(org.nexus.gateway.observability.PaymentMetrics paymentMetrics) {
        this.paymentMetrics = paymentMetrics;
    }

    @Autowired
    public WebhookDeliveryService(
            WebhookDeliveryRepository repository,
            WebhookRetryService retryService,
            WebhookSignatureService signatureService,
            DeadLetterSender deadLetterSender,
            @Qualifier("webhookRestTemplate") org.springframework.web.client.RestTemplate restTemplate,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            @Value("${nexus.webhook.callback-secret:}") String signingSecret,
            WebhookUrlValidator urlValidator,
            @Value("${nexus.webhook.finality-threshold:OPTIMISTIC}") String finalityThreshold) {
        this.repository = repository;
        this.retryService = retryService;
        this.signatureService = signatureService;
        this.deadLetterSender = deadLetterSender;
        this.restTemplate = restTemplate;
        this.signingSecret = signingSecret;
        this.objectMapper = objectMapper;
        this.urlValidator = urlValidator;
        this.finalityThreshold = finalityThreshold;
    }

    /** 测试构造器：可注入 RestTemplate + UrlValidator，finalityThreshold 默认 OPTIMISTIC。 */
    public WebhookDeliveryService(
            WebhookDeliveryRepository repository,
            WebhookRetryService retryService,
            WebhookSignatureService signatureService,
            DeadLetterSender deadLetterSender,
            RestTemplate restTemplate,
            String signingSecret,
            WebhookUrlValidator urlValidator) {
        this.repository = repository;
        this.retryService = retryService;
        this.signatureService = signatureService;
        this.deadLetterSender = deadLetterSender;
        this.restTemplate = restTemplate;
        this.signingSecret = signingSecret;
        this.objectMapper = new ObjectMapper();
        this.urlValidator = urlValidator;
        this.finalityThreshold = "OPTIMISTIC";
    }

    /**
     * 投递 Webhook 通知。
     *
     * <p>同步执行：包含重试与退避等待。调用方若需异步，应包装在 {@code @Async} 中。
     *
     * <h3>事务边界（A3 修复）</h3>
     * <p>无方法级事务：PENDING 落库与每次状态更新均为 repository 短事务；
     * HTTP 投递与退避等待在事务外，不占用数据库连接。
     * SSRF 校验仍在落库之前（非法 URL 不产生投递记录）。</p>
     *
     * @param paymentId    支付 ID
     * @param merchantId   商户 ID
     * @param notifyUrl    回调地址（null/空则跳过）
     * @param payload      投递 payload（Map 形式）
     * @param statusEvent  状态事件名（如 "payment.succeeded"，用于去重与日志）
     * @return 投递记录（最终状态：DELIVERED 或 DEAD_LETTER）；若 notifyUrl 为空则返回 null
     */
    public WebhookDeliveryRecord deliver(String paymentId, Long merchantId, String notifyUrl,
                                         Map<String, Object> payload, String statusEvent) {
        EnqueuePlan plan = planEnqueue(paymentId, merchantId, notifyUrl, payload, statusEvent);
        if (plan.record() == null || !plan.created()) {
            return plan.record();
        }
        return executeWithRetry(plan.record(), payload);
    }

    /**
     * 入队 Webhook 通知（R11）：只落一条 {@code PENDING} 记录并立即返回，不做 HTTP 投递。
     *
     * <p>实际投递由 {@link WebhookDispatchScheduler} 在 ShedLock 保护下按
     * {@code next_attempt_at} 推进，调用方（订单/退款事件线程）不再承担 HTTP 与退避等待。</p>
     *
     * <p>校验顺序与 {@link #deliver} 完全一致：notifyUrl 空 → 返回 null；
     * SSRF 校验失败 → 抛 {@link IllegalArgumentException}；finality 抑制 → null；
     * 去重命中 → 返回既有记录。</p>
     *
     * @return 落库后的 {@code PENDING} 记录（或既有记录 / null，见上）
     */
    public WebhookDeliveryRecord enqueue(String paymentId, Long merchantId, String notifyUrl,
                                         Map<String, Object> payload, String statusEvent) {
        return planEnqueue(paymentId, merchantId, notifyUrl, payload, statusEvent).record();
    }

    /**
     * 单次投递尝试（R11，供独立调度器调用）。
     *
     * <p>只做一次 HTTP POST，不做退避等待：
     * <ul>
     *   <li>2xx → {@code DELIVERED}（清空 {@code nextAttemptAt}，计一次成功指标），返回 {@code true}</li>
     *   <li>失败 → {@code attemptCount + 1}、{@code lastError} 截断 1024；
     *       若 {@link WebhookRetryService#shouldRetry(int)} 仍为真，置 {@code RETRYING} 并
     *       按 {@link WebhookRetryService#computeDelayMs(int)} 排下次尝试时间；
     *       否则置 {@code DEAD_LETTER} + 投死信队列 + 计一次失败指标</li>
     * </ul>
     *
     * @return {@code true} 仅当本次 HTTP 成功并置 {@code DELIVERED}
     */
    public boolean attemptOnce(WebhookDeliveryRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("record must not be null");
        }

        Map<String, Object> payload;
        try {
            payload = deserializePayload(record.getPayload());
        } catch (RuntimeException e) {
            // 毒消息：payload 永远无法解析。若继续留在 PENDING/RETRYING，调度器会
            // 每 5 秒重捞同一条并反复抛异常。直接进死信并停止调度，保留原因供人工处理。
            poisonToDeadLetter(record, e);
            return false;
        }
        if (payload == null) {
            poisonToDeadLetter(record, new IllegalArgumentException("payload JSON is null"));
            return false;
        }
        // 每次投递前重新校验目标：DNS 可能在入队后改指向内网（rebinding），
        // 且重试间隔可长达数分钟；校验失败直接死信，绝不继续向该地址发请求。
        try {
            urlValidator.validate(record.getNotifyUrl());
        } catch (IllegalArgumentException e) {
            deadLetterUnsafeUrl(record, e);
            return false;
        }
        String key = activeKey(record.getPaymentId(), record.getEventType());
        if (key != null && record.getActiveKey() == null) {
            WebhookDeliveryRecord active = repository.findByActiveKey(key).orElse(null);
            if (active != null && !active.getDeliveryId().equals(record.getDeliveryId())) {
                deadLetterConflict(record, key);
                return false;
            }
            record.setActiveKey(key);
        }
        record.setLastAttemptAt(Instant.now());

        String lastError;
        try {
            HttpHeaders headers = buildHeaders(record, payload);
            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(payload, headers);
            ResponseEntity<String> resp = restTemplate.exchange(
                    record.getNotifyUrl(), HttpMethod.POST, entity, String.class);

            if (resp.getStatusCode().is2xxSuccessful()) {
                record.setStatus(WebhookDeliveryStatus.DELIVERED);
                record.setActiveKey(null);
                record.setDeliveredAt(Instant.now());
                record.setDeadLetteredAt(null);
                record.setLastError(null);
                record.setNextAttemptAt(null);
                repository.save(record);
                if (paymentMetrics != null) {
                    paymentMetrics.webhookDelivered();
                }
                log.info("Webhook delivered: deliveryId={}, paymentId={}, attempt={}",
                        record.getDeliveryId(), record.getPaymentId(), record.getAttemptCount() + 1);
                return true;
            }
            lastError = "HTTP " + resp.getStatusCode().value();
            log.warn("Webhook non-2xx: deliveryId={}, status={}, attempt={}",
                    record.getDeliveryId(), resp.getStatusCode(), record.getAttemptCount() + 1);
        } catch (RuntimeException e) {
            lastError = e.getMessage();
            log.warn("Webhook attempt {} failed: deliveryId={}, error={}",
                    record.getAttemptCount() + 1, record.getDeliveryId(), e.getMessage());
        }

        record.setAttemptCount(record.getAttemptCount() + 1);
        record.setLastError(truncate(lastError, 1024));

        if (!retryService.shouldRetry(record.getAttemptCount())) {
            record.setStatus(WebhookDeliveryStatus.DEAD_LETTER);
            record.setActiveKey(null);
            record.setDeadLetteredAt(Instant.now());
            record.setNextAttemptAt(null);
            repository.save(record);

            // 指标语义与同步路径一致：只有「重试耗尽进死信」才计失败。
            if (paymentMetrics != null) {
                paymentMetrics.webhookFailed();
            }
            try {
                deadLetterSender.sendToDeadLetter(DeadLetterMessage.fromRecord(record, lastError));
            } catch (RuntimeException e) {
                log.error("Failed to send to DLQ: deliveryId={}, error={}",
                        record.getDeliveryId(), e.getMessage(), e);
            }
            log.error("Webhook dead-lettered: deliveryId={}, paymentId={}, attempts={}",
                    record.getDeliveryId(), record.getPaymentId(), record.getAttemptCount());
            return false;
        }

        record.setStatus(WebhookDeliveryStatus.RETRYING);
        record.setActiveKey(activeKey(record.getPaymentId(), record.getEventType()));
        record.setNextAttemptAt(Instant.now().plusMillis(retryService.computeDelayMs(record.getAttemptCount())));
        repository.save(record);
        log.warn("Webhook attempt failed, retry scheduled: deliveryId={}, attempt={}, nextAttemptAt={}",
                record.getDeliveryId(), record.getAttemptCount(), record.getNextAttemptAt());
        return false;
    }

    /**
     * 不可解析 payload 的毒消息：一次性推进到 DEAD_LETTER 并尽力投递死信队列。
     */
    private void poisonToDeadLetter(WebhookDeliveryRecord record, RuntimeException cause) {
        String error = "payload 无法解析: " + truncate(cause.getMessage(), 900);
        record.setAttemptCount(record.getAttemptCount() + 1);
        record.setLastError(truncate(error, 1024));
        record.setStatus(WebhookDeliveryStatus.DEAD_LETTER);
        record.setActiveKey(null);
        record.setDeadLetteredAt(Instant.now());
        record.setNextAttemptAt(null);
        repository.save(record);
        if (paymentMetrics != null) {
            paymentMetrics.webhookFailed();
        }
        try {
            deadLetterSender.sendToDeadLetter(DeadLetterMessage.fromRecord(record, error));
        } catch (RuntimeException e) {
            log.error("Failed to send poison webhook to DLQ: deliveryId={}, error={}",
                    record.getDeliveryId(), e.getMessage(), e);
        }
        log.error("Webhook payload unparseable, dead-lettered: deliveryId={}, paymentId={}",
                record.getDeliveryId(), record.getPaymentId());
    }

    /**
     * 投递时发现目标已不再安全（DNS 重绑定/私网地址）：立即死信，绝不发请求。
     */
    private void deadLetterUnsafeUrl(WebhookDeliveryRecord record, IllegalArgumentException cause) {
        String error = "notify_url 复核失败: " + truncate(cause.getMessage(), 900);
        record.setAttemptCount(record.getAttemptCount() + 1);
        record.setLastError(truncate(error, 1024));
        record.setStatus(WebhookDeliveryStatus.DEAD_LETTER);
        record.setActiveKey(null);
        record.setDeadLetteredAt(Instant.now());
        record.setNextAttemptAt(null);
        repository.save(record);
        if (paymentMetrics != null) {
            paymentMetrics.webhookFailed();
        }
        try {
            deadLetterSender.sendToDeadLetter(DeadLetterMessage.fromRecord(record, error));
        } catch (RuntimeException e) {
            log.error("Failed to send unsafe-url webhook to DLQ: deliveryId={}, error={}",
                    record.getDeliveryId(), e.getMessage(), e);
        }
        log.error("Webhook notify_url failed SSRF revalidation, dead-lettered: "
                        + "deliveryId={}, paymentId={}, reason={}",
                record.getDeliveryId(), record.getPaymentId(), cause.getMessage());
    }

    /**
     * 旧记录试图重挂 active_key，但同 payment/event 已有别的 active 行：
     * 当前行已失去投递归属，直接死信，避免调度器热循环。
     */
    private void deadLetterConflict(WebhookDeliveryRecord record, String key) {
        String error = "active delivery conflict: " + key;
        record.setStatus(WebhookDeliveryStatus.DEAD_LETTER);
        record.setActiveKey(null);
        record.setDeadLetteredAt(Instant.now());
        record.setNextAttemptAt(null);
        record.setLastError(truncate(error, 1024));
        repository.save(record);
        if (paymentMetrics != null) {
            paymentMetrics.webhookFailed();
        }
        try {
            deadLetterSender.sendToDeadLetter(DeadLetterMessage.fromRecord(record, error));
        } catch (RuntimeException e) {
            log.error("Failed to send conflict webhook to DLQ: deliveryId={}, error={}",
                    record.getDeliveryId(), e.getMessage(), e);
        }
        log.error("Webhook active-key conflict, dead-lettered stale row: deliveryId={}, key={}",
                record.getDeliveryId(), key);
    }

    /**
     * {@link #deliver} 与 {@link #enqueue} 共享的入队准备逻辑。
     *
     * @return {@code record} 为 null 表示跳过；{@code created=false} 表示命中去重/幂等，
     *         返回的是既有记录（同步路径不应再次投递）
     */
    private EnqueuePlan planEnqueue(String paymentId, Long merchantId, String notifyUrl,
                                    Map<String, Object> payload, String statusEvent) {
        if (notifyUrl == null || notifyUrl.isBlank()) {
            log.debug("Webhook skipped: no notifyUrl, paymentId={}", paymentId);
            return new EnqueuePlan(null, false);
        }

        // SSRF 防护：投递前校验回调 URL（非法/内网地址抛异常 → 事务回滚，不落投递记录）
        urlValidator.validate(notifyUrl);

        // Step 3：投递前检查 finalityStatus 是否达到阈值
        String finalityStatusStr = (String) payload.get("finalityStatus");
        if (finalityStatusStr != null && shouldSuppressByFinality(finalityStatusStr)) {
            log.info("Webhook suppressed: finalityStatus={} below threshold={} for paymentId={}",
                    finalityStatusStr, finalityThreshold, paymentId);
            return new EnqueuePlan(null, false);
        }

        // 去重：同一支付 + 同一事件只保留一条有效投递。
        // eventId 优先取 payload 的 "event" 字段（如 "payment.succeeded"），否则用调用方传入的
        // statusEvent（如 "PAYMENT_CONFIRMED"）。查询命中 event_type 列，不再误查 status 列。
        String eventId = payload.get("event") != null ? String.valueOf(payload.get("event")) : statusEvent;
        WebhookDeliveryRecord existing = repository
                .findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(paymentId, eventId).orElse(null);
        if (existing != null && existing.getStatus() != WebhookDeliveryStatus.DEAD_LETTER) {
            log.debug("Webhook dedup: existing delivery paymentId={} event={} status={}",
                    paymentId, eventId, existing.getStatus());
            return new EnqueuePlan(existing, false);
        }

        String deliveryId = UUID.randomUUID().toString().replace("-", "");
        String payloadJson = serializePayload(payload);
        String signature = signatureService.sign(payload, signingSecret);

        WebhookDeliveryRecord record = new WebhookDeliveryRecord();
        record.setDeliveryId(deliveryId);
        record.setPaymentId(paymentId);
        record.setEventType(eventId);
        record.setActiveKey(activeKey(paymentId, eventId));
        record.setMerchantId(merchantId);
        record.setNotifyUrl(notifyUrl);
        record.setPayload(payloadJson);
        record.setSignature(signature);
        record.setStatus(WebhookDeliveryStatus.PENDING);
        record.setAttemptCount(0);
        record.setNextAttemptAt(Instant.now());
        try {
            record = repository.save(record);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            // 多副本并发入队：唯一 active_key 只允许一个赢家，输家复用它。
            WebhookDeliveryRecord winner = repository
                    .findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(paymentId, eventId)
                    .orElse(null);
            if (winner == null) {
                throw e;
            }
            log.debug("Webhook enqueue lost active-key race, reusing winner: paymentId={}, event={}",
                    paymentId, eventId);
            return new EnqueuePlan(winner, false);
        }
        return new EnqueuePlan(record, true);
    }

    /** 入队准备结果：{@code record == null} 表示跳过，{@code created=false} 表示命中去重/幂等。 */
    private record EnqueuePlan(WebhookDeliveryRecord record, boolean created) {
    }

    /**
     * 从死信队列重投。
     *
     * <p>将死信消息重新投递，状态从 DEAD_LETTER 转为 RETRYING。
     * 事务边界同 {@link #deliver}：状态更新走 repository 短事务，
     * HTTP 与退避在事务外。
     *
     * @param message 死信消息
     * @return 投递记录（最终状态）
     */
    public WebhookDeliveryRecord replay(DeadLetterMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("dead letter message must not be null");
        }
        log.info("Webhook replay: deliveryId={}, paymentId={}",
                message.getDeliveryId(), message.getPaymentId());

        // SSRF 防护：死信重投同样校验回调 URL
        urlValidator.validate(message.getNotifyUrl());

        // 先解析 payload/事件键，再改状态：避免“状态已提交、active_key 冲突”的
        // 中间态让调度器以 RETRYING+NULL 键重复投递。
        Map<String, Object> payload = deserializePayload(message.getPayload());
        String eventType = payload.get("event") != null
                ? String.valueOf(payload.get("event"))
                : (payload.get("eventType") != null ? String.valueOf(payload.get("eventType")) : null);

        WebhookDeliveryRecord record = repository.findById(message.getDeliveryId()).orElse(null);
        if (record != null) {
            if (record.getStatus() != WebhookDeliveryStatus.DEAD_LETTER) {
                throw new IllegalStateException(
                        "only DEAD_LETTER records can be replayed: deliveryId=" + message.getDeliveryId()
                                + ", status=" + record.getStatus());
            }
            if (eventType == null || eventType.isBlank()) {
                eventType = record.getEventType();
            }
        }
        String paymentId = record != null ? record.getPaymentId() : message.getPaymentId();
        String key = activeKey(paymentId, eventType);
        if (key != null) {
            WebhookDeliveryRecord active = repository.findByActiveKey(key).orElse(null);
            if (active != null && (record == null
                    || !active.getDeliveryId().equals(record.getDeliveryId()))) {
                throw new IllegalStateException(
                        "another active delivery already owns payment/event: " + key);
            }
        }

        if (record == null) {
            log.warn("Replay: delivery record not found, creating new one: deliveryId={}",
                    message.getDeliveryId());
            record = new WebhookDeliveryRecord();
            record.setDeliveryId(message.getDeliveryId());
            record.setPaymentId(message.getPaymentId());
            record.setEventType(eventType);
            record.setActiveKey(key);
            record.setMerchantId(message.getMerchantId());
            record.setNotifyUrl(message.getNotifyUrl());
            record.setPayload(message.getPayload());
            record.setSignature(message.getSignature());
            record.setStatus(WebhookDeliveryStatus.PENDING);
            record.setAttemptCount(0);
            record.setNextAttemptAt(Instant.now());
        } else {
            record.setEventType(eventType);
            record.setActiveKey(key);
            record.setStatus(WebhookDeliveryStatus.RETRYING);
            record.setDeadLetteredAt(null);
            record.setNextAttemptAt(Instant.now());
        }
        try {
            record = repository.save(record);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            throw new IllegalStateException(
                    "active delivery conflict while replaying deliveryId=" + message.getDeliveryId(), e);
        }
        return executeWithRetry(record, payload);
    }

    /**
     * 查询投递状态。
     *
     * @param deliveryId 投递 ID
     * @return 投递记录（若不存在返回 null）
     */
    public WebhookDeliveryRecord getDelivery(String deliveryId) {
        return repository.findById(deliveryId).orElse(null);
    }

    /**
     * 按支付 ID 查询所有投递记录。
     */
    public java.util.List<WebhookDeliveryRecord> getByPaymentId(String paymentId) {
        return repository.findByPaymentId(paymentId);
    }

    /**
     * 执行投递（含重试逻辑）。
     *
     * <p>重试策略由 {@link WebhookRetryService} 控制：
     * <ul>
     *   <li>首次投递（attempt=0）</li>
     *   <li>失败后 {@code shouldRetry(1)} → 退避 {@code computeDelayMs(0)} → 重试</li>
     *   <li>...直到成功或重试耗尽</li>
     *   <li>重试耗尽后转入死信队列</li>
     * </ul>
     */
    private WebhookDeliveryRecord executeWithRetry(WebhookDeliveryRecord record, Map<String, Object> payload) {
        int maxRetries = retryService.getMaxRetries();
        String lastError = null;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                urlValidator.validate(record.getNotifyUrl());
            } catch (IllegalArgumentException e) {
                deadLetterUnsafeUrl(record, e);
                return record;
            }
            record.setAttemptCount(attempt);
            record.setLastAttemptAt(Instant.now());

            try {
                HttpHeaders headers = buildHeaders(record, payload);
                HttpEntity<Map<String, Object>> entity = new HttpEntity<>(payload, headers);
                ResponseEntity<String> resp = restTemplate.exchange(
                        record.getNotifyUrl(), HttpMethod.POST, entity, String.class);

                if (resp.getStatusCode().is2xxSuccessful()) {
                    record.setStatus(WebhookDeliveryStatus.DELIVERED);
                    record.setActiveKey(null);
                    record.setDeliveredAt(Instant.now());
                record.setDeadLetteredAt(null);
                    record.setLastError(null);
                    record.setNextAttemptAt(null);
                    record = repository.save(record);
                    // 业务指标：按「投递记录」计数，不按「支付」计数——
                    // 同一笔支付的多次重投（replay）各自成功会各计一次，这是有意的：
                    // 该指标衡量的是投递通道健康度，不是支付笔数。
                    if (paymentMetrics != null) {
                        paymentMetrics.webhookDelivered();
                    }
                    log.info("Webhook delivered: deliveryId={}, paymentId={}, attempt={}",
                            record.getDeliveryId(), record.getPaymentId(), attempt + 1);
                    return record;
                }
                lastError = "HTTP " + resp.getStatusCode().value();
                log.warn("Webhook non-2xx: deliveryId={}, status={}, attempt={}",
                        record.getDeliveryId(), resp.getStatusCode(), attempt + 1);
            } catch (RuntimeException e) {
                lastError = truncate(e.getMessage(), 1024);
                log.warn("Webhook attempt {} failed: deliveryId={}, error={}",
                        attempt + 1, record.getDeliveryId(), e.getMessage());
            }

            record.setLastError(lastError);
            // 同步路径若在退避等待中崩溃，调度器仍须能按 next_attempt_at 接管；
            // 只把状态置 RETRYING 而不写时间会让记录永远不再被捞取。
            // 最后一次失败直接与 DEAD_LETTER 一次落库，避免“RETRYING+NULL 键”
            // 的中间态在崩溃时既不可调度又阻塞后续同事件入队。
            if (attempt < maxRetries) {
                record.setStatus(WebhookDeliveryStatus.RETRYING);
                record.setActiveKey(activeKey(record.getPaymentId(), record.getEventType()));
                record.setNextAttemptAt(Instant.now().plusMillis(
                        retryService.computeDelayMs(attempt)));
            } else {
                record.setStatus(WebhookDeliveryStatus.DEAD_LETTER);
                record.setActiveKey(null);
                record.setDeadLetteredAt(Instant.now());
                record.setNextAttemptAt(null);
            }
            record = repository.save(record);

            // 是否继续重试
            if (attempt < maxRetries) {
                if (!retryService.awaitRetry(attempt)) {
                    log.info("Webhook retry interrupted: deliveryId={}", record.getDeliveryId());
                    break;
                }
            }
        }

        // 重试耗尽，转入死信队列
        record.setStatus(WebhookDeliveryStatus.DEAD_LETTER);
        record.setActiveKey(null);
        record.setDeadLetteredAt(Instant.now());
        record.setLastError(lastError);
        record.setNextAttemptAt(null);
        record = repository.save(record);

        // 业务指标：只有「重试耗尽进死信」才计失败——中间某次尝试失败不计，
        // 否则一次成功的重试会产生 1 次成功 + N 次失败，成功率被系统性压低。
        if (paymentMetrics != null) {
            paymentMetrics.webhookFailed();
        }

        DeadLetterMessage dlqMessage = DeadLetterMessage.fromRecord(record, lastError);
        try {
            deadLetterSender.sendToDeadLetter(dlqMessage);
        } catch (RuntimeException e) {
            log.error("Failed to send to DLQ: deliveryId={}, error={}",
                    record.getDeliveryId(), e.getMessage(), e);
        }

        log.error("Webhook dead-lettered: deliveryId={}, paymentId={}, attempts={}",
                record.getDeliveryId(), record.getPaymentId(), record.getAttemptCount());
        return record;
    }

    /**
     * 构建投递请求头（含签名）。
     *
     * <p>短期项 #4c（2026-09-17）：签名升级为 v2——绑定 deliveryId + 时间戳 +
     * canonical payload，接收方可校验时间戳头与签名一致并拒绝过期重放。
     * 每次投递/重试按当次时间戳重签（时间戳头与签名严格一致）。</p>
     */
    private HttpHeaders buildHeaders(WebhookDeliveryRecord record, Map<String, Object> payload) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        // 事件名以落库的 event_type 为准（PaymentEventListener 的 payload 只有 eventType，
// 没有 event 字段；旧实现导致该头恒为 "unknown"）。历史行可回退 payload.event。
        String event = record.getEventType();
        if (event == null || event.isBlank()) {
            Object payloadEvent = payload.get("event");
            event = payloadEvent != null ? String.valueOf(payloadEvent) : "unknown";
        }
        headers.set("X-NexusChain-Event", event);
        headers.set("X-NexusChain-Payment-Id", record.getPaymentId());
        // v2：时间戳先入头，再参与签名（保证接收方按头验证字节级一致）
        String timestamp = Instant.now().toString();
        headers.set("X-NexusChain-Timestamp", timestamp);
        headers.set("X-NexusChain-Delivery-Id", record.getDeliveryId());
        String v2Signature = signatureService.signV2(payload, signingSecret, record.getDeliveryId(), timestamp);
        if (!v2Signature.isEmpty()) {
            headers.set(WebhookSignatureService.SIGNATURE_HEADER, v2Signature);
        } else if (record.getSignature() != null && !record.getSignature().isEmpty()) {
            // signingSecret 未配置（如独立测试环境）：退回创建时记录的 v1 签名（fail-safe，不无签名裸投）
            headers.set(WebhookSignatureService.SIGNATURE_HEADER, record.getSignature());
        }
        return headers;
    }

    private String serializePayload(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize webhook payload", e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> deserializePayload(String json) {
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize webhook payload", e);
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    /** 有效投递唯一键；终态必须清空，否则死信重投无法新建 PENDING。 */
    private static String activeKey(String paymentId, String eventType) {
        if (paymentId == null || eventType == null || eventType.isBlank()) {
            return null;
        }
        return truncate(paymentId + ":" + eventType, 160);
    }

    // ─── Step 3：FinalityStatus 阈值检查（委托 FinalityLevelUtils） ─────────

    /**
     * 判断给定 finalityStatus 字符串是否应抑制 Webhook 投递。
     * fail-open 原则：未知状态不抑制（避免阻断合法通知）。
     */
    private boolean shouldSuppressByFinality(String finalityStatusStr) {
        return FinalityLevelUtils.shouldSuppress(finalityStatusStr, finalityThreshold);
    }

    // ─── Wave 8-A5：幂等校验 + At-least-once 投递保证 ──────────────────────

    /**
     * 幂等校验：检查同一 paymentId + eventId 是否已成功投递过。
     *
     * <p>At-least-once 投递保证的核心：投递前检查是否已有 DELIVERED 状态的记录，
     * 若已成功投递则跳过，避免重复投递。投递失败后由 {@link #executeWithRetry}
     * 自动触发重试流程，确保消息至少投递一次。
     *
     * @param paymentId 支付 ID
     * @param eventId   事件 ID（payload 中的 "event" 字段值）
     * @return {@code true} 若已成功投递过（应跳过）；{@code false} 若未投递过（可投递）
     */
    public boolean isAlreadyDelivered(String paymentId, String eventId) {
        // 查找该 paymentId + eventId 的最新记录；仅当它已 DELIVERED 时才算已投递
        WebhookDeliveryRecord delivered = repository
                .findFirstByPaymentIdAndEventTypeOrderByCreatedAtDesc(paymentId, eventId).orElse(null);
        if (delivered != null && delivered.getStatus() == WebhookDeliveryStatus.DELIVERED) {
            log.debug("Idempotent check: paymentId={}, eventId={} already DELIVERED (deliveryId={})",
                    paymentId, eventId, delivered.getDeliveryId());
            return true;
        }
        return false;
    }

    /**
     * At-least-once 投递保证：投递失败后自动触发重试流程。
     *
     * <p>此方法为 {@link #executeWithRetry} 的公开入口，供外部调度器
     * （如定时任务、消息队列消费者）在检测到失败投递后调用，确保消息至少投递一次。
     *
     * @param deliveryId 投递 ID
     * @return 投递记录（最终状态：DELIVERED 或 DEAD_LETTER）；若记录不存在返回 null
     */
    public WebhookDeliveryRecord retryDelivery(String deliveryId) {
        WebhookDeliveryRecord record = repository.findById(deliveryId).orElse(null);
        if (record == null) {
            log.warn("Retry delivery: record not found, deliveryId={}", deliveryId);
            return null;
        }

        // 幂等校验：若已成功投递，不再重试
        if (record.getStatus() == WebhookDeliveryStatus.DELIVERED) {
            log.info("Retry delivery skipped: already DELIVERED, deliveryId={}", deliveryId);
            return record;
        }

        // 重挂 active_key 前先确认没有别的 active 行；否则 save 冲突会让状态与投递脱节。
        String key = activeKey(record.getPaymentId(), record.getEventType());
        if (key != null) {
            WebhookDeliveryRecord active = repository.findByActiveKey(key).orElse(null);
            if (active != null && !active.getDeliveryId().equals(record.getDeliveryId())) {
                throw new IllegalStateException(
                        "another active delivery already owns payment/event: " + key);
            }
        }

        // 状态转为 RETRYING
        record.setStatus(WebhookDeliveryStatus.RETRYING);
        record.setDeadLetteredAt(null);
        record.setActiveKey(key);
        record = repository.save(record);

        Map<String, Object> payload = deserializePayload(record.getPayload());
        return executeWithRetry(record, payload);
    }
}