-- V6: MPC 冷钱包出金地址白名单表
--
-- 背景（prod 阻断项）：白名单此前是 MpcApprovalPolicy 里的进程内空集，
-- 且 addToWhitelist 无任何调用方 ⇒ /cold-wallet/transfers 的白名单校验恒失败
-- （409），冷钱包资金出不去。白名单是"资金可转往哪里"的唯一准入清单，必须
-- 跨实例共享、重启不丢，故落 DB（与 V1/V5 同库）。
--
-- 语义：
--   * address 统一小写存储（EVM hex 大小写不敏感，写入/查询两侧都归一化）；
--   * label / created_by 仅供审计展示，不参与校验；
--   * 删除即撤销准入（在途会话不受影响，新会话按最新清单校验）。
--
-- 方言说明（对齐 V1/V5）：生产 MySQL 8.x；开发/测试 H2 MODE=MySQL。
-- 不使用 ENGINE=InnoDB / DEFAULT CHARSET 后缀（H2 不支持，MySQL 默认行为一致）。

CREATE TABLE IF NOT EXISTS mpc_address_whitelist (
    address    VARCHAR(64)  NOT NULL,  -- 出金地址（小写，EVM 0x + 40 hex）
    label      VARCHAR(128),           -- 备注/对手方名称（审计展示）
    created_by VARCHAR(128),           -- 登记操作人（JWT subject）
    created_at TIMESTAMP    NOT NULL,  -- 登记时间（UTC）
    PRIMARY KEY (address)
);
