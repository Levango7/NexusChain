-- V111: Webhook 投递独立调度 + 事件类型去重键（R11 / A2）。
--
-- next_attempt_at：独立调度器只扫描到期记录（status IN (PENDING, RETRYING)
--   AND next_attempt_at <= now）。
-- event_type：同一 payment_id + event_type 只保留一条有效投递记录，修复
--   旧代码把事件名当作 status 列查询导致的去重恒不命中。
--   历史行该列为 NULL，不参与新去重；新行由 WebhookDeliveryService 写入。
--
-- DDL 采用 H2(MODE=MySQL) 与 MySQL8 双兼容写法（与 V98/V103/V109 同口径）。
ALTER TABLE webhook_deliveries ADD COLUMN next_attempt_at TIMESTAMP(6) NULL;
ALTER TABLE webhook_deliveries ADD COLUMN event_type VARCHAR(64) NULL;

-- 回填升级前遗留的 PENDING/RETRYING：调度器只取 next_attempt_at <= now，
-- 新列为 NULL 会让这些记录永远不被捞取（升级即静默丢弃未投递通知）。
UPDATE webhook_deliveries
SET next_attempt_at = COALESCE(last_attempt_at, created_at)
WHERE status IN ('PENDING', 'RETRYING')
  AND next_attempt_at IS NULL;

CREATE INDEX idx_wd_status_next ON webhook_deliveries (status, next_attempt_at);
CREATE INDEX idx_wd_payment_event ON webhook_deliveries (payment_id, event_type);
-- 不建 (payment_id,event_type,status) 唯一索引：死信重投会保留旧 DEAD_LETTER
-- 记录并新建 PENDING，新记录再次死信时会与旧行同状态冲突。并发去重由
-- WebhookDeliveryService 的先查后插 + 单调度器 ShedLock 共同收敛；多副本
-- 极端竞态仍是已知残余（不宣称强幂等）。