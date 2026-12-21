-- V125: explicit, auditable links between terminal legacy RefundRequest rows
-- and orchestrated payments/refunds. No money movement or automatic guessing:
-- operators create links only after checking status/amount/merchant evidence.
CREATE TABLE legacy_refund_migrations (
    legacy_refund_id       BIGINT       NOT NULL,
    orchestrated_payment_id VARCHAR(64) NOT NULL,
    orchestrated_refund_id  VARCHAR(64) NULL,
    migration_type         VARCHAR(48)  NOT NULL,
    note                   VARCHAR(512) NULL,
    created_by             VARCHAR(128) NOT NULL,
    created_at             TIMESTAMP(6) NOT NULL,
    updated_at             TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (legacy_refund_id)
);
CREATE INDEX idx_lrm_payment ON legacy_refund_migrations (orchestrated_payment_id);
CREATE INDEX idx_lrm_refund ON legacy_refund_migrations (orchestrated_refund_id);
