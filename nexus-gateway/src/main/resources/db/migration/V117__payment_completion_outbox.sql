-- V117: durable payment completion outbox.
--
-- The payment SUCCEEDED row and a PENDING completion row commit in the same
-- transaction. PaymentCompletionOutboxDispatcher then publishes the completion
-- event (clearing/analytics) and settlement confirmation in one transaction and
-- marks the row SENT. A crash after commit is retried by the scheduler instead
-- of losing the clearing order. ClearingOrderRepository.existsByPaymentId makes
-- replays idempotent.

CREATE TABLE payment_completion_outbox (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    payment_id       VARCHAR(64)  NOT NULL COMMENT 'orchestrated_payments.id',
    event_type       VARCHAR(32)  NOT NULL COMMENT 'PAYMENT_COMPLETED',
    payload          TEXT         NOT NULL COMMENT 'PaymentCompletionPayload JSON',
    status           VARCHAR(16)  NOT NULL COMMENT 'PENDING/SENT/FAILED',
    attempts         INT          NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMP(6) NOT NULL,
    last_error       VARCHAR(512) NULL,
    created_at       TIMESTAMP(6) NOT NULL,
    sent_at          TIMESTAMP(6) NULL,
    version          BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT uk_pco_payment_event UNIQUE (payment_id, event_type)
);
CREATE INDEX idx_pco_status_next ON payment_completion_outbox (status, next_attempt_at);
