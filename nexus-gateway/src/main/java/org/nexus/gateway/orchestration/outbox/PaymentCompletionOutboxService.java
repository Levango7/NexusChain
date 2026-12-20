package org.nexus.gateway.orchestration.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.nexus.gateway.orchestration.model.OrchestratedPayment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;

/**
 * Writes the payment-completion outbox row inside the caller's payment-status
 * transaction and records retry state after a failed dispatch.
 */
@Service
public class PaymentCompletionOutboxService {

    private static final Logger log = LoggerFactory.getLogger(PaymentCompletionOutboxService.class);
    private static final int LAST_ERROR_MAX = 512;

    private final PaymentCompletionOutboxRepository repository;
    private final PaymentCompletionOutboxDispatcher dispatcher;
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Value("${nexus.completion-outbox.max-attempts:10}")
    private int maxAttempts = 10;

    public PaymentCompletionOutboxService(PaymentCompletionOutboxRepository repository,
                                          PaymentCompletionOutboxDispatcher dispatcher) {
        this.repository = repository;
        this.dispatcher = dispatcher;
    }

    /**
     * Must be called inside the same transaction that changes the payment to
     * SUCCEEDED. Joins that transaction; the row and the status commit together.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void enqueue(OrchestratedPayment payment) {
        if (payment == null || payment.getId() == null) {
            return;
        }
        PaymentCompletionPayload payload = new PaymentCompletionPayload();
        payload.orchestrationPaymentId = payment.getId();
        payload.paymentId = (long) payment.getId().hashCode();
        payload.amount = BigDecimal.valueOf(payment.getAmount());
        payload.currency = payment.getCurrency();
        payload.connector = payment.getConnectorId();
        payload.merchantId = payment.getMerchantId();
        payload.chainTxHash = payment.getTransactionHash();
        payload.payerAddress = payment.getPayerAddress();
        payload.payeeAddress = payment.getPayeeAddress();
        payload.occurredAt = Instant.now();
        payload.latencyMs = payment.getLatencyMs() != null ? payment.getLatencyMs() : 0L;
        payload.costBps = payment.getCostBps() != null ? payment.getCostBps() : 0;

        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize payment completion outbox payload", e);
        }
        LocalDateTime now = LocalDateTime.now();
        int inserted = repository.insertIgnore(payment.getId(), PaymentCompletionOutbox.EVENT_TYPE,
                json, PaymentCompletionOutbox.STATUS_PENDING, now, now);
        if (inserted == 0) {
            log.debug("Payment completion outbox already exists: paymentId={}", payment.getId());
        }
    }

    /**
     * Best-effort immediate dispatch after the status transaction commits. A
     * failure is intentionally swallowed here: the row stays PENDING and the
     * scheduler retries it.
     */
    public void dispatchNow(String paymentId) {
        repository.findByPaymentIdAndEventType(paymentId, PaymentCompletionOutbox.EVENT_TYPE)
                .filter(row -> PaymentCompletionOutbox.STATUS_PENDING.equals(row.getStatus()))
                .ifPresent(row -> dispatcher.dispatchOne(row.getId()));
    }

    /** Called after a rolled-back dispatch transaction; independent retry state update. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(Long id, String error) {
        repository.findById(id).ifPresent(row -> {
            if (!PaymentCompletionOutbox.STATUS_PENDING.equals(row.getStatus())) {
                return;
            }
            int attempts = row.getAttempts() + 1;
            row.setAttempts(attempts);
            row.setLastError(truncate(error));
            if (attempts >= maxAttempts) {
                row.setStatus(PaymentCompletionOutbox.STATUS_FAILED);
                log.error("Payment completion outbox reached max attempts, manual action required: id={}, paymentId={}, error={}",
                        id, row.getPaymentId(), error);
            } else {
                long backoffSeconds = Math.min(60L, 1L << Math.min(attempts, 6));
                row.setNextAttemptAt(LocalDateTime.now().plusSeconds(backoffSeconds));
            }
            repository.save(row);
        });
    }

    private String truncate(String message) {
        if (message == null) {
            return null;
        }
        return message.length() <= LAST_ERROR_MAX ? message : message.substring(0, LAST_ERROR_MAX);
    }
}
