package org.nexus.gateway.orchestration.outbox;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * Repairs the remaining outbox crash window: a payment committed by an older
 * fallback path (or by a process that died before the separate outbox insert)
 * has no outbox row. The idempotent INSERT IGNORE naturally leaves existing rows
 * untouched. This is a bounded recent-row lookback, not a full-table scan.
 */
@Service
public class PaymentOutboxGapRepairService {

    private static final Logger log = LoggerFactory.getLogger(PaymentOutboxGapRepairService.class);
    private static final List<OrchPaymentStatus> NON_SUCCESS = List.of(
            OrchPaymentStatus.CREATED, OrchPaymentStatus.PROCESSING, OrchPaymentStatus.FAILED,
            OrchPaymentStatus.EXPIRED, OrchPaymentStatus.CANCELLED, OrchPaymentStatus.REFUNDED);

    private final OrchestratedPaymentRepository paymentRepository;
    private final PaymentCompletionOutboxService outboxService;

    @Value("${nexus.outbox.gap-repair-lookback-seconds:604800}")
    private long lookbackSeconds = 604800;

    @Value("${nexus.outbox.gap-repair-batch-size:100}")
    private int batchSize = 100;

    public PaymentOutboxGapRepairService(OrchestratedPaymentRepository paymentRepository,
                                         PaymentCompletionOutboxService outboxService) {
        this.paymentRepository = paymentRepository;
        this.outboxService = outboxService;
    }

    @Scheduled(fixedDelayString = "${nexus.outbox.gap-repair-interval-ms:60000}")
    @SchedulerLock(name = "paymentOutboxGapRepair", lockAtMostFor = "PT2M", lockAtLeastFor = "PT10S")
    public void repairMissingOutboxRows() {
        Instant since = Instant.now().minusSeconds(lookbackSeconds);
        Pageable page = PageRequest.of(0, batchSize);
        for (OrchestratedPayment payment : paymentRepository.findMissingOutboxRows(
                OrchPaymentStatus.SUCCEEDED.name(), since,
                PaymentCompletionOutbox.EVENT_TYPE, page)) {
            try {
                outboxService.enqueue(payment);
                log.warn("Repaired missing PAYMENT_COMPLETED outbox row: paymentId={}", payment.getId());
            } catch (RuntimeException e) {
                log.warn("Outbox gap repair failed: paymentId={}, eventType={}, error={}",
                        payment.getId(), PaymentCompletionOutbox.EVENT_TYPE, e.getMessage());
            }
        }
        for (OrchPaymentStatus status : NON_SUCCESS) {
            String eventType = PaymentCompletionOutbox.EVENT_TYPE_WEBHOOK_PREFIX + status.name();
            for (OrchestratedPayment payment : paymentRepository.findMissingStatusWebhookOutboxRows(
                    status.name(), since, eventType, page)) {
                try {
                    outboxService.enqueueStatusWebhook(payment);
                    log.warn("Repaired missing status webhook outbox row: paymentId={}, status={}",
                            payment.getId(), status);
                } catch (RuntimeException e) {
                    log.warn("Status webhook outbox gap repair failed: paymentId={}, eventType={}, error={}",
                            payment.getId(), eventType, e.getMessage());
                }
            }
        }
    }
}
