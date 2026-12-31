-- V127: persist ambiguous connector outcomes instead of silently failing over.
-- PROCESSING + UNKNOWN/UNAVAILABLE means the request may have reached the provider;
-- operators must query/reconcile before any retry or channel switch.
ALTER TABLE orchestrated_payments ADD COLUMN failure_kind VARCHAR(16) NULL;
ALTER TABLE orchestrated_payments ADD COLUMN failure_reason VARCHAR(512) NULL;
