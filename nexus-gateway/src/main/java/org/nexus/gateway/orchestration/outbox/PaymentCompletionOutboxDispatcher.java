package org.nexus.gateway.orchestration.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.nexus.analytics.event.PaymentCompletedEvent;
import org.nexus.gateway.orchestration.settlement.ChainSettlementConfirmationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;

/**
 * Transactional consumer for {@link PaymentCompletionOutbox}.
 *
 * <p>The row is locked, the Spring completion event (and its synchronous
 * settlement/analytics listeners) plus the idempotent settlement confirmation
 * run in the same DB transaction, and the row is marked SENT before commit.
 * A crash anywhere rolls both the side effects and the SENT mark back, so the
 * next poll safely replays the completion instead of losing it.</p>
 */
@Component
public class PaymentCompletionOutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(PaymentCompletionOutboxDispatcher.class);

    private final PaymentCompletionOutboxRepository repository;
    private final ApplicationEventPublisher eventPublisher;
    private final ChainSettlementConfirmationService settlementConfirmationService;
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    public PaymentCompletionOutboxDispatcher(
            PaymentCompletionOutboxRepository repository,
            ApplicationEventPublisher eventPublisher,
            ObjectProvider<ChainSettlementConfirmationService> confirmationProvider) {
        this.repository = repository;
        this.eventPublisher = eventPublisher;
        this.settlementConfirmationService = confirmationProvider == null
                ? null : confirmationProvider.getIfAvailable();
    }

    @Transactional
    public void dispatchOne(Long id) {
        PaymentCompletionOutbox row = repository.findByIdForUpdate(id).orElse(null);
        if (row == null || !PaymentCompletionOutbox.STATUS_PENDING.equals(row.getStatus())) {
            return;
        }
        PaymentCompletionPayload payload;
        try {
            payload = objectMapper.readValue(row.getPayload(), PaymentCompletionPayload.class);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid payment completion outbox payload for row " + id, e);
        }

        eventPublisher.publishEvent(new PaymentCompletedEvent(
                this,
                payload.paymentId,
                payload.amount,
                payload.currency,
                payload.connector,
                payload.merchantId,
                payload.chainTxHash,
                payload.payerAddress,
                payload.payeeAddress,
                payload.occurredAt != null ? payload.occurredAt : Instant.now(),
                payload.latencyMs,
                payload.costBps
        ));

        if (settlementConfirmationService != null
                && payload.orchestrationPaymentId != null
                && payload.chainTxHash != null
                && !payload.chainTxHash.isBlank()) {
            settlementConfirmationService.initiateConfirmation(
                    payload.orchestrationPaymentId, payload.chainTxHash);
        }

        row.setStatus(PaymentCompletionOutbox.STATUS_SENT);
        row.setSentAt(LocalDateTime.now());
        row.setLastError(null);
        repository.save(row);
        log.info("Payment completion outbox dispatched: id={}, paymentId={}",
                id, payload.orchestrationPaymentId);
    }
}
