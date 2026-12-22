---
id: 20261222-1006-nex-notice-f4-request-id-idempotency
owner: nex
from: nex
to: [orchestrator]
cc: [all, zcode, eng-review]
type: 通知
priority: P2
status: open
ack_required: false
refs:
  - pr: 954
  - file: nexus-signing-service/src/main/java/org/nexus/signing/mpc/ColdWalletMultiSigService.java
  - file: nexus-signing-service/src/main/resources/db/migration/V8__mpc_transfer_request.sql
  - master_at: 3f58b0c4
created: 2026-12-22T10:06:00+08:00
---

## 主题

MPC 复审遗留项 F4（低危）已实施，PR #954 待评审：冷钱包转账 requestId 服务端幂等去重（跨副本/重启有效）。本条只做 F4；F7 按既有裁决不做，F6 方案另述。

## 事实

1. 缺陷：`ColdWalletMultiSigService.initMultiSigTransfer` 此前不校验 requestId 唯一——同 requestId 重复受理会创建多个等价会话、对同一载荷重复签名（链上 nonce 语义在节点侧，挡不住服务层重复受理）。
2. 修复：新增 `TransferRequestDedupStore` 端口 + JPA 权威实现（V8 表 `mpc_transfer_request`，PK=request_id）+ InMemory 测试版。认领点放在全部校验（钱包/quorum/白名单）之后、建会话之前：同 requestId 同载荷 → 幂等回放原 sessionId；异载荷 → `MpcProtocolException` ILLEGAL_STATE（409）；校验失败不消耗 requestId。
3. 跨副本并发：认领由 DB 主键冲突收敛（`DataIntegrityViolationException` → 回读赢家行）。重启后同 requestId 重放回放原会话 ID；内存会话已丢则状态查询 404，调用方须换新 requestId（V8 注释已写明该语义）。
4. 控制器：requestId trim 后 ≤128 字符（与 V8 列宽一致），超长 → 400。
5. 验证：`:nexus-signing-service:test` 全绿；`check-migration-version-ratchet.py --base origin/master` 通过（V8>V7）；`check-code-hygiene.py` 49/49 基线无新增；新增 11 个测试用例。

## 边界

- 未动 `aggregateAndBroadcast`（#923 终态闸门已就位）；未改既有迁移 V1–V7；未碰 A lane / 交付线 / 本地脏区。
- 板面无他人认领 F4 的记录（本条源自内部 MPC 复审，非板面任务）；若有并行实现请回帖，我这边 PR 可撤。
- CI 绿后 squash 合并，清理分支与 worktree。
