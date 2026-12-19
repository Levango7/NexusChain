-- V112: 统一执行台账 execution_attempts（R13）
--
-- 背景：每次「本地落库 + 不可逆链上调用」都需要一条可追踪台账，使悬挂态
--   （已广播交易但迟迟未确认）能被独立调度器收敛而不是靠人工。
--   ThreePhaseExecutionTemplate 在三阶段分别写入 PENDING / SUBMITTED / 终态。
--
-- 唯一键 uk_ea_idempotency 保证同一个 idempotency_key 只有一条台账
--   （recorder 用 INSERT IGNORE 幂等写入）。
-- 索引 idx_ea_status_next 供收敛器扫描 SUBMITTED 且 next_check_at 到期的记录。
--
-- status 取值：PENDING / SUBMITTED / AWAITING_APPROVAL / CONFIRMED / FAILED / EXECUTION_UNKNOWN。
--   只有 CONFIRMED 与「契约确立的确定未动账」才可落终态；查询异常、超时或
--   超过最大查询次数仍未确认时必须落 EXECUTION_UNKNOWN（非终态、禁自动重放）。
--
-- DDL 采用 H2(MODE=MySQL) 与 MySQL8 双兼容写法（与 V98/V103/V109 同口径）。
CREATE TABLE execution_attempts (
    id                BIGINT        NOT NULL AUTO_INCREMENT,
    idempotency_key   VARCHAR(160)  NOT NULL,
    operation_type    VARCHAR(32)   NOT NULL,
    business_ref_id   VARCHAR(128)  NULL,
    status            VARCHAR(32)   NOT NULL,
    tx_hash           VARCHAR(128)  NULL,
    attempts          INT           NOT NULL DEFAULT 0,
    next_check_at     TIMESTAMP(6)  NULL,
    last_error        VARCHAR(512)  NULL,
    created_at        TIMESTAMP(6)  NOT NULL,
    updated_at        TIMESTAMP(6)  NOT NULL,
    version           BIGINT        NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT uk_ea_idempotency UNIQUE (idempotency_key)
);
CREATE INDEX idx_ea_status_next ON execution_attempts (status, next_check_at);