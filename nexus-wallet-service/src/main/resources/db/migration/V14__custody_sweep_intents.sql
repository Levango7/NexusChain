-- V14（2026-12-07）：D Phase 1b —— 手工 HOT→COLD 归集意图/状态机。
--
-- 背景：ledger mode 下 custody_balances 的唯一写入口是 CustodyLedgerService，
--   旧的 DefaultCustodyService.depositToCold 被硬禁，热钱包 cap/归集在生产形态下不可用。
--   本表给「手工归集」提供 durable intent：
--     PENDING    —— 意图已登记，尚未抢占执行
--     EXECUTING  —— 已抢占。两种形态必须人工区分：(a) 抢占后、过账前崩溃 ⇒ 没有任何
--                   账本腿，也绝不可能已广播；(b) 两腿已 POSTED（HOT- / COLD+）后
--                   广播中/曾广播但未回填哈希 ⇒ 可能已出账。v1 没有自动清理入口，
--                   `/custody/sweeps/anomalies` 只保证两类都可见。
--     COMPLETED  —— 链上成功、两腿 POSTED 并回填 txHash
--     FAILED     —— 确定未动账：两腿分录已 REVERSED、余额已恢复
--     UNVERIFIED —— 结果不明（含 signing 审批仍 OPEN）：分录保持 POSTED（按“可能已出”
--                   处理），等人工核对/审批处置
--
-- 顺序为什么是「先记账、再广播」：若先广播，HOT 余额不足/冷钱包 cap 只能在广播后才发现，
--   届时无法回滚链上动作；先 post 两腿分录把余额扣住，确定失败再用 REVERSED 分录恢复，
--   不变量（余额 = sum(POSTED)）始终成立。
--
-- 同一 request_id 的重试按状态短路：COMPLETED/FAILED/UNVERIFIED/EXECUTING 均不会再广播，
--   新的一次归集必须换新 request_id。
--
-- DDL 采用 H2(MODE=MySQL) 与 MySQL 8 双兼容写法（与 V5/V10 同口径）。
CREATE TABLE IF NOT EXISTS custody_sweep_intents (
    request_id     VARCHAR(64)    NOT NULL,            -- 幂等键（调用方提供）
    cold_address   VARCHAR(128)   NOT NULL,            -- 目标冷钱包地址
    amount         DECIMAL(36,18) NOT NULL,            -- 归集金额（正数）
    asset          VARCHAR(16)    NOT NULL,            -- 当前 Phase 1 仅 NEX
    status         VARCHAR(16)    NOT NULL,            -- PENDING/EXECUTING/COMPLETED/FAILED/UNVERIFIED
    chain_tx_hash  VARCHAR(128),                       -- 链上成功后的哈希
    reason         VARCHAR(1024),                      -- 失败/不明原因，供人工核对
    created_by     VARCHAR(64)    NOT NULL,            -- 发起归集的 ADMIN 标识（审计）
    executed_at    TIMESTAMP,                          -- 抢占执行时间
    created_at     TIMESTAMP      NOT NULL,
    updated_at     TIMESTAMP      NOT NULL,
    version        BIGINT         NOT NULL DEFAULT 0,  -- @Version
    PRIMARY KEY (request_id),
    CONSTRAINT ck_custody_sweep_amount_positive CHECK (amount > 0),
    CONSTRAINT ck_custody_sweep_status
        CHECK (status IN ('PENDING','EXECUTING','COMPLETED','FAILED','UNVERIFIED'))
);

-- 异常队列（EXECUTING/UNVERIFIED）与状态短路查询
CREATE INDEX idx_custody_sweep_status_updated
    ON custody_sweep_intents (status, updated_at);
