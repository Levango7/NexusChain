-- V17（2026-12-29）：人工 cold→hot 调拨的数据库级防重复 bottom line。
--
-- V16 的 tx_hash 可为空（提案/审批阶段尚无链上哈希）；确认后回填真实哈希。
-- 本唯一索引允许任意多行 NULL，但保证同一非空 tx_hash 最多落在一个提案上，
-- 与应用层 `custody_ledger_entries.chain_tx_hash` 查重形成双保险。
CREATE UNIQUE INDEX uk_custody_manual_rebalances_tx_hash
    ON custody_manual_rebalances (tx_hash);
