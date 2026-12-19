-- V115: 人工打款任务台账（row 8：ManualPayoutExecutor 进程内台账持久化 + 核销）
--
-- 背景：ManualPayoutExecutor 原先把 reference→ticket 存在进程内 ConcurrentHashMap；
-- 重启后任务丢失，运营也没有待打款/已核销查询与核销入口。本迁移建立持久化台账：
--   · 同一 reference 唯一（幂等登记，不会重复建任务）；
--   · status=PENDING 表示待运营线下打款；SETTLED 表示运营已回填银行/渠道流水号核销；
--   · account_* 为打款去向快照；bank_ref / settled_by / settled_at 为核销留痕。

CREATE TABLE IF NOT EXISTS manual_payout_tasks (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    reference VARCHAR(128) NOT NULL COMMENT '出款幂等引用（调用方派生）',
    ticket VARCHAR(160) NOT NULL COMMENT '人工打款凭据号（MANUAL_PAYOUT_<reference>）',
    merchant_id BIGINT NOT NULL COMMENT '商户 ID',
    account_id BIGINT NULL COMMENT '出款账户 ID（快照）',
    account_type VARCHAR(32) NOT NULL COMMENT '打款去向类型快照',
    account_no VARCHAR(128) NOT NULL COMMENT '打款去向账号快照',
    account_name VARCHAR(128) NOT NULL COMMENT '打款去向户名快照',
    amount DECIMAL(36,18) NOT NULL COMMENT '打款金额',
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / SETTLED',
    bank_ref VARCHAR(128) NULL COMMENT '运营回填的银行/渠道流水号',
    settled_by VARCHAR(128) NULL COMMENT '核销操作人',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    settled_at TIMESTAMP NULL,
    version BIGINT NOT NULL DEFAULT 0,
    UNIQUE KEY uk_mpt_reference (reference),
    KEY idx_mpt_status_created (status, created_at),
    KEY idx_mpt_merchant (merchant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='人工打款待办/核销台账';
