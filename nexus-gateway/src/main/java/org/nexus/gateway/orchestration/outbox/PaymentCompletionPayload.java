package org.nexus.gateway.orchestration.outbox;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * JSON-serialised into {@link PaymentCompletionOutbox#getPayload()}. Public
 * fields keep the outbox format stable and independent of Spring event objects.
 */
public class PaymentCompletionPayload {
    public String orchestrationPaymentId;
    /** Legacy compatibility correlation only; never use as a financial identity key. */
    public Long paymentId;
    public BigDecimal amount;
    public String currency;
    public String connector;
    public Long merchantId;
    public String chainTxHash;
    public String payerAddress;
    public String payeeAddress;
    public Instant occurredAt;
    public long latencyMs;
    public int costBps;
}
