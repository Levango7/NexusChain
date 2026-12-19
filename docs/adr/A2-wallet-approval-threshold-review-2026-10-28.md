# A2 开闸前置复核：wallet 多签阈值与审批人独立性配置记录

- 日期：2026-10-28
- 复核人：zcode（ADR-036 残余风险条款要求的开闸前置材料）
- 关联：ADR-036 §2.2（A2，master `212c1de8`）、设计稿 §6（残余风险）、
  板 20261028-0608（A2 立项认领）
- 结论：**A2 当前默认关闭；本文档是开闸（`NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED=true`）
  前必须存在的复核记录**。本记录核对了代码事实并逐项给出评估；审批人独立性一项
  已于 2026-10-29 由创始人确认（见 §4）；staging 观察已完成（见 §7），
  **但观察是在 §7.4 的 5 项缺陷修复之上做的——这五项修复已于 2026-10-29/30
  全部合入 master**（#329/#330/#331；2026-11-03 核对至 master `91212220`，证据见 §7.4 表），
  **「master 现状未含这些修复」的但书已失效，不再构成开闸阻塞**；开闸前置只剩
  部署侧动作（§5 条目 6/7）与 §7.5 ④ 的 3 副本观察窗。
- 修订：2026-10-29 补 §4 的创始人确认与 §5 检查单勾选（qoder CN 代录）。
- 修订：2026-10-29 补 §5 开闸阻断项「词表对齐」，并把 §7.5 观察项 ①②③ 标记为已解决
  （板 20261029-1053 三项裁决；①③ 由本次 wallet 修复落实，② 由 PR #333 落实）。
- 修订：2026-10-29 补 §7 staging 观察记录与 5 项缺陷（qoder CN）。
- 修订：2026-11-03 修订 §5 条目 5 与头部的过期但书：§7.4 五项修复已随 #329/#330/#331
  合入 master（核对至 `91212220`），「master 现状（未含这些修复）不可开闸」不再成立；
  本次为纯事实核对，不构成对条目 6/7 的勾选（勾选权仍在部署方）（zcode）。
- 修订：2026-11-04 勘正 §5 条目 6 伴生注的 staging 现状：#372（2026-10-31，创始人指示）
  已把 staging A2 观察开关整体关闭，「flag 开+公钥缺 ⇒ 每笔被拒」状态不复存在；
  补重开配方（extraEnv 两键同下，板 20261031-0310）（zcode）。

## 1. 复核对象：A2 之后一笔提现实际经过的闸门

A2 跳过的**只有 signing 侧大额审批**；wallet 侧业务闸门原样保留。开启 A2 后
一笔提现的完整闸门链：

```
requestWithdrawal（fail-closed）
  ① 地址白名单：isAddressWhitelisted(to) —— 不在名单直接抛错，不落单
  ② 业务多签（本记录 §2 的阈值）：N 名审批人 approve → APPROVED
  ③ [A2 开启时] 登记业务凭据 → signing 校验（哈希绑定载荷 + 一次性消费）→ 直接签名广播
  ③' [A2 关闭时] signing 大额审批（1~3 名签名人再次审批）→ executeApproved
```

即 **A2 的安全强度 = ①+② 的强度**（signing 侧人审被凭据替代）。这正是
ADR-036 §6 要求"与 wallet 多签阈值配置一同评审"的原因。

## 2. 阈值配置事实（master 代码核对，2026-10-28）

- 阈值为 `DefaultApprovalPolicy` 的**代码常量**，无 yml / helm / env 覆写
  （deploy 资产 grep 无命中）：

| 提现金额 | 所需审批人数 |
| --- | --- |
| ≤ 10,000 | 1 |
| ≤ 100,000 | 2 |
| > 100,000 | 3 |

- 计数口径：`approvedCount` 按 `withdrawal_approvers` 表**实际行数**统计
  （`countByRequestId`），非内存自增；
- 防重复审批：`existsByRequestIdAndApproverId` 应用层拦截 +
  数据库唯一约束 `uk_request_approver` 兜底——**同一 approverId 无法重复计数**。

**评估**：三档阈值与 signing 侧大额审批的同型分层一致，A2 开启后
"少一层审批"的缺口由业务层档位覆盖：大额（>10 万）仍需 3 人。
**未发现需要调阈值的理由**；若运营侧认为 1/2/3 档对 A2 形态偏松，
应调常量并同步本记录，而不是不开 A2。

## 3. 白名单与治理入口

- 白名单写入（add/remove）仅 `ROLE_ADMIN`（`WalletController /whitelist/add|remove`）；
  查询 ADMIN/OPERATOR；`DefaultApprovalPolicy` 与 `DefaultAddressWhitelistService`
  共用 `address_whitelist` 表（Phase 4 消重）；
- **平台地址禁配约束**（ADR-036 §2.1 / #261 教训）：白名单是**收款方**名单，
  与 `exempt-from-pubkeys` 无关；后者在本仓代码中从未实现（板 20261028-0450）。
  A2 不引入任何新配置面。

**评估**：收款白名单 fail-closed + ADMIN 独占写入，与 A2 组合无削弱。

## 4. 审批人独立性 —— 已由创始人确认（2026-10-29）

代码层能保证的是"**同一 approverId 不能重复计数**"（§2）。但代码**不能**保证
不同 approverId 背后是不同的自然人（如同一人持有两个账号）。此项无法用
单测或静态检查钉住，属于运营/组织事实，**必须由负责人（创始人）确认**：

> 提现审批人账号（approverId 的来源身份）是否由不同自然人持有？
> 尤其 3 人档的大额提现，3 个 approverId 是否对应 3 个人？

- **确认属实** ⇒ 在本文件补一行确认记录（日期 + 确认人），A2 开闸检查单即满足；
- **不属实**（存在一人多号）⇒ A2 保持关闭，先收紧 approver 账号治理。

### 确认记录

| 项 | 内容 |
| --- | --- |
| 日期 | 2026-10-29 |
| 确认人 | 仓库所有者 / 创始人（GitHub `Levango7`） |
| 结论 | **属实**：提现审批的 `approverId` 由不同自然人持有；3 人档大额提现的 3 个 `approverId` 对应 3 个人 |
| 性质 | 运营/组织事实的书面确认，非代码证据（代码侧仍只保证同一 `approverId` 不重复计数） |
| 代录 | qoder CN（经所有者当轮确认后记录，内容未经改写） |

## 5. 开闸检查单（全部满足才允许把 flag 置 true）

- [x] 阈值三档（1/2/3 人）核对无误，且与 signing 侧大额审批分层对齐（本文档 §2）
- [x] 防重复审批 + 唯一约束核实（本文档 §2）
- [x] 白名单 fail-closed、ADMIN 独占写入核实（本文档 §3）
- [x] **审批人独立性人工确认**（本文档 §4；2026-10-29 创始人确认属实，见 §4「确认记录」）
- [x] staging 先开：观察 signing `BUSINESS_APPROVAL` 审计事件
      （register/consumed/denial 分布）与 wallet 侧 A2 腿日志 ≥ 1 个完整周期
      —— 2026-10-29 在 kind staging 完成，数据见 §7。**注意口径**：本次观察是跑在
      §7.4 所列 5 项修复之上的本地构建上；**该但书已于 2026-11-03 失效**——§7.4
      五项修复已随 #329/#330/#331 全部合入 master（核对至 `91212220`），观察口径
      与 master 在这五项上一致。残余仅 §7.5 ④（3 副本 CAS/ShedLock 未验）。
- [ ] **词表对齐（§7.5 ③；2026-10-29 裁决为开闸阻断项，板 20261029-1053 决策三）**：
      wallet→signing 的 `fromPubkey`/`toPubkeyHash` 转换代码已随本次修复落地（收款地址
      经 base58 校验后转 40-hex pubkeyHash；A2 开启时发起方必须是 pubkey）。
      **开闸前部署环境必须下发 `nexus.wallet.platform-pubkey`**（镜像 gateway 侧
      `nexus.exchange-wallet.platform-pubkey` 的口径）；留空时 A2 开启状态下的提现会被
      fail-closed 拒绝（原因明写 not configured）。此项须由部署方确认配置就位后方可勾选。
      **伴生记录（2026-10-30，zcode 收口 qoder 板 20261030-0112 复核点 B）**：上述
      「必须下发」已从人肉核升级为 **CI 渲染门禁**——`.github/workflows/k8s-sync-check.yml`
      新增「A2 开闸配置门禁」步：凡 `NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED=true` 的
      覆盖层渲染，必须带非空 `NEX_WALLET_PLATFORM_PUBKEY`（env 路径，即子 chart
      `extraEnv`）。**prod 侧为硬断言**（开 prod A2 而漏公钥 ⇒ CI 红）；**staging 侧
      当前为软告警**（不阻断）。
      **⚠️ staging 现状勘正（2026-11-04）**：上文「staging flag 已开启、公钥未下发、
      提现腿每笔被拒」的状态描述**已失效**——2026-10-31 经创始人指示，staging 的 A2
      观察开关已被 **#372 整体关闭**（flag=false，见 `deploy/helm/values-staging.yaml`
      注释块），staging 此后走 legacy 路径，**不再处于 fail-closed 每笔被拒状态**；
      门禁 staging 软告警步在 flag 关闭时显示绿（「flag 未开启」）。**重开配方**（板
      20261031-0310）：`values-staging` 的 wallet `extraEnv` **同时**下发
      `NEX_WALLET_PLATFORM_PUBKEY` 与 `NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED: "true"`
      ——届时该步的硬断言生效（有 flag 无公钥即红），可去掉 `continue-on-error`
      升级为阻断。⚠️ 本伴生项**不构成**对本检查单条目的勾选：勾选权仍在部署方（须由其确认
      真实公钥值已在目标环境就位；门禁只把 values 路径的漏配挡在 CI 里，不能证明
      落盘的值是对的公钥）。
- [ ] 生产开启时走 env（`NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED=true`），
      回滚 = 置 false（即回 A0 双闸形态，零迁移）

> **⚠️ 生产切流侧的独立阻断项（2026-10-29 增；板 `20261029-2057` nex 裁决 F3、
> 板 `20261029-2331` nex 新报 P0-A、板 `20261029-2345` 分工）**：上表约束的是 **A2 flag 本身**；
> 但**同一次生产切流**的另一侧是 gateway 的 `nexus.exchange-wallet.platform-pubkey` 下发——一旦下发，
> `isSandboxMode()`（`pubkeyMissing || skipConfirm`）关闭，结算执行腿的 P0 立即触发
>（`"MERCHANT:<id>"` 不是合法 Base58 ⇒ 每笔结算执行腿失败，且发生在 `bookSettlement`
> **贷账之后**，`FAILED` 是终态、`drainStaging` 只捞 `PENDING` ⇒ 账本永久偏移）。而在**下发之前**
> 也不安全：结算调度默认开（`nexus.settlement.enabled:true`）且 pubkey 恒空 ⇒ 沙箱内**假 SETTLED
> + 对账自喂 `SOURCE_CHAIN` 记录报 clean**（P0-A）。该两项缺陷与 A2 flag 解耦，但**生产切流不与它们
> 解耦**：gateway platform-pubkey 下发前，结算 S1（取 `payeeAddress` + 前置校验前移）必须先修；
> P0-A 的 fail-closed 口径需另定。详见 ADR-036 §5 增项；分工与复核结论见板
> `20261029-2345-zcode-lane-redivision` 与 `20261030-0011-zcode-s1-claim`。

## 6. 本次复核未改动的部分

阈值常量、白名单逻辑、审批计数逻辑——**零产品改动**；本记录只产生证据与检查单。

## 7. staging 观察记录（2026-10-29，kind，qoder CN）

### 7.1 环境与偏差

集群 `kind-nexus-staging`（3 节点，k8s v1.35.0）；`nexus-signing-service` 与
`nexus-wallet-service` 各 1 副本、镜像由 master `619da18f` 本地构建（GHCR 的
`:staging` 标签停在 v2.75.0，**不含 A2**，故未用）；MySQL 8.0 / Redis 7 /
Nacos 2.4.3 / Seata 2.5.0 以宿主 Docker 容器提供，服务经 `172.18.0.1` 接入。
`SPRING_PROFILES_ACTIVE=prod`，`NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED=true`。

与生产的**刻意偏差**（均不影响本文档结论，逐条列出以免误读）：
1. 链节点是替身（只应答 `sendNonce`/`sendTransaction`/`transactionConfirmed`），
   不是 nexus-core 真链 —— 因此「链上是否真的落账」未被验证，`chainTxHash`
   仅证明签名腿返回成功；
2. 平台密钥用 NexusChain 原生 keystore（Ed25519 + Argon2id，由仓库 `WalletUtils`
   生成），未走 MPC 3 节点 + DKG 仪式；
3. 单副本（生产 3 副本 / HPA），本轮不覆盖副本间并发；
4. Nacos 为空库（`nexus-common.yaml` 等共享配置不存在），服务靠本地 yml 启动。

另需澄清口径：helm 侧 PR #326 只是把 `NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED=true`
写进 `values-staging`，**不含部署与观察数据**；本 §7.2–7.3 才是观察本身。

### 7.2 观察到的 A2 审计分布（signing，40 分钟窗口）

| type | outcome | reason | 次数 |
|---|---|---|---|
| BUSINESS_APPROVAL | SUCCESS | `registered` | 3 |
| BUSINESS_APPROVAL | SUCCESS | `consumed` | 3 |
| BUSINESS_APPROVAL | SUCCESS | `revert_after_failed_broadcast` | 2 |
| BUSINESS_APPROVAL | DENIED | `consume_already_consumed` | 1 |
| SIGN_TRANSFER | FAILURE | `nonce_fetch_failed` / `tx_build_failed` | 各 1 |

wallet 侧 A2 腿日志同步命中：`A2 凭据登记失败，回落既有 signing 审批流`、
`A2 携凭据签名结果不明（可能已广播，需人工核对）`、`Withdrawal UNVERIFIED`。

### 7.3 关键断言实测

- **成功腿**：3 人审批 → `execute` → `status=EXECUTED`、
  `chainTxHash=e6147d912a6542d594d113bfd3988da12286bea2a4d4fa50b109d900a92e3810`；
  `signing_business_approval.state=CONSUMED`。
- **防双花（A2 的核心安全属性）**：拿已消费的 `businessApprovalId` 再签名 →
  `HTTP 409` + `statusCode=5003`，**没有回落人审**。
- **回落语义**：注册未成功（403）时回落 legacy，凭据零消费、无资金动作；
  广播前失败时 `revert_after_failed_broadcast` 把凭据退回 `REGISTERED`（可重试）。
- **表状态**：`CONSUMED=2 / REGISTERED=3 / 过期仍 REGISTERED=0`。

### 7.4 观察中暴露的 5 个缺陷（均已在本地构建修复并复验）

| # | 缺陷 | 观察到的后果 | 修复 |
|---|---|---|---|
| 1 | wallet `application.yml` 缺 `nexus.security.jwt.secret: ${JWT_SECRET:}`（signing/gateway 都有） | prod 档位 `@Value` 恒空 → 每进程随机密钥 → **wallet 全部受保护端点恒 403** | 补该行 |
| 2 | wallet 出向 Feign 不带 `Authorization`（全仓仅 gateway 有拦截器） | wallet→signing 的 `sign` 与 A2 `business-approvals`（均要求 `ROLE_SIGNER`）恒 403 = **执行腿从未成功过** | 新增 `FeignJwtRequestInterceptor`（与 gateway 同约定，roles 默认 `SIGNING_SERVICE`，signing 侧归一化为 `SIGNER`） |
| 3 | `withdrawal_requests.rejection_reason VARCHAR(256)` 装不下 Feign 异常文案（实测 319 字符） | FAILED/UNVERIFIED **终态永远落不了库**：行停在 `EXECUTING`、端点 500、原因只剩日志 | Flyway V8 加宽到 1024 |
| 4 | `wallet_audit_events.detail VARCHAR(512)` 同型溢出且被 catch 忽略 | 资金相关状态转换的审计**静默丢失** | 同 V8 加宽到 2048 |
| 5 | `NonceAllocator` 建行用 `INSERT … SELECT … WHERE NOT EXISTS`，Seata AT 解析器不支持 | 全局事务内**首次签名必 500**（`NotSupportYetException`）；AT 全回滚还会抹掉 A2 凭据的登记/消费 | 拆成 `UPDATE` + `INSERT`（语义不变，主键兜并发） |

复验结果（与 prod 同口径：Seata 开启、只注入 `JWT_SECRET`、nonce 表清空：
A2 成功腿仍 `EXECUTED`；失败腿落库 `EXECUTED_UNVERIFIED` + 原因 551 字符 +
审计 557 字符；重放仍 `409/5003`。

### 7.5 观察项追踪（①②③ 已于 2026-10-29 裁决并修复；④ 仍另立议题）

- **失败三态映射** —— **已解决**（裁决见板 20261029-1053 决策一）。signing 的
  「明确未动账」以 HTTP 5xx + `statusCode=5000` 表达，而 wallet 侧 Feign 把任何非 2xx
  变异常 → 一律判 `EXECUTED_UNVERIFIED`，**A2 设计里「明确失败 ⇒ FAILED」的分支在
  生产路径上不可达**。裁决为 **wallet 侧解析响应体（不动 signing 的 HTTP 语义）**：
  两条返回路径（FeignException 直接抛出 + 熔断 fallback 降级）已汇合到同一个 SDK 解析器
  （`SigningResponses`）——catch 与 fallback 均从响应体信封解析 `statusCode`，契约上
  已确立的「明确未动账」码（5000/5001/4000/4030）⇒ `FAILED`；5003（凭据已消费）
  与未知/不可解析响应 ⇒ 保持 `EXECUTED_UNVERIFIED`（fail-closed，绝不自动重放）。
  两条路径均有单测覆盖（`WithdrawalBusinessApprovalLegTest`、
  `WalletSvcSigningServiceFallbackFactoryTest`）。
- **审计不落盘** —— **已解决**（PR #333，板 20261029-1053 决策二）。根因是
  `nexus-core` jar 内 `logback.xml` 被 logback 自动配置抢先加载，遮蔽服务的
  `logback-spring.xml`（staging 实证：prod `/var/log/nexus/signing-audit.json`
  从未生成、root=DEBUG）。修法：jar 内改名 `logback-node.xml` 脱离自动发现路径，
  standalone 节点经 `-Dlogback.configurationFile` 显式引用（build.gradle 与
  Dockerfile 双入口）。
- **地址/公钥词表错位** —— **已解决**（裁决见板 20261029-1053 决策三）。wallet 的
  `nexus.wallet.platform-address` 被当作 signing 的 `fromPubkey`（必须是 pubkey），
  提现 `toAddress` 被当作 `toPubkeyHash`（必须是 40-hex pubkeyhash，base58 地址会
  `tx_build_failed`）。裁决为 **wallet 侧承担转换**：新增 `nexus.wallet.platform-pubkey`
  配置（镜像 gateway 侧 `nexus.exchange-wallet.platform-pubkey` 的部署口径）；A2 开启时
  `from` 用 pubkey（未配置 ⇒ fail-closed 拒绝），`toAddress` 经 base58 校验后转
  40-hex `toPubkeyHash`（非法地址 ⇒ fail-closed 拒绝）；转换后的值贯穿登记载荷、
  `canonicalHash` 与签名调用（signing 按请求字段双侧同算法重算，故登记与签名必须用
  同一组转换值）。legacy 路径（A2 关闭）在未配置 pubkey 时仍取 platform-address 作为
  `from`，保持向后兼容。**已列为 §5 开闸阻断项**（开闸前须下发该配置）。
- 观察窗只覆盖单副本、单笔并发；3 副本下的 CAS/ShedLock 行为未验。**（仍未解决）**

