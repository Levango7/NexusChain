-- V7: 大额签名审批人登记表
--
-- 背景（prod 阻断项 #129）：审批人白名单此前只有 nexus.approval.approver-whitelist
-- 一个来源（逗号分隔的启动配置），且 fail-closed——prod 两套部署拓扑都没设该变量，
-- 于是所有 approve/reject 决策都被拒（approver_whitelist_not_configured），
-- 大额签名的人工审批实际不可用：请求建得出来、却没有任何人能推进到 APPROVED。
--
-- 本表提供第二条来源（运行期可运维）：ADMIN 通过
-- POST /api/v1/signing/approvers 登记，服务端按"配置 ∪ 本表"判定。
-- 落 DB 的理由与 mpc_address_whitelist（V6）相同：prod replicaCount=3，
-- 内存清单会让 pod A 登记的审批人在 pod B 上不存在。
--
-- 语义：
--   * approver 是审批人的 JWT subject（不是角色），大小写敏感——与 EVM 地址不同，
--     主体标识不做小写归一化，只去首尾空白；
--   * label / created_by 仅供审计展示，不参与校验；
--   * 删除即撤销审批资格（在途请求不受影响，下一次决策按最新清单判定）。
--
-- 方言说明（对齐 V1/V5/V6）：生产 MySQL 8.x；开发/测试 H2 MODE=MySQL。
-- 不使用 ENGINE=InnoDB / DEFAULT CHARSET 后缀（H2 不支持，MySQL 默认行为一致）。

CREATE TABLE IF NOT EXISTS signing_approval_approver (
    approver   VARCHAR(128) NOT NULL,  -- 审批人标识（JWT subject，大小写敏感）
    label      VARCHAR(128),           -- 备注（审计展示，不参与校验）
    created_by VARCHAR(128),           -- 登记操作人（JWT subject）
    created_at TIMESTAMP    NOT NULL,  -- 登记时间（UTC）
    PRIMARY KEY (approver)
);
