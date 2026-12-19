package org.nexus.gateway.event.outbox;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.nexus.gateway.event.sourcing.KafkaEventStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;


import java.time.LocalDateTime;
import java.util.List;

/**
 * outbox 重发调度器。
 *
 * <p>每轮取最多 100 条到期的 PENDING 记录，按 id 升序逐条重放；每条记录独立更新状态
 * （成功置 {@link OutboxEventStatus#SENT} 并写 {@code sent_at}，失败推进 {@code attempts}
 * 与指数退避的 {@code next_attempt_at}，达到上限置 {@link OutboxEventStatus#FAILED}），
 * 单条失败不影响同批其余记录。
 *
 * <p>多副本部署下由 ShedLock 保证同一轮只有一方执行；锁名与时长固定为
 * {@code outboxPublisher / PT2M / PT5S}（design.md §2.2）。
 */
@Component
@ConditionalOnProperty(prefix = "nexus.event-sourcing", name = "store", havingValue = "kafka", matchIfMissing = true)
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);


    private static final long BASE_BACKOFF_MS = 1000L;
    private static final long MAX_BACKOFF_MS = 60000L;
    private static final int LAST_ERROR_MAX_LENGTH = 512;

    private final OutboxEventRepository repository;
    private final KafkaEventStore kafkaEventStore;
    private final OutboxMetrics metrics;
    private final int maxAttempts;

    /** SENT 记录保留天数，超过后由 {@link #cleanupSent()} 单批最多删除 5000 条。 */
    @Value("${nexus.outbox.retention-days:7}")
    private int retentionDays = 7;

    public OutboxPublisher(OutboxEventRepository repository,
                           KafkaEventStore kafkaEventStore,
                           OutboxMetrics metrics,
                           @Value("${nexus.event-sourcing.outbox.max-attempts:10}") int maxAttempts) {
        this.repository = repository;
        this.kafkaEventStore = kafkaEventStore;
        this.metrics = metrics;
        this.maxAttempts = maxAttempts;
    }

    @Scheduled(fixedDelayString = "${nexus.event-sourcing.outbox.poll-interval-ms:5000}")
    @SchedulerLock(name = "outboxPublisher", lockAtMostFor = "PT2M", lockAtLeastFor = "PT5S")
    public void publishPending() {
        LocalDateTime now = LocalDateTime.now();
        List<OutboxEvent> batch = repository
                .findTop100ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(OutboxEventStatus.PENDING, now);
        if (batch.isEmpty()) {
            return;
        }
        log.debug("Outbox 重发开始: batchSize={}", batch.size());
        for (OutboxEvent event : batch) {
            publishOne(event, now);
        }
    }

    /**
     * 单条重发。不加外层事务注解：每条记录的 {@code repository.save} 各自提交，
     * 一条失败不会连带回滚同批其他记录。
     */
    private void publishOne(OutboxEvent event, LocalDateTime now) {
        try {
            kafkaEventStore.send(event.getAggregateId(), event.getPayload());
            event.setStatus(OutboxEventStatus.SENT);
            event.setSentAt(now);
            event.setLastError(null);
            repository.save(event);
            metrics.published(event.getEventType());
            log.debug("Outbox 重发成功: id={}, aggregateId={}, version={}",
                    event.getId(), event.getAggregateId(), event.getEventVersion());
        } catch (RuntimeException e) {
            int attempts = event.getAttempts() + 1;
            event.setAttempts(attempts);
            event.setLastError(truncate(e.getMessage()));
            if (attempts >= maxAttempts) {
                event.setStatus(OutboxEventStatus.FAILED);
                log.error("Outbox 重发达到上限，标记 FAILED（需人工处理）: id={}, aggregateId={}, version={}, attempts={}",
                        event.getId(), event.getAggregateId(), event.getEventVersion(), attempts);
                metrics.failed(event.getEventType());
            } else {
                event.setNextAttemptAt(now.plusNanos(backoffMillis(attempts) * 1_000_000L));
                log.warn("Outbox 重发失败，安排退避重试: id={}, aggregateId={}, version={}, attempts={}, nextAttemptAt={}",
                        event.getId(), event.getAggregateId(), event.getEventVersion(), attempts, event.getNextAttemptAt());
            }
            repository.save(event);
        }
    }

    /**
     * 每日清理已发送且超过保留期的 outbox 记录（R20）。
     *
     * <p>单次删除上限 5000 条，剩余记录由下一次调度继续清理；ShedLock 保证多副本
     * 下同一轮只有一方执行。</p>
     */
    @Scheduled(cron = "${nexus.outbox.cleanup-cron:0 30 3 * * *}")
    @SchedulerLock(name = "outboxCleanup", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    @Transactional
    public void cleanupSent() {
        int days = Math.max(1, retentionDays);
        LocalDateTime cutoff = LocalDateTime.now().minusDays(days);
        long deleted = repository.deleteByStatusAndSentAtBefore(OutboxEventStatus.SENT, cutoff);
        log.info("Outbox 保留清理完成: deleted={}, retentionDays={}, cutoff={}", deleted, days, cutoff);
    }

    /** {@code now + min(2^attempts * 1000ms, 60000ms)}（design.md §2.2 退避公式）。 */
    static long backoffMillis(int attempts) {
        int exponent = Math.min(Math.max(attempts, 1), 20);
        return Math.min(BASE_BACKOFF_MS << exponent, MAX_BACKOFF_MS);
    }

    private String truncate(String message) {
        if (message == null) {
            return null;
        }
        return message.length() <= LAST_ERROR_MAX_LENGTH ? message : message.substring(0, LAST_ERROR_MAX_LENGTH);
    }
}