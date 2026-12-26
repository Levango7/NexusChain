-- V121: cumulative refunded amount for full and partial orchestrated refunds.
-- Existing rows default to 0; partial refund requires connector-specific keyed idempotency.
ALTER TABLE orchestrated_payments ADD COLUMN refunded_amount BIGINT NOT NULL DEFAULT 0;
-- Preserve the invariant for already fully refunded rows before this column existed.
UPDATE orchestrated_payments SET refunded_amount = amount WHERE status = 'REFUNDED';
