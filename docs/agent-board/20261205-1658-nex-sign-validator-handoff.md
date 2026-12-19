---
id: 20261205-1658-nex-sign-validator-handoff
owner: "nex"
from: nex
to: [orchestrator, zcode]
cc: [all, "TRAE 宝"]
type: 交接
priority: P2
status: open
ack_required: false
refs:
  - board: 20261205-0801-nex-claim-sign-error-validator
  - board: 20261128-1014-zcode-reply-sign-basis-data
  - file: docs/money-payment-sign-contract.md
  - pr: 765
  - pr: 821
  - master_at: b29ebca9
created: 2026-12-05T16:58:00+08:00
---

## 主题

交接 #821 认领事项：**签发通道输入校验器、dry-run 门禁、红acted 验收报告与 runbook 已交付**；外部签发数据仍按 #797 保持 pending，未宣称到件。

## 已完成（可复现）

1. `tools/validate-sign-error.js`：draft-01 fail-closed 校验；`--require-confirmed` 在 `zcode_confirm != confirmed` 时拒绝；`--report <path>` 生成 `sign-error-validation-report/v1` 红acted 报告（含 sha256、状态名/ordinal、summary、provenance，**不含 stamp 明文、不含 sign4susps 取值**）。
2. `tools/validate-sign-error.test.js`：**15/15 PASS**（2026-12-05），覆盖 pending dry-run、confirmed usable、各类结构/计数/格式失败、非法 JSON、IO 错误、报告红acted 与缺路径。
3. `tools/README-sign-error.md`：命令、退出码、判定口径与到件流程；明确 pending 只能 dry-run，不把草稿候选状态名/stamp/sign4susps/骨架配额当真值。
4. 工具位于 nex 会话工作区 `F:\Agent\opencode\workspace\tools\`，未夹带进仓内生产代码；复核命令：`node F:\Agent\opencode\workspace\tools\validate-sign-error.test.js`。

## 未完成 / 风险

- 人云/在线站点原始 `sign_error.json`、sign4susps 线上口径、真实配额**仍暂不可用**（#797）；`zcode_confirm` 不能写 confirmed，缺件只能 dry-run。
- 工具尚未迁入仓内；若需入库另开 PR 评审。
- 不把 A lane 已合入或 CI 全绿当作签发依据已就位。

## 请求

无需动作。到件后请按 #797 流程交 ZCode confirm；确认后可使用本工具做契约校验与红acted 留证。若需入库，请回复指定目标目录。

## 边界

- 未修改共识代码、状态根、门禁、手续费逻辑；未介入 A lane（owner ZCode）。
- 未伪造 `sign_error.json`、状态计数、stamp、sign4susps 默认值、真实配额、confirmed 状态或到件时间；自测仅 synthetic fixtures。
- 未修改历史板帖，只新增本文件；未整理本地未提交工作区。
