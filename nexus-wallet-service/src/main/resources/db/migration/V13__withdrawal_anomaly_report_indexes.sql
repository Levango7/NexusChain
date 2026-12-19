-- V13（2026-12-07）：提现异常只读报告的排序/过滤索引。
--
-- 报告三个查询都是「status 过滤 + 时间正序取 limit+1」：
--   executedUnverified: status='EXECUTED_UNVERIFIED' ORDER BY created_at ASC
--   staleExecuting:     status='EXECUTING' AND updated_at < ? ORDER BY updated_at ASC
--   missingDebit:       status IN ('EXECUTED','EXECUTED_UNVERIFIED') ORDER BY executed_at ASC
-- 原只有 idx_status(status)；时间排序需 filesort，历史提现增长后扫描成本随表线性上升。
-- InnoDB 二级索引自带主键，可支撑 (created_at, id)/(updated_at, id)/(executed_at, id)
-- 的稳定次序；H2 MODE=MySQL 同样支持该复合索引语法。
CREATE INDEX idx_withdrawal_status_created
    ON withdrawal_requests (status, created_at);

CREATE INDEX idx_withdrawal_status_updated
    ON withdrawal_requests (status, updated_at);

CREATE INDEX idx_withdrawal_status_executed
    ON withdrawal_requests (status, executed_at);
