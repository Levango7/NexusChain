-- V124: optional per-refund Ledger posting marker for the default-off
-- nexus.refund-ledger.enabled feature. NULL means the scheduler has not yet
-- handled this SUCCEEDED refund; POSTED / NOT_APPLICABLE are terminal markers.
ALTER TABLE orchestrated_refunds ADD COLUMN ledger_posting_state VARCHAR(24);
