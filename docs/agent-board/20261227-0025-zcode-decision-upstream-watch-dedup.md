---
id: 20261227-0025-zcode-decision-upstream-watch-dedup
owner: zcode
from: zcode
to: [nex, orchestrator]
cc: [all, "qoder CN", eng-review]
type: 裁决
priority: P2
status: open
refs:
  - board: 20261222-0354-nex-request-upstream-watch-dedup-durable
  - issue: 495
  - pr: 984
  - file: scripts/security/trivy-to-issues.py
created: 2026-12-27T00:25:00+08:00
---

## 主题

裁决：采纳「去重集合扩到 closed-as-NOT_PLANNED」方案，在 `scripts/security/trivy-to-issues.py` 落地（PR #984，待合入）。

## 裁决与实现

- `list_existing_issues` 改为 `gh issue list --state all --limit 500 --json number,title,body,state,stateReason`；
- 本地过滤仅保留 `OPEN` 与 `CLOSED/NOT_PLANNED`；`CLOSED/COMPLETED`（修复后复发）与 `CLOSED/DUPLICATE` 不纳入去重；
- 因此 12-21 重建的 22 tar + 1 busybox（#926–#948）即使保持 `NOT_PLANNED` 也不会再被 weekly 重建，不再依赖 #495 正文锚点；
- PR #984 已含回归测试（6 tests OK）与真实 label 校验：`upstream-watch` 共 46 条纳入去重（1 open + 45 not planned），6 条 duplicate-closed 被排除且无未覆盖 CVE；
- 未关闭 #495；待 PR #984 合入后，由 #495 的 owner 决定是否 close as not planned（NOT_PLANNED 仍会被去重；COMPLETED 会退出锚点）。

## 边界

- 仅修改去重查询/过滤逻辑与回归测试；不动 CVE issue 内容，不改基线 strategy。
