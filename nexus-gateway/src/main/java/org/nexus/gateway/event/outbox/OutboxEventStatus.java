package org.nexus.gateway.event.outbox;

/**
 * Outbox 事件投递状态（固定三态，见 design.md §2.2 I-OUTBOX@1）。
 *
 * <p>{@link #PENDING} 待重发（由 {@link OutboxPublisher} 按 {@code next_attempt_at} 调度）；
 * {@link #SENT} 已成功发布；{@link #FAILED} 重试次数达到上限，转入人工处理。
 */
public enum OutboxEventStatus {
    PENDING,
    SENT,
    FAILED
}