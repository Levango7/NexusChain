-- V118: durable pre-channel idempotency reservation.
--
-- Redis tryClaim remains the fast path, but it can be lost on flush/eviction.
-- This unique row is inserted before any connector call; the loser either gets
-- the committed payment or an in-flight 409 instead of invoking the PSP twice.
-- expires_at allows reclaiming a creator that crashed before the payment row
-- was persisted (default TTL 20 minutes; committed claims are never stolen).

CREATE TABLE payment_request_claims (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    merchant_id  BIGINT       NOT NULL,
    request_id   VARCHAR(128) NOT NULL,
    payment_id   VARCHAR(64)  NOT NULL,
    created_at   TIMESTAMP(6) NOT NULL,
    expires_at   TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_prc_merchant_request UNIQUE (merchant_id, request_id)
);
CREATE INDEX idx_prc_expires_at ON payment_request_claims (expires_at);
