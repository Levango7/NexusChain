# NexusChain 全链路严谨性审计与完善报告

审计日期：2027-01-01  
审计工作树：`F:/Nexus/nc-wt-audit-20261231`（detached，未提交、未推送、未创建分支）  
共享主树：`F:/Nexus/NexusChain` 未改动  
当前分支：`board/20261119-prod-align-recheck` @ `a7dcaa5abe4e57419fa4157635b7b389c4a06a23`  
远程 `origin/master`：`c26701cbe550480a1ad237e6f003b9bfa9ff65c7`（审计期间已从 `f559a23b` 前进）

## 1. 结论摘要

### 1.1 总体判断

NexusChain 已经具备相当多的工程资产：模块化拆分、Spring Boot 4 / Java 17、composite build、JUnit / Vitest / Playwright / Testcontainers / ArchUnit / JaCoCo / SpotBugs / Trivy / OWASP Dependency-Check、ShedLock、Outbox、清结算账本、退款状态机、审批执行链、NexusFinality、StateCommitment、MPC/gRPC 等。它不是简单的“拼装项目”。

但按“精密系统”而非“拼装品”的标准衡量，本次审计仍未通过：

1. **资金身份键曾使用 `String.hashCode()`**，存在真实碰撞导致漏清分、错对账、退款记到他人清算单的风险（本次已修）。
2. **渠道超时/异常仍会自动 failover**，可能在第一个渠道已受理后再次向第二个渠道下单；测试甚至把该行为写成绿色断言（本次已修）。
3. **契约真实性不足**：多语言 SDK 与后端路径/认证头不一致，mock 测试掩盖断裂；部分测试把错误行为固化为预期。
4. **多真源与文档漂移明显**：版本号、PRD、方向锚、验收矩阵、Agent Board 规则存在互相矛盾。
5. **一致性证据不足**：最终性 UI 是最终一致的；物理多机、完整拜占庭矩阵、长程攻击、私钥泄露、真实链上不可逆性均未被证明。
6. **生产级高并发证据有限**：已有 250 RPS 本机 mock+H2 数据，但 300 RPS 出现 31% 429；README 的 1000/2000 RPS 目标没有对应实测支撑。
7. **CI 门禁有“覆盖但未必拦截”的部分**：required checks 缺少 MPC Cluster E2E 与 ShedLock 签名守卫；事件接线门禁 `continue-on-error`；无强制人工评审；最新 master push 的 MPC CI 为 cancelled。

**结论：当前不能宣称“可承接真实资金的生产系统”。它可以作为私有化支付编排平台的强工程原型/预生产候选，但必须先关闭剩余 P0/P1。**

### 1.2 两个基线的差异

| 维度 | 当前分支 `board/20261119-prod-align-recheck` | `origin/master` |
|---|---|---|
| 分叉 | 领先 51、落后 178 | 领先 178、落后 51 |
| 差异规模 | 约 807 文件、6.7 万行 | 同左 |
| 产品口径 | 旧口径残留较多 | 已加入“私有化交付持牌机构支付编排平台”纠偏 |
| Agent Board | 直接回改历史留言 `20261114-2228`，违反“整篇不可变” | 已通过 `20261221-0611` 勘误修复 |
| Board 校验 | code hygiene 64 条 vs 基线 49；新增 15 条 `System.out`；缺少 `scripts/check-app-env-contract.py` | 通过 allowlist 放行 `PlatformWalletEnvTool` |
| CY 管线 | 缺少 master 最新治理补丁 | 13 项 required checks、`enforce_admins=true`、linear history 等 |

**建议：不要把当前分支直接当主开发基线继续堆功能。先决定是 rebase/merge master，还是只保留当前分支独有提交后重新对齐；否则后续修复会继续在两个口径之间来回漂移。**

## 2. 主要发现与本次修复

### 2.1 已修复（高置信度）

#### 修复 1：资金身份键不再使用 `String.hashCode()`

**问题**：`OrchestrationService` / `PaymentCallbackService` / `PaymentCompletionOutboxService` 把字符串 paymentId 转成 32 位 Long；结算归集、对账、退款记账再用该 Long 作为清本身份。实证：

- `pay_206a8babf9312d0ee23fd1159207ef70`
- `pay_ea476c833016a8061d1ddfad75f73d28`

两者 `hashCode()` 都为 `1639907470`；约 4.9 万个伪随机样例即可出现碰撞。

**修复**：

- `PaymentCompletedEvent` 增加 `orchestrationPaymentId`，旧构造器保持兼容。
- `ClearingOrder` 增加唯一可空列 `orchestration_payment_id`。
- `V126__clearing_orchestration_payment_id.sql` 加列与唯一约束。
- `SettlementEventCollector` 优先按 canonical string 幂等；旧事件回退 legacy Long。
- `OrchestrationService`、`PaymentCallbackService`、Outbox Dispatcher 发布真实字符串 ID。
- 对账、退款记账优先按字符串查找；legacy 回退只查 `orchestration_payment_id IS NULL` 的历史行。
- 新增碰撞回归测试：两个同 hash 不同字符串 ID 不得合并为同一清算单。

**边界说明**：历史行没有原始字符串 ID，仍只能使用 Long 兼容键；历史碰撞不可能从 hash 反推，需后续离线对账/人工回填。新数据已不再依赖 hash。

#### 修复 2：渠道结果未知时禁止自动 failover

**问题**：`OrchestrationService` 对 connector 抛出的任何 `RuntimeException` 都继续下一个渠道；对 `FailureKind.UNAVAILABLE` 失败结果也继续 failover。第一渠道可能已下单/已扣款，第二渠道再次下单，形成重复支付风险。已有测试 `createPayment_infraException_passesRealExceptionToBreaker` 甚至断言超时后切换到第二渠道成功。

**修复**：

- `FailureKind` 新增 `UNKNOWN`；`DECLINE` / `CONFIG` 明确未动账才允许 failover；`UNAVAILABLE` / `UNKNOWN` 禁止自动 failover。
- `ConnectorPaymentResult.fail(String)` 默认分类改为 `UNKNOWN`；未分类失败不再默认当作可重试拒绝。
- `ConnectorFailureClassifier` 无法识别异常时返回 `UNKNOWN`。
- 各渠道将“明确本地拒绝/配置问题”显式标为 `DECLINE` / `CONFIG`，将空响应/空 payment id 等歧义结果标为 `UNKNOWN`。
- `OrchestratedPayment` 增加 `failure_kind` / `failure_reason`；`V127__orchestrated_payment_failure_outcome.sql` 加列。
- connector 抛异常、返回 null、或返回 `UNKNOWN`/`UNAVAILABLE` 时：
  - 支付保留 `PROCESSING`；
  - 持久化 `connector_id`、`failure_kind`、`failure_reason`；
  - 记录幂等映射；
  - 立即返回，不再尝试下一个渠道。
- `refreshStatus` 在 `connectorPaymentId` 为空时不做不可查询的调用，避免 `queryPayment(null)` 误判。
- `PaymentCallbackService` 收到最终成功回调时清理失败字段。

**边界说明**：`refreshStatus` 仍依赖各 connector 的 `queryPayment` 契约；部分 PSP 在查询失败时默认返回 `FAILED`，这是剩余风险，见后续路线图。

#### 修复 3：Java SDK 编排客户端契约修复

**问题**：

- 只发 `Authorization: Bearer`，不发网关要求的 `X-NexusChain-ApiKey` 与 HMAC 头；
- 不检查 HTTP 状态；
- `parseJson` 只返回 `{_raw: ...}`；
- JSON 转义不完整（未处理 `\r`/`\t` 等）。

**修复**：

- 新增三参构造器 `PaymentOrchestrationClient(baseUrl, apiKey, signingSecret)`；
- 发送 `X-NexusChain-ApiKey`、`X-NexusChain-Timestamp`、`X-NexusChain-Nonce`、`X-NexusChain-Signature`（v2 canonical HMAC-SHA256）；
- HTTP >= 400 抛 `V2ApiException`；
- 使用 Jackson 解析为 `Map<String,Object>`；
- 补全 JSON 转义；
- 新增本地 HttpServer 契约测试与已知签名向量测试。

**未修**：TypeScript / Python / Go SDK 的钱包接口仍 POST `/api/v1/transfers`，而 wallet-service 实际控制器前缀为 `/api/v1/wallet`；当前测试 mock 了错误端点，属于假绿。

#### 修复 4：Explorer BFF 审批链路

**问题**：

- BFF 只读白名单缺少 `/withdrawal/queue`，前端调 `/pending`，批准后条目消失，执行入口不可达；
- 审批会话存在 BFF 进程内 Map，explorer 多副本/重启后 401。

**修复**：

- `walletProxy.ts` 增加 `/withdrawal/queue` 只读路由；
- 审批会话改为无状态 HMAC 签名 token，服务端校验版本/审批人/过期时间；
- 前端 `listPendingWithdrawals` 改调 `/withdrawal/queue`；
- 补充 queue 分类、篡改 token 拒绝测试。

#### 修复 5：演示与 AI 路由边界

- `demo/run-demo.js` 明确打印 `[SIMULATED DEMO] No real funds, no real chain finality.`，避免把模拟最终性当链上不可逆证据。
- AI 路由默认关闭：`nexus.routing.ai.enabled=false`、`ab-test.enabled=false`。
- `AiRoutingConfiguration` 校验 `model-type`，非 `heuristic` 启动即 fail-fast，避免配置了不存在的 linear/external 模型却静默回退。

### 2.2 仍未关闭的高风险项

| 级别 | 问题 | 证据/影响 | 建议 |
|---|---|---|---|
| P1 | PSP `queryPayment` 依赖进程内 Map，默认失败即 `FAILED` | Stripe/WeChat/Alipay/HttpPsp/DynamicHttpPsp/Adyen 查询异常或缓存缺失时默认 FAILED；Adyen 甚至不查 PSP | 查询结果改为三态（成功/明确失败/未知）；未知不得落 FAILED；跨副本共享/直查 PSP |
| P1 | Chain/Consortium 广播后、DB 落 `connectorPaymentId/txHash` 前崩溃窗口 | DB hydration 只能从已落库字段恢复；崩溃窗口内无 txHash | 引入广播前 intent/outbox 持久化 + 幂等恢复扫描 |
| P1 | StateCommitment V2/V3 默认未激活 | 激活高度默认 `Long.MAX_VALUE`；生产默认仍用不承诺余额/nonce 的 legacy 根 | 完成容量基准与持久化链尖索引后按高度/配置双阈激活 |
| P1 | 多节点最终性仍是最终一致，不是强一致 | 5 秒收敛；独立存储靠反熵补票；未验证物理多机、完整拜占庭矩阵、长程攻击、私钥泄露 | 出正式一致性模型/测试报告，再对外宣称强一致 |
| P1 | 高并发目标无实测支撑 | 本机 mock+H2：250 RPS 无 5xx、max 1.68s；300 RPS 31% 429；1000/2000 RPS 目标无证据 | 固定压测拓扑、数据规模、SLO、失败预算；把结果纳入 CI/发布门禁 |
| P1 | SDK TS/Python/Go 钱包端点错误 | 实际控制器 `/api/v1/wallet`；SDK 调 `/api/v1/transfers`；mock 测试假绿 | 统一从后端 OpenAPI/契约生成客户端；加真实 controller 契约测试 |
| P1 | Explorer 仍有绕过同源 BFF 的路径 | `ManualPayoutsPage` 直连 gateway，ADMIN JWT 存 `sessionStorage`，默认 `localhost:8080` | 所有资金操作走 BFF；JWT 用 HttpOnly+SameSite cookie；CSP 收紧 |
| P2 | 前端竞态与可用性 | 详情页多数缺 AbortController/序号守卫；首页 64 字符一律按 txHash，不能按 blockHash 搜索；i18n 固定中文 | 统一请求序号守卫；显式搜索类型；语言切换入口与真实英文资源 |
| P2 | CSP 过宽 | `script-src 'unsafe-inline'`、`connect-src ... https:` | nonce/hash 化脚本；connect-src 收窄到 BFF/明确域名 |
| P2 | AI 路由名不副实且指标碎片化 | 仅启发式加权评分；无 LLM/训练/推理；`MetricsCollector`/A/B 是进程内；`linear/external` 无实现 | 对外改称“规则路由”；指标持久化/共享；未实现模型类型继续 fail-fast |
| P2 | CI 门禁存在“报告但不阻断” | 事件接线门禁 `continue-on-error`；release preflight 只跑 4 个核心模块单测；CHANGELOG 缺失仅 warning；无 cosign/制品签名；SpotBugs 报告缺失可能 0 finding 通过 | 逐项升级为阻断；制品签名与 provenance；异常路径反向用例 |
| P2 | required checks 不完整 | 13 项中无 `MPC Java Cluster E2E`、`ShedLock Method Signature Guard`；`required_pull_request_reviews=null`；strict=false；最新 master push MPC CI cancelled | 把关键检查加入 required；至少 1 名人工 review；调查并修复 cancelled 根因 |
| P2 | 文档多真源 | `AGENTS.md` 写 2.77.0，实际 2.78.1；`PRD.md` 仍含 GG20/待实现；`direction-anchor.md` 把已答复交付形态留待确认，验收矩阵主体为空；无 Figma/Sketch/PDF/图片原型，仅 Explorer 设计规范+demo | 单一真源 + 机械校验；PRD 加历史横幅/拆分现行需求；补原型或明确“代码即原型”的边界 |
| P2 | Agent Board 当前分支违规 | 直接回改 `20261114-2228`，违反整篇不可变；master 用 `20261221-0611` 勘误 | 当前分支同步 master 勘误方式；禁止回改历史留言 |
| P2 | 测试存在反向绿盾/跳过 | Hardhat E2E 可 `assumeTrue` 整类跳过，CI 只打印 skipped 数；SDK mock 了错误端点；超时 failover 曾被断言为成功 | 测试必须来自真实契约/控制器；skip 计数失败预算；反向用例验证门禁会红 |

## 3. 分领域评估

### 3.1 产品定位与原型

- master 已把定位纠偏为“私有化交付给持牌机构的支付编排平台，区块链是结算基础设施”，方向比当前分支清楚。
- 但需求、方向锚、验收矩阵、Agent Board 仍多真源；尚未形成“一条需求 → ADR → 代码 → 测试 → 发布证据”的强追溯链。
- 原型侧未发现 Figma/Sketch/PDF/图片或用户旅程/信息架构稿；Explorer 设计规范 + demo 不能替代核心支付/退款/清分/审批流程原型。
- `PRD.md` 历史内容与现行实现混在一起，容易被 Vibe Coding 当成现行需求继续生成。

### 3.2 架构、模块与边界

- 模块化边界清楚：gateway / settlement / analytics / compliance / oracle / core / bridge / wallet / signing / SDK / explorer。
- 但关键资金链路跨 Spring 事件、Outbox、清分、账本、退款、审批执行链，边界上有“同步事件 + 异步 outbox + 进程内状态”并存，语义要靠大量注释和板规维持，尚未形成单一可执行业务契约。
- `hashCode` 与 failover 两个问题说明：边界上的“看起来只是关联字段/降级策略”实际会进入资金路径。

### 3.3 后端资金链路与一致性

已确认并修复的两项是本次最高价值修复。剩余重点：

1. PSP 查询契约三态化；
2. 链上广播 intent/outbox 持久化，关闭崩溃窗口；
3. StateCommitment V2/V3 激活条件与容量基准；
4. 高并发/多节点最终性实测；
5. 退款/清分历史数据回填与碰撞排查。

### 3.4 前端与多端

- BFF 审批链路修复后，Explorer 的资金审批入口可跨副本/重启工作。
- 但 `ManualPayoutsPage` 仍绕过 BFF；token 放 `sessionStorage`；CSP 宽；i18n 固定中文；请求竞态守卫不足。
- 多端 SDK 只有 Java 修复到位；TS/Python/Go 钱包端点仍错，需从契约生成或统一修。

### 3.5 AI

- 没有 LLM/训练/推理；所谓 AI 路由是固定权重启发式评分。
- 本次将默认关闭并 fail-fast `model-type` 非 heuristic，避免静默实验和假模型配置。
- 后续对外命名应改为“规则路由/策略路由”，除非真正接入模型并给出离线评估、线上灰度和回滚。

### 3.6 测试与 CI/CD

- 测试数量多、层次多（JUnit/Vitest/Playwright/ArchUnit/JaCoCo/SpotBugs/Trivy/OWASP/Hardhat/k6），但“测试是否验证真实契约”比“测试数量”更关键。
- 已发现并修复 Java SDK 假契约、超时 failover 反向断言；TS/Python/Go SDK 假绿仍在。
- CI required checks 与关键检查不完全一致；MPC CI cancelled；release preflight 覆盖面窄；制品签名缺失。

### 3.7 文档与 Vibe Coding 门禁

- 项目对 Vibe Coding 的主要防线是：AGENTS.md、Agent Board、ADR、CHANGELOG、脚本门禁、required checks。
- 有效性判断：**能拦住一部分格式/结构/覆盖问题，但拦不住“语义错误被测试固化”和“多真源漂移”**。
- 典型证据：`hashCode` 资金身份键、超时 failover、SDK 错端点、PRD 过期、版本多源、Agent Board 回改历史。
- 要让 Vibe Coding 产出精密系统，必须把门禁从“文件/行数/脚本存在”升级为“契约/不变量/反向用例/真实集成”：
  - 资金身份键、状态机、幂等键、渠道结果三态、账本引用唯一性写成可执行不变量；
  - 每个门禁必须有“改坏会红”的反向用例；
  - 文档版本/口径机械校验；
  - 关键 PR 强制人工 review；
  - 真实支付/清分/退款/审批集成测试进入 required checks。

## 4. 本次验证记录

以下为本次审计工作树内实际执行结果：

- `:nexus-analytics:test --tests org.nexus.analytics.event.PaymentCompletedEventTest`：BUILD SUCCESSFUL
- `:nexus-settlement:test --tests org.nexus.settlement.clearing.ClearingOrderRepositoryTest`：BUILD SUCCESSFUL
- `:nexus-sdk:java:test --tests org.nexus.sdk.PaymentOrchestrationClientTest`：BUILD SUCCESSFUL（1m49s）
- `:nexus-gateway:test --tests ...`（结算事件、Outbox、OrchestrationService、Callback、对账、退款记账、H2 schema、ConnectorResult、Classifier）：BUILD SUCCESSFUL
- `:nexus-gateway:test` 全量单测：BUILD SUCCESSFUL（7m42s）
- `:nexus-gateway:test --tests 'org.nexus.gateway.orchestration.connectors.*' --tests ChainConnectorTest --tests ChainConnectorApprovalTest`：BUILD SUCCESSFUL
- `:nexus-gateway:integrationTest --tests RefundLedgerPostingH2IT --tests OutboxGapRepairQueriesIT`：BUILD SUCCESSFUL
- `:nexus-gateway:integrationTest --tests OrchestratedPaymentFailureOutcomeSchemaIT --tests RefundLedgerPostingH2IT`：BUILD SUCCESSFUL（修复 V127 H2 多列 ALTER 语法后）
- `git diff --check`：通过（无输出）
- 此前同一审计已执行：Explorer frontend 28 files / 221 tests、build/verify:build、70 组对比度通过（2 个既有 unused warning）；BFF typecheck/lint/build、node-test 12/12、vitest 8 files 89 passed / 2 skipped；Playwright 19/19；SDK TS 8/8、Python 15/15、Go 通过。

说明：Gradle 使用独立缓存 `-g F:/Nexus/.gradle-audit-20261231` 和 JDK 17；默认 `java` 是 JDK 8，未使用。共享主树未执行任何修改。

## 5. 建议路线图

### 0-2 周：发布阻断

1. 对齐当前分支与 master，停止双线漂移。
2. 修复 TS/Python/Go SDK 钱包端点，改用真实 controller/OpenAPI 契约测试。
3. PSP `queryPayment` 三态化（SUCCEEDED / FAILED / UNKNOWN），查询失败不得落 FAILED。
4. Explorer 资金操作全部走 BFF；JWT 改 HttpOnly cookie；CSP 收紧。
5. CI：把 MPC Cluster E2E、ShedLock 守卫、事件接线门禁纳入阻断；修复 MPC cancelled；加制品签名/provenance。
6. 文档单一真源：AGENTS 版本、PRD 现行需求、方向锚、验收矩阵。

### 2-6 周：资金链路精密化

1. Chain/Consortium 广播 intent 持久化 + 崩溃恢复扫描。
2. 清分/退款历史数据回填与碰撞影响排查（提供只读脚本 + 人工核对报告）。
3. StateCommitment V2/V3 容量基准、激活方案与回滚。
4. 物理多机/独立存储最终性、拜占庭矩阵、网络分区、长程攻击测试。
5. 固定压测拓扑与 SLO，把 1000/2000 RPS 目标变成可复现实验或删除该口径。

### 6-12 周：从门禁到不变量

1. 资金路径可执行不变量：身份键、幂等、状态机、账本引用唯一、三态渠道结果。
2. 每个门禁配反向用例（故意改坏必须红）。
3. 关键 PR 至少 1 名人工 review；要求 conversation resolution。
4. 对外命名去“AI”化或补真实模型评估体系。
5. 核心流程原型/用户旅程；验收矩阵逐条挂证据。

## 6. 本次改动文件

说明：以下均在 detached worktree `F:/Nexus/nc-wt-audit-20261231`，未提交。

- 资金身份：`PaymentCompletedEvent`、`ClearingOrder`、`ClearingOrderRepository`、`SettlementEventCollector`、`OrchestrationService`、`PaymentCallbackService`、`PaymentCompletionOutboxDispatcher`、`PaymentCompletionPayload`、`OrchestratedReconciliationService`、`RefundLedgerPostingService`、`V126__clearing_orchestration_payment_id.sql`。
- Failover：`FailureKind`、`ConnectorPaymentResult`、`ConnectorFailureClassifier`、各 connector 实现、`OrchestratedPayment`、`OrchestrationService`、`PaymentCallbackService`、`V127__orchestrated_payment_failure_outcome.sql`、`ConnectorCircuitBreaker` 注释。
- Explorer：`walletProxy.ts`、`index.ts`、`wallet.ts`、相关测试。
- Java SDK：`PaymentOrchestrationClient.java`、`PaymentOrchestrationClientTest.java`。
- AI/demo：`application.yml`、`AiRoutingConfiguration.java`、`demo/run-demo.js`。
- 测试：Analytics/Settlement/Gateway 相关回归测试 + `OrchestratedPaymentFailureOutcomeSchemaIT.java`。

## 7. 最终判断

NexusChain 的工程底子和治理意识明显强于典型 Vibe Coding 项目，但当前仍处于“有大量门禁和模块的复杂系统”，尚未达到“靠不变量和契约自动收敛的精密系统”。

本次最关键的改进是：**把两条会直接进入资金路径的隐性假设——字符串 hash 作为资金身份、超时后自动 failover——从“测试默认接受”改成了显式契约和回归测试。**

剩余发布阻断未关闭前，建议定位为：**预生产 / 私有化试点候选**，不要对外宣称生产级真实资金可用。
