package org.nexus.gateway.orchestration.service;

import org.nexus.analytics.event.PaymentCompletedEvent;
import org.nexus.gateway.orchestration.model.OrchPaymentStatus;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.nexus.gateway.orchestration.outbox.PaymentCompletionOutboxService;
import org.nexus.gateway.orchestration.repository.OrchestratedPaymentRepository;
import org.nexus.gateway.orchestration.settlement.ChainSettlementConfirmationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

/**
 * Payment callback persistence and provider-state transition gate.
 *
 * <p>Provider callbacks used to call {@code save()} directly, only changing the
 * status: no webhook, no clearing event, no settlement confirmation. They also
 * allowed a late PROCESSING notification to move a SUCCEEDED payment backwards.
 * This service locks the row, applies the monotonic transition, and only the
 * winner of PROCESSING/CREATED → SUCCEEDED publishes the completion event
 * (which creates the clearing order) and initiates settlement confirmation.
 * Webhook/events run after commit; duplicate callbacks observe the same state
 * and produce no side effects.</p>
 */
@Service
public class PaymentCallbackService {

    private static final Logger log = LoggerFactory.getLogger(PaymentCallbackService.class);

    private final OrchestratedPaymentRepository paymentRepository;
    private final OrchestrationWebhookDispatcher webhookDispatcher;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final ChainSettlementConfirmationService settlementConfirmationService;
    private PaymentCompletionOutboxService completionOutboxService;

    /** One-arg constructor kept for direct construction in legacy tests. */
    public PaymentCallbackService(OrchestratedPaymentRepository paymentRepository) {
        this(paymentRepository, null, null, (ChainSettlementConfirmationService) null);
    }

    /** Spring wiring. Confirmation service is optional (analytics-only profiles). */
    @Autowired
    public PaymentCallbackService(OrchestratedPaymentRepository paymentRepository,
                                  OrchestrationWebhookDispatcher webhookDispatcher,
                                  ApplicationEventPublisher applicationEventPublisher,
                                  ObjectProvider<ChainSettlementConfirmationService> confirmationProvider) {
        this(paymentRepository, webhookDispatcher, applicationEventPublisher,
                confirmationProvider == null ? null : confirmationProvider.getIfAvailable());
    }

    /** Explicit constructor for unit tests and non-Spring callers. */
    public PaymentCallbackService(OrchestratedPaymentRepository paymentRepository,
                                  OrchestrationWebhookDispatcher webhookDispatcher,
                                  ApplicationEventPublisher applicationEventPublisher,
                                  ChainSettlementConfirmationService settlementConfirmationService) {
        this.paymentRepository = paymentRepository;
        this.webhookDispatcher = webhookDispatcher;
        this.applicationEventPublisher = applicationEventPublisher;
        this.settlementConfirmationService = settlementConfirmationService;
    }

    @Autowired(required = false)
    public void setCompletionOutboxService(PaymentCompletionOutboxService completionOutboxService) {
        this.completionOutboxService = completionOutboxService;
    }

    /**
     * 根据支付订单 ID 查询。
     */
    public Optional<OrchestratedPayment> findById(String paymentId) {
        return paymentRepository.findById(paymentId);
    }

    /**
     * Persist a provider-reported status change.
     *
     * <p>Locks and reloads the current row, so the caller's possibly stale
     * snapshot cannot move a terminal state backwards. Completion side effects
     * are scheduled after commit and exactly once for the winning transition.</p>
     */
    @Transactional
    public OrchestratedPayment save(OrchestratedPayment incoming) {
        if (incoming == null || incoming.getId() == null) {
            return paymentRepository.save(incoming);
        }
        OrchestratedPayment current = paymentRepository.findByIdForUpdate(incoming.getId()).orElse(null);
        if (current == null) {
            return paymentRepository.save(incoming);
        }

        OrchPaymentStatus from = current.getStatus();
        OrchPaymentStatus to = incoming.getStatus();
        if (!shouldTransition(from, to)) {
            if (to == OrchPaymentStatus.SUCCEEDED && from == OrchPaymentStatus.SUCCEEDED
                    && current.getConfirmedAt() == null && incoming.getConfirmedAt() != null) {
                current.setConfirmedAt(incoming.getConfirmedAt());
                current = paymentRepository.save(current);
            }
            return current;
        }

        current.setStatus(to);
        if (to == OrchPaymentStatus.SUCCEEDED) {
            current.setFailureKind(null);
            current.setFailureReason(null);
        }
        if (to == OrchPaymentStatus.SUCCEEDED && current.getConfirmedAt() == null) {
            current.setConfirmedAt(incoming.getConfirmedAt() != null
                    ? incoming.getConfirmedAt() : Instant.now());
        }
        // Provider identifiers discovered by a later notification must not be lost.
        if (current.getConnectorPaymentId() == null && incoming.getConnectorPaymentId() != null) {
            current.setConnectorPaymentId(incoming.getConnectorPaymentId());
        }
        if (current.getTransactionHash() == null && incoming.getTransactionHash() != null) {
            current.setTransactionHash(incoming.getTransactionHash());
        }

        final boolean newlySucceeded = to == OrchPaymentStatus.SUCCEEDED;
        OrchestratedPayment saved = paymentRepository.save(current);
        if (newlySucceeded && completionOutboxService != null) {
            // Same transaction as the status change: commit of SUCCEEDED and the
            // durable completion event are atomic. A crash afterwards cannot lose clearing.
            completionOutboxService.enqueue(saved);
        } else if (!newlySucceeded && completionOutboxService != null) {
            // Non-success status webhooks are snapshotted in the same transaction
            // so a crash after commit cannot lose them.
            completionOutboxService.enqueueStatusWebhook(saved);
        }
        afterCommit(() -> sideEffectsAfterCommit(saved, newlySucceeded));
        return saved;
    }

    /**
     * Monotonic state gate. A successful charge may be proven after a local
     * FAILED/EXPIRED/CANCELLED state (money really arrived), but it may never
     * be downgraded by a late PROCESSING notification. REFUNDED is terminal for
     * this payment's success event; SUCCEEDED may transition only to REFUNDED.
     */
    static boolean shouldTransition(OrchPaymentStatus from, OrchPaymentStatus to) {
        if (to == null || to == from) {
            return false;
        }
        if (from == null) {
            return true;
        }
        if (to == OrchPaymentStatus.SUCCEEDED) {
            return from != OrchPaymentStatus.REFUNDED;
        }
        if (from == OrchPaymentStatus.SUCCEEDED) {
            return to == OrchPaymentStatus.REFUNDED;
        }
        if (from == OrchPaymentStatus.REFUNDED) {
            return false;
        }
        if (from == OrchPaymentStatus.FAILED
                || from == OrchPaymentStatus.CANCELLED
                || from == OrchPaymentStatus.EXPIRED) {
            return false;
        }
        // REFUNDED is only reachable from a successful payment, not from PROCESSING.
        return to != OrchPaymentStatus.REFUNDED;
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private void sideEffectsAfterCommit(OrchestratedPayment payment, boolean newlySucceeded) {
        // Non-success status webhooks are dispatched by the durable outbox when
        // available; only fall back to the in-process path without it. SUCCEEDED
        // still dispatches immediately here (the completion outbox has its own copy).
        boolean durableStatusWebhook = completionOutboxService != null
                && payment.getStatus() != OrchPaymentStatus.SUCCEEDED;
        if (webhookDispatcher != null && !durableStatusWebhook) {
            try {
                webhookDispatcher.dispatch(payment);
            } catch (RuntimeException e) {
                log.warn("Webhook dispatch failed for payment {} after callback: {}",
                        payment.getId(), e.getMessage());
            }
        }
        if (!newlySucceeded) {
            return;
        }
        if (completionOutboxService != null) {
            try {
                completionOutboxService.dispatchNow(payment.getId());
            } catch (RuntimeException e) {
                // The row is already committed PENDING; the scheduled publisher retries it.
                log.warn("Immediate completion outbox dispatch failed for payment {}: {}",
                        payment.getId(), e.getMessage());
            }
            return;
        }
        publishPaymentCompleted(payment);
        initiateSettlementConfirmation(payment);
    }

    private void publishPaymentCompleted(OrchestratedPayment payment) {
        if (applicationEventPublisher == null) {
            return;
        }
        try {
            Long paymentId = payment.getId() != null ? (long) payment.getId().hashCode() : null;
            applicationEventPublisher.publishEvent(new PaymentCompletedEvent(
                    this,
                    paymentId,
                    payment.getId(),
                    BigDecimal.valueOf(payment.getAmount()),
                    payment.getCurrency(),
                    payment.getConnectorId(),
                    payment.getMerchantId(),
                    payment.getTransactionHash(),
                    payment.getPayerAddress(),
                    payment.getPayeeAddress(),
                    Instant.now(),
                    payment.getLatencyMs() != null ? payment.getLatencyMs() : 0L,
                    payment.getCostBps() != null ? payment.getCostBps() : 0
            ));
        } catch (RuntimeException e) {
            log.warn("Failed to publish PaymentCompletedEvent for {}: {}", payment.getId(), e.getMessage());
        }
    }

    private void initiateSettlementConfirmation(OrchestratedPayment payment) {
        if (settlementConfirmationService == null
                || payment.getTransactionHash() == null
                || payment.getTransactionHash().isBlank()) {
            return;
        }
        try {
            settlementConfirmationService.initiateConfirmation(payment.getId(), payment.getTransactionHash());
        } catch (RuntimeException e) {
            log.warn("Settlement confirmation initiation failed for payment {}: {}",
                    payment.getId(), e.getMessage());
        }
    }
}
