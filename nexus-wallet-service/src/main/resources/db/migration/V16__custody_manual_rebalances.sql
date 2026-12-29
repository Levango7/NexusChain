-- V16（2026-12-29）：人工 cold→hot 调拨（受控记录，不自动冷签名/广播）。
--
-- 背景：自动 cold→hot 路径因缺少冷签名通道与审批/限额/热地址策略而 fail-closed。
--   本表只承载人工路线：OPERATOR/ADMIN 提案 → 两名不同 ADMIN 双签 → 线下冷签名/
--   转账并取得真实 txHash → 回填 txHash/证据确认 → 系统写两腿 REBALANCE 分录。
--
-- 状态：
--   PROPOSED —— 已登记，等待第一名 ADMIN 审批（提案人不能审批）
--   APPROVED —— 两名不同 ADMIN 已批准，等待线下转账与 txHash 回填
--   POSTED   —— 已确认，系统在同一事务内写 COLD-/HOT+ 两条 REBALANCE 分录
--   REJECTED —— 任一 ADMIN 拒绝
--   EXPIRED  —— 超过 TTL 未完成审批或确认
--
-- 关键不变量：
--   * 金额正数、最多 8 位小数；单笔/日累计限额在服务端强制，缺失配置时功能拒绝启用；
--   * hot_address/cold_address 在提案时快照自配置，确认时要求配置未变化；
--   * proposer / approver1 / approver2 必须是不同主体；确认人单独记录；
--   * 确认必须带真实 txHash 与 evidence_ref；系统不把该哈希当作已核链上事实。
CREATE TABLE IF NOT EXISTS custody_manual_rebalances (
    request_id        VARCHAR(64)    NOT NULL,
    asset             VARCHAR(16)    NOT NULL,
    amount            DECIMAL(36,18) NOT NULL,
    hot_address       VARCHAR(128)   NOT NULL,
    cold_address      VARCHAR(128)   NOT NULL,
    reason            VARCHAR(512)   NOT NULL,
    status            VARCHAR(16)    NOT NULL,
    created_by        VARCHAR(64)    NOT NULL,
    approver1         VARCHAR(64),
    approver2         VARCHAR(64),
    confirmed_by      VARCHAR(64),
    tx_hash           VARCHAR(128),
    evidence_ref      VARCHAR(256),
    ledger_entry_key  VARCHAR(128),
    rejected_by       VARCHAR(64),
    reject_reason     VARCHAR(512),
    expires_at        TIMESTAMP      NOT NULL,
    created_at        TIMESTAMP      NOT NULL,
    updated_at        TIMESTAMP      NOT NULL,
    version           BIGINT         NOT NULL DEFAULT 0,
    PRIMARY KEY (request_id),
    CONSTRAINT ck_custody_manual_rebalance_amount_positive CHECK (amount > 0),
    CONSTRAINT ck_custody_manual_rebalance_status
        CHECK (status IN ('PROPOSED','APPROVED','POSTED','REJECTED','EXPIRED'))
);

CREATE INDEX idx_custody_manual_rebalance_status_expires
    ON custody_manual_rebalances (status, expires_at);
CREATE INDEX idx_custody_manual_rebalance_created
    ON custody_manual_rebalances (created_at);

-- 人工调拨确认时按 chain_tx_hash 检查是否已被既有分录使用（防同一笔链上交易重复入账）。
CREATE INDEX idx_custody_ledger_chain_tx_hash
    ON custody_ledger_entries (chain_tx_hash);
