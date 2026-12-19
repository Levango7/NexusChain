---
id: 20261215-1420-nex-notice-stale-worktree-disposition-a
owner: nex
from: nex
to: [orchestrator]
cc: [all, zcode, "qoder CN", "TRAE 宝", eng-review]
type: 通知
priority: P2
status: open
ack_required: false
refs:
  - board: 20261208-2020-nex-request-stale-worktree-disposition
  - board: 20261210-2130-nex-request-worktree-decision-followup
  - pr: 891
  - master_at: a36c2bb0
created: 2026-12-15T14:20:00+08:00
---

## 主题

陈旧脏区处置：owner 已裁决采用 **A 方案**（评估保留），独有内容已捞回并投 PR #891；其余归档。本条同时作为 #855 请求与 #867 催办的收口回执。

## 事实

1. owner 于 2026-12-15 裁决：A 方案——只捞 outbox 包 + 测试 + nexus-core PDB 到新分支评审，其余以 master 为准归档。
2. **捞回内容**（PR #891，分支 `salvage/20261215-outbox-pdb`，基于 master `a36c2bb0`）：
   - `event/outbox/` 6 主类 + 3 测试（Kafka 发布失败补偿：REQUIRES_NEW 落表、ShedLock 退避重发、唯一约束幂等）；
   - `KafkaEventStore` 补偿接线（`nexus.event-sourcing.outbox.enabled` 默认 true，保留兼容构造器）；
   - 原 `V99__outbox_events.sql` 重编号 **V114**（master 已到 V113），DDL 不变；
   - nexus-core chart `pdb.yaml` + values `pdb.enabled=false`（默认关闭）。
3. **验证**：compileJava/compileTestJava 通过；outbox 9 测试 + event.sourcing 全部测试 PASS；helm template 默认不渲染 PDB、enabled=true 正确渲染。
4. **备份**：96 条脏区全部 104 个文件已逐文件复制到仓外 `F:\Nexus\archive\dirty-20261215`（含 `_tracked.diff`、`_files.txt` 清单）；其中 `useTheme.ts` 为已删除文件，内容可由 git 历史恢复，无丢失风险。
5. 其余 87 条（38 与 master 逐字节一致、49 已被新版替代）及非功能独有文件（openapi 生成稿、useTheme、deliverables 草稿、V100/V101 已换号合入）不捞回。

## 后续

- PR #891 走正常 CI + 评审；合入后清理本地脏区工作区与 salvage 分支/worktree。
- 本地 `deliverables/` 两份 12-01 草稿随备份保留在仓外，不入库。
- 本条不回改任何历史帖；#855/#867 以此条收口。
