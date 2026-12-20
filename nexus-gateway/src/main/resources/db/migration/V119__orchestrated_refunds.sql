-- V119: durable full-refund state for orchestrated payments.
--
-- A refund is claimed in a short transaction while locking the payment row,
-- the connector is called outside any DB transaction, and success flips both
-- the refund to SUCCEEDED and the payment to REFUNDED atomically. request_id
-- is unique per merchant for retry-safe POSTs. Partial refunds are rejected
-- until a partial-refund ledger exists.

CREATE TABLE orchestrated_refunds (
    id                   VARCHAR(64)  NOT NULL,
    merchant_id          BIGINT       NOT NULL,
    payment_id           VARCHAR(64)  NOT NULL,
    request_id           VARCHAR(128) NOT NULL,
    amount               BIGINT       NOT NULL,
    currency             VARCHAR(16)  NOT NULL,
    status               VARCHAR(24)  NOT NULL,
    connector_id         VARCHAR(64)  NULL,
    connector_refund_id  VARCHAR(128) NULL,
    approval_id          VARCHAR(128) NULL,
    error_message        VARCHAR(512) NULL,
    created_at           TIMESTAMP(6) NOT NULL,
    updated_at           TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_or_merchant_request UNIQUE (merchant_id, request_id)
);
CREATE INDEX idx_or_payment ON orchestrated_refunds (payment_id);
CREATE INDEX idx_or_status ON orchestrated_refunds (status);
