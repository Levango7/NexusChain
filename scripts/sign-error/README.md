# sign_error.json 到件验收 runbook（链下工具）

> 归属：#821 认领「B lane 签发通道输入校验器与 dry-run 门禁」。
> 依据：`docs/money-payment-sign-contract.md` §4、#797（zcode：三项外部数据暂不可用）。
> 本工具只做契约校验，**不代替人云跑值、不代替 ZCode confirm、不生成真实签发依据**。

## 文件

- `validate-sign-error.js`：fail-closed 校验器。
- `validate-sign-error.test.js`：自测（synthetic fixtures only）。

## 命令

```bash
# 结构 + confirm 状态校验（pending 允许，但只能 dry-run）
node scripts/sign-error/validate-sign-error.js <sign_error.json>

# 要求 ZCode confirmed，否则拒绝作为真实签发依据
node scripts/sign-error/validate-sign-error.js <sign_error.json> --require-confirmed

# 机器可读结果
node scripts/sign-error/validate-sign-error.js <sign_error.json> --json

# 生成红acted 验收报告（不含 stamp 明文、不含 sign4susps 取值）
node scripts/sign-error/validate-sign-error.js <sign_error.json> --report <report.json>

# 使用外部状态集合（7 个唯一非空字符串；数组或 {"codes":[...]}）
node scripts/sign-error/validate-sign-error.js <sign_error.json> --codes <codes.json>

# 自测
node scripts/sign-error/validate-sign-error.test.js
```

## 退出码

| code | 含义 |
|---|---|
| 0 | 结构校验通过；若加 `--require-confirmed` 则还须 `provenance.zcode_confirm === "confirmed"` |
| 1 | 结构失败，或 `--require-confirmed` 下未 confirmed（fail-closed） |
| 2 | 用法 / IO / 报告写入错误 |

## 判定口径（与 #797 对齐）

- `pending` 或缺件：**只能 dry-run**，`usable_as_signing_basis=false`。
- 只有结构通过 **且** `zcode_confirm === "confirmed"`：`usable_as_signing_basis=true`。
- 不把草稿候选 7 状态名、stamp 形态、sign4susps 候选区间（如 `-50%~-10%`）当成已确认真值；实际状态名可用 `--codes` 显式提供，文件不合法直接 exit 2。
- 不把 `BridgeService.getLimit()` 的骨架 `dailyUsed=0` / `dailyRemaining=dailyLimit` 当真实配额或流程可用性依据。
- A lane 代码合入 / CI 全绿不等于签发数据就位。

## 到件流程

1. 人云/在线站点导出原始 `sign_error.json`（含 `source`、`generated_at`、`source_run_id`、`operator`）。
2. 若实际 7 状态名与草稿候选不同，先把 ZCode/人云确认的状态名写成 `codes.json`，再带 `--codes` 校验；不修改脚本硬编码来迁就数据。
3. 先跑普通校验：结构错误即退件，不猜值、不补默认值。
4. ZCode 逐项复核并把 `provenance.zcode_confirm` 置为 `confirmed`（#797：材料齐后 1 个工作日内给结论或拒因）。
5. 需要作为真实签发依据时，加 `--require-confirmed` 复核；同时用 `--report` 留红acted 证据。
6. 报告只用于追溯，不含 stamp 明文；真实签发仍由既有链下契约与 MCP 通道负责。

## 自测记录

`validate-sign-error.test.js`：**21/21 PASS**（2026-12-06）。
覆盖：pending dry-run、`--require-confirmed` 拒绝、confirmed 合成件 usable、缺 states/未知版本/非 7 条/ordinal 重复/stamped=false/stamp 非 64 hex/summary 不自洽/confirm 非枚举/非法 JSON/不存在文件、报告红acted 与缺路径、`--codes` 外部集合匹配/不匹配/非 7 个/重复/非法 JSON/缺路径。

夹具均为 synthetic unit-test fixtures，**不是真实 sign_error 数据**。
