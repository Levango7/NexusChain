-- V15（2026-12-10）：D Phase 2 —— ADJUSTMENT 提案/双人审批状态机。
--
-- 背景：账本完整性监控只告警不修复；此前差异只能人工受控 SQL 补 ADJUSTMENT 分录，
--   没有审批链、证据与幂等结构。本表把「差异修正」变成可审计提案：
--     PROPOSED  —— 已登记，等待两名不同 ADMIN 审批（提案人不能审批）
--     APPROVED  —— 第一签完成
--     POSTED    —— 第二签完成，系统在同一事务内写 ADJUSTMENT 分录并更新投影
--     REJECTED  —— 任一 ADMIN 拒绝
--     EXPIRED   —— 超过 TTL 未完成双签
--     STALE     —— 审批时账本余额已变化，提案作废，需重新发起
--
-- 关键不变量：
--   * 金额有符号且非零；写入前在行锁下校验「当前余额 == 提案快照」；
--   * 单笔/日累计限额在服务端强制，缺失配置时整个功能拒绝启用（fail-closed）；
--   * 第二签达成后自动 POSTED，不提供手工 post 端点；
--   * proposer / approver1 / approver2 必须是不同主体，双人控制由调用方 IAM 保证。
CREATE TABLE IF NOT EXISTS custody_adjustment_proposals (
    request_id        VARCHAR(64)    NOT NULL,
    tier              VARCHAR(16)    NOT NULL,            -- HOT / WARM / COLD
    asset             VARCHAR(16)    NOT NULL,            -- 当前仅 NEX
    amount            DECIMAL(36,18) NOT NULL,            -- 有符号，非零
    reason_code       VARCHAR(32)    NOT NULL,            -- CHAIN_RECON / MANUAL_CORRECTION / FEE_CORRECTION / MIGRATION / OTHER
    evidence_ref      VARCHAR(256)   NOT NULL,
    observed_balance  DECIMAL(36,18) NOT NULL,            -- 外部观察/业务核对值（CHAIN_RECON 必填且 amount=observed-ledger）
    ledger_balance    DECIMAL(36,18) NOT NULL,            -- 提案时的账本快照；审批时行锁复检
    block_height      BIGINT,
    snapshot_digest   VARCHAR(128),
    status            VARCHAR(16)    NOT NULL,            -- PROPOSED/APPROVED/POSTED/REJECTED/EXPIRED/STALE
    created_by        VARCHAR(64)    NOT NULL,
    approver1         VARCHAR(64),
    approver2         VARCHAR(64),
    rejected_by       VARCHAR(64),
    reject_reason     VARCHAR(512),
    ledger_entry_key  VARCHAR(128),
    expires_at        TIMESTAMP      NOT NULL,
    created_at        TIMESTAMP      NOT NULL,
    updated_at        TIMESTAMP      NOT NULL,
    version           BIGINT         NOT NULL DEFAULT 0,
    PRIMARY KEY (request_id),
    CONSTRAINT ck_custody_adjustment_amount_nonzero CHECK (amount <> 0),
    CONSTRAINT ck_custody_adjustment_status
        CHECK (status IN ('PROPOSED','APPROVED','POSTED','REJECTED','EXPIRED','STALE'))
);

CREATE INDEX idx_custody_adjustment_status_expires
    ON custody_adjustment_proposals (status, expires_at);
CREATE INDEX idx_custody_adjustment_created
    ON custody_adjustment_proposals (created_at);
