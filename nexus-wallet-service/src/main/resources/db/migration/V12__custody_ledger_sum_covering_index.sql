-- V12（2026-12-06）：完整性监控 SUM(tier, asset, status) 覆盖索引。
--
-- 监控每 5 分钟对 custody_ledger_entries 做
--   SELECT sum(amount) WHERE tier=? AND asset=? AND status='POSTED'
-- 原索引 idx_custody_ledger_tier_asset_status 不含 amount，需要回表；分录是
-- append-only，表随提现历史线性增长。覆盖索引让 SUM 只扫索引，缩短监控持有
-- HOT 行锁的窗口（HOT 锁与提现扣账争用同一行）。
CREATE INDEX idx_custody_ledger_sum_cover
    ON custody_ledger_entries (tier, asset, status, amount);
