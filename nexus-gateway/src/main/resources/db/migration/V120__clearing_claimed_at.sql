-- V120: claim timestamp for safe stale PROCESSING recovery.
-- Only PROCESSING rows older than the configured cutoff with NO ledger entries
-- for their orderId may be reset to PENDING and claimed again.
ALTER TABLE clearing_order ADD COLUMN claimed_at TIMESTAMP(6) NULL;
