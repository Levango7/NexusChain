package org.nexus.gateway.orchestration.webhook;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * Webhook 投递独立调度器（R11）。
 *
 * <p>订单/退款链路只在调用线程落一条 {@code PENDING} 记录；HTTP 投递、退避等待
 * 全部移到本调度器，避免占用调用方（{@code @Async} 线程池）线程，且进程重启后
 * {@code PENDING}/{@code RETRYING} 记录仍会被继续处理。</p>
 *
 * <p>每轮最多取 50 条 {@code next_attempt_at <= now} 的记录，逐条做<b>一次</b>尝试
 * （{@link WebhookDeliveryService#attemptOnce}）：单条失败只推进该记录的状态与
 * 下次尝试时间，不影响同批其余记录。多副本部署时由 ShedLock 保证同一轮只有
 * 一方执行（锁名与时长固定为 {@code webhookDispatcher / PT30M / PT5S}；单批最多 50 条、
 * 单条读超时 30s，锁上限必须覆盖最坏批次时长，否则锁过期后另一副本会重复投递）。</p>
 */
@Component
@ConditionalOnProperty(prefix = "nexus.webhook.dispatch", name = "enabled",
        havingValue = "true", matchIfMissing = true)
public class WebhookDispatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatchScheduler.class);

    private final WebhookDeliveryRepository repository;
    private final WebhookDeliveryService deliveryService;

    @Autowired
    public WebhookDispatchScheduler(WebhookDeliveryRepository repository,
                                    WebhookDeliveryService deliveryService) {
        this.repository = repository;
        this.deliveryService = deliveryService;
    }

    /**
     * 扫描到期记录并逐条尝试投递。
     *
     * <p>不加外层事务：每次 {@code attemptOnce} 内部的 {@code repository.save}
     * 各自提交，单条异常不会连带回滚同批其他记录。</p>
     */
    @Scheduled(fixedDelayString = "${nexus.webhook.dispatch.poll-interval-ms:5000}")
    @SchedulerLock(name = "webhookDispatcher", lockAtMostFor = "PT30M", lockAtLeastFor = "PT5S")
    public void dispatchDue() {
        List<WebhookDeliveryRecord> due = repository
                .findTop50ByStatusInAndNextAttemptAtLessThanEqualOrderByNextAttemptAtAsc(
                        List.of(WebhookDeliveryStatus.PENDING, WebhookDeliveryStatus.RETRYING),
                        Instant.now());
        if (due.isEmpty()) {
            return;
        }

        log.debug("Webhook 调度开始: due={}", due.size());
        for (WebhookDeliveryRecord record : due) {
            try {
                deliveryService.attemptOnce(record);
            } catch (RuntimeException e) {
                // 单条异常（如 payload 损坏）不得中断整批；记录保留原状态，下轮再试。
                log.error("Webhook 调度单条尝试异常: deliveryId={}, error={}",
                        record.getDeliveryId(), e.getMessage(), e);
            }
        }
    }
}