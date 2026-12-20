-- V116: orchestration idempotency is merchant-scoped.
--
-- request_id is a caller-chosen idempotency key. The old global unique index let
-- merchant B reuse merchant A's key (and read A's payment through the Redis
-- mapping), while a 24h Redis TTL could outlive the DB row and cause a second
-- charge attempt. The DB uniqueness is now (merchant_id, request_id); the
-- application also checks this durable mapping before calling any connector.

ALTER TABLE orchestrated_payments
    DROP INDEX uk_op_request_id,
    ADD CONSTRAINT uk_op_request_id UNIQUE (merchant_id, request_id);
