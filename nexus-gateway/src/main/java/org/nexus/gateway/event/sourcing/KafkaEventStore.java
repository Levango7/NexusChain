package org.nexus.gateway.event.sourcing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.nexus.gateway.event.outbox.OutboxEventWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 基于 Kafka 的事件存储实现。
 *
 * <p>事件以 JSON 序列化后写入 Kafka topic {@code payment-events}，
 * 以 {@code aggregateId} 作为分区键，保证同一聚合根的事件有序落盘。
 *
 * <p>设计要点：
 * <ul>
 *   <li>事件溯源的"持久化"语义：append 即 produce，Kafka 的不可变日志天然满足事件不可变</li>
 *   <li>乐观锁：通过 {@code version} 字段在消费端校验（Kafka 单分区内消息有序，
 *       生产端追加时若版本不连续，消费投影会拒绝应用并告警）</li>
 *   <li>{@link #loadEvents} 与 {@link #loadEventsFromVersion} 在 Kafka 实现中需要回溯消费，
 *       生产环境通常由消费者维护本地物化视图；本实现返回空列表并记录 WARN，
 *       实际重放由 {@link EventReplayService} 配合 Kafka consumer.seek 完成</li>
 *   <li>{@link #loadAllEvents} 同上，全量重放通过 Kafka consumer 全分区扫描实现</li>
 * </ul>
 *
 * <p>激活条件：{@code nexus.event-sourcing.store=kafka}（默认），
 * 测试环境可通过该开关切换为 {@link InMemoryEventStore}。
 *
 * @since Phase 3 - P3-T3 事件溯源 + CQRS
 */
@Component
@ConditionalOnProperty(prefix = "nexus.event-sourcing", name = "store", havingValue = "kafka", matchIfMissing = true)
public class KafkaEventStore implements EventStore {

    private static final Logger log = LoggerFactory.getLogger(KafkaEventStore.class);

    /** Kafka topic：支付事件流（与 P3-T4 Kafka 部署对齐） */
    public static final String TOPIC_PAYMENT_EVENTS = "payment-events";

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    /** 是否等待 Kafka ack 后返回；测试环境可关闭以避免依赖 broker */
    private final boolean waitForAck;

    /** 等待 Kafka ack 的上限（毫秒），超时即取消发送并失败返回。 */
    private final long ackTimeoutMs;

    /** outbox 补偿写入器；不启用补偿时为 {@code null}。 */
    private final ObjectProvider<OutboxEventWriter> outboxWriterProvider;

    /** {@code nexus.event-sourcing.outbox.enabled}（默认 true）：发布失败时落 outbox 而非抛异常。 */
    private final boolean outboxEnabled;

    @Autowired
    public KafkaEventStore(KafkaTemplate<String, String> kafkaTemplate,
                           @Value("${nexus.event-sourcing.kafka.wait-for-ack:true}") boolean waitForAck,
                           @Value("${nexus.event-sourcing.kafka.ack-timeout-ms:5000}") long ackTimeoutMs,
                           ObjectProvider<OutboxEventWriter> outboxWriterProvider,
                           @Value("${nexus.event-sourcing.outbox.enabled:true}") boolean outboxEnabled) {
        this.kafkaTemplate = kafkaTemplate;
        this.waitForAck = waitForAck;
        this.ackTimeoutMs = ackTimeoutMs;
        this.outboxWriterProvider = outboxWriterProvider;
        this.outboxEnabled = outboxEnabled;
        this.objectMapper = new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
    }

    /**
     * 兼容构造器：不启用 outbox 补偿，发布失败直接抛 {@link EventStoreException}。
     */
    public KafkaEventStore(KafkaTemplate<String, String> kafkaTemplate,
                           boolean waitForAck,
                           long ackTimeoutMs) {
        this(kafkaTemplate, waitForAck, ackTimeoutMs, null, false);
    }

    @Override
    public void append(PaymentEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("event must not be null");
        }
        String payload = serialize(event);
        try {
            send(event.getAggregateId(), payload);
        } catch (RuntimeException publishFailure) {
            compensate(event, publishFailure);
        }
    }

    /**
     * 单条事件的 Kafka 发送路径（{@link #append} 与 outbox 重发共用）。
     *
     * @param aggregateId 分区键，保证同一聚合根事件落同一分区、有序
     * @param payload     事件 JSON 载荷
     * @throws EventStoreException 发送失败、等 ack 超时或线程中断
     */
    public void send(String aggregateId, String payload) {
        CompletableFuture<SendResult<String, String>> future =
                kafkaTemplate.send(TOPIC_PAYMENT_EVENTS, aggregateId, payload);

        if (!waitForAck) {
            log.debug("Event fire-and-forget to Kafka: aggregateId={}", aggregateId);
            return;
        }
        try {
            SendResult<String, String> result = future.get(ackTimeoutMs, TimeUnit.MILLISECONDS);
            log.debug("Event appended to Kafka: topic={}, partition={}, offset={}, aggregateId={}",
                    TOPIC_PAYMENT_EVENTS,
                    result.getRecordMetadata().partition(),
                    result.getRecordMetadata().offset(),
                    aggregateId);
        } catch (TimeoutException te) {
            // broker 无响应时不能无限阻塞调用线程：取消发送并快速失败
            future.cancel(true);
            throw new EventStoreException("Timed out after " + ackTimeoutMs + "ms waiting for Kafka ack: "
                    + "aggregateId=" + aggregateId, te);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new EventStoreException("Interrupted while appending event to Kafka", ie);
        } catch (ExecutionException ee) {
            // future.get() 的 ExecutionException：解包 cause 抛出
            Throwable cause = ee.getCause() != null ? ee.getCause() : ee;
            throw new EventStoreException("Failed to append event to Kafka: " + cause.getMessage(), cause);
        } catch (RuntimeException e) {
            throw new EventStoreException("Failed to append event to Kafka: " + e.getMessage(), e);
        }
    }

    /**
     * 发布失败补偿：开关开启且 writer 可用时落 outbox 并正常返回，否则维持抛异常语义。
     */
    private void compensate(PaymentEvent event, RuntimeException publishFailure) {
        OutboxEventWriter writer = outboxWriterProvider == null ? null : outboxWriterProvider.getIfAvailable();
        if (outboxEnabled && writer != null) {
            try {
                writer.write(event);
                log.warn("Kafka 发布失败，事件已落入 outbox 待补偿重发: eventId={}, aggregateId={}, version={}, "
                                + "eventType={}, cause={}",
                        event.getEventId(), event.getAggregateId(), event.getVersion(), event.getEventType(),
                        publishFailure.getMessage());
                return;
            } catch (RuntimeException outboxFailure) {
                log.error("Kafka 发布失败且 outbox 补偿写入失败: eventId={}, aggregateId={}, version={}",
                        event.getEventId(), event.getAggregateId(), event.getVersion(), outboxFailure);
                throw new EventStoreException("Failed to append event to Kafka and to outbox: "
                        + publishFailure.getMessage(), publishFailure);
            }
        }
        if (publishFailure instanceof EventStoreException) {
            throw (EventStoreException) publishFailure;
        }
        throw new EventStoreException("Failed to append event to Kafka: " + publishFailure.getMessage(), publishFailure);
    }

    @Override
    public List<PaymentEvent> loadEvents(String aggregateId) {
        // Kafka 是只追加日志，无法直接按 key 随机读取历史事件。
        // 生产环境重放由 EventReplayService 通过 KafkaConsumer.seek + poll 实现。
        // 本方法返回空列表，调用方应使用 EventReplayService.replay(aggregateId)。
        log.warn("KafkaEventStore.loadEvents is not supported directly; use EventReplayService for replay. aggregateId={}",
                aggregateId);
        return Collections.emptyList();
    }

    @Override
    public List<PaymentEvent> loadEventsFromVersion(String aggregateId, long fromVersion) {
        log.warn("KafkaEventStore.loadEventsFromVersion is not supported directly; use EventReplayService. aggregateId={}, fromVersion={}",
                aggregateId, fromVersion);
        return Collections.emptyList();
    }

    @Override
    public long currentVersion(String aggregateId) {
        // 同上，Kafka 不支持按 key 查询最新版本号。
        // 调用方应在聚合根缓存或读模型中维护版本号。
        log.warn("KafkaEventStore.currentVersion is not supported directly; aggregateId={}", aggregateId);
        return 0L;
    }

    @Override
    public List<PaymentEvent> loadAllEvents() {
        log.warn("KafkaEventStore.loadAllEvents is not supported directly; use EventReplayService for full replay");
        return Collections.emptyList();
    }

    /**
     * 序列化事件为 JSON 字符串。
     *
     * <p>JSON 中包含 {@code eventType} 字段，消费端据此反序列化为具体子类。
     */
    private String serialize(PaymentEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new EventStoreException("Failed to serialize event: " + event, e);
        }
    }

    /**
     * 反序列化 JSON 为具体事件子类（供消费端使用）。
     *
     * @param json   JSON 字符串
     * @param target 目标事件类型
     * @return 反序列化后的事件对象
     */
    public PaymentEvent deserialize(String json, Class<? extends PaymentEvent> target) {
        try {
            return objectMapper.readValue(json, target);
        } catch (JsonProcessingException e) {
            throw new EventStoreException("Failed to deserialize event: " + json, e);
        }
    }
}