# NexusChain 产品范围与全栈审计（2026-12-20）

> 基线：`origin/master` @ `59fdb6fd`（审计起始为 `7b1ee888`，随后只快进 1 个文档提交）。
> 工作树：`F:\Nexus\nc-wt-deepseek-product-audit`，分支 `fix/product-audit-20261220`。
> 方法：源码/配置/文档静态审阅 + 前端现有门禁 + 网关定向单测 + 脚本探针；没有连接真实支付渠道、
> 真实资金、真实链网络或 Git 远端分支保护。本文区分**已修复**、**已确认未修**、**需决策**。

## 0. 结论先行

**产品范畴**：NexusChain 是私有化交付给持牌支付机构/有资质集团的自托管**支付编排平台**；
统一 API 编排订单、路由、对账、清结算与退款，区块链只是结算/确认基础设施。它不是可直接运营资金
的持牌支付机构，也不能把链/MPC/桥/L2/ZK 的研究指标当成产品进展。完整约束见
[`docs/product/scope.md`](../product/scope.md)。

**产品结论**：工程体量很大、单元/契约门禁很多，但**当前主线不能判定为可承载真实资金或生产可用**。
本轮确认多条发布阻断：支付受理（含 `PROCESSING`）即触发清分/完成事件；真实 PSP 成功回调不可达；
清分取出即删除且批次无条件标 SETTLED；链连接器状态仅驻 JVM 多副本会误判 FAILED；编排幂等只在
Redis 24h 且不按商户隔离；统一入口/Explorer 商户控制台存在互不兼容的 API-key/HMAC/CORS/角色模型。

**本分支已落地（均附回归）**：
1. 堵住 v2 批量建单的 `merchantId` 跨租户伪造，并允许省略该字段；
2. `/api/v1/payments/{id}/refresh` 的归属校验移到任何状态/连接器副作用之前；
3. v2 退款在进入服务前拦截 null/0/负数金额；
4. Stripe 表单改用 Spring form encoder，堵住 `description` 注入/覆盖 `amount`；
5. 资金看板金额改为十进制字符串，避免 JSON number 精度丢失；
6. Explorer 首屏初始化已保存/系统主题，刷新/深链不再回退暗色；
7. Explorer README 修正 K8s/Helm、路由数、跨源数据面等失真描述；
8. `doctor.sh` 的 Rust 许可证检查不再因根 `Cargo.lock` 不存在而恒 SKIP；
9. CI 挂靠 required job 运行镜像扫描范围分类器自测；Hardhat E2E 关闭 `tee` 吞失败；
10. 新增产品范围基线、README/PRD 口径修正和本审计报告。

**未修复的发布阻断**见 §2；必须按 §6 顺序处理，不能靠文档掩盖。

## 1. 产品、模块与真实数据面

| 域 | 主要代码/配置 | 事实 |
|---|---|---|
| 支付核心 | `nexus-gateway` | 订单/编排/路由/退款/风控/清结算库均在进程内；当前产品主体 |
| 支撑服务 | `nexus-wallet-service`、`nexus-signing-service`、`nexus-core` | 钱包审批/签名/链确认；依赖部署与外部配置 |
| 展示面 | `nexus-explorer`（React + Express BFF） | BFF 只同源代理链只读接口；商户/审批三页直连下游 |
| 链基础设施/研究 | `nexus-consortium`、`nexus-bridge`、`mpc-engine`、L2/ZK、zk-groth16 | 支撑/研究，不是本轮目标，不新增链特性 |
| 交付/运维 | `deploy/`、`scripts/`、`.github/workflows/` | Compose/Helm/K8s、离线包、验收和门禁；多处漂移 |

实际拓扑与文档描述有偏差：

- **生产 compose 实际发布的入口是 `nexus-gateway:8080`**；`nexus-api-gateway:8085` 仅 `expose`，
  且路由未覆盖 audit/payout/auto-withdraw/risk/limits/mpc 等前缀
  （`docker-compose.prod.yml:43-44,355`、`deploy/k8s/10-gateway.yml:139-141`、
  `nexus-api-gateway/.../GatewayConfig.java:66-128`）。
- `nexus-settlement` / `nexus-compliance` / `nexus-analytics` / `nexus-oracle` 以库形态进程内嵌
  gateway，不是独立微服务（`nexus-gateway/build.gradle:158-162`）。
- `nexus-api-gateway` 与 gateway 的请求签名模型互不兼容（见 B1），且 API Gateway 对非 actuator
  路径全量要求自己的 HMAC；当前“统一入口”既不是默认发布入口，也不能透传商户 API。

### 编排支付实际链路（静态追踪）

1. 商户 → API Key 认证（`ApiKeyInterceptor`，写 `nexus.merchantId`）→ HMAC
   （`RequestSignatureInterceptor`，共享 `NEXUS_REQUEST_SIGNING_SECRET`）→
   `PaymentOrchestrationController.createPayment`（merchantId 取认证上下文）。
2. `OrchestrationService.createPayment`：`request_id` 幂等占位（Redis `SET NX`，TTL 24h）→
   风控 → `RoutingEngine` 选 connector → `connector.createPayment()`。
3. `ChainConnector` → signing-service → core；PSP connector → 外部 API。
4. `ConnectorPaymentResult` 后：`isSuccess()` 为真即 `repo.save`、`publishPaymentCompleted`
   （`SettlementEventCollector` 建清分订单、触发结算确认入口）、`webhookDispatcher.dispatch`。
5. `POST /api/v1/payments/{id}/refresh` 查询 connector；外部回调走
   `POST /api/v1/callbacks/{wechat|alipay}`（当前被拦截且只 `save` 状态）。
6. `SettlementScheduler` → `SettlementEventCollector.drainStaging()` → `ClearingEngine.batchClear()` →
   `ledger.bookSettlement` → `OnChainExecutionChannel.execute(SETTLEMENT)`。

**核心语义错误**：`ConnectorPaymentResult.ok(id, PROCESSING)` 的 `success` 也为 true
（`ConnectorPaymentResult.java:39-46`），第 4 步把“已受理/待付款”当“已完成”发完成事件。
WeChat/Alipay 的 `createPayment` 正是返回 `PROCESSING`；真实成功回调又不触发
PaymentCompletedEvent、清分和 webhook。这是 P0 资金正确性问题。

## 2. 发布阻断（未修复）

### B1 [P0] 商户/运营端到端鉴权、地址和 CORS 模型不成立

- 前端用商户 API Secret 做 HMAC：`nexus-explorer/frontend/src/api/auth.ts:186-207`、
  `api/client.ts:184-190`；gateway 用服务端全局密钥验签：
  `nexus-gateway/.../security/RequestSignatureInterceptor.java:80,186-205,288-300`、
  `application.yml:350-358`。商户 secret 在库里仅存 SHA-256 hash
  （`MerchantServiceImpl.java:57-73,111+`），无法按商户验 HMAC。真实配置下 `/orchestration`
  固定 40107，页面又把所有 401 当“需要配置 Key”（`OrchestrationDashboard.tsx:96-98`）。
- `client.ts:15-16` 的 `GATEWAY_BASE` 默认编译为 `http://localhost:8080`；单容器部署时远程浏览器
  请求的是用户本机。提现审批页直连 wallet-service（`api/wallet.ts:24-28,139-160`，默认
  `http://localhost:8083`）；wallet `SecurityConfig.java` 无 CORS，跨源预检不能完成。
  e2e 用 `page.route` 伪造 OPTIONS/CORS 响应（`frontend/e2e/home.spec.ts:378-417`），
  CI 全绿不代表真实浏览器可用。
- `nexus-api-gateway` 与 `nexus-gateway` 的 v2 canonical 不同（前者含 apiKey，
  `AuthenticationFilter.java:342-381`；后者不含，`RequestSignatureInterceptor.java:185-200,319-328`），
  密钥不同；经统一入口的受保护 API 无法同时满足两层。

**决策需要**：以 gateway:8080 还是 api-gateway 为唯一入口？HMAC 是“BFF 持共享密钥代签”
还是“每商户独立密钥（需可验证的密钥存储）”？在拍板前不能靠放宽 CORS 或把 secret 塞浏览器修通。

### B2 [P0] “已受理”被当“已完成”，真实 PSP 成功又不触发完成链路

- `ConnectorPaymentResult.java:39-46` 无条件 `success=true`；`OrchestrationService.java:370-399`
  在 `isSuccess()` 时发 `publishPaymentCompleted` / 确认 / webhook；`SettlementEventCollector.java:81-97`
  收事件即建 `ClearingOrder(PENDING)`。
- WeChat/Alipay 创建结果为 `PROCESSING`（`WeChatPayConnector.java:171-213`、
  `AlipayConnector.java:220-277`）。
- 真实回调 `PaymentCallbackController.java:224-233,300-309` 验签后只 `setStatus/setConfirmedAt/
  callbackService.save`，没有 webhook、结算确认或 PaymentCompletedEvent；叠加 B3 回调到不了。

**影响**：用户未付款的支付宝/微信订单 3 分钟后可被清分；若传了 `payee_address`，未付款订单可能
进入结算/出款；真实付款成功后反而不会再建清分单、商户收不到 `payment.succeeded`。
**建议**：统一状态迁移/Outbox；只有 `PROCESSING→SUCCEEDED` 才写完成事件、建清分、发 webhook；
回调、refresh、冲正走同一入口，做幂等和单调状态校验。

### B3 [P0/P1] PSP 异步回调与公开 QR 付款被商户鉴权拦截，统一入口也不路由回调

`WebConfig.java:91-142` 的 `ApiKeyInterceptor` 排除项有 checkout/webhooks，无
`/api/v1/callbacks/**`、无 `/api/v1/qr/**`；`ApiKeyInterceptor.java:39-46` 无 key 即 401；
`TenantApiKeyInterceptor`（同文件 165-176）也未排除。`GatewayConfig.java` 无
`/api/v1/callbacks/**` 路由，且 API Gateway 对所有非 actuator 路径强制 HMAC。

**影响**：微信/支付宝通知（无商户 API Key）永远到不了验签控制器；付款人扫码 `/api/v1/qr/pay`
被 401。控制器单测直接 `new`，绕过 MVC 拦截器，故门禁看不见。
**建议**：在真实入口建精准白名单（渠道回调/收银台/必要 QR），回调靠平台证书验签 + 金额/
out_trade_no 绑定；同时完成 B2 的回调后处理，不能只放行不处理。

### B4 [P0] 清分先删后清、批次无条件 SETTLED，T+N 配置不生效

- `SettlementEventCollector.java:100-118` 在事务内 `findByStatusForUpdate(PENDING)` 后
  `deleteAll(pending)`；`SettlementScheduler` 先 drain 提交，再 `batchClear`
  （`SettlementScheduler.java:71-87`）。drain 后崩溃/`batchClear` 失败，PENDING 行不可恢复。
- `DefaultClearingEngine.java:127-153` 单笔异常只把订单标 FAILED，循环结束仍无条件
  `batch.setStatus(SETTLED)`（:150）；调度器见 SETTLED 即发 `ClearingBatchCompletedEvent`。
- `settlementCycle` 在 collector 写入但调度器未按周期过滤；T+1/T+2/WEEKLY 对执行无约束。

**建议**：PENDING→PROCESSING 的 claim/lease，禁止取出即删；批次状态按订单聚合（全成功 SETTLED，
否则 PARTIAL/FAILED）；drain 按 settlementCycle 到期过滤；加“drain 后、clear 前崩溃可恢复”
故障注入测试。

### B5 [P0/P1] `ChainConnector` 状态只在 JVM，多副本/重启把真实在途支付判 FAILED

`ChainConnector.java:76-83` 的 `pendingPayments`、`txHashMap`、`payeeHashMap`、`payerHashMap`、
`approvalRequestKeys` 全为 `ConcurrentHashMap`；`queryPayment:255-258` 缓存缺失直接返回 FAILED。
`OrchestrationService.refreshStatus:449-479` 收到 FAILED 即落终态，`:459-461` 早退不恢复；
`chain.refund:360-369` 丢本地 hash 即报原支付不存在。gateway Helm 默认 2 副本
（`deploy/helm/charts/nexus-gateway/values.yaml:11,99-100`）。

**影响**：Pay 在副本 A 广播，refresh 到副本 B/RollingUpdate 后即误判 FAILED；已付款不结算/不通知，
或商户按失败重试导致二次付款；大额审批也丢上下文。
**建议**：把 txHash/connectorPaymentId/payer/payee hash/approval requestKey 持久化；查询缺失返回
PROCESSING/UNKNOWN 而非 FAILED；用持久化 txHash 查最终性；加跨 Pod/重启测试。

### B6 [P0/P1] 编排幂等：24h TTL 后重复资金操作；request_id 不按商户隔离

- `OrchestrationService.java:200-239` 的 `checkDuplicate(requestId)`/`tryClaim(requestId)` 只用
  全局 `requestId` 作 key；Redis 存储 TTL 24h（`RedisIdempotencyStore.java:30-32,49-51`），但
  `orchestrated_payments.request_id` 永久唯一（`OrchestratedPayment.java:14-16`、
  `V4__request_id_unique.sql:10-11`）。
- TTL 过期/Redis 淘汰后，同 request_id 重新 tryClaim 成功、生成新 paymentId 并**先调 connector**，
  之后 `repo.save` 才因 DB 唯一约束失败。ChainConnector 签名幂等键按新 paymentId 生成
  （`ChainConnector.java:170-174`），无法拦住 → 可重复链上转账。
- 商户 B 复用商户 A 用过的 request_id 时，`:200-210` 不校验 merchantId 直接返回 A 的支付，
  造成跨商户泄露和租户级 key 占用；DB 也无 `(merchant_id, request_id)` 唯一性。

**建议**：DB 复合唯一键，先落幂等占位再做 connector；同 key 不同参数返回 409；Redis 只做加速；
测试 TTL 过期/Redis 丢失/唯一冲突。

### B7 [P1] 路由不看币种支持；默认 dual-chain/错误 oracle 回退把任意币种当 NEX

`RoutingEngine.java:251-258` explicit 只看 active/熔断，不看 supportedCurrencies；
`:504-532` priority/weight/cost 全不按币种过滤；仅 fallbackConnectors（:534-538）用
`getActiveForCurrency`。默认 dual-chain 规则（:188-219）priority 50 高于默认 NEX 规则，
`application.yml:488-497` 默认开启且 prod 未覆盖。Chain/Consortium 支持币种为 NEX
（`ChainConnector.java:411`、`ConsortiumConnector.java:382`），WeChat/Alipay 仅 CNY。
`ChainConnector.resolveChainAmount:237-251` 在 oracle 缺失/失败时回退原数值（当 NEX）。

**影响**：USD/CNY 可被路由到只支持 NEX 的链并按 1:1 入账；显式 wechat 的 USD 被硬编码为 CNY；
生产未部署 consortium 却默认优先尝试。
**建议**：任何策略前按 supportedCurrencies 交集过滤（explicit 同样）；dual-chain 规则加
currency=NEX 条件或明确换算设计；oracle 不可用不默认 1:1；对齐生产部署的连接器。

### B8 [P1] 编排支付没有退款，PSP 退款是死代码，旧退款只出 NEX

`PaymentOrchestrationController.java:71-168` 无 refund；`PaymentConnector.refund` 有
WeChat/Alipay/Stripe/Chain 实现，但 gateway 生产源码无调用方。退款入口 `RefundController.java:84-111`
用旧 `PaymentOrder`，编排 `pay_...` 不在该表；`DefaultRefundApprovalService.java:451-469` 固定
`NEX` 和链上地址 `platformRefundAddress → order.payerAddress`；直通退款
`PaymentServiceImpl.java:660-712` 也走链上 NEX。PSP 原路退款不可用，表/币种错配。

补充：WeChat connector refund 每次随机 `out_refund_no`（重试二次退）、`amount.total=amount`
（部分退款不合法，`WeChatPayConnector.java:276-313`）。旧审批部分退款第一笔成功后把整单置
REFUNDED（`DefaultRefundApprovalService.java:126-148,239-264`），第二笔永远无法执行。

### B9 [P1] 编排支付和清分/对账体系脱节

`ReconciliationFileService.java:357-371`、`ReconciliationEngine.java:91-131`、
`DailyReconciliationScheduler.java:142-149` 只对旧 `PaymentOrder`；编排支付 out_trade_no 是
`pay_...`（`OrchestrationService.java:241`、`WeChatPayConnector.java:178`），存于
`orchestrated_payments`，对账全部表现为单边；清分/结算腿（ClearingOrder）也不在对账输入。

### B10 [P1] 提现审批：角色模型互斥、队列丢单、无可达执行入口

- 页面表单提示“需 APPROVER”（`WithdrawalApprovalsPage.tsx:317-337`），但
  `getCustodyBalance`/`whitelist/check`/`execute` 要求 OPERATOR
  （`WalletController.java:98-105,235-238,265-268,292-299`）。仅 APPROVER 的 JWT 使 pending 成功、
  余额 403，catch 清空整个队列并显示“当前 JWT 角色不足”错误提示。
- `/withdrawal/pending` 只按 PENDING 查（`DefaultWithdrawalApprovalService.java:1331-1337`）；
  达到门槛转 APPROVED 后从列表消失。前端只在 APPROVED/EXECUTING 时显示执行按钮，但无入口取
  APPROVED 项（`WithdrawalApprovalsPage.tsx:129,469-485`）；后端 CAS 又不接受 EXECUTING 重试
  （同文件 305-308,407-428）。
- 批准/执行点击即发请求无确认；白名单未知（查询失败）仍可批准
  （`WithdrawalApprovalsPage.tsx:443-485,140-148`；现有测试还固定该行为）。

### B11 [P1] 多副本安全/限流假设不成立（待核实部署覆盖）

- 网关 `application-prod.yml:104-116` 自述多副本应使用 Redis 重放存储，但 prod compose 未见
  `NEXUS_REPLAY_STORE` 覆盖；Helm 默认 ≥2 副本。若确未配置，nonce 防重放只在单 Pod 内。
- API Gateway `AuthenticationFilter:148-152` nonce 是进程内 CHM，`ratelimit.fail-closed:false`；
  Redis 故障时放行，多副本同签名各过各的。发布前需核对实际环境变量/Secret。

## 3. 其他已确认缺陷

| ID | 级别 | 位置 | 问题 / 建议 |
|---|---|---|---|
| F-02 | P1 | `AlipayConnector.java:263-277,299-324,405-415,469-484` | 生产普通 RestTemplate 不解析支付宝嵌套响应；测试自定义“解包”RestTemplate，掩盖真实失败。需取 `*_response` 内层并校验 code=10000；保存/查询使用一致的 out_trade_no。 |
| F-03 | P1 | `OrchestrationService.java:314-353,401-415`；`StripeConnector` | connector 超时/未知响应被当失败并 failover 下一渠道；Stripe 创建无稳定 Idempotency-Key；可能两笔有效付款/已付款判失败。应落 UNKNOWN/PROCESSING、不 failover、稳定幂等键。 |
| F-04 | P1 | `PaymentCallbackController` | 仅 setStatus/save，状态可倒退（SUCCEEDED 后迟到 CLOSED 覆盖），不写交易号/不发 webhook/不触发清分；并入 B2/B3 状态机修复。 |
| F-08 | P2 | `AccountController`、`AuditEventController`、`Reconciliation*` 等 | 多个路径直接接收 `merchantId`；是否有统一归属校验未逐条证明，需补跨租户矩阵测试（本次只列风险，不全部定缺陷）。 |
| F-09 | P2 | `nexus-sdk/java/.../PaymentOrchestrationClient.java:49-62,107-141` | 创建 JSON 无强制 `request_id`，HTTP helper 仅 Bearer 无 API key/HMAC，`parseJson` 只返回 `_raw`；与当前编排网关契约不一致。README 的“SDK 可用”需 caveat。 |
| F-10 | P2 | API Key 两套并存 | 认证拦截器只查 `merchant_api_keys`（`cpk_*`）；新 `ApiKeyService/ApiKeyController` 管 `ak_live_*` 但无认证调用方，轮换/吊销对现有访问无效。统一凭据模型或先下线新端点。 |

## 4. UI / 前端 / 交互（部分已修）

已修：
- **首屏主题**：之前只有进入 `/settings` 才调 `useTheme`，刷新 `/`、`/fund` 等深链回退暗色。
  现 `main.tsx` 渲染前调 `initializeTheme()`，`resolveInitialTheme` 对 storage 异常兜底；
  新增 `useTheme.test.ts`。
- **资金看板金额**：服务端改十进制字符串并保留前端 string 原样展示；避免 `12345.6789` 被
  `toLocaleString` 截成 3 位，新增超大整数+小数测试。

其余已确认未修：
| 级别 | 位置 | 问题 / 影响 |
|---|---|---|
| P1 | `WithdrawalApprovalsPage.tsx:443-485` | 批准/执行无确认；白名单未知仍能盲批。复用已有 Modal 展示金额/地址/状态；未知/非白名单显式风险确认或默认禁用。 |
| P2 | `HomePage.tsx:113-120` | 搜索把长度 64 的输入一律送 `/tx/:hash`，无法按区块哈希查；非法输入直接拼地址页。 |
| P2 | `BlockDetailPage.tsx:32-51`、`TxDetailPage.tsx:31-50`、`AddressPage.tsx:29-56`、`ContractPage.tsx:32-58` | 请求无 AbortController/序号守卫；快速切换路由旧响应可能覆盖新页。 |
| P2 | `useTheme.ts`、`Settings.tsx:178-199` | 主题按钮无 aria-pressed/radio 语义。 |
| P2 | `i18n/index.ts:6-16`、`Settings.tsx` | 初始化固定 `zh`，无语言切换入口，`en.json` 基本是死资源；加切换/持久化或删多语言承诺。 |
| P2 | Explorer README | 原写“9 条路由 / K8s/Helm 未提供 / 单容器无需任何跨源配置”与代码/清单不符；本轮已修 README，但 B1 的架构阻断仍是代码层问题。 |

## 5. 测试、CI/CD、交付与文档

### 已确认并已修

1. **`doctor.sh` Rust 许可证恒 SKIP**：只判仓库根 `Cargo.lock`，实际 lock 在 `mpc-engine/Cargo.lock`、
   `zk-groth16-service/Cargo.lock`。已修；实跑 `bash scripts/doctor.sh --only license-policy`
   → `PASS=1 FAIL=0 SKIP=0`。
2. **Hardhat E2E `tee` 吞退出码**：Gradle 管道未开 pipefail，失败后 tee 返回 0，grep 也恒成功。
   已加 `set -o pipefail`。仍遗留：环境失败时 `assumeTrue(false)` 整类跳过
   （`AbstractHardhatIntegrationTest.java:152-203`）；CI 还需对 JUnit XML 断言 skipped=0/tests>0。
3. **镜像扫描范围分类器自测未进 required**：PR 13 腿矩阵依赖该分类器；错误分类可让 0 腿 PR
   success。已把 `--self-test` 加入 `code-hygiene` required job；实跑 11/11 通过。

### 已确认未修

| 级别 | 位置 | 问题 / 建议 |
|---|---|---|
| High | `.github/workflows/release.yml:13-16,76-88,244-261` | 任意 `v*.*.*` tag 直接构建/推 13 镜像并可能部署 staging；无测试/版本一致性门禁，CHANGELOG 缺版本仅 warning。加 `verify-release`（版本+commit CI 状态），`build-images.needs`，CHANGELOG 缺失 fail。 |
| High | `scripts/build-delivery-bundle.sh:211-235,298-318,436`；`verify-delivery-bundle.py:165-210` | 缺 jar/镜像/SBOM 失败只 skip，最终 `exit 0`；verify V4 不检查 `images/*.tar` 存在；workflow 不调用。缺核心件返回非 0/`--require-complete`，V4 逐条核对 lock→文件，加 CI round-trip。 |
| Medium | `nexus-gateway/build.gradle:214-241,264-283`；根 `build.gradle:148-169` | 网关 `test` 排除 integration；integrationTest 不计入覆盖率；bundle 指令覆盖 30%、仅 orchestration 包 60%。把 integration exec 并入报告，给 controller/refund/security 包单独下限。 |
| Medium | `.github/workflows/ci.yml:156-165` | 事件接线门禁 `continue-on-error: true`，是报告不是门禁；至少把 `--selftest` 拆成阻断步骤。 |
| Medium | `.github/workflows/ci.yml:600-607` | SDK TS 用 `npm install` 且无 lockfile；Go 无 setup-go 固定版本；门禁随 runner/registry 漂移。 |
| Medium | `security-scan.yml:1541-1562`；根 `build.gradle:184` | SpotBugs `ignoreFailures=true`，total=0 只累加找到的 XML；报告缺失仍 0 finding 绿。校验预期模块报告数量。 |
| Medium | Explorer e2e | 商户/资金/审批 e2e 把 gateway/wallet 和 CORS 全 mock（`e2e/home.spec.ts:235-245,301-353,378-417`）；无真实入口契约测试，所以 B1–B4 不可见。 |
| Low | 文档 | README/AGENTS/gateway README 仍有多处旧版本 2.51.0/2.77.0；offline-install 写 22 个强制变量而脚本实际 29；镜像 19 vs 20；skipped-tests 写 29 处 assumeTrue 当前 26 且引用已不存在的 `MpcEndToEndTest.java`；交付 SOP jar 示例 2.77.0。删除硬编码数字/版本，引用脚本/清单产物。 |
| Low | `PRD.md`/`ARCHITECTURE.md`/`docs/product/direction-anchor.md` | PRD 仍把 GG20/L2 标 Delivered、connectors 写待实现；ARCHITECTURE 仍列 IoT/300+ connectors 愿景；direction-anchor 把已答复交付形态当待确认。本轮给 PRD 加历史横幅并新建 scope.md，其余专项更新。 |

## 6. 本轮已落地修改与验证

### 6.1 修复批次

1. **v2 batch 跨租户建单（P1→已修）**：`PaymentV2Controller.batchCreate` 注入
   `MerchantOwnershipGuard`/`HttpServletRequest`，merchantId 强制来自认证上下文；
   `BatchPaymentRequest.PaymentItem.merchantId` 变可选并忽略；OpenAPI 标 deprecated/optional。
   回归：`V2ApiIntegrationTest#v2BatchCreatePaymentsDerivesMerchantFromApiKey` 用伪造并省略字段的
   item，断言归认证商户。
2. **refresh 归属校验在副作用之前（P1→已修）**：`PaymentOrchestrationController.refreshStatus`
   先 `getPayment` + `requireOwned`，再调 `orchestrationService.refreshStatus`。新增
   `PaymentOrchestrationControllerRefreshOwnershipTest`（他人 403 且不调用 refresh、本人 200、缺失 404）。
3. **v2 退款金额快速失败（P1→已修）**：`OrderV2Controller.refund` 对
   `amount == null || signum() <= 0` 返回 400 BAD_REQUEST，与 v1 对齐。回归：
   `V2ApiIntegrationTest#v2RefundRejectsMissingOrNonPositiveAmount`。
4. **Stripe 表单参数注入（P1→已修）**：`StripeConnector` create/refund 改用
   `LinkedMultiValueMap`/Spring 表单编码。WireMock 测试断言 description 中的 &/= 不产生额外字段。
5. **资金看板金额精度（P2→已修）**：`FundDashboardService` 的余额/趋势/流水/异常金额和余额全改为
   `stripTrailingZeros().toPlainString()` 字符串；前端 DTO 注释同步；新增超大整数+小数精度用例。
6. **首屏主题丢失（P2→已修）**：`useTheme.ts` 导出 `initializeTheme()`，`main.tsx` 渲染前调用并
   兜底 storage 异常；新增 `useTheme.test.ts`（亮色持久化、暗色清除属性、无 matchMedia 回退）。
7. **文档/验收脚本**：产品范围基线 `docs/product/scope.md`；README/PRD 口径修正；Explorer README
   更新；`doctor.sh` license-policy 修复；CI `image-scan-scope --self-test` 挂靠；Hardhat
   `set -o pipefail`。

### 6.2 验证记录

- 工作树：`F:\Nexus\nc-wt-deepseek-product-audit`（基线 `59fdb6fd`）。
- Explorer 初始门禁（修改前，Node 26.15.0）：
  - `npm test` → 前端 23 文件/226 用例全过，BFF 8 用例全过；
  - `npm run check --workspace @nexus/explorer-frontend` → Prettier/ESLint/Vitest/tsc+Vite/
    verify:build/verify:contrast 全通过（对比度 70 组全过）；
  - BFF `typecheck` + `lint` + `build` → 通过。
- 网关定向测试首次尝试被环境 Gradle 缓存 I/O 故障阻塞：
  `Could not create service of type GeneralCompileCaches ... IOException: Input/output error`
  （cache 在 `/mnt/e` 的 DrvFs），**不是代码测试失败**。改用本地 ext4 cache 的复跑结果见 §6.3。
- `bash scripts/doctor.sh --only license-policy` → `PASS=1 FAIL=0 SKIP=0`（修复后）。
- `python3 scripts/security/image-scan-scope.py --self-test` → 11/11 通过。

### 6.3 最终验证状态

- **Explorer 前端完整门禁（修改后，Node 26.15.0）**：
  `npm run check --workspace @nexus/explorer-frontend` 全阶段通过 —— Prettier 全匹配、
  ESLint 0 error（仅 `useHeadStream.test.ts` 原有的 2 个 unused-import warning）、
  **24 个测试文件 / 229 个用例全过**（新增 `useTheme.test.ts` 3 例）、`tsc && vite build`
  成功、`verify:build` 与 `verify:contrast`（70 组）全通过。BFF 的 typecheck/lint/build 与
  8 个真实 HTTP 测试在本轮修改前已全过，本轮未改 BFF 源码。
- **网关定向单测（Windows 原生 JDK 17 + Gradle 8.14，独立 Gradle home）**：
  `:nexus-gateway:test` —— **31 tests, 0 failures, 0 skipped**：
  `PaymentOrchestrationControllerRefreshOwnershipTest` 3、`FundDashboardServiceTest` 7、
  `StripeConnectorWireMockTest` 18、`OpenApiV2ConsistencyTest` 3。
- **网关 v2 集成回归**：`:nexus-gateway:integrationTest --tests ...V2ApiIntegrationTest`
  —— **18 tests, 0 failures, 0 skipped**，包含本批新增的批量建单归属（伪造/省略 merchantId）
  与 v2 退款金额校验回归；Spring Boot + H2 + MockMvc 真实上下文。
- **环境说明**：机器共享 Gradle home 的 `.tmp` worker classpath 曾在并发构建
  （多个 agent 共用 `E:\dev-data\gradle-user-home`）下丢失 `GradleWorkerMain`；改用独立
  `F:\Nexus\.gradle-dsh-audit` 后同一代码/测试全部通过。这是环境并发问题，不是测试失败。
  首次 WSL 跑 Gradle 还遇到 DrvFs I/O 错误；后用 Windows 原生 Gradle 完成编译和测试。
- **脚本**：`doctor.sh --only license-policy` PASS、`image-scan-scope.py --self-test`
  11/11 PASS。

## 7. 建议的下一步顺序（不要并行铺开）

1. **先拍板入口与鉴权**（B1、B3、B11）：唯一对外入口、商户 API Key/HMAC 模型、API Gateway 是否
   启用、公开回调/收银台白名单、提现审批角色/会话模型。没有这个决策，Explorer 商户页与统一入口
   无法安全修通。
2. **修支付状态机/Outbox（B2、F-04）**：PROCESSING 不触发完成事件；SUCCEEDED 由回调/refresh 统一
   迁移；同事务写 outbox，驱动 webhook/清分/对账；补“未付款不结算、真实成功恰好一次”测试。
3. **修清分与连接器持久化（B4、B5、F-03）**：claim 替代 delete，批次聚合状态，周期生效；
   connector 状态和幂等键落库；未知结果不 FAILED、不 failover；补重启/跨 Pod/崩溃注入。
4. **修幂等与路由（B6、B7）**：DB 幂等占位与复合唯一键；supportedCurrencies 全策略过滤；
   禁 1:1 oracle fallback；补真实渠道契约测试（Alipay 解包、WeChat 退款、Stripe 幂等）。
5. **产品化退款与对账（B8、B9）**：以 OrchestratedPayment 为根的退款状态机；渠道原路退；
   编排/清分接入对账与差错队列。
6. **最后补 UI 与门禁**（B10 + §5）：审批确认/角色拆分、真实浏览器 e2e、release/delivery 负向测试、
   覆盖率与门禁强化。不要先靠文档把未修项写成“已完成”。

## 8. 覆盖与边界

- **已检查**：README/PRD/ARCHITECTURE/AGENTS/CHANGELOG 顶部、`docs/product/*`、`docs/roadmap-next.md`、
  `docs/delivery/*`、CI 的 `ci.yml`/`release.yml`/`security-scan.yml` 相关作业、`scripts/doctor.sh`
  与 security 脚本；gateway 编排/退款/认证/清分/连接器/路由/资金看板关键路径和测试；
  Explorer 全部页面/API/auth/BFF/测试与 e2e；api-gateway 鉴权/路由；wallet 审批角色/状态/安全配置；
  SDK Java 支付客户端与 README；Helm、compose 关键拓扑。
- **未检查/未运行**：未连接真实微信/支付宝/Stripe/Adyen、真实银行/存管、真实多机链网络；未跑
  全仓 Gradle `testAll`、Docker builds、Playwright 真实 Chromium、Helm 安装、k6、GitHub Actions
  远端 run；无法读取 GitHub 分支保护实际 required 清单；未逐行审 bridge/consortium/L2/ZK/
  MPC-engine 内部（按产品范围排除）；未验证 license 法务结论。
- 因此报告中的“可用/不可用”结论是静态+局部验证，不是生产安全认证。

## 9. 后续整改进展

### 9.1 第二批：商户/审批控制台同源 BFF 与凭据校验（2026-12-20）

- **B1 入口/签名模型部分解决**：浏览器不再用商户 `apiSecret` 充当 gateway HMAC 密钥。
  `/orchestration`、`/fund` 的只读请求改为浏览器 → 同源 Explorer BFF → gateway：
  BFF 先用新增的 `POST /api/v1/auth/merchant/verify` 校验 API Key/Secret（Secret 与库内
  SHA-256 哈希做常量时间比较），再用服务端 `NEXUS_REQUEST_SIGNING_SECRET` 对允许列表内的
  gateway 端点代签 v2 canonical；浏览器不再发送 Timestamp/Nonce/Signature，也不再需要
  `VITE_GATEWAY_BASE` 或 gateway CORS。
- **钱包页面同源化**：BFF 新增固定上游的 `/api/wallet/**` 代理，仅放行
  `/api/v1/wallet/**` 且原样转发 `Authorization: Bearer`；前端默认 wallet base 从
  `http://localhost:8083` 改为 `/api/wallet`，连接表单改为文本输入（相对地址可用）。
  这解决远程部署的 localhost 与 wallet-service 无 CORS 的阻断，不再依赖浏览器预检。
- **部署接线**：`docker-compose.yml`、`docker-compose.prod.yml` 为 explorer 注入
  `NEXUS_GATEWAY_URL` / `NEXUS_WALLET_URL` / `NEXUS_REQUEST_SIGNING_SECRET`；dev gateway
  补显式 dev-only 签名密钥。Explorer Helm 子 chart 与 `deploy/k8s/28-explorer.yml` 增加同源
  上游与服务端代签密钥引用；prod/staging 指向既有 `nexus-secrets` 的
  `NEXUS_REQUEST_SIGNING_SECRET`（optional，缺失时商户路由 503，不阻断链浏览）。
  README 配置表与安全边界同步。
- **验证**：BFF `typecheck` + `lint` 通过，新的真实 HTTP 测试共
  **13 tests / 13 pass**（含新增的 5 个代理用例）；网关 `MerchantApiKeyLookupTest` 2/2、
  `V2ApiIntegrationTest` 19/19 全过（含 BFF 凭据校验的 204/401 回归）。Explorer 前端
  **25 文件 / 236 用例**分两批全过（23 文件/198 例 + 2 个重文件单独 38 例），Prettier/ESLint
  通过，`build`、`verify:build`、对比度 70 组通过。本机夹并发压力下一次性 `npm run check`
  的两个 Vitest fork worker 启动超时属于环境波动；同一两份文件用 `--maxWorkers=1` 即全过，
  并非断言失败。Helm `lint`、`template`（默认与 prod overlay）通过；kubeconform 因拉取
  schema 网络被重置未完成。
- **仍未解决（保持报告前文阻断结论）**：公开回调/QR 的鉴权白名单与回调路由（B3）、
  支付状态机/回调 Outbox（B2）、清分持久化（B4）、ChainConnector 跨进程状态（B5）、
  幂等与路由（B6/B7）、退款/对账（B8/B9）、审批角色/队列（B10）、多副本 replay（B11），
  以及测试/CI/交付门禁。BFF 只代理控制台只读网关端点，写操作仍不经过它。

### 9.2 第三批：可到达的回调、完成事件、清分认领、幂等与路由（2026-12-20）

- **B3 已修（入口层）**：gateway 的 `ApiKeyInterceptor` 与 `TenantApiKeyInterceptor` 排除
  `/api/v1/callbacks/**`、`/api/v1/qr/parse`、`/api/v1/qr/pay`；`/qr/generate` 与
  `/qr/collect` 仍受商户鉴权。api-gateway 增加 `callbacks-route`、`qr-route`，并对
  回调、收银台、webhooks、QR parse/pay 放行到下游自行验签；商户 QR 生成仍被 401 拒绝。
  控制器内的微信 RSA/APIv3、支付宝 RSA2 验签现成为公开入口的实际保护。
- **B2 状态层面已修（仍有 Outbox 残留）**：`OrchestrationService` 仅在 connector 结果
  `SUCCEEDED` 时发布 `PaymentCompletedEvent`（PROCESSING 不再创建清分订单）；
  `PaymentCallbackService.save()` 改为数据库行锁内的状态迁移门：SUCCEEDED 只从受限前态
  进入，已成功回调不再回退到 PROCESSING/FAILED，重复成功回调不重复发事件；成功后
  after-commit 才投递 webhook、发布完成事件、创建链上结算确认。微信/支付宝真实回调
  与 `refreshStatus` 共用该门。**残留**：完成事件本身仍在进程内，没有与状态写入同一
  事务的持久 Outbox（进程在提交后、发布前崩溃仍可能漏清分）；本批没有声称“恰好一次”。
- **B4 清分先删先清已修**：DB 模式的 `drainStaging()` 在悲观锁事务内把
  PENDING 认领为 `PROCESSING` 并保留行，不再 `deleteAll`；`SettlementCycleService`
  按 T+N/WEEKLY/MONTHLY/CUSTOM 判断到期，未到期订单留在 PENDING；清分批次只有全部
  订单 SETTLED 才返回 SETTLED，混合失败/待审批批次不再发布“批次完成”；`settle()`
  不再重复处理 FAILED/AWAITING/UNVERIFIED。**残留**：没有 claimed_at 与自动超时重领，
  进程崩在清分中途的 PROCESSING 行需人工/对账恢复；内存 staging 模式仍仅用于单测。
- **B6 已收紧**：Redis 受理键改为 `m<merchantId>:<requestId>`，DB 唯一约束改为
  `(merchant_id, request_id)`（迁移 V116），并在调用 connector 前查永久 DB 映射：Redis
  TTL 过期后同商户重试仍重放，不再二次调渠道；商户 B 不再命中商户 A 的 request_id/拿回
  A 的支付。**残留**：仍未建立“调用渠道前持久占位”的独立 reservation；若 Redis 在
  并发窗口完全丢失，DB 约束只能在完成落库时拒绝，无法阻止两个并发请求都先打到渠道。
- **B7 已修**：explicit、priority、weight、cost、MULTI_OBJECTIVE、fallback chain 都按
  `supportedCurrencies()` 过滤（空集合仍表示全币种，大小写不敏感），没有兼容通道时
  fail-closed 而非退回全部 active；ChainConnector 与 ConsortiumConnector 对非 NEX 币种
  在 oracle 缺失/失败/非正数时直接拒绝，不再把 100 USD 当 100 NEX 签名。
- **验证（Windows JDK17 + Gradle 8.14，独立 home）**：组合门禁 BUILD SUCCESSFUL ——
  gateway **145 tests / 0 fail / 0 skip**（含新增 `PaymentCallbackServiceTest` 5 例、
  `OrchestrationServiceTest` 40 例、`RoutingEngineTest` 19 例，以及 webhook/回调/清分
  相关回归），nexus-settlement **38/38**，nexus-api-gateway **21/21**（白名单回归）。
  API-gateway 测试依赖是在线补全到独立 Gradle home 后执行；不是 `--offline` 的假跳过。

### 9.3 第四批：提现动作队列、审批 fail-closed 与多副本配置（2026-12-20）

- **B10 核心链路已修**：wallet-service 新增 `GET /api/v1/wallet/withdrawal/queue`
  （APPROVER/OPERATOR 可读），返回 PENDING / APPROVED / AWAITING_APPROVAL / EXECUTING；
  前端兼容函数 `listPendingWithdrawals` 改走 `/queue`，APPROVED 不再从界面消失，
  APPROVED/AWAITING_APPROVAL 显示执行入口，EXECUTING 仅可见、不再提供会必然失败的重试按钮；
  批准/拒绝按钮只对 PENDING 出现。
- **APPROVER-only 队列不再被余额 403 清空**：页面先取动作队列（权威），余额读取失败时
  仅把余额置空；只有余额 401 才沿用原整页 auth 错误。白名单查询失败/未知时批准按钮
  `disabled`（fail-closed），不再把“未知”当可批准。
- **B11 部分修复**：prod compose 的 gateway 补 `NEXUS_REPLAY_STORE=redis`（与 Helm
  values-prod 对齐，nonce 跨 Pod 共享）；api-gateway prod 把限流
  `fail-closed` 置 true（Redis 故障不再静默放行）。**残留**：api-gateway 的
  AuthenticationFilter 仍用进程内 `seenNonces`；它不是 prod compose 的对外发布路径
  （只 expose 8085），若未来作为多副本边缘启用仍需 Redis/粘性会话改造。
- **交付脚本收紧**：`build-delivery-bundle.sh` 对显式请求的 `--with-jars`（应为 10 个）
  与 `--with-images`（应导出全部 images.lock）缺项改为 exit 3，不再以 0 假成功。
- **验证**：`DefaultWithdrawalApprovalServiceTest` **44/44**，其中新增队列保留 APPROVED
  用例；Explorer `WithdrawalApprovalsPage.test.tsx` **31/31**、`wallet.test.ts` **18/18**；
  Prettier 通过。新增 APPROVER 余额 403 不清空队列与白名单未知禁用的回归用例。
  `bash -n scripts/build-delivery-bundle.sh` 通过；未实际构造完整交付包（需镜像/ jar）。

### 9.5 第五批：链连接器跨副本恢复与支付宝真实响应（2026-12-20）

- **B5 关键路径已修**：`ChainConnector` 增加可选 `OrchestratedPaymentRepository` 注入；
  当本副本内存 map 未命中（重启/换 Pod）时，按 `connector_payment_id` 读取已持久化
  支付行，恢复 status、transactionHash、payer/payee pubkeyHash 和确定性的
  approval requestKey，再继续 finality 确认、审批推进或退款。此前缺缓存直接返回
  FAILED，会把已广播支付判失败；新副本现在可继续把已确认交易推到 SUCCEEDED。
  **残留**：内存 map 仍是热路径缓存；若进程在“已广播但支付行尚未 persist connectorId/
  txHash”之间崩溃，DB 没有可恢复字段；未新增独立 connector state 表或 outbox；
  ConsortiumConnector 及其他渠道的内存状态仍未做同等持久化。
- **支付宝真实响应解析已修**：create/query/refund 现兼容
  `alipay_trade_*_response` 嵌套结构（保留旧扁平 mock 兼容），业务 `code != 10000`
  会带 subCode/subMsg fail-closed；下单 connectorPaymentId 改用 `out_trade_no`
  （不再依赖真实预下单通常没有的 `trade_no`，否则后续 query/refund 全查不到单）。
- **验证**：`ChainConnectorTest` 9/9（新增重启/新副本经 DB hydration 后确认成功 1 例）、
  `ChainConnectorApprovalTest` 9/9、`AlipayConnectorTest` 32/32（新增嵌套 create 与
  nested query/refund + code!=10000 3 个场景），BUILD SUCCESSFUL。

### 9.6 第六批：api-gateway 外层的双重 HMAC 冲突（2026-12-20）

- **B1 的 api-gateway 二层冲突已修**：`AuthenticationFilter` 新增
  `nexus.api-gateway.auth.delegated-prefixes`；prod 配置对 gateway 自鉴权的
  payments/orders/refunds/merchants/callbacks/qr/checkout/webhooks/v2 路径放行到下游，
  nexus-gateway 继续按商户 API Key + 同一份请求签名密钥验签（同一套 X-NexusChain-* 头），
  不再出现“外层静态 key/HMAC + 内层商户 HMAC 两套 canonical 永远无法同时通过”。
  wallet/signing/bridge 等不在委托列表的路径仍保留 edge 鉴权。
- **验证**：`AuthenticationFilterTest` **22/22**（新增委托路径免双层鉴权、非委托
  wallet 路径仍 401 的回归）；BUILD SUCCESSFUL。

### 9.7 收尾复验

- 全部 wiring 改动后重新跑 Spring 集成测试：`:nexus-gateway:integrationTest
  --tests V2ApiIntegrationTest --tests MerchantApiKeyLookupTest` → **19/19 + 2/2**，
  BUILD SUCCESSFUL（确认新 Optional setter、`PaymentCallbackService` 构造器、
  `ChainConnector` repository 注入、BFF verify 端点均能被 Spring 正常装配）。
- 推送分支 `fix/product-audit-20261220`；本轮各批都独立验证、提交并推送，
  收尾文档提交紧随 `d6341b67`。

### 9.8 第七批：支付完成事件的持久 Outbox（2026-12-21）

- 新增迁移 `V117__payment_completion_outbox.sql` 与 `payment_completion_outbox`
  实体/Repository/Dispatcher/Service/Publisher（ShedLock 每 2s 扫描，最多 50 条/轮）。
- **回调/轮询状态迁移**：`PaymentCallbackService.save()` 在把支付改为 SUCCEEDED 的同一个
  DB 事务内 `INSERT IGNORE` 一条 PENDING 完成事件；事务提交后立即尝试 dispatch，失败或
  崩溃则留在 PENDING 由调度器重试（指数退避，`max-attempts` 默认 10，达到后 FAILED
  等人工）。Dispatcher 锁住 outbox 行，在**同一事务**发布 `PaymentCompletedEvent`
  （清分/分析同步监听器）并调用幂等结算确认，最后才标记 SENT；崩溃会整体回滚后重放。
- **消费幂等**：`SettlementEventCollector` 在 DB 模式先按 paymentId
  `existsByPaymentId`，重复事件不会重复建清分单；结算确认/分析消费者按自身幂等语义。
- **创建同步 SUCCEEDED 路径**：`OrchestrationService` 在 persist 之后、直接发事件之前也
  写入 outbox 并立即 dispatch；写入失败才回退旧的进程内事件（不掩盖失败）。**该方法
  的 enqueue 在 persist 事务之后，因此“支付行已提交但 enqueue 前崩溃”的窗口仍在**；
  只有状态迁移的 outbox 写入是真正同事务。
- **验证**：`PaymentCompletionOutboxTest` 3/3（序列化字段、同事务发布+确认+SENT、
  已 SENT 不重发）、`PaymentCallbackServiceTest` 6/6、`SettlementEventCollectorTest`
  10/10、`OrchestrationServiceTest` 40/40；`V2ApiIntegrationTest` **20/20**（新增
  outbox 表 native insert-ignore 持久化/唯一键幂等测试，修复了直接调用 native query
  需事务的测试设置）。BUILD SUCCESSFUL。
- **仍未覆盖**：webhook 派发仍是 afterCommit 尽力而为、不在 outbox 内；达到 FAILED 的
  outbox 没有运维查询/重放入口；不能宣称全系统 exactly-once。

### 9.9 第八批：渠道调用前的持久幂等占位（2026-12-21）

- 新增迁移 `V118__payment_request_claims.sql` 与 `payment_request_claims` 实体/Repository/
  `PaymentRequestClaimService`：唯一键 `(merchant_id, request_id)`，保存预生成的
  paymentId、created_at 与 expires_at（默认 20 分钟）。
- **流程**：Redis `tryClaim` 仍是快路径；赢得 Redis 后、风控与任何 connector 调用之前，
  通过 native `INSERT IGNORE` 抢占 DB 占位。若占位已被他人持有：查到胜者已落库的支付
  则回填 Redis 映射并幂等返回；尚未落库则 409，**不会进入 connector 循环**。异常路径
  只释放自己且未落库的 DB 占位（payment 已存在则保留为回放指针），同时释放 Redis 占位。
  过期且无 payment 的崩溃占位可在 TTL 后条件删除并重试抢占（按旧 paymentId 条件删除，
  不会删新赢家）；已有 payment 的 claim 永远不回收。
- **验证**：`PaymentRequestClaimServiceTest` **5/5**（首抢成功、在飞 409、已落库重放、
  过期回收、仅释放未落库自有 claim），`OrchestrationServiceTest` **42/42**（新增 DB 占位
  在飞不调渠道/已有支付幂等返回 2 例），真实内存并发回归
  `OrchestrationIdempotencyConcurrencyTest` **5/5**，`V2ApiIntegrationTest` **21/21**
  （新增 claim 表 native insert-ignore 唯一性/持久化测试）。均 BUILD SUCCESSFUL。
- **边界**：占位 TTL（20 分钟）短于极慢外部调用时，过期后可被回收——应结合 PSP 超时
  配置评估；无后台 claim 清理任务（过期行只在同 request_id 重试时被条件回收）；
  空白 requestId 不参与幂等（既有语义）。

### 9.10 第九批：发布 tag 前置门禁（2026-12-21）

- `.github/workflows/release.yml` 新增 `release-preflight`，`build-images` 通过
  `needs` 依赖它：tag push（及 `workflow_dispatch` dry_run）先校验
  ① tag 提交是 `origin/master` 可达祖先；② tag `vX.Y.Z` 等于 build.gradle version；
  ③ `scripts/check-version-consistency.sh` 通过；④ 运行 gateway / settlement /
  wallet-service / api-gateway 四个核心模块的 `test` 任务，再才开始构建镜像。
  回滚/prod 手动部署（dry_run=false）不经过 build-images，不受影响。
- **验证**：release.yml 经 YAML 解析确认（jobs 顺序与 needs 正确）；当前分支
  `bash scripts/check-version-consistency.sh` 通过（2.78.1）。未在 GitHub runner
  真跑该 workflow（本机无法执行 Actions），不能把它当成已端到端验证。
- **边界**：只纳核心四模块单测，不等于 CI 全量；仍缺制品签名/SBOM 强门禁与
  SDK 文档漂移清理。dry_run 分支只经过版本/单测门禁，不执行 tag-on-master 与 tag==version。

### 9.11 第十批：编排支付的全额退款闭环（2026-12-21）

- 新增 `V119__orchestrated_refunds.sql` 与 `orchestrated_refunds` 实体/Repository/
  `OrchestratedRefundStateService`/`OrchestratedRefundService`，并在
  `PaymentOrchestrationController` 增加 `POST /api/v1/payments/{id}/refund`
  （必须走既有商户 API 鉴权；先做 `requireMerchantId`、支付存在性检查与归属校验）。
- **状态机**：请求需带 `request_id` + `amount`；仅接受 `SUCCEEDED` 支付且仅接受
  **全额**（`amount == payment.amount`，部分退款明确 400，避免错误的部分退款账本）。
  短事务内锁 payment 行、拒绝已 REFUNDED/其他活跃退款、写 PROCESSING 退款行；
  connector 调用在 DB 事务之外；成功时同一事务把退款置 SUCCEEDED、payment 置 REFUNDED；
  connector 返回 pending approval 置 PENDING_APPROVAL 并保持 payment SUCCEEDED（202）；
  连接器失败/异常置 FAILED（409）并保留 error；同 merchant+request_id 重试幂等返回，
  绝不再次调用 connector（即便上次 PROCESSING 未完成）。
- **幂等/并发边界**：同一 `request_id` 换 payment/amount 被拒绝；同一 payment 有
  PROCESSING/SUCCEEDED/PENDING_APPROVAL 时拒绝新 refund；退款行 request_id 唯一。
- **验证**：`OrchestratedRefundStateServiceTest` 7/7、`OrchestratedRefundServiceTest`
  5/5、`PaymentOrchestrationControllerRefundTest` 3/3（400 缺 request_id、200 成功、202
  pending）；`V2ApiIntegrationTest` **22/22**（Spring context 启动 + refund 表持久化、
  (merchant,request_id) 唯一约束验证）。BUILD SUCCESSFUL。
- **仍未完成**：部分退款账本未实现（本批明确拒绝）；PENDING_APPROVAL 没有后续审批
  推进/对账器；PROCESSING 在 connector 调用中途崩溃后无自动恢复（同 request 重试不重调，
  需人工核对）；旧 `RefundController`/旧 `PaymentOrder` 退款、WeChat 退款
  out_refund_no/amount.total、旧默认 NEX 地址等仍未改；退款不写清分/对账流水。

### 9.12 第十一批：编排支付/清分的只读对账报告（2026-12-21）

- 新增 `OrchestratedReconciliationService` 与控制器端点
  `GET /api/v1/reconciliation/orchestrated/summary`（JSON）、
  `GET /api/v1/reconciliation/orchestrated/export`（CSV）。商户身份由
  `MerchantOwnershipGuard.requireMerchantId` 从认证上下文取得，**不接受路径里的
  merchantId**（避免旧对账接口的跨商户生成风险）。
- 报告覆盖（按服务器本地时区日界）：orchestrated payments 数量/状态/金额、refunds
  成功数量/金额、clearing_order 各状态数量与 SETTLED 金额、clearing_settlement_records
  已 BOOKED 数量/金额；显式差异码：
  `MISSING_CLEARING_ORDER`、`CLEARING_AMOUNT_MISMATCH`、`CLEARING_FOR_UNPAID_PAYMENT`、
  `REFUND_SUCCEEDED_PAYMENT_NOT_REFUNDED`。T+N 的正常 PENDING/PROCESSING 仅计数，不当作
  差错。CSV 含每个 payment 的状态/清分/退款/差异列及汇总。
- **验证**：`OrchestratedReconciliationServiceTest` **4/4**（汇总、清分缺失/金额不符、
  退款成功但支付未 REFUNDED、未支付却清分、CSV）；`V2ApiIntegrationTest` **22/22**
  （Spring context 正常加载新 repository 派生查询、服务与控制器）。BUILD SUCCESSFUL。
- **边界**：这是只读报告，不自动写差异账/调账/补偿；旧 `ReconciliationFileService`
  仍以 PaymentOrder 为根；未直接解析渠道账单，也未替代银行/链上对账；日期按服务器
  本地时区，跨时区运营需在报表层换算。

### 9.13 第十二批：WeChat 退款幂等键与异步受理态（2026-12-21）

- `WeChatPayConnector.refund`：`out_refund_no` 从随机 UUID 改为按
  `(connectorPaymentId, amount, CNY)` 计算 SHA-256 派生（`nxr_<32hex>`，≤64 字符）；
  同一支付同一金额的退款重试复用微信幂等键，不再重复发起退款。
- 微信返回 `refund_status=PROCESSING` 时不再当作 SUCCEEDED/把本地支付写 REFUNDED：
  connector 返回 `ConnectorRefundResult.pending(refundId, null)`；orchestrated 退款新增
  `PENDING_CONFIRMATION` 状态（仍保持 payment SUCCEEDED，控制器返回 202），
  只有 SUCCESS 才进入 SUCCEEDED→payment REFUNDED。带 approvalId 的 pending 仍走
  `PENDING_APPROVAL`。
- **验证**：`WeChatPayConnectorTest` **34/34**（新增 PROCESSING 非成功、同键重试同
  out_refund_no 两例）；`OrchestratedRefundServiceTest` **6/6**（新增无 approvalId 的
  pending→PENDING_CONFIRMATION）；`OrchestratedRefundStateServiceTest` **7/7**
  （新增 pendingConfirmation 不翻转 payment）。BUILD SUCCESSFUL。
- **仍未完成**：`PENDING_CONFIRMATION` 无后续查询推进器（需要轮询微信退款结果并收口）；
  微信退款请求的 `amount.total` 仍使用本次退款金额（全额退款路径正确，旧的部分退款
  路径仍可能错）；微信退款请求仍按 out_trade_no 发起，未改用 transaction_id/refund_id
  查询；旧 RefundController/旧 PaymentOrder 退款链仍未治理。

### 9.14 第十三批：成功 webhook 纳入完成 Outbox（2026-12-21）

- `PaymentCompletionOutboxDispatcher` 增加可选
  `OrchestrationWebhookDispatcher`/`OrchestratedPaymentRepository` 注入；完成事件在
  同一事务内发布并调用结算确认之后，按 payload 的 orchestrationPaymentId 重新读取
  payment 并触发 webhook 派发（异步入队），随后才标记 outbox SENT。这样回调/轮询成功
  后、afterCommit webhook 调用前崩溃，Outbox 重放仍会补上成功 webhook。
- 幂等：`WebhookDeliveryService` 按 paymentId+event 去重（active_key / 历史记录），
  与 `PaymentCallbackService.afterCommit` 的原派发重复时只保留一条有效投递；Dispatcher
  在事务内触发的是 @Async 入队，不等待 HTTP。
- **验证**：`PaymentCompletionOutboxTest` 3/3（新增断言成功 dispatch 会调用 webhook）；
  `V2ApiIntegrationTest` 22/22（Spring context 注入无循环）。BUILD SUCCESSFUL。
- **边界**：只覆盖成功完成事件；PROCESSING/FAILED 等非成功状态 webhook 仍是
  afterCommit 尽力派发，没有独立 outbox；webhook 投递队列本身仍依赖
  WebhookDeliveryService/Kafka 模式配置。

### 9.15 第十四批：旧链上退款路径的非 NEX 资产 fail-closed（2026-12-21）

- `DefaultRefundApprovalService.executeOnChain` 在付款人与平台地址校验之后、提交
  `TransactionRequest` 之前新增资产检查：旧链上退款执行腿只支持 `NEX`；若旧
  `PaymentOrder.tokenSymbol` 为空或非 NEX（如 USDT），直接抛出明确错误，退款请求
  落 FAILED，**不会把 NEX 当作原资产发给付款人**。orchestrated 付款继续走各 connector
  的退款路径，不使用此旧链上腿。
- **验证**：`DefaultRefundApprovalServiceTest` **26/26**（新增非 NEX 在
  `executionChannel.execute` 之前失败、不调用通道且记录 supports only NEX 的错误）。
  BUILD SUCCESSFUL。
- **边界**：这是让旧腿在不能正确退款时拒绝，不等于旧 PaymentOrder 退款链已支持
  多资产；旧 `RefundController` 的审批/执行与旧 `PaymentOrder` 的退款额度/对账仍未
  完全迁移到新退款模型；WeChat 部分退款的 amount.total 也未改。

### 9.16 第十五批：提现执行前二次确认（2026-12-21）

- `WithdrawalApprovalsPage` 的“执行”按钮不再直接调用 `executeWithdrawal`，改为打开
  二次确认 Modal：展示金额、币种、收款地址，并用危险色提示链上广播不可撤销；
  “取消”不调用后端，“确认执行”才调用。确认后 Modal 关闭再进入既有动作/刷新流程。
  解决 B10 残留中的“无执行前确认弹窗”风险（防误触广播）。
- **验证**：`WithdrawalApprovalsPage.test.tsx` **32/32**（新增执行确认用例：打开 Modal
  时未调用、取消后仍未调用、确认后才调用 `executeWithdrawal(..., "r-appr")`）；
  Prettier 通过；`npm run lint --workspace @nexus/explorer-frontend` 0 errors（只保留
  既有 2 个无关 warning）；`npm run build --workspace @nexus/explorer-frontend` 通过。
- **仍未完成**：APPROVER-only 仍能看到“执行”按钮并收到后端 403（队列已不会清空），
  未按角色隐藏或显示能力；执行中的提现仍需运维走 recovery；审批动作无独立审计确认理由。

### 9.17 第十六批：api-gateway 共享 Redis nonce 防重放（2026-12-21）

- `AuthenticationFilter` 新增可选 `ReactiveStringRedisTemplate` 注入（与
  RateLimitFilter 相同的 Redis bean）；Spring runtime 存在 Redis 时，nonce 防重放改为
  `SET NX` + TTL（`nexus:apigateway:nonce:<nonce>`，TTL=replayWindowMs），多副本共享，
  原子保证同一 nonce 只有一个请求通过。Redis 已配置但不可用时 **fail-closed** 拒绝请求
  （不再静默回退到单实例内存 reopen 跨 Pod 重放）；无 Redis bean 的单元测试仍走本地
  ConcurrentHashMap 路径。
- **验证**：`AuthenticationFilterTest` **24/24**（新增 2 例：SET NX 首过次拒并验证调用
  同一 Redis key/TTL；Redis 异常时拒绝而非本地放行）；既有白名单/委托鉴权/旧头兼容的
  22 例继续通过。BUILD SUCCESSFUL。
- **边界**：此改动只覆盖 api-gateway 的鉴权 nonce；nexus-gateway 的 Redis replay store
  已在 prod compose/Helm 配置；Redis 运维可用性和告警仍是部署前提；无 Redis bean 的
  单元/本地模式仍使用进程内 Map（仅适用于单实例）。

### 9.18 第十七批：清分 PROCESSING 的安全自动恢复（2026-12-21）

- `ClearingOrder` 新增 `claimedAt`（`@JsonIgnore`，不改变旧 JSON 契约）与迁移
  `V120__clearing_claimed_at.sql`；`SettlementEventCollector.drainStaging()` 在 DB 模式
  认领 PENDING→PROCESSING 时写入 claimedAt，并在每轮开头回收**过期且没有账本分录**的
  PROCESSING：
  - 用悲观锁读取 `status=PROCESSING AND claimed_at < now - staleProcessingSeconds`
    （默认 1800 秒，可配 `nexus.settlement.stale-processing-seconds`）；
  - 通过 `Ledger.hasSettlementEntries(orderId)` 检查账本（DB 模式查 ledger_entry 的
    reference，内存模式查 entries）——**无分录**才安全重置为 PENDING、清空 claimedAt，
    随后在同一事务按正常周期与 PENDING 锁重新认领；
  - 已有分录（说明 bookSettlement 可能已发生或链上可能已执行）的陈旧 PROCESSING
    **绝不自动重跑**，仅告警留给人工核对，避免重复贷账/重复出款。
- `Ledger` 新增只读 `hasSettlementEntries(reference)`；不改 bookSettlement 的现行语义。
- **验证**：`SettlementEventCollectorTest` **12/12**（新增无账本陈旧单回收并重新认领、
  有账本陈旧单保持 PROCESSING 且不 saveAll 2 例）；`:nexus-settlement:test` 通过（同时
  修正既有 ClearingOrder 状态枚举计数测试从 5→6 以包括之前新增的 PROCESSING）；
  `V2ApiIntegrationTest` 22/22。BUILD SUCCESSFUL。
- **边界**：有账本分录的 PROCESSING 仍需人工/后续对账处理（没有自动冲正或重放）；
  stale 阈值依赖调度单实例锁与时间假设（晚于阈值且记账前长时间卡住的批次可能被回收，
 但需符合 ShedLock 与配置前提）；未新增人工恢复 API 或报警指标；`claimedAt` 迁移需
  在部署前执行 V120。

### 9.19 收尾全量复验（2026-12-21）

- **Windows 本地全量测试（独立 Gradle home / JDK17）**：
  - `:nexus-gateway:test`：**344 suites / 3094 tests / 0 failures / 0 errors / 0 skipped**，
    BUILD SUCCESSFUL（耗时约 5 分钟）。
  - `:nexus-settlement:test`：**40 suites / 350 tests / 0 failures / 0 errors / 0 skipped**。
  - `:nexus-api-gateway:test`：**3 suites / 35 tests / 0 failures / 0 errors / 0 skipped**。
  - `:nexus-wallet-service:test`：**52 suites / 476 tests / 0 failures / 0 errors / 7 skipped**。
  - `:nexus-gateway:integrationTest --tests V2ApiIntegrationTest`：**22/22**（Spring 完整
    context + outbox/claim/refund 的建表与 SQL 检查；V120 claimed_at 由下文 schema
    validation 测试覆盖）。
- **首轮全量发现并已修复的 3 个失败（都是测试期望/防线配置，不是新增产品逻辑失败）**：
  ① `SettlementPersistenceSchemaValidateIT` 只加载 V18 DDL 做 validate，未含 V120 的
  `claimed_at` 列 → 测试改为在同一 H2 中按顺序加载 V18 + V120 后再 ddl-auto=validate；
  ② `AlipayE2ETest` 仍断言旧 connectorPaymentId 为 trade_no → 更新为 9.5 已确定的
  `out_trade_no` 合约（原 query/refund 路径即按 out_trade_no 查找）。
- **Explorer 前端**：在 `--maxWorkers=1` 下全量 **25 files / 238 tests 通过**（含执行前
  二次确认新增用例）；此前该机资源压力下一次性 check 的 Vitest fork 启动会超时，现
  单 worker 全量通过；`npm run lint` 0 errors、`npm run build` 通过。
- **其他**：`scripts/check-version-consistency.sh` 通过（2.78.1）。release.yml 的
  `release-preflight` 仅做了 YAML 解析和本地版本检查，**未在 GitHub runner 实跑**。
- **结论口径**：上述是本地可重复的回归证据，不等于线上已验收；§10 的剩余阻断仍存在，
  不能把本地全绿解释为生产可用或可承载真实资金。

### 9.20 第十八批：退款 PENDING_CONFIRMATION 推进器（2026-12-21）

- 新增可选连接器能力 `RefundStatusQuery.queryRefund(connectorPaymentId, amount)`；
  `WeChatPayConnector` 实现：按与退款相同的确定性 `out_refund_no` 调用
  `GET /v3/refund/domestic/refunds/<out_refund_no>`（签名 GET），SUCCESS → ok，
  PROCESSING/未知/空/网络异常 → pending（不完成），CLOSED/ABNORMAL → fail。
- 新增 `OrchestratedRefundConfirmationReconciler`：ShedLock 保护的定时任务（默认每
  60s，可用 `nexus.refund.confirmation-poll-interval-ms` 配置）扫描
  `PENDING_CONFIRMATION` 退款（每次 100 条，按 updatedAt 升序），通过 registry 取
  connector，找不到 `RefundStatusQuery` 能力则保持 pending；reconcile 只调用现有
  `OrchestratedRefundStateService.succeed/fail` 短事务，成功才把 payment 改为
  REFUNDED；异常只记日志不终结退款。
- **验证**：`OrchestratedRefundConfirmationReconcilerTest` **4/4**（成功终结、pending
  不终结、CLOSED/ABNORMAL fail、无能力 connector 跳过）；`WeChatPayConnectorTest`
  **36/36**（新增 queryRefund SUCCESS/PROCESSING 与 CLOSED/网络异常测试）；
  `V2ApiIntegrationTest` 通过（Spring context 启动无循环）。BUILD SUCCESSFUL。
- **仍未完成**：WeChat 查询仅以 out_refund_no + deterministic amount 定位，不支持按
  refund_id 查询的旧/部分退款场景；调度轮询没有告警指标；PROCESSING 退款进程崩溃仍
  可能停在 PENDING（同 request 重试不重调，需人工/未来重试策略）；PENDING_APPROVAL
  的链上审批推进在下一批（9.21）补齐。

### 9.21 第十九批：链上退款的 PENDING_APPROVAL 推进（2026-12-21）

- `ChainConnector` 实现 `RefundStatusQuery`：`queryRefund(connectorPaymentId, amount)`
  用与退款相同的确定性 requestKey（`SigningTransfers.requestKey("CHAIN_REFUND",
  connectorPaymentId + ":" + amount, "chain_refund_" + connectorPaymentId)`）调用
  `SigningApprovalExecutionService.refresh`，从而推进待签名审批/已批准执行腿；
  只有 `EXECUTED` 返回成功并置本地 REFUNDED，`AWAITING_APPROVAL`/`EXECUTING`/
  `requiresManualVerification` 返回 pending，未装配审批服务或异常也保持 pending；
  approval link not found 不被当作失败关闭（避免副本丢链接误终结退款）。
- `OrchestratedRefundConfirmationReconciler` 的定时扫描现在同时扫描
  `PENDING_CONFIRMATION` 与 `PENDING_APPROVAL`（各最多 100 条/轮），使
  ChainConnector 的链上退款审批可自动推进；不需查询能力的 connector 仍跳过。
- **验证**：`OrchestratedRefundConfirmationReconcilerTest` **5/5**（新增
  PENDING_APPROVAL→成功推进）；`ChainConnectorTest` **10/10**（新增审批链接 EXECUTED→
  退款成功、AWAITING_APPROVAL→pending 2 场景）；`V2ApiIntegrationTest` 通过（Spring
  context）。BUILD SUCCESSFUL。
- **仍未完成**：PENDING_APPROVAL 的推进依赖 signing approval link 已存在且在有效
  状态，链接缺失只能保持 pending 人工核对；人工核对/重试入口仍未提供；WeChat 的异步
  结果推进器没有告警指标；PROCESSING 退款中途崩溃的自动恢复仍缺。

### 9.22 第二十批：清分 PROCESSING 的 ADMIN 人工恢复入口（2026-12-21）

- 新增 ADMIN-only `POST /api/v1/recovery-admin/clearing/{orderId}/resolve`：
  请求体 `{action, txHash, reason, confirmed}`，必须 `confirmed=true` 且填写非空 reason；
  仅允许当前状态为 `PROCESSING`、且账本中存在该 `orderId` 分录的订单（无分录的单留给
  下一轮自动回收，避免人工抢先操作）。`/api/v1/recovery-admin/**` 从 API Key
  interceptor 排除（管理员只有 JWT、没有商户 API Key），由方法安全
  `@PreAuthorize("hasRole('ADMIN')")` 保护；处理结果与 actor/reason 落 WARN 日志。
  - `SETTLED`：必须提供 `txHash`，仅把订单置 `SETTLED` 并回填 settlementTxHash，
    **不重复 bookSettlement**（账本已记账）；
  - `FAILED_REVERSED`：仅当运维确认未广播链上交易时使用；如 `orderId:REV` 尚不存在则
    调用 `ledger.reverseSettlement` 冲正已记账分录一次，然后置 FAILED；已存在冲正时
    不重复冲正，避免唯一键冲突/双重冲正。
- 为人工处置新增 `ClearingOrderRepository.findByIdForUpdate(orderId)` 悲观锁；
  `ManualClearingRecoveryService` 用 `@Transactional` 包住锁、校验、冲正/状态保存。
- **验证**：`ManualClearingRecoveryServiceTest` **5/5**（SETTLED 不二次记账；FAILED_REVERSED
  只冲正一次；已冲正不重复；缺少 confirmed/reason/txHash/非法 action 400；非
  PROCESSING/无账本分录 409 且不保存）；`:nexus-gateway:integrationTest
  --tests V2ApiIntegrationTest` 通过（新 service/controller/repository 方法装配）。
  BUILD SUCCESSFUL。
- **仍需人工决策/后续**：该入口要求运维确实核对链上事实，系统无法代替链上证据；
  没有退款人工处置入口、没有告警指标，也还没有自动发现/排队这些人工候选的只读运维
  列表；审计日志目前仅应用 WARN，不是不可篡改审计表。

### 9.23 第二十一批：审批台按 JWT 角色显示动作（2026-12-21）

- 新增前端 `decodeWalletRoles(jwt)`：解析 wallet JWT payload 中的 `roles`（或
  `role`）claim，兼容逗号字符串/数组，去掉 `ROLE_` 前缀并规范化大小写；缺失、非法
  或无法解析时返回 null。**它只用于按钮可见性，JWT 签名未验签，服务端
  `@PreAuthorize` 仍是授权边界。**
- `WithdrawalApprovalsPage`：
  - 仅 roles 包含 `APPROVER` 时显示 PENDING 的“批准/拒绝”按钮；APPROVER-only 不再
    看到“执行/已满足审批门槛”；
  - 仅 roles 包含 `OPERATOR` 时显示 APPROVED/AWAITING_APPROVAL 的“执行”入口及二次确认；
    OPERATOR-only 不再看到“批准/拒绝”；
  - roles 无法解析时默认不显示审批/执行动作（fail-closed 的 UI 展示），避免向无角色
    token 暗示可操作；现有 401/403 错误与重新配置指引不变。
- **验证**：`WithdrawalApprovalsPage.test.tsx` **35/35**（新增 APPROVER-only 不显示执行、
  OPERATOR-only 不显示批准/拒绝但显示执行、无效 JWT 不显示任何动作；既有余额 403
  测试改为显式 APPROVER-only 并继续保留队列/批准按钮）；Prettier 通过；
  `npm run lint --workspace @nexus/explorer-frontend` 0 errors（仅既有 2 个无关 warning）；
  `npm run build --workspace @nexus/explorer-frontend` 通过。
- **仍未完成**：批准动作仍无独立理由输入（reject 已有 reason）；角色展示依赖 JWT
  payload 约定，未做统一登录/验签层；后端 execute 只给 OPERATOR、approve/reject 只给
  APPROVER，ADMIN 不会自动获得两者；执行中订单仍需运维恢复流程。

### 9.24 第二十二批：FAILED completion outbox 的 ADMIN 查询与重放（2026-12-21）

- `PaymentCompletionOutboxService` 新增 `replayFailed(id, reason, actor)`：
  必须非空 reason；用 `findByIdForUpdate` 行锁，仅允许当前 `FAILED` 的行重放
  （其他状态 409）；重置为 `PENDING`、attempts=0、lastError/sentAt=null、
  nextAttemptAt=now，由既有 ShedLock scheduler 在下一次轮询派发；不直接绕过 outbox
  同步调用 listener/webhook。**仍是 at-least-once**，依赖下游 listener/webhook 的
  幂等去重；操作 actor/reason 落 WARN 日志。
- 新增 `listFailed()`（最多 100 条）与 ADMIN 端点（沿用已排除 API key、要求
  ROLE_ADMIN 的 `/api/v1/recovery-admin`）：
  - `GET /api/v1/recovery-admin/outbox/completion/failed`：返回 id、paymentId、
    eventType、status、attempts、lastError、createdAt、nextAttemptAt、sentAt；
  - `POST /api/v1/recovery-admin/outbox/completion/{id}/replay`：
    `{reason, confirmed}`，必须 `confirmed=true` 和非空 reason。
- **验证**：`PaymentCompletionOutboxTest` **5/5**（新增 FAILED→PENDING 重置 retry
  预算且不直接调用 dispatcher；缺 reason 400、非 FAILED 409 且不 save）；
  `V2ApiIntegrationTest` 通过（controller 新构造依赖与 repository 方法装配）。
  BUILD SUCCESSFUL。
- **仍未完成**：非成功状态 webhook 仍 afterCommit 进程内派发；replay 无独立审计表/
  告警指标，仍 at-least-once；FAILED row 仍只保留最后一条错误信息。创建同步 SUCCEEDED
  的原子 persist+enqueue 在下一批（9.25）补齐。

### 9.25 第二十三批：创建同步 SUCCEEDED 的原子落库与 Outbox（2026-12-21）

- 新增 `PaymentCompletionPersistenceService.saveSucceededWithCompletion(payment)`：
  单个 `@Transactional` 方法内先 `paymentRepository.save(saved)`，再
  `completionOutboxService.enqueue(saved)`；payment 行与
  `payment_completion_outbox` 行同事务提交。`OrchestrationService` 可选注入该 helper，
  仅当 `completionPersistenceService` 与 `completionOutboxService` 均可用时走原子路径；
  提交成功后才 `afterPersist`（幂等映射/通用 webhook）并 `dispatchNow`，失败由既有
  ShedLock scheduler 重试，崩溃窗口不再丢失清除完成事件。
- 若原子 helper 抛异常（例如 outbox 插入失败）仍明确回退既有 `persist` + 单独
  `enqueue`/直接事件路径（记录 WARN），保留可用性并保留旧兜底缺陷的边界；无 helper
  的直接单测构造器走原路径。新增 `setCompletionPersistenceService` 可选注入。
- **验证**：新增 `PaymentCompletionPersistenceServiceTest` **1/1**（InOrder 验证先
  `save` 再 `enqueue`）；`PaymentCompletionOutboxTest` 5/5、
  `OrchestrationServiceTest` 42/42；`V2ApiIntegrationTest` 通过（新 helper 装配与
  Spring 事务上下文）。BUILD SUCCESSFUL。
- **仍未完成**：原子路径仅覆盖创建同步 SUCCEEDED；回退路径与 outbox 插入本身失败时
  仍可能没有 completion outbox（已有直接事件兜底，但不是持久保证）；非成功状态 webhook
  仍 afterCommit 进程内派发；全系统 exactly-once 仍不成立。

### 9.26 第二十四批：修正异步退款无法终结的状态门（2026-12-21）

- 发现并修复上一批推进器的真实阻断：`OrchestratedRefundStateService.succeed` 原先只接受
  `PROCESSING`，`fail` 对非 `PROCESSING` 直接返回，因此
  `PENDING_CONFIRMATION`/`PENDING_APPROVAL` 即使查询到 SUCCESS/CLOSED，推进器调用也会
  抛错或什么都不改，异步退款无法真正收口。
- 状态服务新增内部 `isFinalizableStatus`：`PROCESSING`、`PENDING_CONFIRMATION`、
  `PENDING_APPROVAL` 都可以通过 `succeed` 进入 SUCCEEDED（同事务将 payment
  SUCCEEDED→REFUNDED），通过 `fail` 进入 FAILED（不翻 payment）；SUCCEEDED 的重复
  succeed 仍幂等返回，FAILED 的重复 fail 幂等返回；`pendingApproval/pendingConfirmation`
  仍只允许从 PROCESSING 进入，避免重放改写终态。
- **验证**：`OrchestratedRefundStateServiceTest` **9/9**（新增 PENDING_CONFIRMATION
  succeed 同时翻 payment、PENDING_APPROVAL fail 不翻 payment）；
  `OrchestratedRefundConfirmationReconcilerTest` 5/5；`OrchestratedRefundServiceTest`
  6/6。BUILD SUCCESSFUL。
- **说明**：9.20/9.21 的推进器测试只 mock 了 state service，未覆盖真实状态门；
  本批补上真实迁移测试。推进器仍为 at-least-once，没有告警指标；退款人工处置入口、
  部分退款账本与旧退款链迁移仍未完成。

### 9.27 第二十五批：PENDING 退款的 ADMIN 人工处置入口（2026-12-21）

- 新增 `ManualRefundRecoveryService` 与 ADMIN-only
  `POST /api/v1/recovery-admin/refunds/{refundId}/resolve`（沿用已排除 API key、
  `@PreAuthorize("hasRole('ADMIN')")` 的 recovery-admin 控制器）：
  请求体 `{action, connectorRefundId, reason, confirmed}`；必须 `confirmed=true` 和
  非空 reason；只允许处于 `PENDING_APPROVAL`/`PENDING_CONFIRMATION` 的全额退款
  （`PROCESSING` 正在渠道调用中，不接受人工抢占；其他状态 409）。
  - `action=SUCCEEDED`：复用 `OrchestratedRefundStateService.succeed`，同一事务把
    refund 置 SUCCEEDED、payment SUCCEEDED→REFUNDED；`connectorRefundId` 可传入证据
    引用，缺省沿用行上已有 connectorRefundId。
  - `action=FAILED`：复用 `fail`，refund 置 FAILED 并写入 `manual: <reason>` 错误，
    payment 保持 SUCCEEDED，允许后续重新请求退款；不调用任何 connector。
  处理 actor/reason/结果写 WARN 日志（非不可篡改审计表）。
- **验证**：`ManualRefundRecoveryServiceTest` **3/3**（SUCCEEDED 使用传入/已有
  connectorRefundId、FAILED 不调 connector 且走 fail、非 pending 409、缺 confirmed/
  reason/非法 action 400）；`V2ApiIntegrationTest` 通过（controller 新依赖装配）。
  BUILD SUCCESSFUL。
- **仍未完成**：人工处置依赖运维确认 PSP/链上事实，不代替对账证据；没有只读的待人工
  退款列表或告警指标；PROCESSING 退款崩溃仍无自动/人工收口；部分退款账本未实现；
  WeChat amount.total 与旧退款链迁移仍在 §10。

### 9.28 第二十六批：待人工状态的只读诊断列表与 Micrometer 指标（2026-12-21）

- 新增 `RecoveryDiagnosticsService`（只读，不修改订单/退款）：
  - `counts()`：退款 `PENDING_APPROVAL`/`PENDING_CONFIRMATION`、completion outbox
    `FAILED`/`PENDING`、清分 `PROCESSING` 的真实计数（repository `countByStatus`）。
  - `pendingRefunds()`：两种 pending 退款各最多 100 条，返回 id、paymentId、merchantId、
    amount/currency、status、connectorId、connectorRefundId、approvalId、errorMessage、
    createdAt/updatedAt，供人工核对。
  - `processingClearing()`：最多 100 条 PROCESSING 清分单，含 claimedAt、amount、
    paymentId 以及 ledgerBooked/reversalExists 两个账本标志，便于识别
    `FAILED_REVERSED` 与 `SETTLED` 候选。
  - 新增 ADMIN 只读端点（同 recovery-admin 鉴权）：
    `GET /api/v1/recovery-admin/summary`、`GET .../refunds/pending`、
    `GET .../clearing/processing`。
- 新增 `RecoveryMetrics`：注册 5 个 Micrometer Gauge（`nexus.recovery.refund_pending_approval`、
  `...refund_pending_confirmation`、`...completion_outbox_failed`、
  `...completion_outbox_pending`、`...clearing_processing`），由 scheduled refresh
  （默认 60s，可配 `nexus.recovery.metrics-interval-ms`）更新；DB 刷新失败保留旧值并
  WARN，不中断业务。指标可被 Prometheus 抓取。
- **验证**：新增 `RecoveryDiagnosticsAndMetricsTest` **4/4**（计数聚合、pending 退款
  映射、PROCESSING 账本标志只读、Gauge 刷新值）；`V2ApiIntegrationTest` 通过（新
  repository 方法、diagnostics 与 metrics bean 装配）。BUILD SUCCESSFUL。
- **仍未完成**：仅暴露指标与只读列表，尚无 AlertEngine 阈值规则/告警路由；列表是固定
  100 条样本且无分页/按商户过滤；`ledgerBooked=true` 的自动/人工差异仍需运维按
  §9.22 的显式接口处置；退款 `PROCESSING` 崩溃、部分退款账本与旧退款链迁移未改。

### 9.29 第二十七批：本轮收尾全量回归（2026-12-21）

- 在修复异步退款状态门、增加退款人工处置、清分人工处置、Outbox 重放/原子
  persist+enqueue、审批 UI 角色门控和恢复诊断指标后，重新跑全量：
  - `:nexus-gateway:test`：**349 suites / 3119 tests / 0 failures / 0 errors / 0 skipped**，
    BUILD SUCCESSFUL（约 8 分钟）；
  - `:nexus-settlement:test`：**40 suites / 350 tests** 通过；
  - `:nexus-api-gateway:test`：**3 suites / 35 tests** 通过；
  - `:nexus-wallet-service:test`：**52 suites / 476 tests / 7 skipped**，0 failures；
  - `:nexus-gateway:integrationTest --tests V2ApiIntegrationTest`：**22/22**（在 §9.26–9.28
    的 controller/service/repository/bean 改动后通过）；
  - Explorer 前端全量（`--maxWorkers=1`）：**25 files / 241 tests** 通过；此前 lint
    0 errors 与 build 通过（角色门控批次）。
- **注意**：这些是本机可重复的测试结果，不是部署验收；§10 的剩余阻断（尤其部分退款、
  旧退款链、非成功 webhook outbox、即将到期的 claim TTL、PROCESSING 退款崩溃恢复、
  AlertEngine 规则/告警路由、release preflight 未在 GitHub runner 实跑）仍然成立。

### 9.30 第二十八批：部分退款账本与按退款 id 的幂等连接器能力（2026-12-21）

- 数据模型与迁移：`orchestrated_payments` 新增 `refunded_amount`（累计
  SUCCEEDED 退款金额）；`V121__partial_refund_tracking.sql` 加列并把已有
  `status='REFUNDED'` 的历史行回填为 `amount`，保留老数据不变量。
  `succeed` 同事务累加 `refunded_amount`，达到 `amount` 才翻 payment REFUNDED；
  未达则保持 SUCCEEDED；超出则抛异常并回滚。`fail` 不动 payment。
- `claim` 改为允许部分金额：必须 >0、<= `payment.amount - refundedAmount`，同一
  payment 仍只允许一个 in-flight 退款，request_id 幂等校验保留；超过剩余额度
  返回明确错误。
- 新增可选连接器能力 `KeyedRefundConnector`（按 orchestrated refund id 做
  幂等/查询）；
  - **WeChat**：部分退款的 `out_refund_no` 由 refundRequestId 派生（不再只由金额
    派生，避免两次相同部分金额碰撞）；先 GET 原交易读取 `amount.total` 作为
    `amount.total`，查询失败 fail-closed 不提交；部分成功不把本地 queryPayment
    缓存翻为 REFUNDED；`queryRefundWithKey` 用同一 out_refund_no 查询。
  - **Alipay**：部分退款请求带 `out_request_no=refundRequestId`，refundId 绑定
    refundRequestId，不翻 queryPayment 的整单缓存。
  - **ChainConnector**：部分退款用 `chain_refund_<refundRequestId>` 作为
    connectorRefundId 与 signing approval request key；查询/审批刷新同样使用
    refundRequestId，可推进部分退款的 PENDING_APPROVAL。
  - 不支持 `KeyedRefundConnector` 的其他 connector 收到部分退款请求时在调用
    connector 之前 fail（不会把部分金额当全额退）。
- `OrchestratedRefundConfirmationReconciler` 对部分退款走 `queryRefundWithKey`；
  full refund 仍走原 `RefundStatusQuery.queryRefund` 保持兼容。对账报告改为按
  payment 聚合 SUCCEEDED 退款总额，与 `refundedAmount`/payment 终态交叉核对
  （部分退款 SUCCEEDED 且 payment 仍 SUCCEEDED 不再误报差异）。
- **验证**：`OrchestratedRefundStateServiceTest` **11/11**、
  `OrchestratedRefundServiceTest` **8/8**、`OrchestratedRefundConfirmationReconcilerTest`
  **6/6**、`OrchestratedReconciliationServiceTest` **4/4**；
  `WeChatPayConnectorTest` **38/38**、`AlipayConnectorTest` **33/33**、
  `ChainConnectorTest` **11/11**；`V2ApiIntegrationTest` 通过（新字段/接口/Spring
  context）；`:nexus-gateway:test` 全量 **349 suites / 3128 tests / 0 failures /
  0 errors / 0 skipped**。BUILD SUCCESSFUL。
- **仍未完成/边界**：部分退款只对实现 `KeyedRefundConnector` 的 WeChat/Alipay/Chain
  三条路径开放；Consortium/其他 PSP 仍拒绝；部分退款没有写清分/退款对账流水；
  旧 `RefundController`/`PaymentOrder` 旧链仍独立且仅支持 NEX（未统一迁移），旧链
  WeChat 部分退款 amount.total 问题未改；`PROCESSING` 退款崩溃恢复仍缺；V121 迁移
  需部署时执行。

### 9.31 第二十九批：旧链边界、孤儿 claim 清理与 Recovery 告警种子（2026-12-21）

- 旧退款链边界：`DefaultRefundApprovalService.requestRefund` 现在在创建退款请求时
  就校验 `PaymentOrder.tokenSymbol == NEX`；非 NEX 旧订单不再先创建/审批再在链上
  执行时才失败，而是直接抛 `IllegalArgumentException`（提示使用 orchestrated
  refund 路径），不写 RefundRequest。旧 `RefundController`/旧 PaymentOrder 链仍独立，
  没有迁移到新编排退款账本；旧链仅支持 NEX 链上执行，这一边界未变。
- 孤儿 claim 清理：`PaymentRequestClaimService` 新增 ShedLock 保护的
  `@Scheduled(fixedDelayString="${nexus.idempotency.claim-cleanup-interval-ms:600000}")`
  `purgeExpiredOrphanClaims()`：每次最多取 100 条已过期 claim，跳过仍能查到
  paymentId 或 merchant+requestId 付款映射的记录，仅对孤儿按
  `(merchant_id, request_id, old payment_id)` 条件删除并记录 INFO。它只做 housekeeping，
  **不消除 TTL 竞态**：外部渠道调用真的超过 20 分钟 TTL 时仍可能在旧 claim 被回收后
  重入；仍要求渠道调用超时/回收策略小于 TTL。
- Recovery 告警规则种子：`V122__recovery_alert_rules.sql` 向 `alert_rules` 插入
  3 条默认规则（`INSERT IGNORE`，可用告警规则 API 调参/禁用）：
  `nexus.recovery.refund_pending_approval > 0`（WARN，15 分钟窗口/60 分钟冷却）、
  `nexus.recovery.refund_pending_confirmation > 0`（WARN，15/30）、
  `nexus.recovery.completion_outbox_failed > 0`（CRITICAL，5/15）。
  clearing_processing 仍无默认阈值（正常批次中短暂 PROCESSING 容易误报）；外部
  通知路由、静默/值班接收人仍需运维配置。
- **验证**：`PaymentRequestClaimServiceTest` **6/6**；
  `DefaultRefundApprovalServiceTest`（含新增非 NEX 请求拒绝测试）BUILD SUCCESSFUL。
  V121/V122 迁移需部署时由 Flyway 执行。

### 9.32 第三十批：非成功状态 webhook 持久快照 Outbox（2026-12-21）

- 复用 `payment_completion_outbox` 增加按状态快照的 webhook 事件：
  `event_type = PAYMENT_WEBHOOK_<STATUS>`（如 `PAYMENT_WEBHOOK_PROCESSING`、
  `PAYMENT_WEBHOOK_FAILED`；SUCCEEDED 仍由 `PAYMENT_COMPLETED` 负责），唯一约束
  `(payment_id,event_type)` 保留每个状态最多一条。新 payload
  `PaymentStatusWebhookPayload` 冻结 `notifyUrl/status/amount/currency/connector/
  transactionHash/merchantId/createdAt/confirmedAt`，避免后续状态推进改写要重试的事件。
- 原子写入：
  - 创建/失败等非 SUCCEEDED 状态由 `PaymentCompletionPersistenceService.
    saveWithWebhookOutbox` 在同一事务内保存 payment + 插入 webhook outbox；
    `OrchestrationService.persist` 在 helper 可用时走该路径，`afterPersist` 不再直接派发；
  - `PaymentCallbackService.save` 的非 SUCCEEDED 状态转移在同事务调用
    `enqueueStatusWebhook`，afterCommit 不再直接派发；无 outbox helper 的单测/旧构造
    路径仍保留进程内派发 fallback。
- `PaymentCompletionOutboxDispatcher` 对 `PAYMENT_WEBHOOK_` 前缀分支重放：重建仅含
  snapshot 字段的 transient payment 并交给同一 `OrchestrationWebhookDispatcher`，
  不发布 `PaymentCompletedEvent`、不触发清分/链上结算确认；成功后标记 SENT。
  FAILED 的 webhook 行也会出现在 ADMIN failed 列表并可通过现有 replay 重试
  （响应中的 `eventType` 可区分 completion 与 status webhook）。
- **验证**：`PaymentCompletionOutboxTest` **8/8**、
  `PaymentCompletionPersistenceServiceTest` **2/2**、
  `PaymentCallbackServiceTest` **7/7**、`OrchestrationServiceTest` **42/42**、
  `PaymentCallbackControllerTest` **18/18**；`V2ApiIntegrationTest` BUILD SUCCESSFUL。
- **边界**：outbox 记录会在调用异步 dispatcher 后标记 SENT；真正的 HTTP 重试仍由
  WebhookDeliveryService（有 DB 投递表时）或内存重试负责，因此仍是 at-least-once，
  不是 exactly-once；退款成功把 payment 翻 REFUNDED 的路径尚未接入状态 webhook
  outbox；无 outbox helper 的非 Spring/旧构造路径仍是进程内 fallback。

### 9.33 第三十一批：退款终态 webhook、陈旧 PROCESSING 收口与 Outbox 缺口修复（2026-12-21）

- 退款终态 webhook Outbox：`OrchestratedRefundStateService` 可选注入
  `PaymentCompletionOutboxService`；全额退款成功把 payment 翻为 `REFUNDED` 后，
  在同一事务调用 `enqueueStatusWebhook(payment)` 写入 `PAYMENT_WEBHOOK_REFUNDED`
  快照。部分退款未达到全额时 payment 仍为 SUCCEEDED，不写 REFUNDED webhook；
  人工恢复 SUCCEEDED 复用同一 stateService 路径也自动获得该 outbox。
- 陈旧 `PROCESSING` 退款收口：
  - `OrchestratedRefundConfirmationReconciler` 新增一轮扫描
    `updatedAt < now - nexus.refund.stale-processing-seconds(默认 300s)` 的
    top100 PROCESSING 退款，调用同样的 connector query（WeChat/Chain 全额的
    确定性查询、部分退款的 keyed query）；只有查询明确成功/关闭才 stateService
    succeed/fail，仍 pending/不支持/网络未知一律不落终态。
  - ADMIN `ManualRefundRecoveryService` 现在允许对「已陈旧超过
    nexus.refund.manual-processing-min-age-seconds(默认 900s)」的 PROCESSING
    退款人工 resolve（仍需 confirmed=true+reason，可传 connectorRefundId 证据）；
    新鲜的 PROCESSING 仍返回 409，避免抢占在途调用。
- Outbox 缺口补偿：新增 `PaymentOutboxGapRepairService`，默认每 60 秒、回看 7 天、
  每状态批量 100：查询 retention 窗口内缺少 `PAYMENT_COMPLETED` 的 SUCCEEDED
  payment 或缺少对应 `PAYMENT_WEBHOOK_<STATUS>` 且有 notifyUrl 的非成功 payment，
  调用幂等 `INSERT IGNORE` 入队；单个修复失败记录 WARN 后继续。它兜底
  `saveSucceededWithCompletion` 抛错后旧 fallback 以及 commit 后进程崩溃留下的缺口
  （7 天之外的旧数据不在批处理内）。`V123` 增加 `(status, created_at)` 索引。
- `V123__outbox_gap_repair_and_clearing_alert.sql` 同时新增默认规则
  `recovery_clearing_processing`（`nexus.recovery.clearing_processing > 0`，WARN，
  15 分钟窗口/60 分钟冷却；可用告警规则 API 调参或禁用）。
- **验证**：`OrchestratedRefundStateServiceTest` 13/13、
  `OrchestratedRefundConfirmationReconcilerTest` 8/8、
  `ManualRefundRecoveryServiceTest` 4/4、`PaymentOutboxGapRepairServiceTest` 2/2；
  `V2ApiIntegrationTest` BUILD SUCCESSFUL（新 JPQL 查询与 Spring context 启动通过）。

### 9.34 第三十二批：确定性的 paymentId 降低 TTL 重入双扣风险（2026-12-21）

- `OrchestrationService.paymentIdFor(merchantId, requestId)`：有 requestId 时使用
  `"pay_" + SHA-256(merchantId + NUL + requestId)` 前 32 hex 作为 paymentId（同一
  商户同一 request_id 稳定得到同一 id，跨商户不同）；requestId 为空仍保持随机 id。
  原先每次请求随机生成 paymentId，若 claim TTL 过期后旧调用仍在途，重试会得到新
  paymentId 并可能以新的 `out_trade_no` 再次下单。
- 因为 WeChat/Alipay 等 connector 使用 request.paymentId 作为 `out_trade_no`/
  provider order id，重试在 TTL 过期后仍复用同一个渠道幂等键，可依靠渠道端
  「同 out_trade_no 不重复下单」保护；数据库主键（payment id）也会阻止同一 id
  写入两行。对没有渠道侧幂等键的 connector，仍不能仅靠本改动保证绝对无双扣。
- **验证**：`OrchestrationServiceTest` **43/43**（含新增确定性与租户隔离测试）；
  `:nexus-gateway:test` 全量 **350 suites / 3143 tests / 0 failures / 0 errors /
  0 skipped**，BUILD SUCCESSFUL。

### 9.35 第三十三批：Stripe PaymentIntent 使用确定性幂等键（2026-12-22）

- `StripeConnector.createPayment` 在 real 模式下为 POST `/payment_intents` 设置
  `Idempotency-Key: request.paymentId`（paymentId 非空时）；配合 9.34 的确定性
  paymentId，同一商户同一 request_id 在 claim TTL 过期/重试后仍发送同一
  Idempotency-Key，由 Stripe 端对重复 Intent 创建去重。dry-run/无 key 路径不受影响。
- **验证**：`StripeConnectorTest` **26/26**（含新增 header 断言），BUILD SUCCESSFUL。

### 9.36 第三十四批：旧退款 API 可运维关闭开关（2026-12-22）

- `RefundController` 新增配置 `nexus.legacy-refund.enabled`（默认 `true` 保持
  既有客户端兼容）。设为 `false` 时，旧退款 API 的
  `POST /api/v1/refunds`、`POST /api/v1/refunds/approve`、
  `POST /api/v1/refunds/{id}/execute` 均在进入业务前返回 **410 Gone**，响应给出
  替代入口 `POST /api/v1/payments/{id}/refund`（并保留 legacy 非 NEX 早拒绝）。
  该开关用于运维在完成客户端迁移后关闭旧链，**不改变默认值、不等于旧链已迁移**。
- **验证**：`LegacyRefundEndpointSwitchTest` **1/1**（三个端点禁用时均 410 且不触达
  guard/order/approval service），BUILD SUCCESSFUL。`RefundApprovalE2ETest` 标有
  `@Tag("integration")`，普通 test task 不包含；默认关闭开关保持 `true` 的原行为。

### 9.37 第三十五批：Adyen / 通用 HTTP PSP 也发送 Idempotency-Key（2026-12-22）

- `AdyenConnector`、`HttpPspConnector`、`DynamicHttpPspConnector` 的 real
  `createPayment` 在 paymentId 非空时发送 `Idempotency-Key: request.paymentId`
  （`reference` 字段原本已是 paymentId）。配合确定性 paymentId，TTL 过期重试会复用
  同一个键；对支持该 header 的 PSP 可减少重复下单，对不支持者仅为额外请求头。
  generic HTTP PSP 无法强制所有 provider 识别该头，因此报告口径仍是「best-effort」，
  不宣称所有通道端到端去重。
- **验证**：`AdyenConnectorTest` **25/25**、`HttpPspConnectorTest` **22/22**
  （各含新增 header 断言），`DynamicHttpPspConnector` 编译通过，BUILD SUCCESSFUL。

### 9.38 第三十六批：Recovery Gauge 接入 PrometheusRule 现有告警路由（2026-12-22）

- 在 `deploy/k8s/50-prometheus-rules.yaml` 新增 `nexuschain.recovery` 组 4 条
  PrometheusRule（总数 30 → 34），引用 `RecoveryMetrics` 真实注册的 Gauge：
  - `RecoveryRefundPendingApproval`：`nexus_recovery_refund_pending_approval > 0`，
    for 15m，warning/payments；
  - `RecoveryRefundPendingConfirmation`：`...pending_confirmation > 0`，for 15m，
    warning/payments；
  - `RecoveryCompletionOutboxFailed`：`...completion_outbox_failed > 0`，for 5m，
    critical/payments；
  - `RecoveryClearingProcessing`：`...clearing_processing > 0`，for 15m，
    warning/clearing。
  这样集群现有 Alertmanager 的 Slack/PagerDuty 路由即可接收（不再只依赖
  AlertEngine 的 DB 告警事件）；规则注解给出各 ADMIN 诊断/恢复端点。
- 同步在 `deploy/k8s/tests/prometheus-rules.test.yaml` 增加 4 条告警各
  trigger / for 边界 / 不触发用例（覆盖口径 30 → 34），并更新规则文件头注释。
  `scripts/extract-prometheus-rules.py` 提取成功（13 groups / 34 rules）、
  Python YAML 解析通过；9.42 已用固定版本 promtool 实跑 check rules + test rules
  通过。Alertmanager receiver（Slack/PagerDuty/SMTP 凭据）仍需运维配置才能实际
  送达到人。

### 9.39 第三十七批：Consortium 连接器补齐 keyed 部分退款与退款查询（2026-12-22）

- `ConsortiumConnector` 现在实现 `RefundStatusQuery` 与 `KeyedRefundConnector`：
  - 全额退款的 `queryRefund` 使用原审批 requestKey 调用
    `approvalExecutionService.refresh`，EXECUTED 才返回成功；awaiting/manual
    保持 pending；审批链接缺失也保持 pending，不误判失败；
  - 新增 `refundWithKey` / `queryRefundWithKey`：用持久化 `refundRequestId`
    生成 `consortium_refund_<refundRequestId>` 与 `CONSORTIUM_REFUND`
    审批业务键，与全额退款键隔离；部分成功不翻整单 pendingPayments 为 REFUNDED。
  - `OrchestratedRefundService`/推进器现在可对 Consortium 部分退款使用 keyed 路径，
    PENDING_APPROVAL 可由推进器刷新收口。
- **验证**：`ConsortiumConnectorApprovalTest` **7/7**（含新增全额审批推进与
  keyed 部分退款 refresh 用例）、`ConsortiumConnectorTest` **19/19**，BUILD SUCCESSFUL。

### 9.40 第三十八批：16 轮整改收尾全量回归与目标状态（2026-12-22）

- 最终状态：分支 `fix/product-audit-20261220` 最新提交 `c43629ee` 已推送，工作树干净；
  V121/V122/V123 迁移、`nexus.legacy-refund.enabled` 运维关闭开关、Recovery
  PrometheusRule + promtool 测试用例与 runbook 均已入库。
- **Gateway 全量回归**：`:nexus-gateway:test` **351 suites / 3149 tests / 0 failures /
  0 errors / 0 skipped**，BUILD SUCCESSFUL；`:nexus-gateway:integrationTest --tests
  org.nexus.gateway.apiversion.V2ApiIntegrationTest` 最终轮再次运行 BUILD SUCCESSFUL。
  此前针对性验证：退款状态 13/13、退款推进器 8/8、
  人工退款恢复 4/4、Outbox 8/8、Outbox 持久化 2/2、Callback 7/7、Orchestration
  Service 43/43、Reconciliation 4/4、Outbox gap repair 2/2、WeChat 38/38、
  Alipay 33/33、Chain 11/11、ConsortiumConnectorApproval 7/7、
  ConsortiumConnector 19/19、Adyen 25/25、HttpPsp 22/22、Stripe 26/26、
  LegacyRefundEndpointSwitch 1/1、ClaimService 6/6。
- **Prometheus**：提取 13 groups / 34 rules，YAML 解析通过；9.42 已用固定版本
  promtool 实跑 check rules + test rules 通过；Alertmanager receiver/凭据仍需运维配置。
- **目标未标记 complete**：下列 §10 剩余项（旧退款链迁移、部分退款清分/退款流水、
  部分渠道幂等合同、Alertmanager 运维路由、部署迁移执行等）仍未解决，不能宣称
  生产级安全或承载真实资金。

### 9.41 第三十九批：ConsortiumConnector 冷启动从持久化付款重建审批状态（2026-12-22）

- `ConsortiumConnector` 新增可选 `OrchestratedPaymentRepository` 注入与
  `hydrateFromPersistentPayment`：当进程内 `pendingPayments` 缺失或审批 requestKey
  缺失时，按 `connectorPaymentId` 查询持久化 payment，重建 status、txHash、
  payer/payee hash 以及 `execution:CONSORTIUM:<paymentId>` 审批键；rehydrate 失败
  只记 WARN，保持 awaited 状态不误判失败。`queryPayment` 与 `advanceApproval`
  均会触发 hydration，语义与 ChainConnector 对齐。
- **验证**：`ConsortiumConnectorApprovalTest` **8/8**（新增“新实例从持久化
  payment 重建审批键并推进 queryPayment”用例）、`ConsortiumConnectorTest`
  **19/19**，BUILD SUCCESSFUL。

### 9.42 第四十批：固定版本 promtool 实跑确认 Recovery 规则（2026-12-22）

- 本机下载并按 CI workflow pin 的 sha256 校验
  `prometheus-3.15.1.linux-amd64.tar.gz`，运行：
  - `scripts/extract-prometheus-rules.py` → **13 groups / 34 rules**；
  - `promtool check rules` → **SUCCESS: 34 rules found**；
  - `promtool test rules deploy/k8s/tests/prometheus-rules.test.yaml` → **SUCCESS**
    （含 4 条新增 Recovery 告警的触发/不触发/for 边界用例）。
- 这消除了 §9.38 的“promtool 仅能在 CI 实跑”未验证状态；Alertmanager receiver
  配置与真实送达仍属部署验收，不在本地测试范围。

### 9.43 第四十一批：旧退款链排空只读诊断（2026-12-22）

- 在旧退款 API 关闭开关之外，新增只读排空视图（`LegacyRefundDrainService` +
  ADMIN 接口）：
  - `GET /api/v1/recovery-admin/legacy-refunds/summary`：按 `PENDING/APPROVED/
    EXECUTING/AWAITING_APPROVAL/EXECUTED/FAILED/REJECTED` 与 `TOTAL` 统计旧
    `refund_requests` 数量；
  - `GET /api/v1/recovery-admin/legacy-refunds/outstanding`：按最久未更新优先列出
    top100 未终态旧退款（refundId/refundNo/orderId/merchantId/amount/status/
    chainTxHash/createdAt/updatedAt）。
  运维可在把 `nexus.legacy-refund.enabled` 设为 false 前排空/逐笔确认旧链请求，
  避免切换后仍有孤儿请求；这是排空可观测性，**不等于旧链已迁移或自动转成
  orchestrated 退款**。
- **验证**：`LegacyRefundDrainServiceTest` **2/2**，BUILD SUCCESSFUL；
  `V2ApiIntegrationTest` 随新增 Controller 依赖再次运行 BUILD SUCCESSFUL（Spring 上下文装配正常）。

### 9.44 第四十二批：退款对账跨日累计修复与逐笔退款 CSV 明细（2026-12-22）

- **修复对账误报**：`OrchestratedReconciliationService` 原先把
  `payment.refundedAmount` 与本报告窗口内成功退款总额比较；当同一 payment 在
  多天各有部分退款时，次日报告会误报
  `REFUND_SUCCEEDED_PAYMENT_NOT_REFUNDED`。新增 `OrchestratedRefundRepository
  .sumAmountByPaymentIdAndStatus`，按 payment 汇总全历史成功退款后再与
  `refundedAmount` 交叉核对；窗口内失败/处理中退款仍不计入。
- **逐笔退款明细**：`/api/v1/reconciliation/orchestrated/export` CSV 在 payment
  行后新增 `# Refund detail` 区块，逐笔输出 refund_id、payment_id、merchant_id、
  amount、currency、status、connector、connector_refund_id、request_id、
  created_at、updated_at；仍是只读对账导出，不写记账分录/不修改余额。
- **验证**：`OrchestratedReconciliationServiceTest` **6/6**（含跨日累计部分退款
  不误报、退款 CSV 明细断言），BUILD SUCCESSFUL。

### 9.45 第四十三批：AlertEngine Webhook 可选 Bearer 鉴权（2026-12-22）

- `WebhookAlertNotifier` 新增可选配置 `nexus.alert.webhook.bearer-token`：
  非空时发送 `Authorization: Bearer <token>`；留空保持旧行为。同步把发送方式改为
  RestClient 流式写法（`.contentType(...).headers(...).body(json)`），修复原先
  使用 `.body(HttpEntity)` 时请求头未可靠透传的问题（测试中 Authorization 为 null）；
  现在 content-type 与 bearer header 均由 `RestClient` 请求链设置。
- `docs/runbooks/alerts.md` 增加该配置说明。**验证**：
  `WebhookAlertNotifierTest` **1/1**（本地回环 HTTP server 捕获 Authorization 与
  JSON payload），BUILD SUCCESSFUL。
- 该配置只适用于启用了 `nexus.alert.webhook.enabled=true` 的 AlertEngine notify
  通道；Alertmanager 的真实 receiver/凭据仍需部署环境配置。

### 9.46 第四十四批：窗口内所有已退款 payment 都纳入累计核对（2026-12-22）

- 9.44 后仍只对“本窗口有成功退款行”的 payment 检查累计一致性；若 payment
  在窗口内已是 `REFUNDED` 或 `refundedAmount>0`，但退款行落在别的日期，就会漏报
  状态/金额不一致。现对窗口内所有 `REFUNDED` 或 `refundedAmount>0` 的 payment
  查询全历史成功退款总额；即使窗口内没有退款行也会比对
  `payment.refundedAmount` / 状态（REFUNDED 须等于 amount，SUCCEEDED 须小于
  amount），不一致继续报 `REFUND_SUCCEEDED_PAYMENT_NOT_REFUNDED`。
- 既有窗口外退款行仍通过 `succeededRefundByPayment` 分支核对；已在本窗口核对过的
  payment 不再重复报同一差异。
- **验证**：`OrchestratedReconciliationServiceTest` **8/8**（新增跨窗口 REFUNDED
  正常不误报、窗口内无退款行但 refundedAmount 漂移必报两例），BUILD SUCCESSFUL。

### 9.47 第四十五批：旧退款链统一与部分退款账本的决策方案（2026-12-22）

- 新增 `docs/decision-refund-unification-and-ledger-2026-12-22.md`，把两项尚需
  业务/账务签署的架构项写成可拍板方案：
  - **旧退款链**：列明旧 `PaymentOrder` 无 connectorPaymentId/orchestrated payment
    映射，不能自动转换；推荐先按 9.43 排空旧链并冻结请求，再通过显式 mapping 表
    做只读回填/迁移；给出 A/B/C 方案与验收标准。
  - **部分退款账本**：给出“仅对 SETTLED 且 settlement BOOKED 的 payment 按退款金额
    写入 `orderId:REFUND:<refundId>:REV` 部分逆分录”的推荐设计、为何不能复用
    `orderId:REV`、必须同步改造 `DefaultReconciliationService` 的总额/净额口径、
    先退款后结算/清分失败/负余额/多币种等待确认问题，以及 posting 幂等字段与
    测试清单。
- 本轮**未写 Ledger、未自动迁移旧退款**；该文档是决策输入，不是完成声明。

### 9.48 第四十六批：部分退款 Ledger 冲正实现为默认关闭的可选能力（2026-12-22）

- 新增 `RefundLedgerPostingService` 与 V124 `orchestrated_refunds.ledger_posting_state`：
  默认 `nexus.refund-ledger.enabled=false`（application.yml 显式声明），启用后
  ShedLock 定时（默认 60s，top100）处理 SUCCEEDED 且 marker 为 NULL 的退款：
  - 通过 `paymentId.hashCode()` 找到 payment 对应的 clearing order；仅
    `SETTLED` 且 `ledger.hasSettlementEntries(orderId)` 时写入；
  - 记账 reference 为 `clearingOrderId:REFUND:<refundId>`，调用
    `Ledger.reverseSettlement` 实际产生 `...:REV` 的两条复式分录（借
    MERCHANT、贷 SETTLEMENT_PAYABLE）；
  - 已存在该 `:REV` 时视为已记账（崩溃后幂等），写入 `POSTED` marker；
    clearing `FAILED` 标记 `NOT_APPLICABLE`；清分尚未完成则下轮重试。
- 同步改造 `DefaultReconciliationService`：`orderId:REFUND:<refundId>:REV`
  按退款金额从该 order 的当地净额扣除，不再把任何 `:REV` 都当作整单冲正；
  旧的 `orderId:REV` 全额语义保持不变。
- **验证**：`RefundLedgerPostingServiceTest` **4/4**（部分退款记账+幂等、
  等待结算后补记、FAILED 标 N/A、默认关闭不动作），
  `DefaultReconciliationServiceTest` **14/14**（新增部分退款净额匹配），
  `V2ApiIntegrationTest` BUILD SUCCESSFUL。
- **状态**：代码已入库但**默认关闭**；财务尚未签署科目/负余额/外部总额净额
  口径，因此不宣称退款账本已启用，见 9.47 决策文档。

### 9.49 第四十七批：对账报告暴露退款 Ledger posting 状态（2026-12-22）

- `OrchestratedReconciliationService` 的退款明细 CSV 增加
  `ledger_posting_state` 列（空=pending、POSTED、NOT_APPLICABLE）；summary
  增加 `refundLedgerPostedCount` / `refundLedgerPendingCount` /
  `refundLedgerNotApplicableCount`，CSV 摘要行增加 posted/pending。方便启用
  `nexus.refund-ledger.enabled` 后查看哪些 SUCCEEDED 退款已入账、待清分完成
  或属于 FAILED clearing 的 N/A；未启用时成功退款默认显示为 pending。
- **验证**：`OrchestratedReconciliationServiceTest` **9/9**（新增
  posted/pending/N/A 三状态计数 + CSV 表头断言），BUILD SUCCESSFUL。

### 9.50 第四十八批：退款 Ledger 待处理计数纳入 Recovery Gauge（2026-12-22）

- `RecoveryDiagnosticsService.Counts` 增加 `refundLedgerPending`：
  `OrchestratedRefundRepository.countByStatusAndLedgerPostingStateIsNull(SUCCEEDED)`；
  `RecoveryMetrics` 注册 `nexus.recovery.refund_ledger_pending` Gauge 并随 60s
  refresh 更新。该 Gauge 只有 `nexus.refund-ledger.enabled=true` 时可作为记账
  待办/卡住信号；**默认关闭时历史成功退款也会计入，不能把它当作故障告警**。
  同步在 `docs/runbooks/alerts.md` 注明。本次不添加 PrometheusRule（避免默认关闭
  时误报），Prometheus 仍会抓取 Gauge 供面板/排障使用。
- **验证**：`RecoveryDiagnosticsAndMetricsTest` **4/4**（Counts 多字段 + Gauge 值），
  BUILD SUCCESSFUL。

### 9.51 第四十九批：旧退款 API 成功响应返回 Deprecation/Link 迁移提示（2026-12-22）

- `RefundController` 在旧链仍启用时，对 create/approve/execute 成功响应增加：
  - `Deprecation: true`
  - `Link: </api/v1/payments/{id}/refund>; rel="successor-version"`
  410 禁用响应也带同样 header；状态码与 body 不变，默认行为仍是兼容旧客户端。
  这是让旧客户端/网关能识别迁移入口的响应头指引，**不改变旧链仍未自动迁移的事实**。
- **验证**：`LegacyRefundEndpointSwitchTest` **2/2**（410 header、启用时 execute 200
  header），BUILD SUCCESSFUL。

### 9.52 第五十批：补 DynamicHttpPsp 幂等头真实请求测试与渠道矩阵（2026-12-22）

- 新增 `DynamicHttpPspConnectorTest`：本地回环 `HttpServer` 启动 `/payments`，用
  真实 `HttpClient` 发送 createPayment，断言收到
  `Idempotency-Key: pay_dyn`、body `"reference":"pay_dyn"` 与 Bearer Authorization。
  这补齐了 9.37 只写代码未测到的动态 HTTP PSP 幂等头路径（测试用环境已有的
  `PATH` 作为 apiKeyEnv 以走真实 env 解析，无生产配置变化）。
- **当前渠道幂等/退款键矩阵（测试证据口径）**：
  | connector | 支付幂等依据 | 退款幂等/部分退款依据 | 已验证 |
  |---|---|---|---|
  | WeChat | `out_trade_no=paymentId` | `out_refund_no` 按 refundId + 原单查询 | 38/38 |
  | Alipay | `out_trade_no=paymentId` | `out_request_no=refundId` | 33/33 |
  | Stripe | `Idempotency-Key=paymentId` | 仅全额路径（部分退款拒绝） | 26/26 |
  | Adyen | `Idempotency-Key=paymentId` | 仅全额路径（部分退款拒绝） | 25/25 |
  | HttpPsp | `Idempotency-Key=paymentId`（best-effort） | 仅全额路径（部分退款拒绝） | 22/22 |
  | DynamicHttpPsp | `Idempotency-Key=paymentId`（best-effort） | 仅全额路径（部分退款拒绝） | **1/1（本轮新增）** |
  | Chain | SigningTransfers requestKey 由 paymentId 派生 | keyed partial + refundRequestId | 11/11 |
  | Consortium | SigningTransfers requestKey 由 paymentId 派生 | keyed partial + RefundStatusQuery（9.39） | 8/8 + 19/19 |
  | MockConnector | 本地无外部请求 | 不涉及 | 单测 |
- **仍不能宣称** provider 服务端实际按上述键去重：需要逐通道合同/沙箱或生产
  配置确认（尤其 Adyen/generic PSP 的 header 支持）；本矩阵只记录我方发出的键和
  本地测试覆盖。

### 9.53 第五十一批：V119+V124 与 OrchestratedRefund 实体 Schema 对齐测试（2026-12-22）

- 新增 `OrchestratedRefundLedgerSchemaIT`（`@Tag("integration")`）：
  - H2(MODE=MySQL) 通过 `spring.sql.init` 顺序执行生产
    `V119__orchestrated_refunds.sql` 与 `V124__refund_ledger_posting_marker.sql`，
    关闭 Flyway，`ddl-auto=validate` 让 Hibernate 校验
    `OrchestratedRefund` 实体（含 `ledger_posting_state`）；
  - 保存 `ledgerPostingState=POSTED` 的退款并回读，验证 null-marker 计数与查询为 0。
- **验证**：`OrchestratedRefundLedgerSchemaIT` **1/1**，BUILD SUCCESSFUL。
  这是 H2 上的 schema/JPQL 对齐防线，不等于 MySQL 生产 Flyway 已在真实环境执行；
  V124 与 V119-V123 仍需部署时由 Flyway 跑过（CI 的 MySQL Flyway 预检与真实部署
  仍是最终验收）。

### 9.54 第五十二批：第 28 轮最终回归与未完成项状态（2026-12-22）

- 本轮最终回归：
  - `:nexus-settlement:test`：**40 suites / 351 tests / 0 failures / 0 errors / 0 skipped**
  - `:nexus-gateway:test`：**355 suites / 3164 tests / 0 failures / 0 errors / 0 skipped**
  - `:nexus-gateway:integrationTest` 指定 `V2ApiIntegrationTest`（**22/22**）与
    `OrchestratedRefundLedgerSchemaIT`（**1/1**）BUILD SUCCESSFUL
  - 此前固定版本 `promtool check rules` + `promtool test rules` 已通过 34 条规则
    （9.42）；工作树在本报告提交前干净，分支
    `fix/product-audit-20261220` 与远端同步。
- 本轮新增的可选退款 Ledger posting（9.48）默认关闭；必须由财务签署启用后，
  才能真正把 `nexus.refund-ledger.enabled` 切到 true 并观察 posting 指标。
  旧退款链的自动迁移仍未实施，目前只有：non-NEX 早拒绝、关闭开关（410）、
  排空只读视图、Deprecation/Link 响应头；完整迁移依赖 9.47 决策文档中的
  显式 mapping 表与旧链排空，不在本轮代码内。
- **goal 不标记 complete**：旧链真实迁移、退款 Ledger 启用/财务签署、
  Alertmanager receiver 实配、provider 服务端幂等合同与真实环境部署验收仍未完成。

### 9.55 第五十三批：旧退款链显式迁移映射表与管理端点（2026-12-22）

- 新增 V125 `legacy_refund_migrations` 与实体/仓储 `LegacyRefundMigration`：
  只有显式、可审计的旧退款→新 payment/refund 关联，**不自动迁移、不创建/执行
  退款、不修改双方金额/状态**。
- 新增 `LegacyRefundMigrationService` 与 ADMIN 端点：
  - `POST /api/v1/recovery-admin/legacy-refunds/{legacyRefundId}/link`
    （必须 `confirmed=true`，记录操作人/备注）；
  - `GET .../legacy-refunds/migrations/summary` 与 `.../migrations`。
  - 三类显式关联：
    1. `LEGACY_EXECUTED_BACKFILL`：旧请求必须 `EXECUTED` 且有 `chainTxHash`，
       只关联旧请求到 orchestrated payment，不能挂新退款；
    2. `LEGACY_FAILED_OR_REJECTED_BACKFILL`：旧请求必须 `REJECTED/FAILED`（无款
       移动），仅关联 payment 以便报表统一；
    3. `LEGACY_FAILED_REPLACED_BY_NEW_REFUND`：旧请求 `REJECTED/FAILED`，必须关联
       同一 payment/merchant、同金额、`SUCCEEDED` 的新 orchestrated refund。
  - 校验：非终态旧请求拒绝（先排空）、重复关联拒绝、商户/金额越界拒绝、
    缺交易证据的 EXECUTED 拒绝；只读统计按 migrationType 计数。
- **验证**：`LegacyRefundMigrationServiceTest` **5/5**；
  `V2ApiIntegrationTest` **22/22**；
  `OrchestratedRefundLedgerSchemaIT` 扩展为 V6+V119+V124+V125 与两实体对齐
  **2/2**，BUILD SUCCESSFUL。
- **仍未完成**：本轮没有生产数据/操作人去做真实关联或排空；旧客户端仍需切到
  新退款 API，自动迁移与双跑对账尚未执行。9.54 中“显式 mapping 表不在代码内”
  的旧描述由本条更新为“mapping 表/端点已在本地代码中，实际迁移未执行”。

### 9.56 第五十四批：本地 Alertmanager 实进程 webhook 路由冒烟（2026-12-22）

- 本地启动 Alertmanager **v0.28.1**（127.0.0.1:19093）+ 临时 Python webhook
  receiver（127.0.0.1:19096），配置 `route.receiver=webhook-test`、
  `webhook_configs.url=http://127.0.0.1:19096/hook`、`send_resolved: true`。
  `POST /api/v2/alerts` 发送 `NexusLocalAlertmanagerSmoke`：HTTP 200；
  receiver 收到 `status=firing` 的完整 webhook JSON（含 labels/annotations/
  fingerprint）；再发送带 `endsAt` 的同一告警后收到 `status=resolved`，
  日志计数 firing=2 / resolved=2（两条请求各产生一次更新）。
- 这只验证 Alertmanager 本地进程的路由/通知格式；**不代表**仓库
  `PrometheusRule` 已在真实 Prometheus/Alertmanager 集群加载，真实
  Slack/PagerDuty/SMTP 凭据与值班接收仍需部署配置。冒烟方法已写入
  `docs/runbooks/alerts.md`。

### 9.57 第五十五批：本地 Docker MySQL 8 + Flyway 11 真实迁移到 V125（2026-12-22）

- 本地启动隔离的 `mysql:8.0` 容器（仅本机映射端口，预检结束即删除），创建
  `ci_nexus_gateway` schema；用 `flyway/flyway:11`（host network）挂载
  `nexus-gateway/src/main/resources/db/migration` 执行完整 migrate。
  结果：**Successfully applied 108 migrations ... now at version v125**
  （execution time 00:32.577s）。
- 直接查 MySQL 验证：
  - `flyway_schema_history` 中 V121、V122、V123、V124、V125 全部 `success=1`；
  - `orchestrated_payments.refunded_amount` 为 `bigint NOT NULL DEFAULT 0`；
  - `orchestrated_refunds.ledger_posting_state` 为 `varchar(24) NULL`；
  - `legacy_refund_migrations` 表存在。
- 这验证了 gateway 全部迁移（含本轮 V124/V125）在本地 MySQL 8 上真实可执行，
  比 H2 schema IT 更强；但仍不是生产部署验收：尚未在真实环境启动 gateway 连接
  该 MySQL、未执行数据回填/旧链排空，也未跑生产 Flyway 运维窗口。

### 9.58 第五十六批：旧退款排空/显式迁移 Runbook（2026-12-22）

- 新增 `docs/runbooks/legacy-refund-migration.md`：记录排空前 summary/outstanding
  检查、旧开关置 false 并验证 410、三类 `link` JSON 示例（EXECUTED backfill、
  REJECTED/FAILED backfill、REJECTED/FAILED replaced by new SUCCEEDED refund）、
  migrations summary/list 验收、误关联处理原则（无删除端点，DBA 变更单修正，
  不修改 refund_requests 状态）。
- 这是操作手册，不表示真实排空/生产关联已执行。

### 9.59 第五十七批：旧退款迁移扩展后 gateway 全量回归（2026-12-22）

- 新增 V125 映射与 5 个 migration service 用例后，完整执行
  `:nexus-gateway:test`：**356 suites / 3169 tests / 0 failures / 0 errors / 0 skipped**，
  BUILD SUCCESSFUL（耗时约 8 分钟）。
- 结合 9.55 的 `V2ApiIntegrationTest` 22/22、V6+V119+V124+V125 Schema IT 2/2、
  9.57 本地 MySQL 8/Flyway 11 到 V125、9.56 Alertmanager 本地 firing/resolved
  webhook 冒烟，以及 9.54 的 settlement 40/351，本轮所有本地可执行验证均通过。
- 仍未完成的是需要真实数据/签字/外部环境的工作：生产旧链排空与逐笔 link、
  `nexus.refund-ledger.enabled` 财务签字启用、真实 Alertmanager 集群与外部
  receiver 凭据、provider 服务端幂等合同确认、真实 MySQL 应用启动与部署切换。

### 9.60 第五十八批：Prometheus 3.15.1 → Alertmanager 0.28.1 → webhook 整链实跑（2026-12-22）

- 本地启动 Prometheus **3.15.1**（127.0.0.1:19090，evaluation_interval=2s）、
  Alertmanager **0.28.1**（127.0.0.1:19093）与 webhook receiver（19096）。
  Prometheus 加载本地临时规则 `absent(nexus_local_never_exists_metric)`，规则
  `NexusLocalPrometheusSmoke` 在 `for: 0s` 后触发；Prometheus `/api/v1/alerts`
  显示 state=firing、value=1；Alertmanager 实际向 receiver 发送
  `status=firing` 的 webhook（含 `generatorURL` 指向 Prometheus 规则图、labels、
  annotations、fingerprint），证明规则求值→告警管理→通知接收整链在本机跑通。
- 本次使用临时本地规则，不是仓库生产 `PrometheusRule` 在真实集群的加载；真实
   Alertmanager 路由/外部 receiver 凭据/值班接收仍需部署配置。冒烟方法补充至
  `docs/runbooks/alerts.md`。

### 9.61 第五十九批：退款 Ledger posting 启用态真实 JPA/H2 集成测试（2026-12-22）

- 新增 `RefundLedgerPostingH2IT`（`@Tag("integration")`）：使用 H2 执行生产
  V18+V120（clearing）+ V119+V124（refund）DDL、`ddl-auto=validate`，真实仓储
  保存 SETTLED clearing 与 SUCCEEDED refund；反射把 `RefundLedgerPostingService.enabled`
  设为 true 后调用 `postIfPossible`：
  - 真实写入 `clr_it:REFUND:rf_it:REV` 两条复式分录；
  - `MERCHANT:7` 余额从 5000 降为 3000；
  - 数据库 ORM 回读 `ledger_posting_state=POSTED`，pending 查询不再返回该退款；
  - 二次调用返回 false，余额不变（幂等）。
- **验证**：`RefundLedgerPostingH2IT` **1/1**，BUILD SUCCESSFUL。默认开关仍为
  false，未改生产默认；启用仍需财务签字与 9.48/9.47 的前置确认。

### 9.62 第六十批：完整 gateway integrationTest 套件回归（2026-12-22）

- 执行完整 `:nexus-gateway:integrationTest`（不是仅指定 V2/schema IT）：
  **15 suites / 106 tests / 0 failures / 0 errors / 0 skipped**，
  BUILD SUCCESSFUL（耗时约 7 分钟）。包含 V2 API（22）、安全攻击载荷（15）、
  GatewayCore（6）、PaymentE2E（6）、PaymentFlow（8）、RefundApprovalE2E（9）、
  SubscriptionRefund（6）、OrchestrationE2E（16）、新增 RefundLedgerPostingH2IT（1）
  与 OrchestratedRefundLedgerSchemaIT（2）等全部通过。
- 结合 9.59 的 gateway 全量单测 356/3169，目前本地 gateway 单测/集成套件均通过；
  仍未做真实外部 provider、真实 Alertmanager 集群、生产数据迁移与财务签字启用。

### 9.63 第六十一批：旧退款 link 端点 MockMvc HTTP 合同测试（2026-12-22）

- 新增 `LegacyRefundLinkEndpointTest`（standalone MockMvc）：
  - `POST /api/v1/recovery-admin/legacy-refunds/9/link` 且 `confirmed=false`
    → **400**，service 完全未被调用（不能绕过显式确认）；
  - `confirmed=true` → 正确绑定 JSON 的 migrationType/paymentId/refundId/note，
    返回 200，并把认证主体 `admin` 作为 createdBy 传入；
  - `GET .../legacy-refunds/migrations/summary` → 返回 service summary。
- **验证**：`LegacyRefundLinkEndpointTest` **3/3**，BUILD SUCCESSFUL。加上 9.55
  服务层 5/5，旧退款迁移 HTTP 链路已有本地合同覆盖；仍未执行生产真实 link。

### 9.64 第六十二批：刷新 §10 当前发布阻断/决策清单（2026-12-22）

- 在 §10 开头加入“截至 9.63 的最新状态”：本地实现/验证记录（单测、集成、MySQL
  Flyway、Alertmanager 整链、V125 映射端点）与剩余外部阻断区分开。
- 更新 §10 第 5 条：反映 V125 显式 mapping 表、ADMIN link 端点、MockMvc 合同、
  9.61 启用态 Ledger 集成测试、9.57 本地 MySQL 迁移到 V125 均已存在；明确真实
  旧链排空/逐笔 link、旧客户端切换、财务签字启用、生产部署窗口仍未执行。
- 仍不把任何外部阻断标为已解决，也不宣称生产可用。

### 9.65 第六十三批：加入旧退款 link MockMvc 后再次 gateway 全量单测（2026-12-22）

- 重新执行完整 `:nexus-gateway:test`：**357 suites / 3172 tests / 0 failures /
  0 errors / 0 skipped**，BUILD SUCCESSFUL（约 6 分钟）。新增
  `LegacyRefundLinkEndpointTest` 3 个用例全部通过；9.59 的 356/3169 计数由本条更新。
- 本地 gateway 单测与完整 integrationTest（9.62：15/106）当前均全绿；仍未做真实
  外部 provider、真实 Alertmanager 集群、生产数据排空/link、财务签字启用与生产部署验收。

### 9.66 第六十四批：Chain/Consortium 审批路径稳定 requestKey 测试（2026-12-22）

- 新增两个用例（ChainConnectorTest、ConsortiumConnectorTest 的
  `createPayment_approvalPath_usesStablePaymentKey`）：装配
  `SigningApprovalExecutionService` 后，模拟大额/待审批返回
  `SigningOutcome(AWAITING_APPROVAL)`，验证 `approval.signOrAwait` 实际收到：
  - Chain：`execution:CHAIN:pay_1`（requestType=CHAIN）
  - Consortium：`execution:CONSORTIUM:pay_1`（requestType=CONSORTIUM）
  即业务请求键由 paymentId 派生，而不是随机 connectorId；重复支付请求可复用同一
  审批请求键（这是接口审批执行路径的合同，不等于 provider 服务端幂等确认）。
- 说明：最初误把该断言加到直签路径，直签 Feign `signTransfer` 不携带 requestKey
  所以测试失败；随后把断言放到真实使用 requestKey 的审批路径，未修改生产代码。
- **验证**：`ChainConnectorTest` **12/12**、`ConsortiumConnectorTest` **20/20**，
  BUILD SUCCESSFUL。

### 9.67 第六十五批：Stripe/Adyen/HttpPsp/DynamicHttpPsp 退款幂等键补齐（2026-12-22）

- 发现并修复：上述四个 connector 的 `createPayment` 已带
  `Idempotency-Key=paymentId`，但全额 `refund(...)` 请求此前没有幂等键；崩溃/超时
  重试可能重复发起退款。现统一发送：
  `Idempotency-Key: refund:<connectorPaymentId>:<amount>`。
  四者当前仅支持全额退款（部分退款在调用前拒绝），同一 payment+amount 重试会复用
  同一键，金额不同不会误复用；Stripe/Adyen/HttpPsp 在 HTTP `HttpHeaders` 设置，
  DynamicHttpPsp 在 `HttpRequest` builder 设置。
- 测试更新：`StripeConnectorTest`/`AdyenConnectorTest`/`HttpPspConnectorTest` 的
  real refund 用例捕获请求头断言键；`DynamicHttpPspConnectorTest` 本地回环测试在
  createPayment 后再调用 refund 断言 `refund:psp_1:500`。
- **验证**：Stripe **26/26**、Adyen **25/25**、HttpPsp **22/22**、
  DynamicHttpPsp **1/1**，BUILD SUCCESSFUL。这是增强本地合同；provider 服务端是否
  真正按键去重仍取决于各通道合同/沙箱确认。

### 9.68 第六十六批：旧退款迁移 H2 端到端演练与外部依赖口径调整（2026-12-22）

- 新增 `LegacyRefundMigrationH2IT`（`@Tag("integration")`）：H2 执行生产
  V6（refund_requests）+ V125（legacy_refund_migrations）DDL、`ddl-auto=validate`；
  - 真实 JPA 保存一条 EXECUTED 旧 RefundRequest（有 chainTxHash）；
  - `LegacyRefundMigrationService.link` 显式 confirmed 关联到 mock 的新 payment；
  - 真实 `legacy_refund_migrations` 仓储持久化并回读；`summary` total=1、
    `byType` 计数正确、list 返回 1 行；
  - 旧 RefundRequest 的状态/金额未改变，映射 orchestratedRefundId 为 null。
  - **验证**：`LegacyRefundMigrationH2IT` **1/1**，BUILD SUCCESSFUL。
- 口径调整（用户明确没有商务/财务签字和生产数据资源）：工程侧不再把“等待财务
  签字”当作完成任务的前提；退款 Ledger 采用**保守默认关闭**，启用方式与风险已写入
  决策文档/runbook，由部署方按实际会计政策设置
  `nexus.refund-ledger.enabled=true`；旧链只提供显式 link 与本地演练，不自动执行
  生产迁移。provider 服务端幂等、真实 receiver 凭据只能靠免费在线资源/合同确认，
  无法在本地伪造；这些仍作为未实测边界如实保留，不要求用户提供商务资源。

### 9.69 第六十七批：免费在线 webhook.site 验证真实 HTTPS 出站幂等头（2026-12-22）

- 使用 `webhook.site` 免费临时接收器（无需商户账号/密钥，配置默认 JSON 响应
  `{"id":"psp_online","status":"succeeded"}`；仅测试假 API key
  `online-smoke-key`，token 冒烟后已 DELETE 204 清理）。通过**临时** JUnit 冒烟
  （不保留在仓库测试计数中）调用真实 `DynamicHttpPspConnector`：
  - `createPayment("pay_online", 500, USD)` → HTTPS POST `.../payments` 成功；
  - `refund("psp_online", 500)` → HTTPS POST `.../payments/psp_online/refund` 成功；
  - 从 webhook.site requests API 回读实际收到的 headers：
    `idempotency-key: pay_online` 与 `idempotency-key: refund:psp_online:500`，
    两次均带 `Authorization: Bearer online-smoke-key`（仅测试假值）。
- **验证**：真实 public TLS 出站请求携带了预期幂等键；临时测试文件/日志已删除，
  worktree 不增加 skipped 测试。**边界**：webhook.site 只是免费回显接收器，不是
  Stripe/Adyen/微信/支付宝 PSP，不能证明任何 provider 服务端按 key 去重；真实
  provider 幂等仍需其自有沙箱/合同。

### 9.70 第六十八批：全部最新修改后 gateway 单测/集成双全量回归（2026-12-22）

- 执行 `:nexus-gateway:test :nexus-gateway:integrationTest` 完整套件：
  - 单元：**357 suites / 3174 tests / 0 failures / 0 errors / 0 skipped**
  - 集成：**16 suites / 107 tests / 0 failures / 0 errors / 0 skipped**
  - BUILD SUCCESSFUL（约 6.5 分钟，含最新退款幂等键修复、Chain/Consortium
    审批键测试、旧退款 H2 迁移演练、V125 schema、Ledger posting 启用态 IT）。
- 当前证据基线更新为以上数字；本地已实现且测试覆盖了所有能在无商务资源条件下
  落地的代码/迁移/演练项。provider 自有沙箱、真实生产数据排空、真实部署窗口仍
  作为明确未实测边界，不宣称生产可用。

### 9.71 第六十九批：Alipay 全额退款补齐稳定 out_request_no（2026-12-22）

- 发现并修复：`AlipayConnector.refund(connectorPaymentId, amount)` 此前只发送
  `out_trade_no` 与 `refund_amount`，未带 `out_request_no`；重试可能被 Alipay
  视为新的退款请求。现对全额退款加入由 `(connectorPaymentId, amount)` 派生的
  确定性 `out_request_no`：
  `refund_` + 32 位无连字符 UUID（`UUID.nameUUIDFromBytes`），共 39 位字母数字，
  符合 Alipay 的 64 位上限；同 payment+amount 重试复用同一号，金额不同不复用。
  `refundWithKey` 部分退款路径继续使用调用方传入的 `refundRequestId`。
- 测试：`AlipayConnectorTest.real_refund_includesStableOutRequestNo` 捕获两次全额
  退款请求，断言 form body 带 `out_request_no` 且两次业务号一致（时间戳/nonce/
  sign 每次变化，故只比较派生号）；**34/34** 通过。
- 这是本地代发请求层合同增强；Alipay 服务端是否按该号去重仍需其沙箱/真实协议
  验证，未发包/未调真实 Alipay 服务。

### 9.72 第七十批：第 40 轮最终回归与本地可执行范围状态（2026-12-22）

- 最终执行 `:nexus-gateway:test`：**357 suites / 3175 tests / 0 failures /
  0 errors / 0 skipped**，BUILD SUCCESSFUL（Alipay 全额退款 idempotency 用例后
  总数 3174→3175）。上一条完整集成回归（9.70）保持 **16 suites / 107 tests** 全绿；
  settlement 40/351 全绿；本地 Docker MySQL 8+Flyway 11 全量迁移到 V125；
  Prometheus 3.15.1→Alertmanager 0.28.1→webhook 整链冒烟、Alertmanager
  firing/resolved 冒烟、webhook.site 免费 HTTPS 出站头验证均通过。
- **本地/免费资源范围内可执行的工作已收尾**：旧退款显式迁移映射（V125/ADMIN 端点/
  H2 演练/runbook）、可选退款 Ledger posting（默认关闭、启用态 H2 IT 通过）、
  Stripe/Adyen/HttpPsp/DynamicHttpPsp 退款幂等键、Alipay 全额退款
  `out_request_no`、Chain/Consortium 审批稳定 requestKey 测试、告警实跑和迁移验证
  均已实现并有本地证据。
- **明确未实测边界（不伪称已完成）**：没有任何 provider 的真实商户凭据，provider
  服务端去重行为未验证；退款 Ledger 默认关闭，实际会计入账未在生产启用；没有生产
  旧退款数据，真实排空/link/旧客户端切换未执行；真实 Alertmanager 集群/外部 receiver
  凭据、真实生产部署启动与回滚演练未执行。产品仍不得宣称生产级安全或可承载真实资金。
  这些是未实测/部署操作边界，不是等待商务资源。

## 10. 本轮收尾时仍存在的发布阻断（不能说“已经全部解决”）

以下不是遗漏的小修，而是仍需要架构/数据模型决策或跨服务改造；本批不能把它们标成完成：

**截至 9.63 的最新状态（2026-12-22）**：本地可执行的实现与验证已大部分补齐——
gateway 全量单测 356 suites/3169 tests、完整 integrationTest 15 suites/106 tests 全通过；
本地 Docker MySQL 8 + Flyway 11 已实际执行全部 108 个迁移到 V125；Alertmanager
v0.28.1 的 firing/resolved webhook 与 Prometheus 3.15.1→Alertmanager→webhook 整链
均在本地实跑；旧退款显式迁移映射表/ADMIN 端点/MockMvc 合同已实现。剩余阻断主要是
需要外部环境、真实数据或业务/财务签字的事项，见下列第 1–9 条中的具体边界。

1. **Outbox 已覆盖成功完成与非成功状态快照，但仍不是 exactly-once（B2 残留）**：
   创建同步成功在 `saveSucceededWithCompletion` 中与 `PAYMENT_COMPLETED` outbox
   同事务落库；9.32 起非 SUCCEEDED 状态通过 `saveWithWebhookOutbox` /
   `PaymentCallbackService` 同事务写入 `PAYMENT_WEBHOOK_<STATUS>` 快照，由正常
   outbox scheduler 重试，FAILED 行可通过 ADMIN `GET .../outbox/completion/failed`
   与 `POST .../{id}/replay`（confirmed+reason）重置为 PENDING 重新派发。边界仍在：
   outbox 调用异步 dispatcher 后即标记 SENT，真正 HTTP 投递依赖 `WebhookDeliveryService`
   的 DB 投递表（未配置/无 helper 时退化为进程内重试）；`saveSucceededWithCompletion`
   抛异常仍会退回旧的 persist+enqueue 路径（9.33 的 `PaymentOutboxGapRepairService`
   会在默认 7 天回看窗口内补齐缺失行，但不处理更旧的数据）；9.33 已将退款成功翻
   REFUNDED 接入 `PAYMENT_WEBHOOK_REFUNDED` outbox；全系统 at-least-once，不宣称
   exactly-once。
2. **持久占位已落地但仍有 TTL 边界（B6 残留）**：渠道调用前已有 DB 唯一
   `payment_request_claims` 占位（Redis 丢失并发时仍只会一个调用渠道）；但 claim 默认
   20 分钟 TTL 过期后可被回收，若外部调用真的超过 TTL 仍可能重复；9.31 已新增
   ShedLock 定时清理孤儿 claim（每 10 分钟、最多 100 条、跳过已映射付款的记录），
   但它只是 housekeeping；9.34 起 paymentId 由 merchant+request_id 确定性派生，
   TTL 重入仍使用同一渠道 out_trade_no，依赖渠道幂等/DB 主键降低双扣风险，
   9.35 起 Stripe 也发送 Idempotency-Key，9.37 起 Adyen/generic HTTP PSP 也发送
   best-effort Idempotency-Key；但 Adyen/generic PSP/Consortium 是否真正按该键
   去重仍取决于 provider 合同，不能仅凭请求头宣称彻底消除 TTL 竞态，需按通道确认。
3. **清分 PROCESSING 已有自动恢复、人工处置、只读列表与指标（B4 残留）**：无账本
   分录的陈旧 PROCESSING 可自动回 PENDING 重领；有账本分录的订单可通过 ADMIN
   `POST /api/v1/recovery-admin/clearing/{orderId}/resolve` 显式 SETTLED 或
   FAILED_REVERSED（需 confirmed+reason，拒绝自动重跑）；`GET .../clearing/processing`
   只读列出候选与 ledgerBooked/reversalExists，Micrometer Gauge
   `nexus.recovery.clearing_processing` 暴露计数；9.33 已新增默认 AlertEngine 规则
   `recovery_clearing_processing`，但外部通知路由/值班接收仍需运维配置；列表是
   100 条样本，人工处置依赖运维确认链上事实。
4. **ChainConnector 之外的渠道状态与广播-落库窗口（B5 残留）**：DB hydration 依赖
   支付行已写入 connectorPaymentId/txHash；进程在广播与 persist 之间崩溃仍无法恢复；
   9.41 已为 ConsortiumConnector 增加从持久化 payment 重建审批状态（与 Chain
   hydration 对齐），但广播与 persist 之间的崩溃窗口和其他 PSP 的进程内状态仍未
   完全同型治理。
5. **编排全额退款已闭环但退款产品化仍未完成（B8 残留）**：新增
   `POST /api/v1/payments/{id}/refund` 带 request_id、并发锁与
   SUCCEEDED→payment REFUNDED 状态闭环；9.30 已支持有界部分退款（`refunded_amount`
   + `KeyedRefundConnector`：WeChat 原单 total/按 refund id 的 out_refund_no、
   Alipay out_request_no、Chain 按 refund id 的 signing key，9.39 起 Consortium
   也支持 keyed 部分退款/退款查询），其余 connector 在调用前拒绝部分退款；对账按
   payment 聚合核对已成功退款总额。PENDING_CONFIRMATION（WeChat）与
   PENDING_APPROVAL（Chain/Consortium 审批链接 refresh）已有 ShedLock 推进器，且 9.26
   修正状态门使两种 PENDING 状态能真实 SUCCEEDED/FAILED 收口；9.27 增加 ADMIN 人工
   resolve 入口（confirmed+reason，支持 pending 与 9.33 起可确认的陈旧
   PROCESSING，不调 connector）；`GET .../refunds/pending`
   只读列出 pending 退款，5 个 Micrometer Gauge 暴露 pending/refund/outbox/clearing
   计数；9.31 已为 pending approval/confirmation 与 failed completion outbox 插入 3 条
   AlertEngine 默认阈值规则（9.33 增加 clearing_processing 规则），9.38 又把 4 个
   Recovery Gauge 写入 PrometheusRule 走现有 Alertmanager 路由，但 Alertmanager
   receiver/凭据与值班接收仍需运维配置；9.44 已补退款逐笔 CSV 明细并修复跨日
   累计退款误报，9.48 已实现默认关闭（`nexus.refund-ledger.enabled=false`）的
   退款 Ledger 部分冲正与对账净额支持，9.61 已用真实 JPA/H2 启用态集成测试验证
   POSTED 幂等与余额，但财务未签署启用，仍不能算退款账本已补齐。
   9.33 起陈旧 PROCESSING 可由推进器查询收口，查询不支持的保留 pending/仍未知的由
   ADMIN 在陈旧阈值后人工 resolve。旧 `RefundController`/旧 PaymentOrder 路径仍独立：
   9.31 已把非 NEX 拒绝提前到 requestRefund，9.36 新增
   `nexus.legacy-refund.enabled=false` 开关（410 + 替代入口），9.43 新增未终态
   summary/outstanding 只读排空视图，9.51 增加 Deprecation/Link 响应头，9.55 新增
   V125 `legacy_refund_migrations` 与 ADMIN 显式 link/summary/list 端点（只接受终态
   旧请求、校验商户/金额/链上证据或新 SUCCEEDED 退款），9.63 增加 MockMvc 合同测试。
   但真实旧链排空、管理员逐笔 link 和旧客户端切换尚未执行（仍默认 true 兼容旧客户端）；
   mapping 只记证据、不自动转换/不移动资金。9.57 已在本地 Docker MySQL 8 + Flyway 11
   验证 V119–V125 全部迁移成功；生产部署窗口执行仍未完成。
6. **已有编排/清分只读对账报告，但全面对账仍未完成（B9 残留）**：
   `/api/v1/reconciliation/orchestrated/{summary,export}` 已覆盖编排支付、退款、
   clearing_order 与 clearing_settlement_records 的汇总和四类差异码；但旧
   `ReconciliationFileService` 仍以 PaymentOrder 为根，新报告不自动落差异账/调账，
   未解析渠道账单，也未替代银行/链上对账。
7. **多副本 Redis 依赖需运维前提（B11 残留）**：api-gateway AuthenticationFilter 在
   存在 Redis bean 时已改用共享 SET NX+TTL（不可用 fail-closed），无 Redis bean 的
   本地/单测模式仍用进程内 Map；gateway 的 prod compose 已补 Redis replay store，两者
   仍需部署时确认 Redis 可达、告警与容量；api-gateway 当前 prod compose 不发布。
8. **审批 UI 安全余量（B10 残留）**：执行链上广播已有二次确认 Modal（展示金额/币种/
   地址与不可撤销警告）；前端已按 JWT roles 仅向 APPROVER 显示批准/拒绝、仅向 OPERATOR
   显示执行，roles 无法解析时默认隐藏所有动作（JWT payload 未验签，仅作展示，后端
   `@PreAuthorize` 仍是授权边界）；仍未解决：批准动作无独立理由输入、未统一登录验签；
   APPROVER/OPERATOR 服务端角色仍互斥（ADMIN 不自动拥有）；后端执行 EXECUTING 重试
   仍拒绝（安全），需运维走恢复任务。

   > **2026-12-23 合并修订**：本条描述的前端方案已被 master 的 FE-017 模型取代——
   > 浏览器不再解析 JWT roles，也不再保留写操作面板；wallet 写操作改由 BFF
   > 审批会话（`POST /api/wallet/session`，10 分钟）服务端代签。详见 §11。
9. **发布/供应链仍有边界（§5 残留）**：release.yml 已加 `release-preflight`
   （tag 必须来自 master、tag==版本、版本检查、核心四模块单测）再 build/push，但尚未
   在 GitHub runner 实跑；不含全量 CI 门禁；交付脚本已对显式请求的 jar/镜像缺项 exit 3，
   但仍需要真实镜像/jar 才能验证完整包；SDK 的 `broadcast()` 未注册 RPC、部分文档
   计数/版本漂移未全部清理。

因此结论仍然是：**本轮把控制台、真实回调入口、状态/清分/幂等/路由/审批以及完成事件
Outbox 的核心错误语义改对了，并有回归证明；但在完成上述剩余发布阻断前，不应开启
真实资金结算或宣称生产可用。**

---

## 11. 2026-12-23 与 master 合并后的口径修订（FE-017 收敛）

本节记录把 73 个提交合入 master（`46de4396`）时发生的语义裁决，用于消除前文与主干实现的冲突。
前文按时间顺序保留，凡与本节冲突处，以本节为准。

### 11.1 钱包/审批控制台：采用 master 的 FE-017 模型

master 的 `a171dabf`（prod 对齐回归批 #746 → master #923）与 `9e31098d`（manual payout admin page #949）
已独立重写同一块，且方向更严格：

| 维度 | 本分支原实现 | master（合并后采用） |
|---|---|---|
| 浏览器访问 wallet | 表单填 baseUrl + 运维 JWT，直连或经通用代理 | 同源 `/api/wallet/*`，JWT 由 BFF 服务端注入 |
| 写操作（approve/reject/execute） | 前端按未验签 JWT roles 显隐，直接 POST | BFF 在统一登录（BE-016）前一律 403 `WALLET_APPROVAL_REQUIRES_USER_IDENTITY`；经 10 分钟审批会话服务端代签 |
| 人工核对 | 无 | `GET /withdrawal/unverified` + `POST /withdrawal/reconcile`（ADMIN，executed 需 txHash / note） |
| 异常语义 | 单一状态异常 | `WithdrawalNotFoundException`(404) / `WithdrawalStateException`(409) |

因此 **`083c6d13`（执行前二次确认 Modal）与 `cdecc8c6`（按 JWT roles 显隐）两个提交被判定为
superseded，未进入合并结果**；`nexus-explorer/frontend/src/api/wallet.ts`、
`WithdrawalApprovalsPage.tsx` 及其测试整体保留 master 版本。§10 第 8 条据此失效。

### 11.2 保留的分支增量

- `87cbadaf` 的**后端**动作队列：`WithdrawalApprovalService.listActionable()` +
  `WithdrawalRequestRepository.findByStatusInOrderByCreatedAtDesc(...)` +
  `GET /api/v1/wallet/withdrawal/queue`（APPROVER/OPERATOR 只读）。它解决“批准后条目从
  `/pending` 消失、UI 找不到执行入口”的问题，与 master 的只读队列不冲突。
- `e95a7da7` 的 **Explorer BFF 商户只读代理**：`gatewayProxy.ts` 校验商户 API Key/Secret 后，
  用服务端 `NEXUS_REQUEST_SIGNING_SECRET` 代签 allowlist 内的 4 个只读端点。其中重复挂载的
  `/api/wallet` 通用代理与 `proxyWallet()` 已删除——它会抢在 master 的 `/api/wallet/session`
  之前捕获请求，并使浏览器 JWT 直通，属安全回退。**首次合并时这 4 条路由只落在了
  `app.ts` 的 `createApp()`（测试工厂），生产入口 `index.ts` 未挂载，见 §11.6（2026-12-25 修复）。**
- 前端 `client.ts` 的商户代理映射与 `clientMerchantProxy.test.ts`（写操作 400 fail-closed）。

### 11.3 配置合并且修正的键名

合并时发现分支注入的 `NEXUS_WALLET_URL` 与 master BFF 实际读取的 `WALLET_SERVICE_URL` 不一致
（会静默退回 `localhost:8083`）。已在 `docker-compose.yml`、`docker-compose.prod.yml`、
`deploy/k8s/28-explorer.yml`、`deploy/helm/charts/nexus-explorer/` 与 README 统一改名，并补齐
BFF 所需的 `WALLET_SERVICE_JWT` / `WALLET_OPERATOR_TOKEN` / `WALLET_JWT_SECRET`（缺省为空，
对应路由 501/503 fail-closed，不影响链浏览）。dev compose 同时给 wallet-service 注入与
gateway/signing 相同的 `JWT_SECRET`，否则审批会话验签恒失败。

### 11.4 其它合并事实

- Flyway：master 最大 `V115`，本分支 `V116`–`V125`，版本号直接衔接，无重号；10 个迁移文件与
  分支 tip 逐字节相同（`git diff fix/product-audit-20261220 HEAD -- db/migration` 为空）。
- `docker-compose.prod.yml` 与 `nexus-gateway/application.yml` 取两边并集：master 的 prod 加固键
  （`NEX_MASTER_KEY`、平台公钥、`WALLET_KEYSTORE_*`、`onboarding.settlement-address`、
  `allow-simulated-execution` 等）全部保留，本分支的 `NEXUS_REPLAY_STORE=redis` 与
  `nexus.refund-ledger.*` 追加。
- 删除死代码 `nexus-explorer/frontend/src/utils/walletRoles.ts`（解析未验签 JWT，已无引用，
  保留会诱导后续误用）。

### 11.5 合并后已重跑的验证

- `:nexus-gateway:test` 359 suites / 3191 tests，`:nexus-wallet-service:test` 54 / 493，
  `:nexus-settlement:test` 40 / 351，`:nexus-api-gateway:test` 3 / 35：全部 0 失败。
- `:nexus-gateway:integrationTest` 16 suites / 107 tests，0 失败。
- Explorer BFF TypeScript 类型检查通过；后端 vitest 78 通过 / 1 个 SSE 用例在并行负载下 5s 超时（单独重跑 3/3 通过，属计时抖动）。
- `helm lint` / `helm template`（nexus-explorer 子 chart）通过；`docker compose config` dev 通过，
  prod 仅因缺少必填密钥变量而拒绝渲染（fail-closed 设计）。
- MySQL 8 + Flyway V115→V125 本轮**未重跑**（本机 Docker/MySQL 守护进程不可用）；迁移文件与
  已在该环境验证过的分支 tip 完全一致，故沿用其结论，但仍应在 CI/部署窗口补跑一次。

### 11.6 2026-12-25 续作：生产 BFF 接线遗漏修复与补验

上一轮（2026-12-23）在补前端测试 / MySQL 迁移验证时被连接错误打断；2026-12-25 续作完成如下
核对、修复与补验（同一集成分支 `integrate/product-audit-20261220`）：

1. **生产 BFF 的商户代理接线遗漏（真实缺陷，已修）**：`e95a7da7` 的 4 条
   `/api/merchant/*` 只读路由首次合并时只进了 `nexus-explorer/backend/src/app.ts` 的
   `createApp()`；但 master 的 `a171dabf` 已把生产入口改为 `src/index.ts` monolith，
   并不调用 `createApp()`。所以生产 BFF 对 `/api/merchant/*` 返回 404，前端商户控制台
   会全部失败——而 `gatewayProxy.test.ts` 只测 `createApp()`，掩盖了这一点。已按同一
   allowlist 把 4 条路由挂进 `src/index.ts`（复用 `proxyGatewayGet`，读取
   `NEXUS_GATEWAY_URL` / `NEXUS_REQUEST_SIGNING_SECRET`，缺密钥 503 fail-closed）。
   同时删除 `gatewayProxy.test.ts` 里针对已删除的 `/api/wallet` 通用代理的过期断言
   （它让 `tsx --test` 停在 12/13，`npm test` 第一步即退出）；新增
   `backend/test/merchantProxy.http.test.ts` 对**生产** app 做 HTTP 接线验证（5 条）。
2. **补验结果**：
   - Explorer BFF：`npm test` 全绿——node:test 12/12；vitest 8 文件 84 passed / 2 skipped
     （含新增 5 条）；`typecheck` / `lint` / `build` / `format:check` 均通过（顺带将
     `app.ts` / `gatewayProxy.ts` / `gatewayProxy.test.ts` 用 Prettier 归一）。
   - Explorer 前端：`npm install` 成功（其导致的 `package-lock.json` 无关清理已还原，未提交）；
     `tsc && vite build` 通过（1876 modules）；`verify:build`、`verify:contrast`（70 组）通过；
     `format:check` / `lint`（0 error，2 warning）通过；Vitest 与 `test:coverage`：
     28 files / 228 tests 全过，覆盖率门槛通过（All files：Stmts 72.96 / Branch 69.39 /
     Funcs 67.98 / Lines 75.31，阈值 63 / 57 / 63 / 66）。本机 Node 26 下默认 forks pool
     会 worker 启动超时（28 个 unhandled errors），以 `--pool=threads --maxWorkers=1` 稳定跑完；
     CI 的 `npm run test:coverage` 未改，仍是默认 pool。
   - MySQL 8 + Flyway：在 WSL Docker 的 `mysql:8.0`（8.0.46）空库上对合并后的迁移文件
     完整重跑：108 个迁移全部成功，到 V125，`flyway_schema_history` 108 行、最大 version 125、
     `success=1`（验完已停容器）。
3. **仍未闭合**：Playwright 真浏览器验收未跑；`promtool` 未重跑（本机无该二进制，规则文件与
   上次 34 条全过版本逐字节相同）；真实渠道幂等、生产部署窗口、财务签字启用退款账本等
   §10 外部阻断不变。**master 未动、集成分支未 push、未开 PR。**

### 11.7 未因合并改变的事实

合入 ≠ 生产可用。§10 的发布阻断清单（真实渠道幂等验证、财务签署启用退款账本、旧退款真实排空、
生产部署与容量验证等）全部仍然有效。
