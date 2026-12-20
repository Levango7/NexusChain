# 人工打款台账（Manual Payout）运维 Runbook

- 适用范围：`AutoWithdrawService` 使用默认 `ManualPayoutExecutor` 时产生的**人工打款待办**。
- 相关实现：`nexus-gateway` 的 `ManualPayoutExecutor`、`ManualPayoutTaskService`、`ManualPayoutAdminController`；迁移 `V115__manual_payout_tasks.sql`。
- 关联风险台账：`docs/money-outlet-boundary.md` §3 row 8。

> **边界**：本流程只登记/核销“运营线下打款”的待办；**不改账本余额**（余额在自动提现认领时已扣）。
> 真实银行/渠道代付执行器接入后，本 Runbook 只对遗留人工任务适用。

## 1. 鉴权

- 端点位于 **nexus-gateway**（不是 wallet-service）。
- 仅 `ADMIN` 角色可访问（`@PreAuthorize("hasRole('ADMIN')")`）。
- 使用人类管理员 JWT（Authorization: Bearer）；不要用服务间内部 token 代替管理员凭证。
- 不要把 JWT 写进脚本、工单或聊天记录；建议只在当前 shell 临时设置环境变量：

```bash
# 示例：交互式读入，避免进入 shell history（变量不落盘）
read -r -s -p "ADMIN JWT: " NEX_ADMIN_JWT; echo
export NEX_ADMIN_BASE="https://<gateway-host>"
```

## 2. 查询待打款任务

```bash
curl -sS \
  -H "Authorization: Bearer $NEX_ADMIN_JWT" \
  "$NEX_ADMIN_BASE/api/v1/auto-withdraw/manual-payouts?status=PENDING"
```

- `status` 可为 `PENDING`、`SETTLED`、`ALL`（缺省 `ALL`）。
- 返回 `count` + `tasks[]`；字段包括：
  - `reference`（幂等引用，核销用）
  - `ticket`（`MANUAL_PAYOUT_<reference>`）
  - `merchantId`、`accountType`、`accountNoMasked`（仅末四位）、`accountName`
  - `amount`、`status`、`createdAt`
  - `bankRef` / `settledBy` / `settledAt`（核销后）

## 3. 线下打款并核销

1. 按 `merchantId`、`accountType`、`accountName`、`accountNoMasked` 与银行/渠道流水核对；
2. 线下用**持牌交付方对公账户**完成打款，拿到银行/渠道流水号；
3. 回填流水号核销：

```bash
curl -sS -X POST \
  -H "Authorization: Bearer $NEX_ADMIN_JWT" \
  -H "Content-Type: application/json" \
  -d '{"bankRef":"<银行或渠道流水号>"}' \
  "$NEX_ADMIN_BASE/api/v1/auto-withdraw/manual-payouts/<reference>/confirm"
```

- 成功：`status=SETTLED`，`settledBy` 为当前管理员 subject，`settledAt` 为核销时间。
- **幂等**：同一 `reference` + 同一 `bankRef` 重复调用返回已核销记录，不覆盖留痕。
- **冲突**：同一 `reference` 已核销但 `bankRef` 不同 ⇒ `409 CONFLICT`；不要用改流水号方式覆盖，先查银行对账。
- `404 NOT_FOUND`：reference 不存在（检查是否查错环境/拼写）；`400 INVALID_PARAMETER`：bankRef 为空或超长。

## 4. 常见问题

- **查不到 PENDING 任务**：确认请求发到 gateway 而非 wallet-service；确认 `status=PENDING`；确认该任务的自动提现规则确实使用了 `ManualPayoutExecutor`。
- **重复登记**：同一 `reference` 不会重复建任务；`ManualPayoutExecutor` 先查 `manual_payout_tasks` 唯一键。
- **核销后余额没变**：预期行为；余额在自动提现认领阶段已扣，核销只更新人工任务状态。
- **生产启用前提**：先确认该网关管理员 JWT 来自独立人类 IdP，且告警/审计可追溯；不要用自动任务/服务账号持有 ADMIN。
