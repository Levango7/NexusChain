-- V11: 旧 debit 行与 ledger 一致性标记 + GENESIS 正数约束
--
-- 1) custody_withdrawal_debits.ledger_entry_required：
--    旧（V9/V10 之前）DEBITED 行没有 ledger 分录，已包含在 V10 的 GENESIS 期初余额里，
--    因此默认 FALSE，不能按“缺分录”告警；新代码创建的 debit 意图一律置 TRUE，
--    若 DEBITED 后没有对应 POSTED 分录，由对账任务报 CRITICAL。
-- 2) GENESIS 只允许正数：防止负 legacy balance 写出负期初。
--
-- H2(MODE=MySQL) 与 MySQL 8 双兼容。

ALTER TABLE custody_withdrawal_debits
    ADD COLUMN ledger_entry_required BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE custody_ledger_entries
    ADD CONSTRAINT ck_custody_ledger_genesis_positive
    CHECK (entry_type <> 'GENESIS' OR amount > 0);