-- V8: 冷钱包转账 requestId 去重登记表
--
-- 背景（MPC 复审 F4，低危）：ColdWalletMultiSigService.initMultiSigTransfer
-- 此前不校验 requestId 唯一——同 requestId 重复受理产生多个等价会话、
-- 对同一载荷重复签名（链上 nonce 语义在节点侧，服务层自身无幂等）。
--
-- 语义：
--   * request_id 即业务幂等键（主键）：一行 = 一次成功受理的
--     「requestId → 会话」绑定；跨副本并发双受理由主键冲突收敛；
--   * payload_hash = SHA-256(walletId + "|" + 待签载荷)，同 requestId 异载荷
--     在服务层判冲突（409），不得回放旧会话 ID 冒充新受理；
--   * 行随受理持久保留（审计口径：requestId → 会话的绑定关系不因会话超时
--     消失；重启后同 requestId 重放回放原会话 ID，会话状态查询自然 404，
--     由调用方换新 requestId 重新发起）。
--
-- 方言说明（对齐 V1/V5/V6/V7）：生产 MySQL 8.x；开发/测试 H2 MODE=MySQL。
-- 不使用 ENGINE=InnoDB / DEFAULT CHARSET 后缀（H2 不支持，MySQL 默认行为一致）。

CREATE TABLE IF NOT EXISTS mpc_transfer_request (
    request_id   VARCHAR(128) NOT NULL,  -- 业务幂等键（HTTP 入口已 trim、限长 128）
    payload_hash VARCHAR(64)  NOT NULL,  -- 钱包 + 完整待签载荷的 SHA-256（hex）
    session_id   VARCHAR(64)  NOT NULL,  -- 首次受理生成的会话 ID（UUID）
    created_at   TIMESTAMP    NOT NULL,  -- 受理时间（UTC）
    PRIMARY KEY (request_id)
);
