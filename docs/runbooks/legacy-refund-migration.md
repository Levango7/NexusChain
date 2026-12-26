# 旧退款链排空与显式迁移关联 Runbook

适用：`fix/product-audit-20261220`，V125 `legacy_refund_migrations` 上线后。

## 原则

- 旧 `RefundController`（`/api/v1/refunds`）与新 orchestrated 退款是两套状态机；
  本流程**不自动转换**，也**不创建/执行退款**。
- 只对终态旧退款做显式关联：`EXECUTED`（有链上交易证据）或
  `REJECTED`/`FAILED`（无资金移动）。
- 未终态（`PENDING`/`APPROVED`/`EXECUTING`/`AWAITING_APPROVAL`）先按 9.43 的
  只读排空接口处理/完结，不能直接 link。
- 所有 link 需要 ADMIN 权限、`confirmed=true`、操作人/备注；接口记录审计。
  关联表是只增证据，不修改旧 `refund_requests` 或新 payment/refund 状态/金额。

## 1. 排空前检查

```bash
curl -sS -H "Authorization: Bearer <ADMIN_TOKEN>" \
  "$BASE/api/v1/recovery-admin/legacy-refunds/summary"
curl -sS -H "Authorization: Bearer <ADMIN_TOKEN>" \
  "$BASE/api/v1/recovery-admin/legacy-refunds/outstanding"
```

逐笔处理未终态旧退款：PENDING/APPROVED 按旧审批流程完成或拒绝；
EXECUTING 核对链上交易；AWAITING_APPROVAL 等审批完成后执行。确认
`^outstanding`（非终态 top100）逐项有结论，再进入下一步。

## 2. 停止接收旧链新请求

旧链开关默认 `true`。排空后把部署配置改为：

```yaml
nexus:
  legacy-refund:
    enabled: false
```

确认旧端点返回 `410 Gone`（带 `Deprecation` / `Link` 提示）。保留回滚开关直到
旧客户端确认已全部切到 `POST /api/v1/payments/{id}/refund`。

## 3. 显式 link 旧终态退款

### 3.1 旧请求 EXECUTED（只做历史回填，不创建新退款）

```json
POST /api/v1/recovery-admin/legacy-refunds/{legacyRefundId}/link
{
  "migrationType": "LEGACY_EXECUTED_BACKFILL",
  "orchestratedPaymentId": "pay_...",
  "orchestratedRefundId": null,
  "note": "verified chain tx 0x...; legacy executed",
  "confirmed": true
}
```

要求：旧状态 `EXECUTED` 且 `chainTxHash` 非空；旧退款金额不超过新 payment 金额；
同一 merchant；不得填写新 refund id（避免把已执行旧退款重复对应到新退款）。

### 3.2 旧请求 REJECTED/FAILED（无资金移动，仅关联 payment 作为报表终止记录）

```json
{
  "migrationType": "LEGACY_FAILED_OR_REJECTED_BACKFILL",
  "orchestratedPaymentId": "pay_...",
  "orchestratedRefundId": null,
  "note": "old request rejected; no funds moved",
  "confirmed": true
}
```

要求：旧状态 `REJECTED` 或 `FAILED`；不得填写新 refund id。

### 3.3 旧请求 REJECTED/FAILED，由新 orchestrated 退款替代

```json
{
  "migrationType": "LEGACY_FAILED_REPLACED_BY_NEW_REFUND",
  "orchestratedPaymentId": "pay_...",
  "orchestratedRefundId": "rf_...",
  "note": "old rejected; replacement rf_... succeeded",
  "confirmed": true
}
```

要求：旧状态 `REJECTED/FAILED`；新退款存在、同 payment/merchant、金额相同且
状态 `SUCCEEDED`；一个旧退款只能 link 一次。

## 4. 对账与验收

```bash
curl -sS -H "Authorization: Bearer <ADMIN_TOKEN>" \
  "$BASE/api/v1/recovery-admin/legacy-refunds/migrations/summary"
curl -sS -H "Authorization: Bearer <ADMIN_TOKEN>" \
  "$BASE/api/v1/recovery-admin/legacy-refunds/migrations"
```

- `total` 与 `byType` 和操作清单一致；旧链未终态计数为 0；旧接口 410。
- 不把 `legacy_refund_migrations` 当作自动退款指令：它只是迁移证据；真实会计
  入账仍按 `docs/decision-refund-unification-and-ledger-2026-12-22.md` 的财务签署
  与退款 Ledger 开关流程执行。
- 如果误 link：没有删除端点；由于关联不移动资金，可由 DBA 在变更单下按主键
  修正/删除该行，并保留操作审计记录。不得用修改 `refund_requests` 状态的方式
  “修复”迁移。
