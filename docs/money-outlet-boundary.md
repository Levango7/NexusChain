# 资金出口边界声明（Money-outlet boundary）

> 建立于 2026-10-12，依据三路只读审计（出款双链 C1）。
> 目的：**在代码之外把"钱从哪里出去、谁批、怎么对账"写成一句能引用的话** ——
> 此前仓库里**没有任何**关于两条出款链边界的声明（审计明确核实：找不到一处），
> 而本仓已有两次"平行实现导致重复动账"的真事故（长款双向动账、结算双实现）。
> 客户尽调问"你们有几条出款链、谁批、怎么对账"时，本文是唯一权威答案。

## 1. 一句话边界

**平台有两条互不相通的资金出口，各自独立审批、独立账本、独立审计；任何一笔提现只走其中一条，
两条链之间不存在自动衔接，也禁止新增衔接。**

| | **链 A：商户结算出款（自动提现）** | **链 B：托管钱包提现** |
|---|---|---|
| 业务语义 | 把**商户在平台的结算余额**打到商户绑定的收款账户（银行卡/支付宝/平台结算账户） | 把**托管钱包里的加密资产**提到指定地址（链上转账） |
| 代码位置 | `nexus-gateway` → `org.nexus.gateway.fundreport`（`AutoWithdrawService` / `AutoWithdrawScheduler` / `PayoutExecutor`） | `nexus-wallet-service` → `org.nexus.walletsvc.approval` + `custody`（`DefaultWithdrawalApprovalService` / `DefaultCustodyService`） |
| 触发方 | 系统按规则（`auto_withdraw_rules`）定时执行 + 商户配置/停用规则；另有手动 `POST /api/v1/accounts/{merchantId}/withdraw` 走同一账本（不经出款执行器） | 人工：`POST /api/v1/wallet/withdrawal/{request,approve,reject,execute}`（OPERATOR/APPROVER） |
| 审批 | 无独立审批流；闸门 = **必须有生效出款账户**（`MerchantPayoutAccount.status=ACTIVE`），无则拒绝扣账（fail-closed） | 多级审批：按金额 1/2/3 人（`DefaultApprovalPolicy`，阈值 1 万/10 万），`PENDING→APPROVED→(EXECUTING)→EXECUTED/FAILED` |
| 账本 | `nexus_gateway.merchant_accounts` + `account_transactions`（法币账） | `nexus_wallet.custody_balances` + `withdrawal_requests`（托管账） |
| 链上动作 | 默认**人工打款**（`ManualPayoutExecutor`，登记待打款）；真实通道（银行代付/渠道代付）为可插拔实现 | 经 signing-service 签名广播（平台热钱包密钥库；**不是** MPC 冷钱包路径） |
| 审计表 | `nexus_gateway.audit_events`（`AUTO_WITHDRAW_*` 事件） | `nexus_wallet.wallet_audit_events`（`WITHDRAWAL_*` 事件） |
| 幂等/引用命名 | `AUTO_WITHDRAW_<date>_<ruleId>`、回滚 `AUTO_WITHDRAW_ROLLBACK_*`、人工凭据 `MANUAL_PAYOUT_*` | 请求号 `WD-<uuid>`（唯一键） |
| 跨服务调用 | **无**（不调 wallet-service，不发链上交易） | **无**（只调 signing-service 签名；不调 gateway 的商户账本） |

> 核实口径：两张审计表、两个库、两套 reference 前缀**互不相交**；gateway→wallet 的 Feign 提现方法
> 在 gateway 生产代码中**零调用**（唯一真实调用是健康探针 `isAddressWhitelisted`）；
> wallet-service 无任何对 gateway 的资金调用。（2026-10-12 审计，证据见 CHANGELOG v2.70.0）

## 2. 不变量（改代码时必须同时成立）

1. **一笔业务只走一条链**：商户结算余额 → 链 A；托管加密资产 → 链 B。
   跨链转账（法币 → 加密资产）不在本系统内自动发生，必须由人工在两条链之外完成并各自留痕。
2. **不新增链**：任何新的出款需求先判"属于 A 还是 B"；要新建第三条链必须同步更新本文 +
   在两条既有链上加互斥闸门（参照 `DefaultSettlementService` 的 `nexus.clearing.legacy-batch-settlement.enabled`
   防误接闸门写法：默认 false + 误接即抛错，错误信息里写明权威路径）。
3. **reference / 幂等键命名空间不重叠**：新增前缀必须是新的、且写明归属链；
   链 A 的键落在 `account_transactions.reference`（**无唯一约束**，靠调用方语义去重），
   链 B 的键落在 `withdrawal_requests.request_id`（有唯一键，可依赖数据库兜底）。
4. **fail-closed 优先于"看起来成功"**：任何"账户/凭据/审批不可用"的情形都必须拒绝执行并留痕，
   不得降级为"记账成功、链上未发生"（本仓为此已修过 MockConnector 静默假成功、桥广播假哈希两处）。
5. **审计旁路**：审计写失败绝不阻断资金流程，但**资金动作必须有审计点**（新链新增时必须补齐）。

## 3. 已知开放风险（最近更新 2026-12-20）

| # | 风险 | 影响 | 状态 |
|---|------|------|------|
| 1 | 提现 `execute` 曾可被并发/重复调用各自广播 | 同一笔提现重复出款 | **已修**（v2.71.0：`APPROVED→EXECUTING` 原子抢占 + 两条回归门禁） |
| 2 | 自动提现调度无 ShedLock、无开关 | 多副本重复出款 | **已修**（v2.71.0：`@SchedulerLock` + `nexus.auto-withdraw.enabled`） |
| 3 | 出款户名一致性校验因无解析器 Bean 而恒跳过 | 可绑定非同名账户（二清环节失守） | **已修**（v2.71.0：生产改由 `MerchantRepository` 取商户名，护栏真正生效） |
| 4 | `POST /api/v1/wallet/custody/rebalance` 的 floor pull 名为冷→热，实际由 gateway 用**热钱包公钥**签名（`fromAddress` 被忽略）⇒ 链上 hot→目标地址、账本 COLD→HOT，方向相反 | 自动回补会走错方向并造成账实不符 | **自动路径仍 fail-closed**（2026-12-03：`legacyColdPathsEnabled=false`，floor pull 在余额变更/链上调用前抛错）。**人工路线已落地**（2026-12-29）：`manual-rebalances` 受控记录，双 ADMIN 审批 + 固定热/冷地址 + 必填真实 txHash/证据 + 限额/TTL，默认关闭；系统不冷签名、不广播。自动冷签名仍未实现。 |
| 5 | `withdrawFromCold` 一次调用触发**两次**链上动作（消耗一次提现审批 + 冷热调拨），且冷腿同受 #4 的热钱包签名问题影响 | 语义重叠，误接即重复/反向动账 | **已从 `CustodyService` 接口移除且生产实现硬关闭**（2026-12-03：接口无声明；`legacyColdPathsEnabled=false` 时在审批消耗前抛错；实现标 `@Deprecated(forRemoval)`，测试显式反射开启）。**Payout 腿已实现**（2026-12-04：热钱包出款 + HOT 幂等扣账）；**人工 cold→hot 记账腿已实现**（2026-12-29，见 §3.1）；自动冷签名腿仍未实现，不得复用当前 gateway 通道。 |
| 6 | 提现审批链不校验/不冻结托管余额 | 理论上可超额提现 | **已修**（2026-12-04）：签名广播前校验币种（仅托管资产）与 HOT 余额，不足 fail-closed；`EXECUTED/EXECUTED_UNVERIFIED` 同事务幂等扣 HOT（`custody_withdrawal_debits`，V9），余额不足留 PENDING 重试，不扣成负数。 |
| 7 | 大额提现（≥1 万）在 signing 侧转人工审批后，wallet 侧直接置 FAILED | 语义错（不是失败而是待审批），两条审批流未打通 | **已修**（2026-10-27 `(c)-lite`，#285 `45df2e05`）：signing 2001 持久化 `signingApprovalId` 并置 `AWAITING_APPROVAL`（不是 FAILED）；重试走 `resumeSigningApproval` 只查询/推进既有审批，绝不再次 `signTransfer`；审批通过后再广播并落 `EXECUTED`/`EXECUTED_UNVERIFIED`。回归：`WithdrawalSigningApprovalReuseTest`、`WithdrawalBusinessApprovalLegTest`、`WithdrawalDoubleSpendGuardTest`。 |
| 8 | `ManualPayoutExecutor` 的"台账"只在进程内存 | 重启失忆、无核销端点 | **已修**（2026-12-20）：`manual_payout_tasks`（V115）落库 reference/账户/金额快照，同 reference 幂等；ADMIN `GET /api/v1/auto-withdraw/manual-payouts?status=PENDING|SETTLED|ALL` 查询、`POST /api/v1/auto-withdraw/manual-payouts/{reference}/confirm` 回填 bankRef 核销；PENDING→SETTLED 原子更新，同 bankRef 幂等、异 bankRef 409。运维操作见 `docs/runbooks/manual-payout-admin.md`。 |
| 9 | `SettlementTransferService` DEBIT 分支不经出款闸门 | 若库中存在存量 PENDING 行会直接扣账 | **已加闸门**（2026-12-19）：`nexus.settlement-transfer.debit-enabled=false` 默认 fail-closed，DEBIT 在落记录/动账前抛错；显式开启后才走既有 withdraw 路径；CREDIT 不受影响。 |

### 3.1 冷钱包出款/调拨拆分（关键前提：当前 gateway 只能热钱包签名）

**现状事实**：`OnChainExecutionClient` → gateway `DefaultOnChainExecutionChannel.executeProduction`
始终使用 `gatewayConfig.getExchangeWallet().getPlatformPubkey()`（平台热钱包）签名；
`WalletTransactionRequest.fromAddress` 只做非空校验，不参与选钥。因此：

- 当前不存在“冷钱包签名广播”的自动通道；
- `transferColdToHotInternal` 实际是“热钱包 → 调用方传入地址”，内部账本却 COLD→HOT；
- 自动 floor pull / `withdrawFromCold` 第二腿都会走错方向。两条路径已在生产默认关闭
  （`legacyColdPathsEnabled=false`，在审批消耗/余额变更前 fail-closed）。

**Payout 腿（可从热钱包实施）**：

1. `executeApprovedWithdrawal(approvalId)` 广播热钱包→收款人；
2. 校验审批单 `toAddress / amount / currency` 与出金意图逐项一致（托管当前仅支持 NEX，
   非 NEX 必须 fail-closed，或把 `custody_balances` 改为 `(tier, asset)` 复合键）；
3. 托管账本 `HOT -= amount` 必须与提现 `EXECUTED/EXECUTED_UNVERIFIED` 状态落库在
   **同一本地事务/同一 durable payout-intent** 内；`AWAITING_APPROVAL`/确定 `FAILED` 不扣，
   `EXECUTED_UNVERIFIED` 按“可能已出”扣减或挂 pending，禁止只广播不扣账。
4. 普通 `/wallet/withdrawal/execute` 与冷钱包编排共用同一提现状态机，也必须同步扣 HOT。

**Cold→HOT 腿（当前不可自动实施）**：

1. 需要真正的冷钱包签名通道：signing-service 的 MPC 冷钱包 `MpcColdWalletController`
   （`ROLE_SIGNER`、2-of-3、多步 init/sign/broadcast、集群不可用 503）或人工/离线金库操作；
2. 链上目标必须是**配置的热钱包地址**，不能由调用方任意传入；
3. 引入独立 `CUSTODY_REBALANCE` 审批类型/限额/目标地址配置；没有这些前置项时，自动路径必须 fail-closed；
4. 以 payout `approvalId` 建 leg 记录（唯一约束）与状态 `PENDING/EXECUTING/DONE/UNVERIFIED`，
   冷腿金额由 payout 审批与配置派生并做等值校验；重试先查 leg，禁止二次广播；
5. 跨服务冷签名不能用本地事务：顺序必须是「写 leg intent（唯一键）→ 条件 claim 为 EXECUTING
   → MPC 冷签名广播 → 同一 durable 状态机落 DONE（COLD-=、HOT+=）或 UNVERIFIED」；
   广播前崩溃 ⇒ intent 停留 PENDING/EXECUTING，人工核对后决定补做或标记失败；
   广播后崩溃 ⇒ 只能按 UNVERIFIED 人工核对，禁止自动重试；
6. `coldWalletAddress` 必须绑定到指定 MPC walletId/publicKey（账本 COLD 地址 == 冷签名 joint key
   对应地址），否则账本与链上冷钱包不是同一个账户，必须在启动/配置校验期 fail-closed。

**净效果与失败语义**：

- 成功：`COLD -= amount`、`HOT` 不变；链上为“热钱包出款 + 冷钱包补回”，
  平台总托管减少 `amount`；
- Payout 成功、冷腿确定失败 ⇒ 记 `REBALANCE_REQUIRED`（流动性未补回，不是链上核对），
  不得重放 payout；
- 冷腿结果不明 ⇒ 记 `COLD_LEG_UNVERIFIED`，禁止重试并人工核对链上；
- 禁止把两腿重新组合进一个 `CustodyService` 方法；编排在上层用例，两腿各有授权与审计事件
  （`CUSTODY_REBALANCE_*` + 复用 withdrawal audit）。

定案前 `withdrawFromCold` 已从 `CustodyService` 接口移除；实现标 `@Deprecated(forRemoval)`，
且生产 Spring 环境下硬关闭（单测与 `WithdrawFromColdTransactionIT` 显式反射开启），禁止新增调用方。

**实现状态（2026-12-04）**：

- **Payout 腿已落地**：`executeApprovedWithdrawal` 在签名广播前校验币种（仅托管资产，默认 NEX）
  与 HOT 余额；提现状态事务**提交后**，通过 `custody_withdrawal_debits`
  （`request_id` 唯一）以 REQUIRES_NEW 幂等扣减 HOT。扣账失败不会回滚已上链的
  `EXECUTED/EXECUTED_UNVERIFIED`；余额不足时扣账意图保持 `PENDING` 由定时任务补做，
  不允许把 HOT 扣成负数。另有对账扫描发现「已执行但无 debit 行」并告警；
  默认不自动补扣历史提现，须人工核对后才能开启 `nexus.custody.debit-reconcile-enabled`。
- **预检位置（2026-12-05 修正）**：币种/HOT 预检只能在**真正发起签名调用之前**执行——
  首腿等 `claimSigningExecutionAttempt` 抢到 marker 后；resume 等审批状态明确为 `APPROVED`
  且执行 marker 抢到后。**不得在 `executeApprovedWithdrawal` 入口处预检**：请求可能已带
  `signingApprovalId` 或执行 marker，signing 侧可能已经广播；此时因 HOT 不足直接判
  `FAILED` 会把已出款判成未执行，人工重提即二次出款。resume 预检拒绝时保持
  `AWAITING_APPROVAL`（审批仍 OPEN），不得判 `FAILED`。
- **升级注意（HOT 初始余额）**：V2 迁移把 `custody_balances.HOT` 预置为 `0`，仓库里没有
  自动把链上热钱包余额同步进账本的路径。启用提现前必须先把 HOT 初始化为链上热钱包的
  **实际可支配余额**（人工核对后的受控操作）；否则预检会把所有提现 fail-closed，表现为
  升级后「全部提现失败」。这不是余额自动发现机制，账本与链上的一致性仍需对账。
- **自动 Cold→HOT 腿仍未实现**：依赖 `MpcColdWalletController` 真冷签名通道与独立
  `CUSTODY_REBALANCE` 跨服务状态机；自动路径保持 fail-closed。
- **人工 Cold→HOT 路线已落地（2026-12-29，默认关闭）**：
  - 配置前缀 `nexus.custody.manual-rebalance.*`；启用必须同时配置单笔/日累计上限、
    `hot-floor`、TTL 秒数，且 `nexus.wallet.platform-address`（固定热钱包目标）与
    `nexus.custody.cold-wallet-address`（冷钱包来源）非空、合法、互不相同；缺一项
    启动失败。`enabled=false` 时控制器不注册（路径 404），不留下休眠资金端点。
  - 流程：`POST /api/v1/wallet/custody/manual-rebalances`（OPERATOR/ADMIN）提案 →
    两名不同 ADMIN 各自 `approve`（提案人不能审批；第一签后状态仍为 `PROPOSED`，
    两签后才进入 `APPROVED`，外部流程不得把单签当可转账）→ **双签后不自动过账** →
    运维在离线/MPC 冷签流程完成链上转账并取得真实 `txHash` → OPERATOR/ADMIN
    `confirm` 回填 `txHash` + `evidenceRef` → 同一事务写两腿分录：
    `REBALANCE:<requestId>:COLD`（COLD 负）与 `REBALANCE:<requestId>:HOT`
    （HOT 正），`entry_type=REBALANCE`、`source=CUSTODY_REBALANCE`。
  - 账本层在锁内复检：单笔限额、日累计限额（只统计 COLD 腿避免两腿双计）、
    COLD 余额充足、提案 TTL、固定锁序 HOT→COLD、两腿幂等、`chainTxHash` 未被
    任何既有账本分录使用；任何一项不满足都不写分录、不动余额。平台总托管不变。
    0x 十六进制哈希按小写归一后查重；V17 另外在 `custody_manual_rebalances.tx_hash`
    上加唯一索引，防止并发确认时同一哈希落到两个提案。
  - 系统不发起冷签名、不广播、不自动重试；回填的 `txHash` 只是操作人提供的证据，
    不是系统已核链上事实。`SIMULATED-` 占位哈希/空证据被拒绝；账实差异仍由 COLD
    观察器与人工对账发现。HOT 低于 `hot-floor` 时只记 CRITICAL + counter
    （`REBALANCE_REQUIRED`），不自动动账。
  - 回归：`CustodyManualRebalanceServiceTest`、`CustodyManualRebalanceLedgerTest`。
- **升级注意**：V9 迁移只覆盖升级后的新执行。升级前已 `EXECUTED/EXECUTED_UNVERIFIED` 的
  历史提现没有扣账记录，需一次性人工对账（按链上热钱包流水核对 HOT 余额），不得用本功能
  自动回补。

### 3.2 托管账本（D Phase 1，2026-12-06）

**唯一写入口**：`CustodyLedgerService`。`custody_balances` 是投影；对每个 `(tier, asset)`：

```
余额 = 所有 POSTED 分录之和（GENESIS 是期初 POSTED 分录）
```

**完整性监控（2026-12-06）**：`CustodyLedgerIntegrityMonitor` 在 `ledger-mode=true` 时
每 5 分钟（`NEX_CUSTODY_INTEGRITY_CHECK_INTERVAL_MS`，运行时强制 ≥60s）做只读校验：
逐 tier **独立事务**「先锁行、再读投影余额与该 `(tier, asset)` 的 POSTED 分录之和」，
漂移记 CRITICAL 并递增 `wallet.custody.ledger.integrity.mismatch{tier,asset}`；
检查失败递增 `...integrity.check.failure`。**绝不自动修复**——Phase 1 没有 ADJUSTMENT
提案/HTTP 入口；Phase 2 v1 提供默认关闭的提案工作流（见下），未启用时仍只能人工双人
复核后以受控 SQL 补 `ADJUSTMENT` 分录。
每 tier 独立事务保证 MySQL REPEATABLE READ 下「锁后建快照」，不会出现锁读新余额 +
SUM 旧快照的假漂移；HOT 行锁窗口仅两条查询。开关
`NEX_CUSTODY_INTEGRITY_CHECK_ENABLED` 默认 true，prod 档位写死开启，非 dev/test/local
关闭会在启动期被拒绝。投影行缺失但仍有 POSTED 分录、或余额行 asset 不是配置资产，
都会作为漂移上报，不会当成「无法验证 = 干净」；WARM 未预置且无分录视为干净。
多副本会各自扫描（无 ShedLock）：只读所以数据安全，但告警/counter 会按副本重复。

新增 `custody_ledger_entries`（不可变分录）：

- `entry_key` 唯一幂等键（`WITHDRAWAL:<requestId>` / `GENESIS:<tier>:<asset>`）；
- `amount` 有符号：正入账、负出账；
- `entry_type`：`GENESIS / WITHDRAWAL_DEBIT / FEE / SWEEP / REBALANCE / ADJUSTMENT`；
- `status`：`PENDING / POSTED / REVERSED`；只有 `POSTED` 影响余额；
- 证据、原因、创建人、审批人、链上哈希全部留痕。

**提现扣账**：`WithdrawalDebitService` 保留 `custody_withdrawal_debits` 作为 PENDING 意图，
实际余额变化由 `CustodyLedgerService.recordWithdrawalDebit` 写 `WITHDRAWAL_DEBIT` 分录并
原子更新投影；余额不足返回 `INSUFFICIENT_BALANCE`，不写分录、不扣负。同一 `requestId`
最多扣一次。

**NEX 金额精度（P0，2026-12-09）**：链上最小单位是 satoshi（1 NEX = 1e8）。
提现/归集/ADJUSTMENT/bootstrap 入口统一要求最多 8 位有效小数（尾部 0 不计），
超过即拒绝，不做静默舍入；`TxUtils` 使用 `NexAmounts.toSatoshiExact`，非整数 satoshi
直接抛错，**禁止 `longValue()` 截断**。

**链上手续费（P0，2026-12-09）**：原生 NEX 转账每笔 fee 由
`TxUtils.transferFeeNex()` 与交易构造使用同一组常量（当前 0.002 NEX）。
费用由平台承担，用户到账金额不变：

- 提现：本金 + fee 在同一事务扣 HOT，分录 `WITHDRAWAL:<id>` + `WITHDRAWAL_FEE:<id>`；
- 归集：广播前预扣 `amount + fee`，分录 `SWEEP_OUT/IN` + `SWEEP_FEE:<id>`；
  确定失败冲正时 fee 腿一起 `REVERSED`；
- fee 分录 `entry_type=FEE`，使「链上减少 = 账本扣减 + fee」可解释。

**升级注意（P0 前的历史归集）**：P0 上线前已 `COMPLETED` 的归集只有
`SWEEP_OUT/SWEEP_IN` 两腿、没有 `SWEEP_FEE`。`CustodySweepService`
每 5 分钟只读巡检并 CRITICAL 告警；历史手续费可能已变化，**不自动补记**，
必须按链上回执人工核对后受控补记。

**升级注意（P0 前历史行）**：P0 上线前已 `DEBITED` 的提现只有本金分录；
`WithdrawalDebitService.backfillMissingFees` 会扫描「本金存在、fee 缺失」的行自动补记，
HOT 不足时持续告警并留待下一轮。若历史行金额含 >8 位小数，新校验会拒绝自动重试，
需人工核对链上实际出款后处理，不会静默放行。历史行补记按当前
`TxUtils.transferFeeNex()` 估算；若升级期间手续费常量发生过变化，必须按链上回执人工校正。

**对账恒等式（观察器前置，P0，2026-12-09）**：对每个 tier，
`链上余额 = 账本余额 + 在途转出 - 在途转入 + 未入账充值 - 未记账转出`；
fee 已入账后不再作为差异。观察器 v1 **只对 COLD**（无用户充值）或先明确 HOT 的
充值/在途口径后再扩；存在 `EXECUTING`/`UNVERIFIED`、已广播未确认、已扣账未确认时
不得据此下调整结论。

**Bootstrap（GENESIS）**：

- 只允许该 `(tier, asset)` 余额为 0 且没有任何 `POSTED` 分录时执行；
- HOT 若存在 `PENDING` 提现扣账意图，必须人工核对/清零后才能 bootstrap（否则期初余额与后续重试会双计）；
- 必须提供链上快照证据、创建人、审批人，且创建人 != 审批人；
  **注意**：这是两个操作者标识的强约束，不是密码学双签；job 的运行权限必须由
  发布/运维流程限制为双人授权，不能把 CLI 参数当成审批凭据；
- 无 HTTP 端点；使用一次性 job/CLI（默认关闭）：

```bash
java -jar nexus-wallet-service.jar \
  --spring.main.web-application-type=none \
  --nexus.custody.bootstrap.enabled=true \
  --nexus.custody.bootstrap.tier=HOT \
  --nexus.custody.bootstrap.asset=NEX \
  --nexus.custody.bootstrap.amount=<核对后的金额> \
  --nexus.custody.bootstrap.evidence=chain-snapshot:<sha256> \
  --nexus.custody.bootstrap.created-by=<operator-a> \
  --nexus.custody.bootstrap.approved-by=<operator-b> \
  --nexus.custody.bootstrap.confirm=true
```

**迁移**：V10 给 `custody_balances` 加 `asset` 列（现有行归 NEX），并为旧非零余额写
`GENESIS:<tier>:<asset>`（`source=MIGRATION_V10`）期初分录；余额为 0 的行不写 0 金额分录，留给受控 bootstrap。
历史 `custody_withdrawal_debits` 不转 POSTED（已含在期初余额里）；历史 PENDING 仍由原表
重试，首次成功才写 `WITHDRAWAL_DEBIT`。V11 给 debit 表加
`ledger_entry_required`：历史 DEBITED 行 false（不能按缺分录告警，期初已含），
新代码创建的意图一律 true；定时对账发现 `true + DEBITED + 无 POSTED 分录` 时告警。
V11 同时约束 `GENESIS` 金额必须为正，防止负 legacy 余额写出负期初。
`CustodyLedgerMigrationGuard` 在启动时检查：若 HOT 存在 PENDING 扣账且已有
`GENESIS:HOT:NEX` 期初分录，直接拒绝启动，必须先人工核对/清零 PENDING。

**手工 HOT→COLD 归集（D Phase 1b v1，2026-12-07）**：
`POST /api/v1/wallet/custody/sweep?requestId=&address=&amount=`（`ADMIN`）。
`requestId` 是调用方提供的幂等键：同一 ID 的重试按状态短路（COMPLETED/FAILED/
UNVERIFIED/EXECUTING 直接返回，绝不二次广播）；新的一次归集必须换新 ID。

- **顺序是「先记账、再广播」**：登记 PENDING → CAS EXECUTING → 两腿分录
  `SWEEP_OUT:<id>`（HOT 负）/ `SWEEP_IN:<id>`（COLD 正）POSTED + 两侧余额 →
  链上广播；成功 COMPLETED + 回填哈希；确定失败两腿 REVERSED + 余额恢复 → FAILED；
  结果不明（EXECUTED_UNVERIFIED）分录**保持 POSTED**（按可能已出处理）→ UNVERIFIED。
- **崩溃窗口**：EXECUTING + 两腿 POSTED 但无哈希 = 记账后/广播前后崩溃，无法证明
  上次未广播 ⇒ 不自动重试；用 `GET /custody/sweeps/anomalies`（`ADMIN`/`OPERATOR`，
  EXECUTING/UNVERIFIED 最旧优先）和 `custody_transfer_pending` 人工核对链上。
- **旧入口**：`DefaultCustodyService.depositToCold` 在 ledger mode 直接报错并指向本端点
  （旧签名没有幂等键，重试可能二次归集）。自动 `rebalance` 仍禁用——cold→hot 自动冷签名
  缺失；人工 cold→hot 受控记账走 `manual-rebalances`（默认关闭，见 §3.1）。
  热钱包 cap 的**自动**归集改由独立的 opt-in 任务负责（见下）。

**自动 HOT→COLD 归集（D Phase 1c，2026-12-08，默认关闭）**：
`nexus.custody.auto-sweep.enabled=true` 才实际执行；默认 false，不改变任何现有行为。
调度器始终注册，但每次 tick 先在 `runOnce()` 检查开关，关闭时不读库、不动钱。
开关是启动期配置（`@Value` 不热刷新），启停需重启。

- **前置条件（缺一即启动失败，不静默跳过）**：`nexus.custody.enabled=true`（策略 bean）、
  正数且精度合规的 `auto-sweep-threshold`、真实 `cold-wallet-address`、正数冷钱包 cap
  （策略或 `nexus.custody.cold-wallet-cap`）、`ledger-mode=true`；`floor > threshold`、
  `sweep-target != COLD`、冷地址与 `nexus.wallet.platform-address` 相同、asset 超长
  也都拒绝启动。
- **只做 hot→cold**：金额 = `min(hot - threshold, coldCap - coldBalance)`；cold→hot
  floor pull 仍不执行。
- **账本锁下复检**：锁外读到的 hot 可能已被提现扣减；过账前在 HOT 行锁下要求
  「当前 hot 仍高于 threshold」且「过账后 hot ≥ threshold 与 floor」，否则转 FAILED、
  不写分录、不广播（防止跨小时边界/多副本并发把余额压穿阈值或 floor）。
- **每小时最多一次**：幂等键 `AUTO-SWEEP:<asset>:<UTC yyyyMMddHH>`；小时内重复 tick
  直接短路，失败也不在小时内重试（避免重试风暴）。下一小时重新计算 excess。
  该小时桶只是限流，**硬安全边界是账本行锁复检**（见上）；跨小时边界/多副本拿到不同
  requestId 时，第二个过账会因跌破 threshold/floor 被拒。
- **PENDING 孤儿**：自动意图若停在 PENDING（begin 后、claim 前崩溃），本小时桶不重试，
  每 tick 打 WARN；该行无分录、无广播，但不在 anomalies 的 EXECUTING/UNVERIFIED 列表，
  需按日志里的 requestId 查 `GET /api/v1/wallet/custody/sweep/{requestId}`。
- **未决意图阻断**：存在任何 `EXECUTING`/`UNVERIFIED` 归集意图时不再发起新的自动转移，
  必须先按 `GET /custody/sweeps/anomalies` 人工核对。自动归集本身仍走
  `CustodySweepService` 的「先记账、再广播」状态机与账本锁校验。
- **调度线程**：`spring.task.scheduling.pool.size` 默认固定 ≥2，避免链上 HTTP
  （最长 30s）阻塞提现重试与账本巡检。
- **签名大额审批**：单次金额达到 signing 服务的 `large-amount-threshold` 会返回
  `AWAITING_APPROVAL` → 账本两腿保持 POSTED、意图 UNVERIFIED，并阻断后续自动归集。
  生产应把 auto-sweep 的 threshold/cap 配在审批门槛以下，或准备好人工处置流程。


**账本模式**：`nexus.custody.ledger-mode` 在 `application.yml` 默认 `true`。为 true 时
`DefaultCustodyService.depositToCold / transferColdToHotInternal / seedBalances / rebalance`
全部硬失败，避免绕过账本直接写余额（手工归集走上面的 `/custody/sweep`；人工 cold→hot
受控记账走 `manual-rebalances`，默认关闭；自动 rebalance 仍缺冷签名通道）。
`CustodyLedgerStartupGuard` 只允许在 `dev/test/local` 关闭账本模式，
其他 profile（含 staging/自定义）关闭即拒绝启动。

**ADJUSTMENT 提案（D Phase 2 v1，2026-12-10，默认关闭）**：
`nexus.custody.adjustment.enabled=true` 才注册 `POST/GET /api/v1/wallet/custody/adjustments*`
（关闭时路径 404，不留下休眠资金端点）。启用必须同时配置 `max-single-amount`、
`max-daily-amount`、`ttl-seconds`，缺一项启动失败（不硬编码业务数字）。

- 流程：`OPERATOR`/`ADMIN` 提案（`PROPOSED`）→ 两名**不同** `ADMIN` 双签
  （第一签 `APPROVED`，第二签达成自动 `POSTED`）→ 系统在同一事务内写
  `ADJUSTMENT:<requestId>` 分录并更新投影。提案人不能审批；两个审批人必须不同；
  没有手工 post 端点。
- 防陈旧：提案记录当时账本余额快照；审批/过账时在行锁下复检，余额已变 → `STALE`，
  必须重新提案。
- 限额：单笔与日累计绝对值上限在提案及过账行锁下双重校验（提案后下调限额仍能拦住
  在途提案）；日界与分录 `posted_at` 使用同一 JVM 时区的自然日零点（UTC 部署即 UTC 日）；
  调整后余额不得为负。
- 证据：`evidenceRef` 必填；`CHAIN_RECON` 的 `amount` 必须等于
  `observedBalance - 提案时账本余额`，且 `observedBalance` 不得为负。**正向**调整还必须
  提供 `blockHeight` 与 `snapshotDigest`；这些值仍由提案人提交，完整链上复核由观察器
  阶段承担，服务端不宣称已自动验证。
- 传输：提案参数与拒绝理由走 JSON body（api-gateway HMAC 覆盖 body，不覆盖 query
  string），避免金额/证据在查询串里被中间层篡改。
- 双人控制只保证 JWT subject 不同；真实身份强度由调用方 IAM 负责。启用前必须保证
  ADMIN 审批使用独立的人类凭证，普通服务 token 不得铸造 ADMIN 角色。
- 告警：服务已注册 Micrometer counters `nexus.custody.adjustment.posted`、
  `.rejected`、`.expired`、`.stale`、`.limit_exceeded`；`deploy/k8s/50-prometheus-rules.yaml`
  已有 `CustodyAdjustmentPosted`（critical）与 `CustodyAdjustmentLimitHit`（warning）。
  **启用前仍必须**确认告警路由/值班接收真实生效，否则内部人缓慢铸造只能靠人工查库发现。
- 错误语义：业务冲突（提案已拒绝/过期、限额、自批、并发改单）返回 **409**
  `ADJUSTMENT_CONFLICT`，并发唯一键冲突提示用同一 `requestId` 重试；不再落入 500。
- 启动约束：`enabled=true` 必须同时 `nexus.custody.ledger-mode=true`，否则拒绝启动，
  防止调整分录与直写余额路径并存破坏 `balance = sum(POSTED)`。
- **链上余额只读观察器 v1（2026-12-15，默认关闭）**：
  `nexus.custody.observer.enabled=true` 才启动调度；启用必须同时配置
  `rpc-url` 与 `platform-address`，且 `nexus.custody.ledger-mode=true`。
  每轮调用 nexus-core `POST /rpc` 的 `nexus_getBalance`（`params=["<address>"]`，
  结果为 satoshi 字符串），与账本 **COLD** 投影比较；差异绝对值 ≥ `min-diff`
  时记 CRITICAL 并递增 `wallet.custody.chain.observer.mismatch`
  （tag `direction=CHAIN_ABOVE_LEDGER|CHAIN_BELOW_LEDGER`），成功轮次递增 `.run`，
  异常递增 `.failure`。**不写账本、不建 ADJUSTMENT 提案、不广播交易**。
  启动校验：`rpc-url` 默认必须 https（仅 `allow-private-network=true` 的集群内
  RPC 允许 http）、拒绝 userinfo 与 localhost/loopback/私网/保留目标。
  IP 字面量直接判定；主机名在 observer 启动期与 client 每次发包前解析后判定，
  解析失败 fail-closed。部署侧仍应加 wallet-service egress NetworkPolicy 白名单：
  JDK HttpClient 连接时会重新解析 DNS，应用层校验与真正连接之间存在 TOCTOU 窗口。
  集群内 RPC 必须显式设 `allow-private-network=true`；该开关会放行私网目标，
  只允许用于受信任的 `nexus-core`。连接/读取超时上限分别为 10s/30s；扫描间隔 ≥10s；
  `tier` 只允许 `COLD`（HOT 的在途/充值口径未实现，观察 HOT 会假告警）。
  RPC 响应体上限 64KiB；远端 error 文本去控制字符并截断后才会进日志。
  不要在 `rpc-url` 内嵌 API key：畸形 URL 的异常不会带原始 URI，但配置本身仍应只放
  无凭据地址；如需鉴权请在网络层/网关做。
  已知边界：只支持 NEX 原生资产、单一 RPC 来源、单地址；不是多源共识或资金证明。
  COLD 投影行必须已初始化（缺失会按 failure 计，不会当成 0 余额）；真实部署前
  必须用真实 RPC 与真实 COLD 地址演练并确认账本期初口径，否则差异数字没有业务含义。
  观察器 v1 **不自动提案/不自动修复**；链上差异必须在剔除
  在途/手续费/未入账充值后仍成立，再由人工双人走 ADJUSTMENT 流程。
  单源 RPC 读数只是线索：ADJUSTMENT 前必须用第二 RPC、区块高度/哈希或 explorer
  独立复核，不能只凭本观察器的一条 critical 告警就正向调账。
  `deploy/k8s/50-prometheus-rules.yaml` 已注册 `CustodyChainObserverMismatch`
  （critical，10min 内出现即告警）、`CustodyChainObserverFailure`
  （warning，15min 内 >3 次失败持续 5min）与 `CustodyChainObserverStale`
  （warning，enabled=1 但 15min 内无成功轮次持续 2min）；**启用前仍必须**确认
  告警路由/值班接收真实生效，否则观察器失明或差异都只能靠人工查日志发现。
  观察器随 wallet-service 每个副本各自调度：多副本会重复轮询与重复告警，
  RPC 负载按副本数线性增长；v1 没有 leader 选举，若要去重需在部署层只开一个副本。

**第二期剩余**：多资产投影重建、signing 冷签名/adapter。

**已知边界与 2026-12-06 收口（提现执行改为本地状态机）**：`executeApprovedWithdrawal`
不再使用 `@GlobalTransactional`。原全局事务对这条链没有提供跨服务原子性——阶段2 的
签名调用在专用线程池执行，Seata XID 不会传播，signing-service 从未加入该事务；全局
事务实际只包住钱包本地分支，却可能在方法异常 / TC 提交失败 / 超时后回滚阶段3，把
一笔已广播出款的 `EXECUTED` 记录与 ledger 扣账一起撤销。现在的语义：

- 抢占 CAS、阶段2 的 `signing_execution_attempted_at` marker、阶段3 状态、HOT 扣账
  全部是独立本地提交，提交后不会被后续异常撤销；阶段3 与扣账顺序不变（先状态、
  后扣账，扣账幂等）。
- 进程在「广播已发出」与「结果落库」之间崩溃留下的 `EXECUTING` 行，由
  `WithdrawalExecutionRecoveryService` 定期扫描：无 marker 退回 `APPROVED`（无审批）
  或 `AWAITING_APPROVAL`（已有审批，走 resume 复用）；有 marker 落
  `EXECUTED_UNVERIFIED` 并<b>补建幂等 HOT 扣账意图</b>（可能已出账，禁止只广播不扣账），
  绝不自动重放，交人工按链上记录核对。
- 恢复任务**默认关闭**（`NEX_WALLET_STALE_RECOVERY_ENABLED=false`；关闭时仍会定期
  扫描并 CRITICAL 告警，只是不改写状态）：升级前可能存在 marker 列上线前的历史
  `EXECUTING` 行，无法区分「从未签名」与「已广播但无 marker」。
  上线 runbook：① 先调只读
  `GET /api/v1/wallet/withdrawal/anomalies?staleMinutes=10` 拿 stale 名单（含 marker/
  审批 ID），必要时再 `SELECT request_id, signing_approval_id,
  signing_execution_attempted_at, updated_at FROM withdrawal_requests
  WHERE status='EXECUTING'` 逐笔核对 signing/链上；
  ② 人工清零或按核对结果处理；③ 再显式开启恢复，并设
  `NEX_WALLET_STALE_RECOVERY_ENABLED=true`。开启后参数：
  `NEX_WALLET_STALE_EXECUTING_THRESHOLD_MS`（默认 600000，代码强制下限
  `max(60s, 3×阶段2 硬超时)`）、`NEX_WALLET_STALE_RECOVERY_INTERVAL_MS`（默认 60000）、
  `NEX_WALLET_STALE_RECOVERY_INITIAL_DELAY_MS`（默认 180000）。
  注意：开关只治理定时自动执行；显式调用 `recoverStaleExecutions()`（测试/运维）
  等于确认立即跑一次，会忽略开关。当前没有把该动作暴露成 HTTP/actuator 端点。
- **残余风险不可消除**：链上广播成功但本地结果全部丢失时，marker 只能保证「不二次
  放款」，不能证明资金是否已出账。真正闭环需要 signing 侧按业务幂等键提供执行结果
  查询（A2 的 `businessApprovalId` 已具备一部分），以及链上余额观察器 → 差异生成
  `PROPOSED` ADJUSTMENT 提案（观察器未实现；ADJUSTMENT 提案端点默认关闭）。
- 恢复产生的 `EXECUTED_UNVERIFIED` 在缺少链上/signing 证据时**不会**被自动放行；需要
  双人复核后通过 ADJUSTMENT 提案（启用时）或受控 SQL（未启用时）补 ledger `ADJUSTMENT`
  （没有 HTTP 端点提供「清 marker」，
  这是刻意 fail-closed）。关闭恢复任务时，崩溃残留会永久停在 `EXECUTING`，必须由
  运维按上述 SQL 巡检。
- **只读对账入口（2026-12-06）**：巡检第一步先调
  `GET /api/v1/wallet/withdrawal/anomalies?staleMinutes=10`（`ADMIN`/`OPERATOR`），
  返回 `executedUnverified` / `staleExecuting` / `missingDebit` 三类，各最多 100 条、
  **最旧优先**，并有 `*Truncated` 标志。每项含 requestId/status/amount/currency/
  toAddress/signingApprovalId/`signingExecutionAttemptedAt`（stale 能否安全重试的关键
  marker）/`chainTxHash`（UNVERIFIED 链上核对）/时间。只读，不扣账、不改状态、不建提案。
  三类**非互斥**（同一 UNVERIFIED 会同时在 executedUnverified 与 missingDebit），数量
  不可相加。报告在**一个只读事务**内查询：MySQL 默认 REPEATABLE READ 下三查询共享
  同一快照；READ COMMITTED（或 H2 默认）下不保证同一时点。`staleMinutes` 夹在
  [1,1440]、默认 10，是报告参数而非恢复任务阈值（恢复强制 `max(60s, 3×阶段2 超时)`；
  1 分钟可能把正常在途执行标成 stale）。时间字段为服务器本地时间（无时区偏移）。
  报告使用只读事务（5s 超时）；V13 为 `(status, created_at)`、`(status, updated_at)`、
  `(status, executed_at)` 增加复合索引；端点**无内置限流**，不要接入高频轮询。
  本端点只是对账索引，marker/哈希仍需结合 §3.2 的 SQL 与链上/signing 记录 triage。
- 因此仍不宣称「已广播结果一定不会丢失本地记录」；只宣称「不会被本地/全局事务
  回滚，且不会因重试造成二次放款」。

**Phase 2 剩余**：多资产投影重建、signing 侧执行结果查询；自动 cold→hot 冷签名腿仍需
真正冷签名通道与跨服务状态机（人工 cold→hot 受控记账已落地，默认关闭，见 §3.1）。

## 4. 改动检查清单（动任一条链前先过一遍）

- [ ] 这次改动属于 A 还是 B？是否会让同一笔钱同时被两条链处理？
- [ ] 新增/修改的 reference 前缀是否与另一条链的命名空间冲突？（本文 §1 表格 + `grep` 两侧代码）
- [ ] 资金动作是否 fail-closed？失败路径是否留痕（审计事件）？
- [ ] 多副本下的幂等：DB 唯一键 / 条件 UPDATE / ShedLock 至少命中一种？
- [ ] 是否需要在本文 §1 表格与 §3 风险表同步更新？
- [ ] 涉及审批口径（几级、金额阈值）变更时，客户合规侧是否需要知会？
