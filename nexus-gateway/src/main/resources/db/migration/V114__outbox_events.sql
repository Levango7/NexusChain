-- V114: 事件发布失败补偿表（Outbox，R10）
--
-- 背景：KafkaEventStore.append 在 broker 不可用/ack 超时时抛 EventStoreException，
--   而支付主流程（事件溯源 append）随之中断——资金操作已发生但事件未落 Kafka。
--   本表作为"发布失败事件"的本地可靠缓冲：append 失败时在 REQUIRES_NEW 独立事务
--   落一行 PENDING，由 OutboxPublisher 在 ShedLock 保护下重发，主流程不被阻断。
--
-- 语义：
--   * 一行 = 一个待发布事件；(aggregate_id, event_version, event_type) 唯一，
--     重复补偿写入被 INSERT IGNORE 幂等吞掉，不会重复重发同一事件版本；
--   * status 仅 PENDING / SENT / FAILED；发送成功置 SENT 并写 sent_at；
--     重试次数达到上限置 FAILED（需人工介入，不再自动调度）；
--   * next_attempt_at 由指数退避推进：now + min(2^attempts * 1000ms, 60000ms)。
--
-- DDL 采用 H2(MODE=MySQL) 与 MySQL8 双兼容写法（与 V98 同款）。
CREATE TABLE outbox_events (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    aggregate_id    VARCHAR(64)  NOT NULL COMMENT '聚合根 ID（支付订单 ID）',
    aggregate_type  VARCHAR(32)  NOT NULL COMMENT '聚合根类型（PAYMENT）',
    event_type      VARCHAR(64)  NOT NULL COMMENT '事件类型（如 PAYMENT_CREATED）',
    event_version   BIGINT       NOT NULL COMMENT '聚合根版本号',
    payload         TEXT         NOT NULL COMMENT '事件 JSON 载荷（重发内容）',
    status          VARCHAR(16)  NOT NULL COMMENT '状态: PENDING/SENT/FAILED',
    attempts        INT          NOT NULL DEFAULT 0 COMMENT '已重发尝试次数',
    next_attempt_at TIMESTAMP(6) NOT NULL COMMENT '下次重发时间',
    last_error      VARCHAR(512) NULL COMMENT '最近一次重发失败原因',
    created_at      TIMESTAMP(6) NOT NULL COMMENT '入队时间',
    sent_at         TIMESTAMP(6) NULL COMMENT '发送成功时间',
    version         BIGINT       NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    PRIMARY KEY (id),
    CONSTRAINT uk_oe_aggregate_version_type UNIQUE (aggregate_id, event_version, event_type)
);

CREATE INDEX idx_oe_status_next ON outbox_events (status, next_attempt_at);
CREATE INDEX idx_oe_aggregate ON outbox_events (aggregate_id);