package org.nexus.gateway.event.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Outbox 补偿链路指标（design.md §2.2 I-OUTBOX@1 固定的三个计数名）。
 *
 * <p>三个 Counter 均带 {@code event_type} 标签；指标由
 * {@link OutboxEventWriter}（enqueued）与 {@link OutboxPublisher}（published/failed）喂数。
 */
@Component
public class OutboxMetrics {

    public static final String ENQUEUED = "nexus.outbox.enqueued";
    public static final String PUBLISHED = "nexus.outbox.published";
    public static final String FAILED = "nexus.outbox.failed";

    private static final String TAG = "event_type";
    private static final String UNKNOWN = "unknown";

    private final MeterRegistry registry;

    public OutboxMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** 发布失败后成功落入 outbox 的事件数（重复幂等写入不重复计数）。 */
    public void enqueued(String eventType) {
        counter(ENQUEUED, eventType, "Events persisted to outbox after Kafka publish failure").increment();
    }

    /** outbox 重发成功的事件数。 */
    public void published(String eventType) {
        counter(PUBLISHED, eventType, "Outbox events successfully republished to Kafka").increment();
    }

    /** 重试次数耗尽、被置为 {@link OutboxEventStatus#FAILED} 的事件数（未达上限的瞬时失败不计）。 */
    public void failed(String eventType) {
        counter(FAILED, eventType, "Outbox events marked FAILED after exhausting retries").increment();
    }

    private Counter counter(String name, String eventType, String description) {
        return Counter.builder(name)
                .tag(TAG, eventType == null || eventType.isBlank() ? UNKNOWN : eventType)
                .description(description)
                .register(registry);
    }
}