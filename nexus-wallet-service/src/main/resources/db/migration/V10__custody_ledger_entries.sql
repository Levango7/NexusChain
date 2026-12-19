-- V10: 托管调整分录 + asset 标记（D Phase 1）
--
-- 背景：custody_balances 只有一个标量余额，任何直接 UPDATE 都无法回答
--   “谁、何时、为什么改了余额”。本迁移新增不可变分录 custody_ledger_entries；
--   余额仍保留 tier 主键，但增加 asset 列，当前只允许 NEX。
--
-- 为什么不本期改成 (tier, asset) 复合主键：
--   custody_balances 是可重建投影，本期先避免 @IdClass/Repository/全部集成测试
--   与 H2/MySQL ALTER PRIMARY KEY 的连锁风险。分录已带 (tier, asset)，
--   未来启用第二资产时可重建投影表（历史流水完整）。
--
-- 兼容性：
--   * 旧行全部标记 asset='NEX'；
--   * 旧非零余额生成 GENESIS 期初分录，保证“投影 = 期初 + POSTED 分录”；
--   * 余额为 0 的旧行不生成 0 金额分录（约束 amount <> 0），后续由受控 bootstrap
--     在首次注资时写 GENESIS；
--   * 不把历史 custody_withdrawal_debits 转成分录：历史已 DEBITED 的扣账已包含在
--     旧余额里，已反映到 GENESIS；历史 PENDING 仍由原表重试，首次成功扣账时
--     才写新的 WITHDRAWAL_DEBIT 分录。
--   * 不使用 MySQL 专有语法；H2(MODE=MySQL) 与 MySQL 8 双兼容。

CREATE TABLE IF NOT EXISTS custody_ledger_entries (
    id              BIGINT        NOT NULL AUTO_INCREMENT,
    entry_key       VARCHAR(128)  NOT NULL,             -- 幂等键（唯一）
    tier            VARCHAR(16)   NOT NULL,             -- HOT / WARM / COLD
    asset           VARCHAR(16)   NOT NULL,             -- NEX / USDT / ...
    amount          DECIMAL(36,18) NOT NULL,            -- 有符号：正=入账，负=出账
    entry_type      VARCHAR(32)   NOT NULL,             -- GENESIS / WITHDRAWAL_DEBIT / SWEEP / REBALANCE / ADJUSTMENT
    source          VARCHAR(32)   NOT NULL,             -- OPS_BOOTSTRAP / MIGRATION_V10 / WITHDRAWAL / CUSTODY_SWEEP / CUSTODY_REBALANCE / CHAIN_RECON / MANUAL_APPROVED
    status          VARCHAR(16)   NOT NULL,             -- PENDING / POSTED / REVERSED
    chain_tx_hash   VARCHAR(128),                       -- 可选的链上交易哈希（同一事务内回填）
    evidence_ref    VARCHAR(256),                       -- 链上快照/交易/对账单的证据引用
    reason          VARCHAR(512),                       -- 人可读原因
    created_by      VARCHAR(64)   NOT NULL,
    approved_by     VARCHAR(64)   NOT NULL,
    created_at      TIMESTAMP     NOT NULL,
    posted_at       TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_custody_ledger_entry_key (entry_key),
    INDEX idx_custody_ledger_tier_asset_status (tier, asset, status, created_at),
    INDEX idx_custody_ledger_type_created (entry_type, created_at),
    CONSTRAINT ck_custody_ledger_amount_nonzero CHECK (amount <> 0),
    CONSTRAINT ck_custody_ledger_status CHECK (status IN ('PENDING','POSTED','REVERSED'))
);

ALTER TABLE custody_balances ADD COLUMN asset VARCHAR(16) NOT NULL DEFAULT 'NEX';

-- 旧非零余额必须有一笔期初分录，否则投影与分录流水不闭合。
INSERT INTO custody_ledger_entries
    (entry_key, tier, asset, amount, entry_type, source, status,
     evidence_ref, reason, created_by, approved_by, created_at, posted_at)
SELECT CONCAT('GENESIS:', tier, ':NEX'), tier, 'NEX', balance, 'GENESIS', 'MIGRATION_V10', 'POSTED',
       'migration:V10:opening-balance', 'opening balance copied from legacy custody_balances',
       'flyway', 'migration', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP
FROM custody_balances
WHERE balance <> 0;
