package org.nexus.gateway.orchestration.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.nexus.analytics.event.PaymentCompletedEvent;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.nexus.gateway.orchestration.service.OrchestrationWebhookDispatcher;
import org.nexus.gateway.orchestration.settlement.ChainSettlementConfirmationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
    private OrchestrationWebhookDispatcher webhookDispatcher;
    private OrchestratedPaymentRepository paymentRepository;

    public PaymentCompletionOutboxDispatcher(
            PaymentCompletionOutboxRepository repository,
            ApplicationEventPublisher eventPublisher,
            ObjectProvider<ChainSettlementConfirmationService> confirmationProvider) {
        this.repository = repository;
        this.eventPublisher = eventPublisher;
        this.settlementConfirmationService = confirmationProvider == null
                ? null : confirmationProvider.getIfAvailable();
    }

    @Autowired(required = false)
    public void setWebhookDispatcher(OrchestrationWebhookDispatcher webhookDispatcher) {
        this.webhookDispatcher = webhookDispatcher;
    }

    @Autowired(required = false)
    public void setPaymentRepository(OrchestratedPaymentRepository paymentRepository) {
        this.paymentRepository = paymentRepository;
    }

    @Transactional
    public void dispatchOne(Long id) {
        PaymentCompletionOutbox row = repository.findByIdForUpdate(id).orElse(null);
        if (row == null || !PaymentCompletionOutbox.STATUS_PENDING.equals(row.getStatus())) {
            return;
        }
        if (row.getEventType() != null
                && row.getEventType().startsWith(PaymentCompletionOutbox.EVENT_TYPE_WEBHOOK_PREFIX)) {
            dispatchStatusWebhook(row);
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
                payload.orchestrationPaymentId,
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

        // Close the crash-after-commit gap for the success webhook too. The
        // dispatcher is async and WebhookDeliveryService dedups by paymentId +
        // event; repeated callback/outbox attempts therefore enqueue at most one
        // active delivery. (Non-success transient webhooks remain best-effort.)
        if (webhookDispatcher != null && paymentRepository != null
                && payload.orchestrationPaymentId != null) {
            OrchestratedPayment payment = paymentRepository
                    .findById(payload.orchestrationPaymentId).orElse(null);
            if (payment != null) {
                webhookDispatcher.dispatch(payment);
            }
        }

        row.setStatus(PaymentCompletionOutbox.STATUS_SENT);
        row.setSentAt(LocalDateTime.now());
        row.setLastError(null);
        repository.save(row);
        log.info("Payment completion outbox dispatched: id={}, paymentId={}",
                id, payload.orchestrationPaymentId);
    }

    /**
     * Retry path for non-SUCCEEDED status webhooks. The snapshot carries the old
     * status/fields; dispatch is async and idempotent per paymentId:status in
     * WebhookDeliveryService (or OrchestrationWebhookDispatcher's fallback).
     */
    private void dispatchStatusWebhook(PaymentCompletionOutbox row) {
        PaymentStatusWebhookPayload payload;
        try {
            payload = objectMapper.readValue(row.getPayload(), PaymentStatusWebhookPayload.class);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid payment status webhook outbox payload for row "
                    + row.getId(), e);
        }
        if (webhookDispatcher == null) {
            throw new IllegalStateException("Webhook dispatcher unavailable for outbox row " + row.getId());
        }
        OrchPaymentStatus status;
        try {
            status = OrchPaymentStatus.valueOf(payload.status);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid payment status in outbox row " + row.getId(), e);
        }
        OrchestratedPayment snapshot = new OrchestratedPayment();
        snapshot.setId(payload.orchestrationPaymentId);
        snapshot.setMerchantId(payload.merchantId);
        snapshot.setNotifyUrl(payload.notifyUrl);
        snapshot.setStatus(status);
        snapshot.setAmount(payload.amount);
        snapshot.setCurrency(payload.currency);
        snapshot.setConnectorId(payload.connectorId);
        snapshot.setTransactionHash(payload.transactionHash);
        snapshot.setCreatedAt(payload.createdAt);
        snapshot.setConfirmedAt(payload.confirmedAt);
        webhookDispatcher.dispatch(snapshot);
        row.setStatus(PaymentCompletionOutbox.STATUS_SENT);
        row.setSentAt(LocalDateTime.now());
        row.setLastError(null);
        repository.save(row);
        log.info("Payment status webhook outbox dispatched: id={}, paymentId={}, status={}",
                row.getId(), payload.orchestrationPaymentId, status);
    }
}
