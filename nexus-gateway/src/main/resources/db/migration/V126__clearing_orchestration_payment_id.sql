-- V126: persist the authoritative orchestration payment identity on clearing orders.
-- Legacy rows keep payment_id (a lossy String.hashCode value) for compatibility;
-- new rows always use orchestration_payment_id for idempotency and reconciliation.
ALTER TABLE clearing_order ADD COLUMN orchestration_payment_id VARCHAR(64) NULL;
ALTER TABLE clearing_order
    ADD CONSTRAINT uk_clearing_order_orchestration_payment_id
    UNIQUE (orchestration_payment_id);
