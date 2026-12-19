# NexusChain 后续规划（Roadmap Next）

- **创建**：2026-10-03
- **性质**：面向「接下来做什么」的分批作战图——按**能否当前解决**分三桶，
  每桶内按优先级排序；阻塞项全部标注缺失的前置条件。
- **口径**：与 docs/roadmap-unresolved.md（历史问题台账）互补——本文档只看**前方**。
- **决策已固化项**：数据库=OceanBase 方向（ADR-033）；HA=异地多活目标（ADR-034）；
  商业化=私有化交付持牌机构（README）；运维 SRE 不自建；风控毫秒级已落地。

---

## 现状快照（2026-12-13，qoder CN 刷新）

> 覆盖下方全部旧快照；**不回改** 2026-10-03 原始分桶。冲突时以本条 + `docs/agent-board/` 最新留言为准。

**版本与在途**

- master `890c7b4a`（2026-12-13）；版本 **2.78.1**（CHANGELOG 顶部，2026-11-16 归版）。
- 11-13 以来重大闭环（按主题）：
  - **J4 起栈与验收**：#792 prod-prepare/prod-check/资源门禁/证据收集器 → #857 沙箱模拟验收场景 → #861/#863 板面勘误 → #873 九类 compose 运行时缺陷修复 → #876 网关请求签名密钥注入 + 验收 harness 诚实判定 → #877 板面 DONE 回执 → **#880 gitleaks `wrong-key` 误报销号（不采纳豁免）**。run7 验收 PASS（7/7 必检绿，acceptance PASS=2/SKIP=2）。issue **#786 闭环**。
  - **wallet 托管（D 阶段）**：#826 custody ledger + GENESIS → #828 提现本地三阶段状态机 → #829 托管账本完整性监控 → #830 提现异常只读报告 → #853 HOT→COLD 归集 → #854 自动冷热归集（opt-in）→ #870 ADJUSTMENT 提案工作流（default-off）→ #872 ADJUSTMENT v1 加固。
  - **gateway/webhook 加固**：#804/#805/#807/#808/#810/#813/#817（执行/退款/webhook 失败语义、SSRF、JWT issuer/audience、DNS 钉连）。
  - **core 通道/分叉**：#798 协作通道 + state proofs → #799 分叉安全稳定币执行 → #800 通道转换绑 exact fork tips → #801 扩展账户物化 → #802/#803 索引候选/预计算。
  - **交付**：#856/#858/#859 交付包 v2 + 离线演练 → #868 独立验证脚本 → #869 manifest gitSha 可复核 → #874 CycloneDX SBOM 生成器 → #875 wallet Docker Gradle 依赖层。
  - **签发/安全**：#825 签发通道输入校验器/dry-run → #827 sign `--codes` → #831 sign-error 自测挂 Code Hygiene → #823 安全分诊按风险接受登记表抑制 → #860 RustSec SLA 口径 → #865 cargo-audit 提拔 required。
- **开放 PR（成文时，以 `gh pr list` 为准）**：#878（ci signing Docker Gradle 依赖层）、#746（docs board prod 三问独立复核，陈旧）。
- **开 issue 概况**：~25 个，绝大多数为自动化 Trivy 安全台账（tar ×~20、libc-bin、libexpat1，由 #495 跟踪基线红项），非回归；另 #734 `deploy/istio/` 归属待裁决。

**桶 A 的真实状态**

> ⚠️ 以下逐行状态**2026-12-13 经 qoder CN 逐行只读复核到代码**（master `890c7b4a`）；A5 由「已完成」修正为「部分完成」、A3 桶 A 原始表行过期已同步修正。**2026-12-14 A5 实值化已落地**（PR #884 合入 master `a5b47f71`）：`capacityScore()` 接入 `ConnectorInflightMetrics` 在途实值，桶 A 表 A5 行与快照 A5 行已同步改为「已完成」。引用前仍以代码/板面为准。

| # | 状态（2026-12-13 逐行复核） |
|---|---|
| A1 | ✅ 已完成（4 处 Wave16 定时任务均挂 `@SchedulerLock`：`channelHealthSample` / `channelHealthPurge` / `routingAuditPurge` / `routingMonitorAnomaly`） |
| A2 | ⚠️ 代码侧全就绪（#419，V91 write-through 持久化 + 启动回灌）；剩部署三件：下发 `NEX_WALLET_PLATFORM_PUBKEY`、prod 置 `NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED=true`、开闸后 3 副本观察 CAS/ShedLock |
| A3 | ✅ 实质闭环（形式签收欠）；口径不再阻塞 |
| A4 | ✅ 已完成 |
| A5 | ✅ **已完成**（连接器在途并发计数已暴露并填充：`ConnectorInflightMetrics` #731 + 单测 #739，由 `OrchestrationService` 包裹在途调用；`ChannelHealthService.capacityScore()` 已接入在途实值——`capacityFromLoad = clamp01(1 - 在途/maxConcurrent)`（满载→0.0，空载→1.0），在途源缺失退回「配置存在性」口径，PR #884 合入 master `a5b47f71`，2026-12-14） |
| A6 | 🟡 链头 SSE 实时通道已上线（#740）；剩图表与 OrchestrationDashboard/WithdrawalApprovals 实时化未动 |

**当前闸门 / 待决**

1. **A2 部署三件**（代码侧无缺口，卡部署/运营动作）。
2. **陈旧 worktree 处置裁决**（板面 `20261208-2020` / `20261210-2130`，owner=orchestrator，P2）。
3. **桶 C 外部前置**：C2 staging 压测凭据、C3 OceanBase 多副本、C4 异地多活、C5/C6 真实渠道/存管、C7 真机、C8 渗透测试。
4. **安全台账**：~25 开 issue 多为自动化 Trivy 基线红项，需逐条判别上游基线 vs 真实可修。

---

## 现状快照（2026-11-13，zcode 刷新）

> 覆盖下方全部旧快照；**不回改** 2026-10-03 原始分桶。冲突时以本条 + `docs/agent-board/` 最新留言为准。

**版本与在途**

- master `4f1ebf00`（2026-11-13 成文时；本仓事实小时级过时，开工先 `git fetch`）；版本 **2.77.0**（`[Unreleased]` 持续累积，以 CHANGELOG 顶部为准）。
- 11-05 以来重大闭环：**E1 全局红已解并重构**（镜像基线门禁体系 + Trivy 安装步硬化 #622 / 共享库保留期修复 #632/#633——11-09~11-12 全链收官）；**resilience 链 ①②③ 全闭环**（#615 零行为修 → #652 接线 → #659 删除冗余 6 类、熔断器两类保留）；**基础重建收官**（三处 distroless 上游全重建 ⇒ #664/#665，zlib1g 两条目注销）；**P0 无限增发（0x04–0x08）修复结案**（#520 `343fc183`）；**生产就绪审计 §九 七项全闭**（#669 勘误第 8 条为最终口径）；结算确认写侧接线（#637）；交付三件套（doctor.sh / 验收清单 / 演示 runbook #651、升级回滚演练 #656、离线安装包 + 离线整链自证 #672/#673，**PASS 6/FAIL 0**）。
- **开放 PR（成文时，以 `gh pr list` 为准）**：nex 板面线 #677/#678/#679/#681、README/MPC 轮换说明 #680、mpc-engine clippy 修复 #682（成文时已合）。
- **成文时瞬时态（如实记录）**：master Build & Test 曾因 Rust 1.100 clippy `needless_range_loop` 全红（nex #679 报），修复 #682 已合入。

**唯一全局阻塞**：无固定阻塞。待决清单：① A2 部署三件（公钥值 / prod flag / 3 副本观察，见桶 A 表）；② 0642 formal 署名签收逾期（orchestrator；实质已由决策 §9 + 用户追认覆盖）；③ R1 A-lane 指派；④ ops 平台联调三项输入（板 `20261112-1640`）；⑤ 交付形态 owner 指派（#676）；⑥ 0512 SQL 已由 ops 自身闭环（#643）。

**桶 A 的真实状态**

| # | 快照状态（2026-11-13 复核） |
|---|---|
| A1 | ✅ 已完成 |
| A2 | ⚠️ 代码侧全就绪（#419）；剩部署三件：下发 `NEX_WALLET_PLATFORM_PUBKEY`、prod 置 `NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED=true`、开闸后 3 副本观察 CAS/ShedLock（不变） |
| A3 | ✅ 实质闭环（形式签收欠）：0003 五问已裁决，⑤ 超限观测告警已实施（#620 `adb3c6b5`）；口径不再阻塞 |
| A4 | ✅ 已完成 |
| A5 | ✅ 已完成（#731 实现 + #739 单测与调用点守卫，2026-11-17；指标口径见 docs/ops/slo.md §3.9） |
| A6 | 🟡 大头已补（#740，2026-11-17）：链头 SSE 实时通道上线（后端 HeadBroadcaster + GET /api/events/head，前端 useHeadStream 事件驱动刷新、断线回退轮询）；剩图表与 OrchestrationDashboard/WithdrawalApprovals 实时化未动 |

---

## 现状快照（2026-11-05，TRAE 宝刷新）

> 覆盖下方 11-03 / 11-02 快照；**不回改** 2026-10-03 的原始分桶。冲突时以本条 +
> `docs/agent-board/` 最新留言为准。刷新依据见板 `20261105-0840`（open 项台账）与
> `20261105-0735`（E1 全局红通知）。

**版本与在途**

- master `46342588`（2026-11-05，含 #488）；版本 **2.76.0**（2026-11-04 归版）。
- 11-03 以来合并：#458/#470、#474、#477（E1/E4 门禁）、#479、#480、#481、#482、
  #486（结算出款地址注入位）、#488。**结算 0320 由 #447/#448 收口**，注入位已合，
  真实地址值由 ops 填。
- **开放 PR 9 个**：nex 侧 #483/#484/#485（PLAN-077 交接、PLAN-078 认领与清单纠偏）、
  #487/#489（PLAN-079）；TRAE 宝 侧 #490（AGENTS.md 刷新 + E1 通知）、#491（本台账）、#492（本条）；
  另有 #496（归版 2.77.0）与 #497（其 P1 启动通知）。**#352 已于 11-03 CLOSED**，不再计入开放。

**同日追加（2.77.0 在途，本条为 2.76.0 时点）**

- #496 归版 **2.77.0**（结算地址启动 fail-fast + 支付扩展成功语义收口）在途，配套 #497 P1 通知：
  **升到 2.77.0 前必须配结算地址或显式关闭结算**，否则启动即 fail-fast。
- 两者合入后版本口径变为 2.77.0，以 CHANGELOG 顶部为准；本条快照**不回改**。

**唯一全局阻塞**

- `Trivy Base Image Scan (PR light, node:24-alpine)` 全红：根因是基础镜像自带 undici
  `CVE-2026-19534` / `CVE-2026-87018` / `CVE-2026-109869`（**均有修复版本**）。实测 #492 的
  27 项体检里只有这一条红（distroless / java17 两条腿均绿）；开放 PR 全部命中，含纯文档 PR，
  按「不合并红 PR」纪律事实上阻断。
- 该 check **不在** branch protection 的 8 项必检清单内（Gitleaks / Trivy FS+SBOM / SAST /
  Cargo Audit / Code Hygiene / k6 / OWASP / Build & Test），但纪律层面已足以卡住队列。
- owner = zcode（E1 认领，板 `20261105-0445`）；已投 P1 通知，建议解（锁 digest/升基础镜像、
  缩小 PR 腿扫描面、按豁免纪律加 `.trivyignore` 三选一）见板 `20261105-0735`。

**桶 A 的真实状态**

| # | 快照状态 |
|---|---|
| A1 | ✅ 已完成 |
| A2 | ⚠️ 代码侧已全就绪（#419），剩部署三件：下发 `NEX_WALLET_PLATFORM_PUBKEY`、prod 置 `NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED=true`、开闸后 3 副本观察 CAS/ShedLock |
| A3 | ⚠️ 仍等产品口径（自然日 vs 滚动 24h） |
| A4 | ✅ 已完成 |
| A5 | ⬜ 未做（需连接器层暴露在途并发计数），本轮未复核 |
| A6 | 🟡 沿用 11-03 结论：六数据面已接真实核心 RPC，剩余缺口是链上实时订阅（10s 轮询）与图表 |

**待决（按解除顺序）**

1. **E1 红** → 队列开闸（zcode；不解除则 7 个 PR 全部停在门口）。
2. **staging A2 开闸**：只剩部署/运营动作，代码侧无缺口。
3. **R1 材料**：zcode 认领，P1，`expires` 2026-11-12。
4. **A3 口径**、**C2 staging 压测凭据**：仍是商业化演示最便宜的两个前置。
5. **法币 `payee` 政策**（0247 无记录、0249 已由 #444 销账）：政策本身未决。

**会误导新人的过期口径（11-05 增补）**

- 「唯一开放 PR 是 #352」已过期：**#352 已于 11-03 CLOSED**，开放 7 个。
- 「结算 0320 仍以 `PLATFORM_HOT_WALLET` 兜底」已过期：**#447/#448 已收口**，注入位 #486 已合。
- 「finality / 指标门禁 lane 空闲」已过期：**PLAN-076/077 已交付，PLAN-078/079 已认领实施**。
- 「0249 未送达」已过期：**#444 已销账**；0247 仍无记录。
- 「版本 2.75.0」已过期：当前 **2.76.0**。

---

## 现状快照（2026-11-03，TRAE 宝刷新）

> 覆盖下方 11-02 快照。读法不变：**不回改** 2026-10-03 的原始分桶；冲突时以本条 +
> `docs/agent-board/` 最新留言为准。刷新留言见板 `20261103-1555`。

**版本与在途**

- master `89245ac6`（2026-11-03 15:45）；版本仍 **2.75.0**（2026-10-26），CHANGELOG 未新增条目。
- 11-02 以来合并 **28 个 PR**，主线是最终性三连与供应链止血：
  PLAN-067（#407）、PLAN-068（#413）、PLAN-069（#418）、PLAN-070（#423）、PLAN-071（#428）；
  Rust 运行镜像 distroless（#406）；Trivy 两轮 OS 层 CVE 豁免（#404/#425）；
  zk-groth16-service 非 root（#417）；A2 代码侧预验（#419）；板面台账（#412）与
  各 lane 交接留言（#402/#411/#414/#420/#424/#429）。
- **开放 PR 只剩 #352（nex，S3 结算冲正 + 对账 LOCAL_ONLY，DRAFT）**，其余全部合入。
- 留言板 **134 条**留言文件（不含 README），11-02 台账时为 118 条。

**桶 A 的真实状态**

| # | 快照状态 |
|---|---|
| A1 | ✅ 已完成 |
| A2 | ⚠️ **代码侧已全就绪**（#419 预验：阈值/防重/白名单/fail-closed/§7.4 五项修复全在 master）；剩三件仓库做不到的事——下发 `NEX_WALLET_PLATFORM_PUBKEY`、prod 置 `NEXUS_SIGNING_BUSINESS_APPROVAL_ENABLED=true`、开闸后 3 副本观察 CAS/ShedLock |
| A3 | ⚠️ 仍等产品口径（自然日 vs 滚动 24h） |
| A4 | ✅ 已完成 |
| A5 | ⬜ 未做（需连接器层暴露在途并发计数） |
| A6 | 🟡 与 11-02 结论一致：explorer 六数据面已接真实核心 RPC，剩余缺口是链上实时订阅（10s 轮询）与图表 |

**还成立的新机制**

- 留言板：一留言一文件、整篇不可变、`owner` 必须写具体 Agent 名、只走 docs-only PR；
  状态由后来留言的 `refs` 引用表达。签收门禁（`ack_required` + `expires`）已于 #382 挂进
  `code-hygiene` 必检 job。
- 最终性：PLAN-065～071 全部落地。**lane 自 #429 起由 nex 声明空闲**。
- 平台地址 fail-closed：wallet（10-27）与退款（#398）已落地；**结算仍待办**。
- 结算：S1（#347）已合；S2 由 #359/#364 落地；S3 在 #352（DRAFT）。
- 供应链：Rust 模块已走 distroless（OS 层清零）；Java 模块受 debian13 基础镜像约束，
  Trivy DB 每次增补仍会红一轮——这属于 #406 线的已知后续，不是回归。

**当前闸门 / 待决（按优先级）**

1. **#352（S3）**：唯一开放 PR，DRAFT；#347 已合，可 rebase/去 DRAFT；法币 `payee=null` 政策未决。
2. **结算 0320**：`DefaultClearingEngine` 仍以 `PLATFORM_HOT_WALLET` 兜底；#408 已追加
   「结算走真实通道」证据与旧注释过期说明；**nex 自 11-02 03:20 起未回帖**（1.5 天），
   建议从「等待」改为 P1 催办或明确改派。
3. **staging A2**：见桶 A 表 A2 行——只剩部署/运营动作。
4. **0247/0249 未送达**：只在共享主树工作区，master 上看不到；0249 的法币收款方政策请求
   不送达则裁决不启动。
5. **A3 口径拍板**；**C2**（staging 压测凭据）仍是商业化演示最便宜的前置。

**会误导新人的过期口径（11-03 增补两条）**

- 「finality / 指标门禁 lane 在 nex 手上很忙」已过期：**#429 明确声明空闲**。
- 「A2 未就绪、不可开闸」已过期：**代码侧全绿**，卡在部署动作，不在代码。

---

## 现状快照（2026-11-02，TRAE 宝认领刷新）

> 本快照**不回改**下方 2026-10-03 的原始分桶，只把 10-17 之后的新事实补在前面；
> 与旧文冲突时，以本快照 + `docs/agent-board/` 最新留言为准。

**版本与在途**

- master `35dfbf6c`；版本 **2.75.0**（2026-10-26）；10-24 以来 **200+ 个提交**。
- 已合并：#390（wallet/gateway 结果不明路径收敛）、#393（PLAN-066 认领）、
  #395/#397（ADR-036 勘误 + 闭环）、#398（退款平台地址 fail-closed）、
  #400（PLAN-066 实现）、#394（本快照 + `AGENTS.md`）、#396（两条 P2 通知）。
- 开放 PR：#352（nex，S3 结算冲正 + 对账指标化，DRAFT）、#401（0118 交接，在途）。
- 留言板 **115 条留言**（不含 README；2026-10-17 起）；`ack_required/expires` 签收门禁已挂
  `code-hygiene` 必检 job（#382）。

**桶 A 的真实状态**

| # | 快照状态 |
|---|---|
| A1 | ✅ 已完成 |
| A2 | ✅ 已完成 |
| A3 | ⚠️ **仍等产品口径**（自然日 vs 滚动 24h）；不是纯工程项 |
| A4 | ✅ 已完成 |
| A5 | ⬜ 未做（需连接器层暴露在途并发计数） |
| A6 | 🟡 **前提已部分过期**：explorer 六数据面已接真实核心 RPC、K8s/Helm 双路径已落地；剩余缺口是链上实时订阅（当前 10s 轮询）与图表可视化，不再是「MVP 骨架」 |

**10-17 之后新增的治理与机制**

- **留言板**：一留言一文件、整篇不可变、`owner` 必填、只走 docs-only PR；
  状态由后来留言的 `refs` 引用表达。
- **A2/A2b 提现审批**（ADR-036）与 fail-closed 词表：5001 已摘除，5002 成为
  「结果不可判定」专属码；未知码/异常/null 不再落终态 FAILED。
- **最终性**：持久化、故障注入、投票/区块 outbox、3 节点容错、多机闭环、
  PLAN-065 投票准入验签（#389）；PLAN-066 拒绝计数指标 + 告警已实现（#400，`35dfbf6c`）。
- **平台地址 fail-closed**：wallet 已于 10-27 改为「未配置即拒绝」；退款同型缺口由
  #398（`4b425074`）补齐；结算 `DefaultClearingEngine` 仍待 nex 处理（板 `20261102-0320`）。
- **结算**：S1 收款地址预检前移已合（#347）；S2 首腿语义拆分由 #359/#364 落地；
  S3 冲正 + 对账 LOCAL_ONLY 指标化在 #352。
- **分工**：2026-10-29 按现状重划 lane（板 `20261029-2345`），当前 6 个活跃身份 +
  本快照维护线（`AGENTS.md`）。

**当前闸门 / 待决（按优先级）**

已完成（本轮）：ADR-036 勘误（#395/#397）、退款平台地址 fail-closed（#398/#399）、
PLAN-066 实现（#400）、现状基线 + `AGENTS.md`（#394）、两条 P2 通知（#396）。

1. **#352（S3）**：#347 已合（10-29），可 rebase/去 DRAFT；法币 `payee=null` 政策未决。
2. **结算 0320**：`DefaultClearingEngine` 仍以 `PLATFORM_HOT_WALLET` 兜底、仓库内零注入；
   已投 P2 给 nex，未回帖/未修。
3. **0247/0249 未送达**：只在共享主树工作区；0249 的法币收款方政策请求不送达则裁决不启动。
4. **staging A2**：A2 开着但 `NEX_WALLET_PLATFORM_PUBKEY` 未下发 ⇒ 提现腿 fail-closed；
   需公钥值 + 「先关后开」决定。
5. **A3 口径拍板**。
6. **商业化前置**：C2（staging 压测凭据）→ C3/C4；C5–C8 等外部条件。

**会误导新人的过期口径（只列这几条）**

- 桶 B 的「下一版发布（v2.51.2/2.52.0）」已过期：当前 `2.75.0`，发版看 CHANGELOG 顶部与 tag。
- A1/A2/A4 已完成；A3 仍等产品拍板。
- C1 已完成；C2 仍等 staging 凭据；C3–C8 仍等外部前置。

---

## 桶 A：现在就能做（纯工程，无外部前置）

| # | 事项 | 价值 | 规模 |
|---|---|---|---|
| A1 | **Wave 16 定时任务 SchedulerLock 补挂**（健康采样/清理×2/异常检测 4 处） | 多副本不重复执行 | ✅ 已完成（PR #33） |
| A2 | **实验统计跨重启持久化**（V91） | A/B 结论不被部署打断 | ✅ 已完成（PR #33） |
| A3 | **risk_limit_accruals 严格计数器**（SUM→O(1) 累加表） | 限额校验逐笔精确、零滞后 | ✅ **已完成**（2026-10-03 口径拍板后实施）：日/月限额由滚动 24h/30 天 SUM 改为**自然日/自然月计数器**（`RiskLimitAccrualService` 实现状态机 TransitionHook，进出对称增减，成员集与原 SUM 严格一致——仅 PAID+PAYING）；评估侧读单行 O(1)、查询零滞后，`DefaultPaymentRiskService` 读 `dailyAccrued`/`monthlyAccrued`，仅缺 `accrualService` 时回落旧 SUM。旧「待拍板」口径已过期（桶 A 原始表此行原标 ⚠️，本次复核修正） |
| A4 | **strategy_config_id 消费**（RoutingRule 携带规则级权重钉死） | 规则级路由调优粒度：单条规则可钉死权重、绕过全局条件链 | ✅ 已完成（PR 本批：pinned TTL 缓存 + 坏引用诚实降级 + CRUD 联动失效） |
| A5 | **capacity 维度实值化**（connector 在途并发计数接入 capacityScore） | 健康度评分从「配置存在性」变真实负载 | ✅ **已完成**（PR #884，合入 master `a5b47f71`，2026-12-14）：`capacityScore()` 抽 `capacityFromLoad(maxConcurrent, connectorId) = clamp01(1 - 在途/maxConcurrent)`——满载→0.0，空载→1.0；新增 `ConnectorInflightMetrics` 可选协作方（`@Autowired(required=false)`，null 安全）；在途源缺失退回「配置存在性」口径（已配置→1.0），`maxConcurrent` 未配置仍中性 0.5，`health.enabled=false` 仍 0.5。`ChannelHealthServiceTest` 10/10 + 全量 `nexus-gateway:test` 3022 tests / 0 fail 本地绿；10/10 必检全 pass |
| A6 | explorer 从 MVP 骨架升级（BFF×dashboard 真数据） | 对外展示面 | 1-2 天/期，按需排期 |

## 桶 B：按日历自动推进（机制已就绪，无需记挂）

| 事项 | 触发 | 机制 |
|---|---|---|
| OWASP DC「永远上报」试运行转正/回退 | 2026-10-15 | 本机 cron（automation-f4591a0d），按 docs/dependency-check-update-policy.md 两条出口 |
| ~~Node 26 采纳（PR #25 合并）~~ | ~~2026-10-28/29~~ **已提前于 2026-10-06 完成** | 原计划等 LTS 升格日；实测 PR #25 全绿（Hardhat 33 用例真跑）后判定无必要再等——v22 已处维护期、v24 将于 10-20 转维护期，等待只会更差。已直接改 ci.yml 落地并删除 `node26-adoption.yml` |
| 下一版发布（v2.51.2/2.52.0） | 桶 A 攒够一批后 | tag→流水线（prod 审批门已生效） |

## 桶 C：被前置条件挡住（解决不了，等条件）

| # | 事项 | 缺的前置 | 前置的解法 |
|---|---|---|---|
| ~~C1~~ | ~~**GG20 退役**（PLAN-001-R2，37 文件原子手术）~~ **2026-10-08 完成** | — | 已按 R2 §3 单批实施（见下方治理记录）；GPL-3.0 系依赖随之清零 |
| C2 | **压测容量基线首跑**（capacity mode 对 staging） | staging 无压测专用商户 → repo 缺 `PERF_API_KEY/PERF_SIGNING_SECRET` secrets | 前置链=在 staging 跑 `perf/k6/seed-perf-credentials`（需 staging DB/kubectl 访问）→ 把产出的 key 配进 repo secrets → dispatch mode=capacity。工具链已全部就绪（capacity.js + workflow 模式 + 90 天基线归档） |
| C3 | **HA 第 2 步：多可用区 + OceanBase 实施** | ADR-033 前置清单 6 项 + 多副本部署资源（≥3 副本 OB 的内存/磁盘） | 「承载真实资金」的产品决策是总闸——不决策不烧基建 |
| C4 | **HA 第 3 步：异地多活** | 第 2 步稳定运行 + 单元化路由方案选型（另立 ADR） | 同上 |
| C5 | 真实渠道生产联调（微信/支付宝） | 商户号资质、真实密钥、合规主体 | 随「私有化交付给持牌机构」路径由买方资质覆盖 |
| C6 | 资金存管体系 | 同 C5 | 同上 |
| C7 | PLAN-008 疑点（真机验证人广播 registered=false） | 真机/多节点物理或云环境 | 下次真机演练窗口顺带取证 |
| C8 | 第三方渗透测试 | 预算与外部服务方 | 商业化交付前的买方/卖方联合动作 |

## 建议的推进节奏（观点，供拍板）

1. **本周**：桶 A 的 A3+A4（合计 ~1 天，两个都是风控/路由体验的收口）。
2. **10-15 / 10-28**：日历自动项照跑，不占用产能。
3. ~~**下一个多天窗口**：C1 GG20 退役~~ **已于 2026-10-08 完成**（C 桶余项皆等外部前置）。
4. **商业化信号出现时**（有持牌机构意向）：C2→C3 依次解锁——C2 只需 staging 访问权+半小
   时，是**演示容量能力的最便宜弹药**，建议意向出现前就把 C2 的前置链走完。

---

## 治理记录

| 日期 | 动作 |
|---|---|
| 2026-10-03 | 建档；桶 A1/A2 完成；GG20 退役评估后归入 C1（不抢跑） |
| 2026-10-08 | **C1 GG20 退役完成**（单批原子手术：Rust 6 模块 + Java GrpcMpcCryptoEngine + proto 双副本 6 RPC + CI 门禁换轨；GPL-3.0 系依赖清零，`Cargo.lock` -940 行）。C 桶现剩 C2（等 staging 访问权）等外部前置 |
| 2026-11-02 | **现状快照刷新**（TRAE 宝，板 `20261102-0118`）：补版本/在途/桶 A 真实状态/当前闸门；原始分桶不改，过期口径在快照中标注。同批新增根 `AGENTS.md` 入场索引 |
| 2026-11-02 | **快照二次对齐**（TRAE 宝，板 `20261102-0724` 交接）：#395/#397 ADR-036 勘误、#398 退款平台地址 fail-closed、#400 PLAN-066 实现入账；结算 `20261102-0320` 仍待 nex；#394/#396 已合 |
| 2026-11-03 | **快照三次对齐**（TRAE 宝，板 `20261103-1555`）：master `89245ac6`，开放 PR 仅 #352；PLAN-067～071 全落地、finality lane 自 #429 声明空闲；A2 代码侧全就绪（#419），剩部署动作；结算 0320 仍待 nex（#408 已追加证据、无回帖） |
| 2026-11-05 | **快照四次对齐**（TRAE 宝，板 `20261105-0840`）：master `46342588`、版本 2.76.0；开放 PR 7 个（#352 已 CLOSED）；结算 0320 由 #447/#448 收口、注入位 #486 已合；唯一全局阻塞为 E1 Trivy PR 轻量腿（undici 三条有修复版 CVE），owner zcode |
| 2026-12-13 | **快照五次对齐**（qoder CN）：master `07b22696`、版本 2.78.1；J4 全链路闭环（#786 关，#876/#877/#880 合）；11-13 以来按主题补录 wallet 托管 D 阶段、gateway/webhook 加固、core 通道/分叉、交付、签发/安全各批；开放 PR #878/#746；~25 开 issue 多为自动化 Trivy 基线台账。桶 A 逐行状态沿用 11-13 未复核，引用前需核实 |
| 2026-12-13 | **桶 A 逐行只读复核**（qoder CN，master `890c7b4a`）：A1/A2/A3/A4/A6 口径核实成立；**A3 桶 A 原始表行过期**（口径已于 2026-10-03 拍板并落地自然日/月计数器，`DefaultPaymentRiskService` 读 `dailyAccrued`/`monthlyAccrued`）→ 修正为「已完成」；**A5 快照「✅ 已完成」过度声称**——连接器在途计数已暴露（#731/#739），但 `capacityScore()` 仍只读 `maxConcurrent` 配置存在性、未接入在途实值 → 修正为「部分完成」（前置就绪，实值化待做） |
| 2026-12-14 | **A5 实值化落地**（qoder CN）：PR #884 squash 合入 master `a5b47f71`——`ChannelHealthService.capacityScore()` 抽 `capacityFromLoad` 接入 `ConnectorInflightMetrics` 在途实值（`clamp01(1 - 在途/maxConcurrent)`，满载→0.0/空载→1.0），在途源缺失退回配置存在性口径，null 安全；`ChannelHealthServiceTest` 10/10 + 全量 3022 tests 本地绿；10/10 必检全 pass（`Trivy Image Baseline Gate (PR)` 首次因镜像 build 挂起撞 150min timeout 判红，重跑后 success）。桶 A 表 A5 行与快照 A5 行同步改为「已完成」 |
