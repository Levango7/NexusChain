-- V9: 提现出款 HOT 扣账 durable intent（2026-12-04，docs/money-outlet-boundary.md §3.1）
--
-- 背景：提现执行成功后，托管账本 HOT 余额此前没有任何扣减入口 ⇒
--   `custody_balances.HOT` 只增不减，账面余额与链上热钱包实际余额持续背离。
--   本表为每笔提现请求记录一次幂等扣账意图，与提现 EXECUTED/EXECUTED_UNVERIFIED
--   状态在同一本地事务内写入；余额实际扣减在 HOT 余额足够时同事务完成，
--   不足时保持 PENDING 并告警/重试，绝不把余额扣成负数，也绝不因扣账失败
--   回滚已上链的执行结果。
--
-- 状态：
--   PENDING —— 已登记出款意图，但 HOT 余额不足，等待补足/重试（需人工关注）
--   DEBITED —— HOT 余额已扣减，本请求完成（重复调用幂等跳过）
--
-- DDL 采用 H2(MODE=MySQL) 与 MySQL 8 双兼容写法（与 V1/V5 同口径）。
CREATE TABLE IF NOT EXISTS custody_withdrawal_debits (
    request_id   VARCHAR(64)    NOT NULL,             -- 提现请求 ID（幂等键，= withdrawal_requests.request_id）
    amount       DECIMAL(36,18) NOT NULL,             -- 本笔出款金额
    currency     VARCHAR(16)    NOT NULL,             -- 币种（当前托管仅支持 NEX）
    status       VARCHAR(16)    NOT NULL,             -- PENDING / DEBITED
    created_at   TIMESTAMP      NOT NULL,
    updated_at   TIMESTAMP      NOT NULL,
    version      BIGINT         NOT NULL DEFAULT 0,   -- 乐观锁版本号（@Version）
    PRIMARY KEY (request_id),
    CONSTRAINT ck_custody_withdrawal_debits_amount CHECK (amount > 0),
    CONSTRAINT ck_custody_withdrawal_debits_status CHECK (status IN ('PENDING', 'DEBITED'))
);

CREATE INDEX idx_custody_withdrawal_debits_status
    ON custody_withdrawal_debits (status, created_at);
