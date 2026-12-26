package org.nexus.gateway.recovery;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Prometheus-visible gauges for states requiring operator attention. The values
 * are refreshed on a schedule; a failed DB read keeps the previous value and logs.
 */
@Component
public class RecoveryMetrics {

    private static final Logger log = LoggerFactory.getLogger(RecoveryMetrics.class);

    private final RecoveryDiagnosticsService diagnostics;
    private final AtomicInteger refundPendingApproval = new AtomicInteger();
    private final AtomicInteger refundPendingConfirmation = new AtomicInteger();
    private final AtomicInteger completionOutboxFailed = new AtomicInteger();
    private final AtomicInteger completionOutboxPending = new AtomicInteger();
    private final AtomicInteger clearingProcessing = new AtomicInteger();
    private final AtomicInteger refundLedgerPending = new AtomicInteger();

    public RecoveryMetrics(MeterRegistry registry, RecoveryDiagnosticsService diagnostics) {
        this.diagnostics = diagnostics;
        Gauge.builder("nexus.recovery.refund_pending_approval", refundPendingApproval, AtomicInteger::get)
                .description("Refunds stuck in PENDING_APPROVAL")
                .register(registry);
        Gauge.builder("nexus.recovery.refund_pending_confirmation", refundPendingConfirmation, AtomicInteger::get)
                .description("Refunds stuck in PENDING_CONFIRMATION")
                .register(registry);
        Gauge.builder("nexus.recovery.completion_outbox_failed", completionOutboxFailed, AtomicInteger::get)
                .description("FAILED payment outbox rows (completion or status webhook)")
                .register(registry);
        Gauge.builder("nexus.recovery.completion_outbox_pending", completionOutboxPending, AtomicInteger::get)
                .description("PENDING payment outbox rows (completion or status webhook)")
                .register(registry);
        Gauge.builder("nexus.recovery.clearing_processing", clearingProcessing, AtomicInteger::get)
                .description("Clearing orders currently PROCESSING")
                .register(registry);
        Gauge.builder("nexus.recovery.refund_ledger_pending", refundLedgerPending, AtomicInteger::get)
                .description("SUCCEEDED refunds with NULL ledger_posting_state (only actionable when refund-ledger enabled)")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${nexus.recovery.metrics-interval-ms:60000}")
    @SchedulerLock(name = "recoveryMetricsRefresh", lockAtMostFor = "PT2M", lockAtLeastFor = "PT10S")
    public void refresh() {
        try {
            RecoveryDiagnosticsService.Counts counts = diagnostics.counts();
            refundPendingApproval.set(Math.toIntExact(counts.refundPendingApproval()));
            refundPendingConfirmation.set(Math.toIntExact(counts.refundPendingConfirmation()));
            completionOutboxFailed.set(Math.toIntExact(counts.completionOutboxFailed()));
            completionOutboxPending.set(Math.toIntExact(counts.completionOutboxPending()));
            clearingProcessing.set(Math.toIntExact(counts.clearingProcessing()));
            refundLedgerPending.set(Math.toIntExact(counts.refundLedgerPending()));
        } catch (RuntimeException e) {
            log.warn("Recovery metrics refresh failed; keeping previous gauges: {}", e.getMessage());
        }
    }
}
