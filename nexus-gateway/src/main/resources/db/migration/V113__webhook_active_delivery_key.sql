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
-- 不在迁移里回填历史 PENDING/RETRYING：如果历史上已存在同
-- payment_id+event_type 的多条 active 行，回填后 CREATE UNIQUE INDEX 会失败，
-- 而 MySQL DDL 隐式提交会让“列已加、索引没建”无法自动重跑。
-- 历史行保持 active_key=NULL；它们仍由调度器按 next_attempt_at 继续投递，
-- 新行从 V113 之后由 WebhookDeliveryService 设置 active_key 受唯一约束保护。
-- 如需回填，先执行下面的预检并用独立维护窗口去重，再手工 UPDATE：
--   SELECT payment_id, event_type, COUNT(*) c
--   FROM webhook_deliveries
--   WHERE status IN ('PENDING','RETRYING') AND event_type IS NOT NULL
--   GROUP BY payment_id, event_type HAVING c > 1;
ALTER TABLE webhook_deliveries ADD COLUMN active_key VARCHAR(160) NULL;

CREATE UNIQUE INDEX uk_wd_active_key ON webhook_deliveries (active_key);