# 退款链统一与部分退款账本：待决事项与推荐方案（2026-12-22）

状态：**PROPOSED / 待业务与账务确认**。当前代码保持现状，未擅自写入 Ledger 分录或自动迁移旧退款请求。

> 2026-12-22 更新：部分退款 Ledger posting 已按本方案实现为**默认关闭**的可选能力
> （`nexus.refund-ledger.enabled=false`、V124 marker、`RefundLedgerPostingService`、
> `DefaultReconciliationService` 对 `:REFUND:` 净额处理，见审计报告 §9.48）；
> 启用仍需下述财务签署。旧退款链的显式 mapping 表/管理端点已实现
> （V125 `legacy_refund_migrations`、`LegacyRefundMigrationService`，见 §9.55），
> 但**没有生产数据回填、自动迁移或真实排空操作**；仍需按第 1 节先排空再由管理员
> 逐笔确认关联，旧客户端切换时间表未定。

> 2026-12-22 当前约束更新：本项目没有可用的商务/财务签字资源或生产数据。
> 因此工程侧统一采用保守默认：`nexus.refund-ledger.enabled=false`，不擅自写入
> Ledger；开关启用和实际会计政策由部署方自行承担并配置。旧链迁移只保留本地 H2
> 演练、显式 link 端点和 runbook，不自动执行生产迁移。下文“待确认/拍板”是风险
> 提示和部署前检查项，不是本 sessions 等待商务资源的前置条件。

相关审计报告：`docs/audit/product-scope-and-full-stack-audit-2026-12-20.md` 的 §9.30、§9.36、§9.39、§9.43、§9.44、§9.46 与 §10。

## 1. 旧退款链（`RefundController` / `PaymentOrder` / `refund_requests`）

### 现状事实

- 旧链以 `RefundRequest`（Long `orderId`、`merchantId`、`amount`、`status`、`chainTxHash`）为根，只执行 NEX 链上退款；`RefundController` 的 create/approve/execute 与旧 `PaymentOrder` 绑定。
- 新链以 `OrchestratedPayment`（字符串 `id`）+ `OrchestratedRefund`（`requestId`、`amount`、`connectorId`、`connectorRefundId`、`approvalId`）为根，退款需要匹配的 payment 行和 connector 退款能力。
- 旧 `PaymentOrder` **没有** `orchestratedPaymentId` 或可用的 `connectorPaymentId` 映射；仅有 `orderNo`、`chainTxHash`、地址、金额与状态。不能可靠地把旧订单自动转换为新 payment，也不能安全假定旧 `refund_requests` 没有已经执行/正在执行。
- 目前已有保护：非 NEX 旧请求在创建前拒绝；`nexus.legacy-refund.enabled=false` 时旧 create/approve/execute 返回 410 并指向 `/api/v1/payments/{id}/refund`；`/api/v1/recovery-admin/legacy-refunds/{summary,outstanding}` 提供只读排空视图。这些**都不是自动迁移**。

### 方案选项

| 方案 | 内容 | 风险 / 成本 | 建议 |
|---|---|---|---|
| A. 冻结并排空 | 保持当前开关默认 true；用 summary/outstanding 清点 PENDING/APPROVED/EXECUTING/AWAITING_APPROVAL；逐笔通过旧审批/执行路径完结后，再把 `nexus.legacy-refund.enabled` 设为 false | 无数据模型变更；旧客户端最终需要切到新 API；旧链仍是独立实现 | **近期推荐**：先排空、冻结新旧链请求，作为完整迁移的前置步骤 |
| B. API facade 映射 | 让旧 API 在收到新 payment id 时转调 `OrchestratedRefundService`，或在新 API 接受旧 orderId | 需要显式映射；旧 `PaymentOrder` 无 connectorPaymentId，不能盲目按金额/订单号猜；审批语义不同，易双退 | 不建议无映射地做 |
| C. 完整迁移 | 新建显式映射表（旧 refundRequestId PK、orchestratedPaymentId、orchestratedRefundId、状态、证据/操作人）；只对已核对终态做回填；open 请求先在旧链完结或标记取消，再用同一 requestId 走新链；迁移期间冻结旧链新请求并双读核对 | 需要数据模型、迁移脚本、双跑对账、回滚方案；工作量最大 | 排空后按映射表实施，不能直接用过期的旧金额/状态生成新退款 |

### 推荐的迁移步骤（方案 A → C）

1. 调用 `GET /api/v1/recovery-admin/legacy-refunds/summary`，记录各状态基线；确认没有新的旧链请求（冻结/通知客户端）。
2. 用 `GET .../legacy-refunds/outstanding` 逐笔处理未终态请求：PENDING/APPROVED 走旧审批，EXECUTING 核对链上状态，AWAITING_APPROVAL 等审批完成后执行；或由业务明确拒绝并记录原因。
3. 只有未终态计数为 0、且旧链已核对完成后，才把 `nexus.legacy-refund.enabled=false`；保留回滚开关与审计记录。
4. 需要把历史旧退款纳入新报表时，先建显式 mapping 表并做只读对账，不要直接插入 `orchestrated_refunds`。
5. 验收：旧链不再产生新请求；所有旧退款有终态/拒绝理由；新退款全部走新 API；迁移表逐笔有证据、无重复金额、旧 `refund_requests` 不被修改/删除。

## 2. 部分退款的清分与 Ledger 流水

### 现状事实

- `nexus-settlement/.../Ledger` 只有 `bookSettlement`（借 `SETTLEMENT_PAYABLE`、贷 `MERCHANT:<id>`）与 `reverseSettlement`（借 `MERCHANT:<id>`、贷 `SETTLEMENT_PAYABLE`，reference 自动加 `:REV`）；没有退款专用方法/科目。
- `DefaultReconciliationService` 把任何 `SETTLEMENT_PAYABLE` 贷方 `:REV` 分录当作其 base reference 的**全额**冲正，并从本地侧剔除。若直接对部分金额调用 `reverseSettlement(..., orderId)`，会把整单视为已冲正，导致对账错误。
- `OrchestratedRefundStateService` 目前只更新退款/支付状态（`refundedAmount`、payment REFUNDED、状态 webhook Outbox），**不写 Ledger**；`ClearingOrder`/`ClearingSettlementRecord` 通过 paymentId hash 与结算批次关联，退款可能发生在清分 PENDING/PROCESSING 期间，也可能发生在 SETTLED 之后。
- 9.44–9.46 已提供只读退款对账明细与全历史成功退款累计核对，但没有会计记账。

### 必须先确认的账务问题

1. 退款是否只在该 payment 的 clearing order 已 SETTLED 且 settlement 已 BOOKED 时冲减商户余额？未结算/未入账就退款时，是否只留待办、在结算时直接按净额入账？
2. 部分退款的分录是否就是“借 `MERCHANT:<merchantId>`、贷 `SETTLEMENT_PAYABLE`”，金额为退款金额（即 settlement 的部分逆操作）？是否另有退款清算/渠道应收/手续费科目？
3. 商户余额已提现时，冲减是否允许负余额？由谁追缴/风控？
4. 外部银行/渠道对账单采用总额还是净额口径？对账如何定义本地侧与外部侧的同一 reference？
5. 多币种/汇率、舍入、跨日、全额与多次部分退款（累计必须等于 `refundedAmount`）的规则。

### 推荐设计（需上表确认后启用）

- 仅对 `OrchestratedRefund.STATUS_SUCCEEDED` 的退款记账，每笔以持久化 `refund.id` 幂等（建议 V124 增加 `ledger_posted_at` 或独立 posting 表，记录状态/尝试/错误/reference）。
- **仅在** clearing order `SETTLED` 且 `ledger.hasSettlementEntries(orderId)` 时，按退款金额调用部分逆操作：

  `reference = clearingOrderId + ":REFUND:" + refundId`

  `Ledger.reverseSettlement(merchantId, BigDecimal.valueOf(refund.amount), reference)`；

  实际分录 reference 为 `clearingOrderId:REFUND:<refundId>:REV`。这样不会复用 `orderId:REV`，不会让现有“整单已冲正”判断误以为整张结算单已全部回滚。写出前检查 `hasSettlementEntries(reference + ":REV")` 防重复。
- 退款发生在 clearing SETTLED 之前时，不写 Ledger，只保留待记账标记；由定时 `RefundLedgerPostingService` 在 clearing 进入 SETTLED 后补记。clearing FAILED/从未 BOOKED 则记录 NOT_APPLICABLE，避免重复扫描饿死。
- **必须同步修改** `DefaultReconciliationService`：目前把所有 `:REV` 当全额冲正；应区分 `orderId:REV`（全额冲正，沿用现有）与 `orderId:REFUND:<refundId>:REV`（按金额递减该 clearing order 的 local 净额），否则对账会出现新的本地/外部差异。同步补测试：多次部分退款、跨日退款、先退款后结算、clearing FAILED、重复记账、全额+部分混合。
- 记录审计日志/指标（posted/duplicate/pending/not-eligible），并把退款 ledger posting 纳入 Recovery 告警/对账报告；在账务签署前不要默认开启。

### 验收标准（实现完成后）

- 每笔成功退款至多产生一组可追溯的 `:REFUND:<refundId>:REV` 分录；同一 refundId 重试不重复。
- `MERCHANT:<id>` 与 `SETTLEMENT_PAYABLE` 的余额变动与退款金额一致；全额退款累计等于 settlement 原额。
- `GET /api/v1/reconciliation/orchestrated/{summary,export}` 能按同一口径核对，不因部分退款误报整单冲正。
- 先退款后结算、清分失败、重复回调、进程重启和并发退款均有测试/演练记录。

## 3. 需要谁拍板

- **产品/支付运营**：旧链排空窗口、旧客户端切新 API 时间表、未终态旧退款处理策略。
- **财务/账务**：退款科目、结算前退款处理、负余额/追缴、外部对账总额/净额口径。
- **技术负责人**：是否接受 V124 迁移、posting 表/字段、对账引擎改造与灰度开关。

在上述签字与联调完成前，本仓库只保留只读对账与诊断能力，不声称“部分退款账本已补齐”或“旧链已统一”。
