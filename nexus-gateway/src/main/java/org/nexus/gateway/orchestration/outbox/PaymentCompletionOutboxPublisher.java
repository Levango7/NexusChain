package org.nexus.gateway.orchestration.outbox;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/** ShedLock-protected retry scheduler for durable payment completion events. */
@Component
public class PaymentCompletionOutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(PaymentCompletionOutboxPublisher.class);

    private final PaymentCompletionOutboxRepository repository;
    private final PaymentCompletionOutboxDispatcher dispatcher;
    private final PaymentCompletionOutboxService service;

    public PaymentCompletionOutboxPublisher(PaymentCompletionOutboxRepository repository,
                                            PaymentCompletionOutboxDispatcher dispatcher,
                                            PaymentCompletionOutboxService service) {
        this.repository = repository;
        this.dispatcher = dispatcher;
        this.service = service;
    }

    @Scheduled(fixedDelayString = "${nexus.completion-outbox.poll-interval-ms:2000}")
    @SchedulerLock(name = "paymentCompletionOutbox", lockAtMostFor = "PT2M", lockAtLeastFor = "PT5S")
    public void publishPending() {
        List<PaymentCompletionOutbox> rows = repository
                .findTop50ByStatusAndNextAttemptAtLessThanEqualOrderByIdAsc(
                        PaymentCompletionOutbox.STATUS_PENDING, LocalDateTime.now());
        for (PaymentCompletionOutbox row : rows) {
            try {
                dispatcher.dispatchOne(row.getId());
            } catch (RuntimeException e) {
                log.warn("Payment completion outbox dispatch failed: id={}, paymentId={}, error={}",
                        row.getId(), row.getPaymentId(), e.getMessage());
                try {
                    service.recordFailure(row.getId(), e.getMessage());
                } catch (RuntimeException recordError) {
                    log.error("Failed to record completion outbox failure: id={}, error={}",
                            row.getId(), recordError.getMessage());
                }
            }
        }
    }
}
