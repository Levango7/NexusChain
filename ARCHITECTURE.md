# NexusChain Architecture

## Table of Contents

- [Product Vision](#product-vision)
- [Product Philosophy](#product-philosophy)
- [Module Map](#module-map)
- [Consensus](#consensus)
- [On-Chain Governance（自 1.3.0）](#on-chain-governance自-130)
- [Signing Approval Flow（自 2.15.0）](#signing-approval-flow自-2150)
- [L2 Rollup（自 1.3.0）](#l2-rollup自-130)
- [Technology Stack](#technology-stack)
- [Architecture Layers](#architecture-layers)
- [Payment Orchestration Roadmap](#payment-orchestration-roadmap)
- [Key Design Decisions](#key-design-decisions)
- [Security Hardening（v2.27.0）](#security-hardeningv2270)
- [Security Hardening（v2.26.0）](#security-hardeningv2260)
- [Running Locally](#running-locally)

## Product Vision

NexusChain is a **Payment Orchestration Platform** built on blockchain infrastructure. It provides multi-chain, multi-channel routing, smart settlement, and subscription management for merchants and enterprises.

Blockchain is the foundational settlement layer — not the product itself. On top of it, we build:
- Unified payment gateway (acquiring)
  - 统一支付网关（acquiring）：订单 API（`/api/v1/orders`）+ 编排 API（`/api/v1/payments`）+ 收银台（`checkout.html` + `/api/v1/checkout`，checkoutToken 重定向流）
- Cross-chain asset bridge
- Recurring/subscription billing engine
- IoT device payment protocols (smart city long-term vision)

## Product Philosophy

- Open-source products start less polished than commercial ones — this is normal
- Direction correctness matters more than short-term completeness
- All modules are retained and mature at their own pace; `nexus-java-sdk` / `nexus-js-sdk` are explicitly **Deprecated and removed**（v2.39.0 目录已删除、git 历史可恢复——见 settings.gradle 注记；能力已并入 `nexus-sdk`）
- Each module matures at its own pace, guided by real usage

## Module Map

| Module | Role | Maturity |
|--------|------|----------|
| nexus-core | Blockchain node (consensus, P2P, storage, RPC) | Core — active |
| nexus-gateway | Merchant payment gateway (orders, checkout, webhooks) | Core — active |
| nexus-api-gateway | API 统一入口（Spring Cloud Gateway，Nacos 服务发现，路由/鉴权/限流/CORS） | Active |
| nexus-bridge | Cross-chain asset bridge (lock/mint/burn/unlock) | Core — active |
| nexus-explorer | Block explorer (React + TypeScript) | Active |
| nexus-sdk | Multi-language SDK (Java/JS/Python/Go) | Active |
| nexus-common | 共享工具库（BusinessSpan 跨模块 tracing，自 v2.2.0） | Active — 库 |
| nexus-consortium | Consortium / sidechain — complete PoA chain (consensus, gRPC/WS P2P, 国密 SM2/3/4) | Active — complete chain |
| nexus-exchange-wallet | Exchange/custodial wallet（已移除，v1.4.0 拆分到 signing-service/wallet-service） | Removed |
| nexus-signing-service | 签名服务独立部署（PoC，HTTP 调用） | Active — PoC |
| nexus-wallet-service | 钱包管理服务独立部署（PoC，HTTP 调用） | Active — PoC |
| mpc-engine | Rust gRPC MPC 密码学引擎 | **已实现 — CGGMP21 门限 ECDSA（keygen/aux/sign/verify，11 个 `Cg*` RPC）；GG20 路径已于 2026-10-08 退役（CGGMP21 独占，依赖树无 GPL）**（见 README 成熟度声明） |
| nexus-settlement | 清结算与风控（复式记账、对账、资金归集、风控规则链） | Active — 库（gateway 进程内消费） |
| nexus-compliance | 合规与身份（KYC/AML/DID/信誉评分） | Active — 库（gateway 进程内消费） |
| nexus-analytics | 数据智能（交易图谱、链上监控、告警、BI、导出） | Active — 库（gateway 进程内消费，事件驱动） |
| nexus-oracle | 预言机与治理（价格聚合、VRF、提案、国库） | Active — 库（gateway 进程内消费，ChainConnector 喂价） |
| nexus-devtools | Developer tools (CLI, testnet faucet) | Skeleton |
| nexus-rpc-doc | RPC API documentation | Reference |
| nexus-java-sdk | Legacy Java SDK（已移除：v2.39.0 目录删除，git 历史可恢复） | Removed |
| nexus-js-sdk | Legacy JS SDK（已移除：v2.39.0 目录删除；迁移至 nexus-sdk/typescript） | Removed |

## Consensus

- **nexus-core**: DPoS (Delegated Proof of Stake) — validators are elected by stake-weighted voting (`ProposersState`). Block proposers rotate via time-window scheduling; lightweight hash verification substitutes for traditional PoW.
  - Minimum proposer mortgage: 100,000 NEX
  - Maximum active proposers: 15
  - Vote decay: 10% per 2,160 eras
  - **PoS 共识（自 1.2.3）**：`ValidatorRegistry`/`StakingServiceImpl`/`PosProposer`/`PosRewardDistributor`/`SlashingService`/`PosConsensusEngine`
- **nexus-consortium**: PoA (Proof of Authority) — permissioned validator set, proposer round-robin (`PoAMiner`), 国密 SM2/3/4 crypto stack.

## On-Chain Governance（自 1.3.0）

- **参数化治理核心**（`governance/`）：12 个可治理参数集中登记，分级 timelock，quorum 双门槛，多版本快照回滚，参数冲突检测
- **commit-reveal 投票**（`governance/voting/`）：防跟票
- **委托加权投票**（`governance/delegation/`）：投票权委托与锁定
- **守护人审核**（`governance/guardian/`）：m-of-n 守护人 veto/approve
- **提案保证金**（`governance/deposit/`）：通过退还/失败罚没
- **紧急回滚通道**（`governance/emergency/`）：m-of-n 守护人批准即生效，跳过 timelock，独立审计日志
- **守护人罢免**（`governance/recall/`）：走正常治理投票流程，通过后移除作恶守护人

## Signing Approval Flow（自 2.15.0；2.31+ 演进）

签名审批服务（`nexus-signing-service`）的多签审批闭环：

- **审批人通知**（`ApprovalNotifier` 接口 + `LoggingApprovalNotifier` 实现）：审批创建时通知审批人，通知异常不影响审批主流程
- **审批人白名单**（fail-closed，2026-10-17 收紧）：`nexus.approval.approver-whitelist` 为空 ⇒ 任何 approve/reject 决策被拒并记审计（不再"未配置 = 不限制"）；生产必须显式配置
- **审批记录持久化**（`ApprovalStore` 接口；`nexus.approval.store-type` 显式选择 memory / file / jpa，未知值拒绝启动）：
  - `MapApprovalStore`（memory，默认）：内存 `ConcurrentHashMap`——仅单实例部署安全
  - `FileBasedApprovalStore`（file）：JSON Lines 文件持久化（`data/approval-records.jsonl`，重启可恢复）
  - `JpaApprovalStore`（jpa）：DB 共享存储——多实例部署必需（prod 两套拓扑均显式 `NEX_APPROVAL_STORE_TYPE=jpa`）；jpa 而 Repository 不可用时**抛错拒绝启动**（不静默回退）
  - 遗留开关 `nexus.approval.use-database=true` ≡ `store-type=jpa`（仅 store-type 未显式配置时生效）
- **审批记录 DTO**（`ApprovalRecordDto`）：审批记录序列化载体

## L2 Rollup（自 1.3.0）

- **Optimistic Rollup**（`l2/`）：欺诈证明 + 挑战窗口 + slashing + challenge bond
  - MPT 状态根（`MerklePatriciaTrie`）+ 单步二分欺诈证明
  - EIP-4844 blob 承载（`l2/blob/`）降低 L1 caldata 成本
  - 多挑战者冲突解决（`l2/challenge/`，first-valid-wins）
  - 现状注记（2026-10）：批次/挑战/bond 状态已 PG 持久化（`JdbcFraudProofStateStore`，2026-10-20），L1 交互默认内存模拟（`real-l1-enabled` 可配真实，真机验证仍未完成——Phase 5 仅覆盖双节点共识/同步）——"锚定到真实 L1 状态"与支付扩展执行接线合并立项为"状态执行接线"专项（`docs/plan/PLAN-014-state-execution-wiring.md`）
  - 支付扩展现状（2026-11）：0x10–0x1a 为**保留类型、未启用**；13 个写端点保留路由与方法签名，有效请求统一返回 `HTTP 501` + `code 5010`，入参校验失败优先 `5000`（RPC broadcast 缺参为 `4001`），读端点返回 `5010`；节点不构造、不签名、不广播此类交易。链上类型门禁不接受 0x10–0x1a（白名单细节以共识层为准，见 #520）；`processTransaction` 生产无调用点，0x19/0x1a 分支仅日志。裁决见 `docs/decision-payment-extension-onchain.md`，详见 PLAN-014 Phase 3。
  - 排序策略（`l2/sequencer/`，account nonce 升序 + priority fee 降序）
  - Gas 估算（`l2/gas/`）
- **ZK Rollup**（`l2/` + `l2/zk/`）：ZK 证明即最终性
  - `ZkProofSystem` 抽象（setup/prove/verify）；halo2/Plonk 按 ADR-001 冻结，Groth16 已接入（方案 C，见下）
  - `ZkCircuit` 电路抽象 + `RollupStateTransitionCircuit` 状态转换电路
  - `TrustedSetup` 可信设置多版本管理
  - **真实 Groth16（方案 C，生产路径）**：`zk-groth16-service`（Rust arkworks，BN254 双线性配对）经 HTTP 提供真实证明；Java `DefaultZkProofSystem` 配置远程 URL 后优先对接，服务不可用即 fail-closed（不降级到 Schnorr/mock）
  - **本地降级路径（非配对实现）**：`l2/zk/groth16/`（BouncyCastle + R1CS 集成）为 Schnorr 简化实现——仅在未配置远程服务时作为降级备胎，不具备真实配对验证的安全属性（详见 ADR-001 P5-T4/T5 与 README）
  - **mock 后端安全控制**（ZK-P2-04）：mock 证明带 "MOCK|" 前缀标记，`zk.prover.mock.allow-verify=false`（默认）时 verify 一律拒绝，防生产误用
  - plonk/halo2 按 ADR-001 决策冻结，当前降级为 groth16 后端

## Technology Stack

- **Language**: Java 17
- **Framework**: Spring Boot — unified to `4.0.8` across all modules（2026-08 升级，配套 Spring Cloud 2025.1.0 / Spring Cloud Alibaba 2025.1.0.0；managed via Spring Boot BOM and io.spring.dependency-management plugin）
- **Build**: Gradle 8.14（wrapper，见 gradle/wrapper/gradle-wrapper.properties）with toolchain auto-provisioning
- **Database**: MySQL 8.0 (production **业务库**——gateway/bridge/signing/wallet/seata/nacos；2026-10-12 全栈对齐，方向见 ADR-033「OceanBase / MySQL 模式」)；nexus-core 例外仍用 PostgreSQL 16（链状态 JDBC 为 PG 方言，迁移需重写 ddl.sql，独立批次）；H2 (dev/sandbox)
- **P2P**: gRPC + Protobuf
- **Smart Contracts**: WASM (Chicory 纯 Java 解释器) + EVM 子集解释器
- **Frontend**: React + TypeScript + Tailwind CSS
- **Observability**: Micrometer + Prometheus + structured logging
- **Resilience**: Resilience4j (circuit breaker, retry, rate limiter)

## Architecture Layers

```text
┌─────────────────────────────────────────────────────────────────────┐
│                       Application Layer                              │
│   nexus-explorer │ nexus-devtools │ Merchant Portal │ Developer Portal │
├─────────────────────────────────────────────────────────────────────┤
│                       Service Layer                                  │
│   nexus-gateway │ nexus-bridge │ nexus-signing-service               │
│   nexus-wallet-service                                               │
│                                                                       │
│   nexus-gateway 内部包（Wave 1-9 新增高亮）：                         │
│   ┌─ orchestration (编排核心 + connectors: wechat/alipay)  ────────┐ │
│   ├─ qr │ split │ settlement │ limit           (Wave 1: 支付核心)  │ │
│   ├─ risk                                       (Wave 2: 风控体系)  │ │
│   ├─ dashboard │ reconciliation │ sandbox      (Wave 4: 商户服务)  │ │
│   ├─ alert │ ops │ sla │ logging │ resilience │ fallback           │ │
│   │                                             (Wave 5: 运维可靠性)│ │
│   ├─ apikey │ webhook │ developer │ apiversion │ export             │ │
│   │                                             (Wave 6: 开放平台)  │ │
│   ├─ onboarding │ orchestration.service        (Wave 7: 入驻+回调)  │ │
│   ├─ reconciliation(扩展) │ split(扩展) │ limit(扩展)              │ │
│   │                                             (Wave 7/8: 对账+策略)│ │
│   ├─ alert(扩展) │ orchestration.settlement    (Wave 9: 告警+结算)  │ │
│   ├─ account │ transaction │ voidreversal │ escrow (Wave 10: 资金) │ │
│   └─ controller │ service │ model │ dto │ repository │ ... (基础)  │ │
│   └───────────────────────────────────────────────────────────────┘ │
├─────────────────────────────────────────────────────────────────────┤
│                   API Gateway Layer (统一入口)                        │
│   nexus-api-gateway (Spring Cloud Gateway, Nacos 路由)                │
├─────────────────────────────────────────────────────────────────────┤
│              Mid-Service Layer (编排支撑，进程内库)                   │
│   nexus-settlement │ nexus-compliance │ nexus-analytics │ nexus-oracle │
├─────────────────────────────────────────────────────────────────────┤
│                       SDK / Integration                              │
│ nexus-sdk (Java/JS/Python/Go) │ nexus-common (tracing) │ nexus-rpc-doc │
├─────────────────────────────────────────────────────────────────────┤
│                    Infrastructure Layer                              │
│   nexus-core (consensus, P2P, storage, VM)                           │
│   nexus-consortium (governance, permissioning)                       │
└─────────────────────────────────────────────────────────────────────┘
```

### 集成方式

- `nexus-gateway` ← `nexus-settlement` / `nexus-compliance` / `nexus-analytics` / `nexus-oracle`：**进程内 composite build**（Gradle `includeBuild`，gateway 直接消费库的 Service Bean，无 HTTP 开销）
- `nexus-gateway` → `nexus-core` / `nexus-consortium`：**HTTP RPC**（独立进程，链节点远程调用）
- `nexus-gateway` → `nexus-signing-service` / `nexus-wallet-service`：**HTTP REST**（独立服务，签名/钱包托管接口，原 `nexus-exchange-wallet` 已于 v1.4.0 拆分移除）
- `nexus-api-gateway` → `nexus-gateway` / `nexus-signing-service` / `nexus-wallet-service` / `nexus-bridge`：**Spring Cloud Gateway 路由**（Nacos 服务发现，lb:// 协议，统一鉴权/限流/CORS）
- `nexus-bridge`：**独立 Spring Boot 应用**（链上执行，Web3j 适配多链）

### nexus-gateway 包结构

`nexus-gateway` 是支付编排的核心模块，包结构如下（`org.nexus.gateway`）：

| 包 | 职责 | Wave |
|---|------|------|
| `orchestration` | 支付编排核心（connector 注册/路由/服务/结算/webhook） | 基础 |
| `orchestration.connector` | Connector 动态注册（ConnectorConfig 持久化、ConnectorFactory 工厂模式） | Wave 3 |
| `orchestration.connectors` | 具体 Connector 实现（chain/consortium/adyen/stripe/http_psp/mock/wechat/alipay）；Wave 7 扩展：WeChatPaySignatureUtil + AlipaySignatureUtil + PaymentCallbackController（渠道回调签名验证与回调入口） | Wave 3/7 |
| `controller` | REST API 端点（v1 + v2 版本） | 基础 |
| `service` | 核心业务服务 | 基础 |
| `model` | 领域模型与实体 | 基础 |
| `dto` | 数据传输对象 | 基础 |
| `repository` | JPA 数据访问层 | 基础 |
| `event` | 事件驱动（Spring ApplicationEvent + 事件溯源） | 基础 |
| `config` | Spring 配置类 | 基础 |
| `security` | 安全配置与鉴权 | 基础 |
| `interceptor` | 请求拦截器 | 基础 |
| `async` | 异步处理 | 基础 |
| `audit` | 审计日志 | 基础 |
| `clearing` | 清算逻辑 | 基础 |
| `compliance` | 合规集成 | 基础 |
| `currency` | 币种处理 | 基础 |
| `execution` | 执行引擎 | 基础 |
| `ratelimit` | 速率限制 | 基础 |
| `refund` | 退款处理 | 基础 |
| `subscription` | 订阅/周期计费 | 基础 |
| `tenant` | 多租户 | 基础 |
| `client` | 客户端适配 | 基础 |
| `util` | 工具类 | 基础 |
| `observability` | 可观测性 | 基础 |
| `qr` | 扫码支付（QrCodeService 生成/解析、QrPaymentController） | Wave 1 |
| `split` | 分账/分润（SplitRule FIXED+RATIO、SplitOrder、SplitService）；Wave 8 扩展：TieredSplitRule（阶梯分账规则）+ DelayedSplitService（延迟分账服务） | Wave 1/8 |
| `settlement` | 灵活结算周期（MerchantSettlementConfig、T0/T1/T2/T3/CUSTOM） | Wave 1 |
| `limit` | 业务级限额（MerchantLimitConfig 单笔/日/月、LimitCheckService）；Wave 8 扩展：ChannelLimitConfig（渠道级限额配置）+ DynamicLimitAdjustmentService（动态限额调整） | Wave 1/8 |
| `risk` | 风控体系（评分引擎、设备指纹、风控事件流） | Wave 2 |
| `dashboard` | 商户门户仪表盘（交易汇总/结算/渠道/风控 5 聚合端点） | Wave 4 |
| `reconciliation` | 对账文件标准化（CSV/JSON 生成/下载）；Wave 7/9 扩展：ReconciliationEngine（自动对账引擎）+ DiscrepancyResolutionService（差错处理服务）+ SuspenseAccount（挂账账户）+ ManualResolutionWorkflow（人工差错处理工作流） | Wave 4/7/9 |
| `sandbox` | API 沙箱增强（模拟支付/重置/测试数据） | Wave 4 |
| `alert` | 告警系统（AlertRule + AlertEngine + 3 渠道通知）；Wave 9 扩展：AlertAggregationService（告警聚合）+ AlertSuppressionService（告警抑制）+ AlertEscalationService（告警升级） | Wave 5/9 |
| `ops` | 运维管理 API（配置/缓存/线程池/连接池/监控） | Wave 5 |
| `sla` | SLA/SLO 监控（4 种 SLA 类型 + 报告 + 仪表盘） | Wave 5 |
| `logging` | 结构化日志增强（JSON + 脱敏 + 采样 + MDC） | Wave 5 |
| `resilience` | 熔断降级（ConnectorCircuitBreaker） | Wave 5 |
| `fallback` | Feign 客户端降级兜底（Bridge/Signing/WalletMgmt 三下游 fallback + 3 个 fallback factory） | Wave 5 |
| `apikey` | API Key 生命周期（创建/轮换/撤销/验证 + 权限范围） | Wave 6 |
| `webhook` | Webhook 订阅管理（事件过滤 + 签名密钥 + 订阅配置） | Wave 6 |
| `developer` | 开发者门户（API 文档 + 代码示例 + SDK + 测试场景） | Wave 6 |
| `apiversion` | API 版本治理（废弃策略 + Sunset 头 + 迁移指南） | Wave 6 |
| `export` | 开放数据导出（异步 CSV/JSON + 文件下载 + 过期清理） | Wave 6 |
| `health` | 健康检查端点 | Wave 5 |
| `onboarding` | 商户入驻流程（MerchantApplication + MerchantReviewService + MerchantOnboardingController） | Wave 7 |
| `orchestration.service` | 回调服务层（PaymentCallbackService，渠道回调统一处理与分发） | Wave 7 |
| `orchestration.settlement` | 链上结算确认（ChainSettlementConfirmationService + SettlementConfirmationRecord） | Wave 9 |
| `account` | 资金账户体系（MerchantAccount + AccountTransaction + AccountService + AccountController，BALANCE/FROZEN/RESERVE 三类型账户，充值/提现/冻结/解冻/转账/余额查询） | Wave 10 |
| `transaction` | 分布式事务框架（TccTransactionManager + SagaTransactionManager + TransactionLog + TransactionRecoveryScheduler，Try/Confirm/Cancel + 编排式补偿 + 超时恢复） | Wave 10 |
| `voidreversal` | 交易撤销与冲正（VoidRequest + ReversalRequest + VoidService + ReversalService + AutoReversalScheduler + VoidReversalController，当日撤销 + 隔日冲正 + 自动冲正） | Wave 10 |
| `escrow` | 担保交易/预授权（EscrowTransaction + PreAuthTransaction + EscrowService + PreAuthService + EscrowTimeoutScheduler + EscrowController，担保交易完整流程 + 预授权冻结/扣款/撤销） | Wave 10 |

## Payment Orchestration Roadmap

### 已交付（Delivered）

**基础设施与核心能力：**

- 双链 acquiring：gateway 路由至 `nexus-core`（公链结算主网）与 `nexus-consortium`（联盟侧链）
- 多通道路由（7 connector）：chain(core) / consortium / adyen / stripe / http_psp(通用REST适配) / mock(sandbox) / oracle 喂价适配器
- 合约引擎：WASM（Chicory 纯 Java 解释器）+ EVM 子集解释器
- 跨链桥（链上执行）：Web3j 3 链适配器，lock/mint/burn/unlock + EmergencyPause/InsuranceFund
- 清结算 + 风控：复式记账、对账、资金归集、风控规则链（`nexus-settlement`）
- 合规（KYC/AML/DID）：身份认证、反洗钱、去中心化身份、信誉评分（`nexus-compliance`）
- 数据智能：交易图谱、链上监控、告警、BI、导出（`nexus-analytics`）
- 预言机：价格聚合喂价 ChainConnector（`nexus-oracle`）
- 前端认证：OrchestrationDashboard HMAC-SHA256 签名
- SDK：4 语言（Java/JS/Python/Go）
- PoS 共识（替换/增强现有 DPoS，自 v1.2.3，实证出块/验签/罚没/同步已闭环）
- L2 Rollup 扩容方案（自 v1.3.0，Optimistic + ZK Groth16，欺诈证明/挑战窗口/slashing）
- 链上治理执行（自 v1.3.0，提案 → 国库 → 链上动作，参数化治理 + commit-reveal + 守护人）
- MPC 多签协议（CGGMP21 阈值签名，原生 t-of-n；GG20 可信协调器路径已于 2026-10-08 退役——见 README「MPC 多方签名」）

**Payment Orchestration Wave 1-6（2026-09-22 ~ 2026-09-24）：**

- **扫码支付**（Wave 1）：QrCodeService 二维码生成/解析，QrPaymentController 扫码支付 API（`qr` 包）
- **分账/分润体系**（Wave 1）：SplitRule（FIXED+RATIO 规则）+ SplitOrder + SplitService + SplitController（`split` 包）
- **灵活结算周期**（Wave 1）：MerchantSettlementConfig + SettlementCycleService（T0/T1/T2/T3/CUSTOM）（`settlement` 包）
- **业务级限额策略**（Wave 1）：MerchantLimitConfig（单笔/日/月限额）+ LimitCheckService + LimitController（`limit` 包）
- **风控评分引擎**（Wave 2）：RiskScoringRule 接口 + DefaultRiskScoreEngine + 3 个规则实现（金额/频率/黑名单）（`risk` 包）
- **设备指纹/反欺诈**（Wave 2）：DeviceFingerprint 指纹采集/匹配/风险标记（`risk` 包）
- **风控事件流**（Wave 2）：RiskEvent 事件记录/查询/API + RiskEventController（`risk` 包）
- **微信支付 Connector**（Wave 3）：WeChatPayConnector（Native/JSAPI，dry-run 模式，60bps）（`orchestration/connectors` 包）
- **支付宝 Connector**（Wave 3）：AlipayConnector（当面付/网页支付，dry-run 模式，38bps）（`orchestration/connectors` 包）
- **动态注册增强**（Wave 3）：ConnectorConfig 持久化 + ConnectorFactory 工厂模式 + ConnectorConfigService（`orchestration/connector` 包）
- **商户门户仪表盘**（Wave 4）：MerchantDashboardController + MerchantDashboardService（交易汇总/结算状态/渠道分布/风控摘要 5 个聚合端点）（`dashboard` 包）
- **对账文件标准化**（Wave 4）：ReconciliationFileService（CSV/JSON 对账文件生成/下载）+ ReconciliationFileController（`reconciliation` 包）
- **API 沙箱增强**（Wave 4）：SandboxController + SandboxSimulationService（模拟支付/重置/测试数据生成）（`sandbox` 包）
- **告警系统**（Wave 5）：AlertRule + AlertEngine + 3 渠道通知器（日志/Webhook/邮件）（`alert` 包）
- **运维管理 API**（Wave 5）：OpsController（配置/缓存/线程池/连接池/系统监控）（`ops` 包）
- **SLA/SLO 监控**（Wave 5）：SlaTarget + SlaMonitorService + SlaReportService（4 种 SLA 类型 + 报告生成 + 仪表盘）（`sla` 包）
- **结构化日志增强**（Wave 5）：SensitiveDataFilter + LogSamplingFilter + BusinessLogContext（JSON 格式 + 敏感脱敏 + 采样 + MDC 上下文）（`logging` 包）
- **熔断降级增强**（Wave 5）：ConnectorCircuitBreaker（Connector 级熔断）（`resilience` 包）
- **API Key 生命周期管理**（Wave 6）：ApiKey + ApiKeyService（创建/轮换/撤销/验证 + 权限范围）+ ApiKeyController（`apikey` 包）
- **Webhook 订阅管理**（Wave 6）：WebhookSubscription + WebhookSubscriptionService + Controller（事件类型过滤 + 签名密钥 + 订阅配置）（`webhook` 包）
- **开发者门户 API**（Wave 6）：DeveloperPortalService + DeveloperPortalController（API 文档元数据 + 代码示例 + SDK 信息 + 测试场景）（`developer` 包）
- **API 版本治理**（Wave 6）：ApiVersionPolicy + ApiVersionDeprecationService + DeprecationFilter（废弃策略 + Sunset 头 + 迁移指南）（`apiversion` 包）
- **开放数据导出**（Wave 6）：DataExportRequest + DataExportService（异步 CSV/JSON 导出 + 文件下载 + 过期清理）+ Controller（`export` 包）

**Payment Orchestration Wave 7-9（2026-09-24 ~ 2026-09-25）：**

- **渠道回调签名验证**（Wave 7）：WeChatPaySignatureUtil（微信支付回调签名验证）+ AlipaySignatureUtil（支付宝回调签名验证）（`orchestration.connectors` 包）
- **统一回调入口**（Wave 7）：PaymentCallbackController（渠道回调统一入口控制器）+ PaymentCallbackService（回调服务层，统一处理与分发）（`orchestration.service` 包）
- **自动对账引擎**（Wave 7）：ReconciliationEngine（自动比对渠道账单与本地订单，差异自动识别）（`reconciliation` 包）
- **差错处理服务**（Wave 7）：DiscrepancyResolutionService（差错自动分类与处理流程）（`reconciliation` 包）
- **挂账账户**（Wave 7）：SuspenseAccount（差错资金暂存与追踪，确保资金可审计）（`reconciliation` 包）
- **商户入驻申请**（Wave 7）：MerchantApplication（商户入驻申请实体，含资质信息与审核状态）（`onboarding` 包）
- **商户审核服务**（Wave 7）：MerchantReviewService（商户资质审核流程，自动化初审 + 人工复审）（`onboarding` 包）
- **商户入驻控制器**（Wave 7）：MerchantOnboardingController（商户入驻 API 端点，申请提交/状态查询/审核操作）（`onboarding` 包）
- **风控评分权重配置**（Wave 8）：RiskScoreWeightConfig（风控评分权重可配置化，支持动态调整规则权重）（`risk` 包）
- **风控规则链服务**（Wave 8）：RiskRuleChainService（风控规则链式执行，多规则组合决策）（`risk` 包）
- **风控阈值动态调整**（Wave 8）：RiskThresholdAdjustmentService（风控阈值根据交易量/时段动态调整）（`risk` 包）
- **Webhook 重试策略**（Wave 8）：WebhookRetryPolicy（可配置重试次数/间隔/退避策略）（`webhook` 包）
- **Webhook 死信队列**（Wave 8）：WebhookDeadLetterQueue（投递失败事件进入死信队列，支持手动重投）（`webhook` 包）
- **Webhook 投递追踪**（Wave 8）：WebhookDeliveryTracker（投递全链路追踪，状态可视化）（`webhook` 包）
- **阶梯分账规则**（Wave 8）：TieredSplitRule（阶梯式分账规则，按金额区间配置不同分账比例）（`split` 包）
- **延迟分账服务**（Wave 8）：DelayedSplitService（延迟分账执行，满足担保交易等场景）（`split` 包）
- **分账执行调度器**（Wave 8）：SplitExecutionScheduler（分账任务定时调度，支持条件触发与定时执行）（`split` 包）
- **渠道级限额配置**（Wave 8）：ChannelLimitConfig（按渠道独立配置限额，差异化风控）（`limit` 包）
- **动态限额调整**（Wave 8）：DynamicLimitAdjustmentService（根据实时交易数据动态调整限额阈值）（`limit` 包）
- **限额阈值告警**（Wave 8）：LimitThresholdAlertService（限额接近阈值时自动告警通知）（`limit` 包）
- **告警聚合服务**（Wave 9）：AlertAggregationService（同类告警自动聚合，减少告警风暴）（`alert` 包）
- **告警抑制服务**（Wave 9）：AlertSuppressionService（重复告警抑制，避免告警疲劳）（`alert` 包）
- **告警升级服务**（Wave 9）：AlertEscalationService（告警按严重度/持续时间自动升级通知渠道）（`alert` 包）
- **人工差错处理工作流**（Wave 9）：ManualResolutionWorkflow（人工差错处理审批工作流，支持挂账资金手动调拨）（`reconciliation` 包）
- **挂账账户对账**（Wave 9）：SuspenseAccountReconciliation（挂账账户定期对账，确保挂账资金可追溯）（`reconciliation` 包）
- **差错处理审计**（Wave 9）：DiscrepancyResolutionAudit（差错处理全流程审计日志，合规留痕）（`reconciliation` 包）
- **链上结算确认服务**（Wave 9）：ChainSettlementConfirmationService（链上结算确认，确保结算最终性可验证）（`orchestration.settlement` 包）
- **结算确认记录**（Wave 9）：SettlementConfirmationRecord（结算确认持久化记录，含区块高度/交易哈希/确认状态）（`orchestration.settlement` 包）
- **结算最终性验证**（Wave 9）：SettlementFinalityVerifier（结算最终性验证器，链上确认数达标校验）（`orchestration.settlement` 包）

**Payment Orchestration Wave 10（2026-09-25）：**

- **资金账户体系**（Wave 10）：MerchantAccount（BALANCE/FROZEN/RESERVE 三类型虚拟账户）+ AccountTransaction（不可篡改审计流水）+ AccountService（充值/提现/冻结/解冻/转账/余额查询/支付联动入账/退款联动扣减）+ AccountController（REST API）+ AccountBalanceChangedEvent（`account` 包）
- **分布式事务框架**（Wave 10）：TccTransactionManager（Try/Confirm/Cancel 三阶段 + 重试 + 幂等）+ SagaTransactionManager（编排式 + 补偿）+ TransactionLog（事务日志持久化）+ TransactionRecoveryScheduler（超时恢复调度）+ TccAction 接口（`transaction` 包）
- **交易撤销与冲正**（Wave 10）：VoidRequest（当日撤销请求）+ ReversalRequest（隔日冲正请求）+ VoidService（撤销窗口检查 + 联动 AccountService）+ ReversalService（冲正联动 AccountService）+ AutoReversalScheduler（自动冲正调度）+ VoidReversalController（REST API）+ OrderVoidedEvent/OrderReversedEvent（`voidreversal` 包）
- **担保交易/预授权**（Wave 10）：EscrowTransaction（担保交易完整生命周期 CREATED→FUNDED→CONFIRMED→RELEASED/REFUNDED）+ PreAuthTransaction（预授权 AUTHORIZED→CAPTURED/VOIDED）+ EscrowService + PreAuthService + EscrowTimeoutScheduler（超时自动确认/释放）+ EscrowController（REST API）+ EscrowStatusChangedEvent/PreAuthStatusChangedEvent（`escrow` 包）
- **支付确认联动余额**（Wave 10）：PaymentEventListener 集成 AccountService，支付确认时 creditOnPayment() 增加商户余额，退款时 debitOnRefund() 扣减商户余额
- **TCC 事务集成**（Wave 10）：PaymentServiceImpl 集成 TccTransactionManager，支付确认流程使用 TCC 分布式事务保障
- **订单状态扩展**（Wave 10）：PaymentOrder.OrderStatus 新增 VOIDED/REVERSED，OrderStateMachine 新增 PAID→VOIDED/PAID→REVERSED 转换
- **Flyway Migrations**（Wave 10）：V44~V49（merchant_accounts/account_transactions/transaction_logs/void_reversal_tables/escrow_preauth_tables/order_status_extension）

### 进行中（In Progress）

- ZK Rollup 真实 ZK 库接入（halo2/Plonk；注：Groth16 后端已可用，plonk/halo2 按 ADR-001 决策冻结，当前使用 groth16）
- 签名服务/钱包服务独立部署（PoC → 生产）

### 规划中（Planned）

- IoT 微支付（device-to-device，智慧城市场景）
- 多 PSP 生产接入（300+ connector 路线）
- A/B testing 路由（实验驱动编排策略）
- 微服务化（SCA 路线，按需拆分 gateway）

## Key Design Decisions

- Gateway communicates with Core via HTTP RPC (not embedded)
- Sandbox profile enables zero-dependency local development
- All state transitions are event-driven (Spring ApplicationEvent)
- Idempotency enforced at API layer (request fingerprint)
- Webhook delivery is async with exponential backoff retry
- **Dual-chain settlement (deliberate)**: `nexus-core` is the public settlement mainnet; `nexus-consortium` is a permissioned consortium/sidechain. Both are first-class chains — the product intentionally supports dual-chain, not a single settlement chain. `nexus-consortium` is consolidated into the unified build via Gradle composite build (`includeBuild`).

## Security Hardening（v2.27.0）

第三轮安全审计完成的安全加固（10个漏洞修复：5个P0 + 3个P1 + 2个P2）：

### P0 退款与交易安全（5项）

- **P0-1 退款无限次重复放款**：`RefundRequestRepository.sumPendingRefundsByOrderId` 将 EXECUTED 状态纳入退款金额统计；`DefaultRefundApprovalService.executeRefund` 执行成功后将订单状态迁移到 REFUNDED
- **P0-2 退款收款方改为付款人地址**：`DefaultRefundApprovalService.executeOnChain` 收款方从字符串常量 `"REFUND:"+refundNo` 改为 `order.getPayerAddress()`；增加模拟交易安全告警
- **P0-3 最终性投票 fail-closed**：`SignatureAggregator` 公钥为 null/empty 时 `return false`（不再跳过验签）
- **P0-4 订单端点 IDOR 防护**：`PaymentController` 的 getOrder/pay/confirm/refund 端点增加商户归属校验（`verifyMerchantOwnership`），从请求属性 `nexus.merchantId` 提取商户 ID 并校验订单归属
- **P0-5 支付确认交易绑定唯一性**：新增 Flyway V12 migration 添加 `chain_tx_hash` 唯一约束；`PaymentServiceImpl.confirmPayment` 增加 `findByChainTxHash` 重复校验

### P1 网关与签名安全（3项）

- **P1-6 Webhook 日志不再回显期望签名**：`WebhookController` 日志从 `log.warn("expected={}, actual={}")` 改为 `log.warn("Invalid webhook signature received")`
- **P1-7 网关 SecurityConfig 回归修复**：新建 `nexus-gateway/.../config/SecurityConfig.java`，启用 `@EnableWebSecurity` + `@EnableMethodSecurity`，激活 `@PreAuthorize` 注解
- **P1-8 签名审批 CAS 原子性**：`SigningApprovalRequest.Status` 新增 `EXECUTING` 中间态；`SigningApprovalService` 新增 `tryMarkExecuting`（APPROVED→EXECUTING CAS）和 `revertExecuting`（EXECUTING→APPROVED 回退）；`TxController.signTransferApproved` 在签名前 CAS、签名失败回退、`markExecuted` 失败抛异常

### P2 工具与路由（2项）

- **P2-11 HashUtil 失败抛异常**：`HashUtil.hash` catch 块从 `e.printStackTrace(); return null` 改为 `throw new IllegalStateException(...)`
- **P2-12 API 网关路由补全**：`GatewayConfig` 新增 orders/refunds/merchants/checkout/webhooks/v2 六条路由

## Security Hardening（v2.26.0）

第 26 轮安全审计工作完成的安全加固（不引入新功能，仅修复与加固）：

### 静态扫描修复（SpotBugs+FindSecBugs，5 个 SECURITY HIGH）

- `HashUtil` / `PeersCache`：`Random` → `SecureRandom`（CSPRNG 替换弱随机数源）
- `AESManage` / `SerializableUtil` / `SecurityConfig`：添加 `@SuppressFBWarnings` 抑制注解（已审计确认安全的误报/受控使用）
- 新增 `spotbugs-annotations` 依赖，统一抑制注解引入
- 所有 SECURITY category 的 HIGH bug 已清除

### SAST 安全审计修复（3 个问题）

- `JwtTokenProvider` / `FeignJwtRequestInterceptor`：硬编码 JWT 密钥 → `SecureRandom` 动态生成
- `WalletController`：`System.out.println` → `logger.debug`（消除敏感信息 stdout 泄露）

### 性能调优

- `NonceTracker`：`synchronized` → `ConcurrentHashMap.putIfAbsent`，无锁化改造，多线程 nonce 申请争用显著降低

### 组件装配增强

- `InMemoryChainDidStore`：添加 `@Component` 注解，支持 Spring 容器自动装配

### 全量回归测试基线

- 2491 个测试用例（该轮回归基线；计数随代码演进，不构成现行指标），63 个失败（全部在 gateway 集成测试，已通过 `ConnectorRegistry` 防御性 null 检查修复），6 个跳过，其余所有模块测试全部通过

## Running Locally

```bash
# Prerequisites: JDK 17+
# 注意：须在仓库根目录执行——nexus-gateway/ 内的独立构建不可用
# （gateway build.gradle 引用根构建子项目 :nexus-common / :nexus-sdk:java）
./gradlew :nexus-gateway:bootRun --args="--spring.profiles.active=sandbox"

# Or use the demo orchestrator:
cd demo
npm install && npm start   # Mock chain on :3000
node run-demo.js           # Full payment flow
```