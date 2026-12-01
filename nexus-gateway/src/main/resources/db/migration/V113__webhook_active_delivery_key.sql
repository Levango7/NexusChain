-- V113: Webhook 有效投递去重键（多副本并发兜底）。
--
-- 问题：V111 的 event_type 去重是“先查后插”，两个副本可同时查空并各插一条
-- PENDING；单调度器的 ShedLock 只能串行化投递，不能阻止入队并发。
--
-- 方案：active_key = payment_id:event_type，仅在 PENDING/RETRYING 时非空；
-- DELIVERED/DEAD_LETTER 置 NULL。唯一索引允许多个 NULL，所以：
--   - 同一 payment+event 的并发入队只有一个能成功；
--   - 死信重投新建 PENDING 不会与旧 DEAD_LETTER 冲突；
--   - 历史行 active_key 为 NULL，不参与约束。
--
-- 回填：当前 PENDING/RETRYING 且 event_type 非空的行需要建立 active_key。
-- 若历史上已有重复 active 行，UPDATE 会因唯一索引冲突失败；部署前应先人工
-- 合并重复记录（本迁移不静默删除任何投递记录）。
ALTER TABLE webhook_deliveries ADD COLUMN active_key VARCHAR(160) NULL;

UPDATE webhook_deliveries
SET active_key = CONCAT(payment_id, ':', event_type)
WHERE status IN ('PENDING', 'RETRYING')
  AND event_type IS NOT NULL
  AND active_key IS NULL;

CREATE UNIQUE INDEX uk_wd_active_key ON webhook_deliveries (active_key);