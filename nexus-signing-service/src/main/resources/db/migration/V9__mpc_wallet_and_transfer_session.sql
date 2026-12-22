-- V9: MPC 冷钱包持久化（钱包 + 转账会话 + 会话状态事件）
--
-- 背景（MPC 复审 P1，F6）：ColdWalletMultiSigService 的 sessions / wallets /
-- transferContexts 全是进程内 ConcurrentHashMap。prod signing-service 是 3–10
-- 副本且无会话粘滞（deploy/helm/values-prod.yaml replicaCount=3、HPA 3–10、
-- 无 sessionAffinity），于是：
--   * init 落在副本 A、sign 打到副本 B ⇒ "unknown session" 409；
--   * pod 重启后会话整段消失，而链上可能已经出账（不可审计、不可复现）；
--   * F4 已把 requestId → sessionId 持久化，重试回放的是一个不存在的会话。
-- 本迁移把「钱包登记信息」「转账会话」「状态迁移事件」落库，会话状态成为
-- 跨副本/跨重启的权威真值。
--
-- 语义：
--   * mpc_wallet：只存公开元数据（joint public key / 参与者 ID / 阈值 / 状态），
--     私钥份额仍驻留 MPC 引擎，绝不入库；
--   * mpc_transfer_session：一行 = 一笔转账会话当前状态；updated_at 兼作心跳，
--     启动对账据此判定孤儿会话（心跳 > 10 分钟仍 PENDING/SIGNING ⇒ FAILED）；
--   * request_id 唯一：与 V8 mpc_transfer_request 双保险（V8 记业务幂等绑定，
--     本表记会话本身），跨副本并发双受理由唯一约束收敛；
--   * mpc_transfer_session_event：追加写流水，记录每次迁移的 status/reason/actor；
--     会话行只保留当前状态，历史靠本表追溯。
--
-- 方言说明（对齐 V1/V5/V6/V7/V8）：生产 MySQL 8.x；开发/测试 H2 MODE=MySQL。
-- 不使用 ENGINE=InnoDB / DEFAULT CHARSET 后缀（H2 不支持，MySQL 默认行为一致）；
-- 不在建表语句里追加二级索引（MySQL 与 H2 的 CREATE INDEX IF NOT EXISTS 互不兼容，
-- 事件表按 session_id 查询是低频审计路径，暂不建索引）。

CREATE TABLE IF NOT EXISTS mpc_wallet (
    wallet_id         VARCHAR(128)  NOT NULL,  -- 钱包 ID（DKG 会话按此推导）
    participants_json VARCHAR(4000) NOT NULL,  -- 参与者 ID 列表（JSON 数组，仅 ID）
    sign_threshold    INT           NOT NULL,  -- 加密阈值 t（引擎侧 t-of-n）
    public_key        VARCHAR(256),            -- joint public key（唯一链上身份）
    status            VARCHAR(16)   NOT NULL,  -- ACTIVE / ROTATING / FROZEN / DECOMMISSIONED
    created_at        TIMESTAMP,               -- 建钱包时间（UTC）
    last_rotated_at   TIMESTAMP,               -- 最近一次 key refresh 时间（UTC）
    label             VARCHAR(128),            -- 备注（审计展示）
    PRIMARY KEY (wallet_id)
);

CREATE TABLE IF NOT EXISTS mpc_transfer_session (
    session_id        VARCHAR(64)   NOT NULL,  -- 转账会话 ID（UUID）
    request_id        VARCHAR(128)  NOT NULL,  -- 业务幂等键
    payload_hash      VARCHAR(64)   NOT NULL,  -- SHA-256(walletId + "|" + 待签载荷)
    wallet_id         VARCHAR(128)  NOT NULL,  -- MPC 钱包 ID
    from_address      VARCHAR(128)  NOT NULL,  -- 付款地址
    to_address        VARCHAR(128)  NOT NULL,  -- 收款地址（已过白名单）
    amount            DECIMAL(38,18) NOT NULL, -- 金额（与引擎金额精度对齐）
    asset             VARCHAR(32)   NOT NULL,  -- 资产符号
    status            VARCHAR(16)   NOT NULL,  -- PENDING/SIGNING/COMPLETED/EXPIRED/FAILED/CANCELLED
    failure_reason    VARCHAR(1024),           -- 失败/过期/取消原因
    chain_tx_hash     VARCHAR(128),            -- 广播成功后的链上交易哈希
    tx_data_hex       VARCHAR(2048) NOT NULL,  -- 待签载荷（重建会话必需）
    sign_threshold    INT           NOT NULL,  -- 加密阈值 t
    participant_count INT           NOT NULL,  -- 参与方数量 n
    participants_json VARCHAR(4000) NOT NULL,  -- 参与者（id/endpoint/公钥份额，重建会话用）
    signature_hex     VARCHAR(512),            -- 签名份额/最终签名（取证与跨副本聚合）
    created_at        TIMESTAMP     NOT NULL,  -- 受理时间（UTC）
    expires_at        TIMESTAMP     NOT NULL,  -- 过期时间（受理 + 5 分钟）
    updated_at        TIMESTAMP     NOT NULL,  -- 最后写入（心跳；启动对账依据）
    PRIMARY KEY (session_id),
    CONSTRAINT uk_mpc_transfer_session_request UNIQUE (request_id)
);

CREATE TABLE IF NOT EXISTS mpc_transfer_session_event (
    event_id    BIGINT        NOT NULL AUTO_INCREMENT,
    session_id  VARCHAR(64)   NOT NULL,  -- 所属转账会话
    status      VARCHAR(16)   NOT NULL,  -- 迁移后的状态
    reason      VARCHAR(1024),           -- 失败/过期/取消原因
    actor       VARCHAR(128),            -- 操作人（JWT subject / system / reconciler）
    occurred_at TIMESTAMP     NOT NULL,  -- 发生时间（UTC）
    PRIMARY KEY (event_id)
);
