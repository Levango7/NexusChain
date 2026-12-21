package org.nexus.gateway.orchestration.outbox;

import java.time.Instant;

/**
 * Immutable-enough snapshot for a non-SUCCEEDED payment status webhook. Keeping
 * the status and fields in the outbox payload prevents a later transition (for
 * example PROCESSING -> SUCCEEDED) from rewriting the event that is retried.
 */
public class PaymentStatusWebhookPayload {
    public String orchestrationPaymentId;
    public Long merchantId;
    public String notifyUrl;
    public String status;
    public long amount;
    public String currency;
    public String connectorId;
    public String transactionHash;
    public Instant createdAt;
    public Instant confirmedAt;
}
