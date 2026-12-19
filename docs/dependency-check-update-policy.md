# OWASP Dependency-Check 版本与覆盖策略（官方 Gradle 插件）

## 概述

本文档定义检查引擎（OWASP Dependency-Check）在本仓库的**引入方式、版本纳管、更新流程
与覆盖度保证**，用于防范供应链攻击风险，并防止「扫描绿了、但其实什么都没扫到」
（空心绿）被误读为安全结论。

## 当前引入方式（2026-10-01 起，PR #17）

| 项目 | 值 |
|------|-----|
| 引入方式 | 官方 Gradle 插件 `org.owasp.dependencycheck`（**不再使用** docker 镜像 / GitHub Action） |
| 版本 | `13.0.0`（钉在根 `build.gradle` 的 `plugins{}`，**不得用动态版本**） |
| 解析源 | Gradle Plugin Portal（`settings.gradle` 的 `pluginManagement` 首项）；注意 **Maven Central 自 11.0.0 起不再发布该插件** |
| 引擎内核 | `dependency-check-core:13.0.0`（由插件 POM 传递） |
| 扫描对象 | 解析后的依赖图坐标（`scanConfigurations = ['runtimeClasspath']`），**不再**是归档文件级识别 |
| 生效条件 | 必须显式传 `-PowaspScan`（理由见下） |
| 执行位置 | `.github/workflows/security-scan.yml` 的 `owasp-dependency-check` job（`workflow_dispatch` / `push master` / 周 cron；**同仓库 PR 也真跑** —— 「永远上报」已于 **2026-10-19 转正**，见下文「转正结论」节） |
| 阻断阈值 | `failBuildOnCVSS = 9.0f`（CRITICAL 才红） |
| 抑制基线 | `config/dependency-check-suppressions.xml` |
| 报告 | `build/reports/dependency-check/dependency-check-report.{html,json}` |

> ✅ **已关闭的历史缺口**：2026-09-10 ~ 2026-10-01 期间该 job 用
> `docker run owasp/dependency-check:latest` 执行 —— 属**浮动 tag、未钉 digest**，
> 每次运行可能拉到不同引擎版本（门禁结果不可复现）；且它**解析不出 Gradle 依赖图**
> （实测 CPE 命中 0/54，见 `docs/audit/2026-09-29-ci-gate-and-mpc-default-findings.md` §10）。
> PR #17 起改为插件路径：**浮动 tag 缺口消失**，引擎版本由 `plugins{}` 中的精确版本号固定。

### 为什么用 `-PowaspScan` 开关，而不是默认生效（刻意的，不是遗漏）

上游插件会把 `dependencyCheckAnalyze` / `dependencyCheckAggregate` 挂到 `check` 任务上。
而本仓库 `ci.yml` 的 **Build & Test** 跑的是 `./gradlew check`，且**没有** `NVD_API_KEY`：
若插件默认 apply，该 job 会被拖去下载约 20 分钟的 NVD 库并失败（每次 PR 时长翻倍且必然红）。

因此根 `build.gradle` 采用 `plugins{} apply false` + `if (project.hasProperty('owaspScan'))` 门控。
**两个失效方向都是响的，不会静默通过**：

- 有人去掉 `-PowaspScan`：DC 任务不存在 → `./gradlew dependencyCheckAggregate` 直接
  「task not found」→ job 立刻红（而不是"跳过扫描却绿"）；
- 有人去掉 `hasProperty` 门控：`./gradlew check` 会拉 NVD → Build & Test 剧慢/变红，立刻可见。

本地实证（`verify-owasp-gradle.ps1`）：

| 断言 | 结果 |
|------|------|
| `./gradlew help`（不给开关） | `exit 0`，任务表中 **dependencyCheck 命中 0 次** |
| `./gradlew dependencyCheckAggregate -PowaspScan --dry-run` | `exit 0`，聚合任务存在（DSL 全键被接受） |
| `./gradlew check --dry-run` | `exit 0`，**dependencyCheck 命中 0 次**（Build & Test 不受影响） |

## 版本引用规则

**强制要求**：插件版本必须是**精确版本号**（如 `13.0.0`），禁止 `latest.release`、`+`、
`[13,)` 等动态/范围版本 —— 与「Action 必须钉 40 位 SHA」同理：门禁引擎自身必须可复现。

```groovy
// ✅ 正确：精确版本
id 'org.owasp.dependencycheck' version '13.0.0' apply false

// ❌ 错误：动态/范围版本（引擎可被上游悄然替换，门禁结果不可复现）
id 'org.owasp.dependencycheck' version 'latest.release'
id 'org.owasp.dependencycheck' version '13.+'
id 'org.owasp.dependencycheck' version '[13,)'
```

**已知未实施项（诚实记录，勿当成已做）**：本仓库**尚未**启用 Gradle 依赖校验
（`git grep verification-metadata` 无命中，CI 也未跑 `--write-verification-metadata`），
因此插件 jar 及其传递依赖的**哈希未被固定**：精确版本号挡住了"版本漂移"，但挡不住
"同一版本被替换产物"。补法与代价见审计 §13 的「未关闭项」。

## 更新频率

- **常规**：每季度检视一次（与依赖升级同批），关注插件 release notes 与引擎 NVD 客户端变更
- **紧急**：上游发布安全修复 / 当前版本被报漏洞 / NVD API 变更导致 CI 红

## 更新审批流程

1. **发起**：改根 `build.gradle` 的 `plugins{}` 版本号，开 PR（base = master）
2. **验证**：PR 必须附以下证据
   - 版本号、发布日期、变更摘要（release notes 链接）
   - 「验证清单」中三项本地断言的**实际输出**
   - 一次 `workflow_dispatch` 的实跑链接（含覆盖度自检输出）
3. **审批**：安全负责人复核并批准
4. **合并**：合并到 master，并**立即**手动 `workflow_dispatch` 一次，确认新引擎真能出结果
5. **记录**：更新本文档「当前引入方式」表 + 审计文档

## 责任人

| 角色 | 职责 | 默认人员 |
|------|------|---------|
| 发起人 | 发起版本更新 PR | 开发工程师 |
| 审核人 | 审核更新安全性与必要性、复核覆盖度证据 | 安全负责人 |
| 执行人 | 合并并跑 `workflow_dispatch` 复验 | DevOps 工程师 |

## 验证清单

更新版本（或改动 DC 接线）时必须逐项确认 —— **每条都要求可复现的证据**：

- [ ] 插件来自 Gradle Plugin Portal 的官方 `org.owasp.dependencycheck`
- [ ] 为精确版本（非动态/范围）
- [ ] `./gradlew help` → `exit 0`，且任务表中 **dependencyCheck 命中 0 次**
- [ ] `./gradlew dependencyCheckAggregate -PowaspScan --dry-run` → `exit 0`
- [ ] `./gradlew check --dry-run` → `exit 0`，且 **dependencyCheck 命中 0 次**（Build & Test 不被污染）
- [ ] `workflow_dispatch` 实跑：OWASP job `success`
- [ ] **覆盖度自检通过**：条目数 > 0 且「已识别（CPE/漏洞 ID）」> 0
      （2026-10-01 起为 0 时该步骤**会失败**，见下节）
- [ ] artifact `owasp-dependency-check-report` 可下载，HTML + JSON 齐备
- [ ] 本文档已同步更新

### 「永远上报」转正结论（✅ 2026-10-19 已决执行 —— 完善路径）

**背景**：本 job 原只在 `push master` / 周 cron / `workflow_dispatch` 上产生结论，PR 路径下不产出
任何结论（`if: github.event_name != 'pull_request'`），因而不能被设为 required check（会复现审计
§11 的「永不上报」死锁）。2026-10-01 ~ 2026-10-15 做「永远上报」试运行：PR 路径也真跑并上报，
用**真实成本/稳定性数据**决定去留。

**决议（2026-10-19，用户拍板「完善他」）**：**保留并转正** —— 同仓库 PR 恒真跑（`if` 定档为
最终形态），本 job 保持在 required contexts；fork PR 跳过（显示 `skipped`，不伪装成绿）语义保留。
**不走替代/摒弃**：与 Trivy（镜像层 JVM 覆盖）为互补关系、Dependabot（升级 PR 供给）各司其职，
无冗余替代物；且首扫即抓到 13 个真 CRITICAL（见上文「首次真实处置」），不可摒弃。

**触发矩阵（转正后即为最终语义）**

| 触发 | 是否扫描 | checks 列表里的表现 |
|------|----------|---------------------|
| 同仓库 PR（head 在 `Levango7/NexusChain`） | ✅ 真跑全量（依赖图 + NVD） | 真实结论（绿/红都可见；已在 required） |
| fork PR | ❌ 跳过（无 `NVD_API_KEY` secret） | `skipped`（如实显示，**不伪装成绿**） |
| `push master` / 周 cron / `workflow_dispatch` | ✅ 真跑（与以前一致） | 真实结论 |

**成本与配套**：冷启动 46m05s（独占）~ 3h03m（与 master 侧扫描并发抢 NVD 配额，2026-10-01
实测）——因此「缓存 NVD 漏洞库目录」两步（`~/.gradle/dependency-check-data`，key 按 ISO 周轮换）
为**永久配套**（转正后保留，勿删）；命中缓存后是**增量更新**。

**评估数据（2026-10-17 对最近 26 次 run 逐次计量）**

| # | 指标 | 通过线 | 实测结论 |
|---|------|--------|----------|
| 1 | 同仓库 PR 墙钟时间（冷/热缓存） | 热缓存 ≤ 10 分钟 | ✅ min 2.1 / **中位 6.0** / max 20.4 分钟（长尾为 NVD 取数速度；「缓存 NVD」步骤 26/26 success，非冷启动） |
| 2 | 失败是否可归因 | 网络类失败偶发且可区分 | ✅ 三类形态各带显式文案：缺 key 守卫（秒级红+指引）/ 覆盖度自检（`::error::` 明示能力回退）/ 扫描结论（CVSS≥9）；唯一红 = 超时截断（外部取数慢，非结论） |
| 3 | 缓存命中与体积 | 未把仓库 10GB 缓存挤满 | ✅ ISO 周轮换（一周至多一条主键）+ 跨周 restore-keys 增量基线；未见配额告警 |
| 4 | 与 push/cron 的 NVD 配额互挤 | 不出现小时级退化 | ✅ 26 次无小时级运行（冷启动/并发抢配额形态已由缓存 + 超时计划覆盖） |
| 5 | fork PR 的 `skipped` 在 branch protection 下的判定 | 实测，不预设 | ⚠ 本仓为单一 owner（User 账号）无 fork PR 实际流量，无从实测；**保守处理**：未来若出现 fork 协作，先小号实测再放行（红线见下方历史注记） |

**历史注记（保留备查，勿删——本仓踩过形态的完整教训）**

> **⚠ 2026-10-06 实测**：本 job **已在** required 列表（`gh api …/required_status_checks` 实测
> 8 条，含 `OWASP Dependency-Check`；另 7 条：Gitleaks / Trivy fs / SpotBugs / Cargo Audit /
> Code Hygiene / k6 Smoke / Build & Test）。由此两条红线：
> ① 「required × 该 job 在 PR 上永不产生状态」= GitHub 永远停在
> "Expected — Waiting for status to be reported"，PR 卡死（**不是变绿**）——因故若要改
> `if` 的方向，**必须与 required contexts 联动评审**（撤 `if` 前先撤 required，或同批做）；
> ② fork PR 的 `skipped` 与 required 的交互未经实测（评估项 5），处理前不要假设。
> 本仓历史上已因相近组合红过一次：PR #51/#52 的 `Trivy Filesystem Scan + SBOM` 在缺
> proxy-addr 修复的分支上判红，说明 required 列表是真拦的。

**转正后的维护约束**：不改 `failBuildOnCVSS = 9.0f`（放宽容阈值需单独论证）；豁免只走
`config/dependency-check-suppressions.xml`（附证据与到期日）；`if` 任何改动需与 required
contexts 联动评审；NVD 缓存两步不得删除（PR 真跑的成本前提）。

#### Dependabot 的定位与修复（2026-10-19，同一轮 SCA 治理）

发现：`.github/dependabot.yml` 自 v2.24.0 引入以来**从未产出任何 PR**（`gh pr list --author
app/dependabot --state all` 为空）——根因是配置含**非 schema 键**（`auto-merge:` 不是
dependabot.yml 的合法字段）且 `reviewers` 引用团队 `nexus-chain/maintainers`（本仓 owner 为
User 账号，无团队概念）；GitHub 对无效配置整体不执行。已修复：移除无效键，保留标准字段
（patch 自动合并如需启用须配专用 workflow，不得写非标准键）。

分工定位（三者互补，互不替代）：

| 工具 | 职责 | 时机 |
|------|------|------|
| **Dependabot** | 版本升级 PR 供给（人工审查合并） | 每周（周一~周三，按生态） |
| **OWASP DC** | 依赖图全量 CVE 匹配 + CVSS≥9 阻断 + 覆盖度自检 | PR（同仓库）/ push / cron |
| **Trivy** | 镜像/文件系统层扫描（含镜像内 JVM 与其它生态） | PR / push |

边界（诚实）：配置含根 `build.gradle` + `nexus-gateway` + `nexus-bridge` 三目录；6 个
includeBuild composite 构建根（consortium / settlement / compliance / analytics / oracle /
api-gateway）**未纳入**（如需请逐目录新增 gradle 条目并评估 PR 洪峰）。

## NVD API Key 配置（✅ 已完成，job 已恢复阻断语义）

### 现状（2026-10-01，PR #17 切换插件后）

| 项目 | 值 |
|------|-----|
| secret | `NVD_API_KEY`（仓库 Actions secrets，2026-09-30 创建） |
| 注入方式 | workflow 以 `env: NVD_API_KEY` 传入 → 根 `build.gradle` 读该环境变量赋给 `dependencyCheck.nvd.apiKey`（**不经命令行参数**，避免 key 进进程表/日志） |
| 限速 | `nvd.delay = 8000`（毫秒） |
| 数据目录 | `GRADLE_USER_HOME/dependency-check-data`（可被 CI 缓存复用，避免每次重下） |
| job 阻断性 | **阻断**（`continue-on-error` 已于 2026-10-01 摘除） |
| 首次合格证据（docker 路径） | run `36784537663`：22:31:36Z → 22:51:48Z，**20 分 12 秒**，`success`；报告 `scanInfo.dataSource` 含 `NVD API Last Checked = 2026-09-30T22:51:36Z`（engine 13.0.0） |
| 插件路径证据 | run `36803239132`（PR #17 分支 dispatch）—— 实测数字见下节 |

**判定依据（为什么这能证明"key 有效、且确实在用 NVD 库"）**：缺 key 时该 job 约 5~7 秒
即 `exit 1`（下方守卫），而合格运行是**分钟级**且报告里留有 NVD 拉取时间戳 ——
两面互证（不是同名不同源的库）。

该守卫**保留不动**（刻意设计，不是缺陷）：与其静默跳过让人以为扫描过了，不如明确报错
并给出申请地址。

```bash
if [[ -z "$NVD_API_KEY" ]]; then
  echo "::error::缺少 NVD_API_KEY secret——NVD 已强制 API key，匿名无法拉取漏洞库。"
  exit 1
fi
```

### 覆盖度实测：空心绿（历史证据）→ 真覆盖（PR #17 起）

**历史（docker 路径 + 文件级扫描，run `36784537663`）—— "空心绿"的证据，保留备查：**

| 指标 | 实测值 |
|------|--------|
| `dependencies` 条目数 | 54 |
| 构成（`.js` / `.json` / `.jar`） | 37 / 15 / 2 |
| **取得 CPE（`packages`）的条目** | **0 / 54** |
| `vulnerabilities` 条数 | 0 |
| JVM 侧 | 仅 2 个 `gradle-wrapper.jar`；**完全未解析 Gradle 依赖图** |

**那里的含义**：该 job 只做**文件级识别**，没有取得任何可比对 NVD 的包坐标，对依赖漏洞的
**实际检测力为零** —— 它的绿 ≠ 依赖无漏洞。同期 JVM 覆盖完全由 **Trivy 镜像扫描的
`Java (jar)` 层**承担（run `36780102329`：`nexus-core` 镜像「Java (jar) Total: 4 (HIGH: 4)」
由红转绿）。

**现在（插件路径 + `runtimeClasspath` 依赖图，PR #17，run `36803239132` 实测）**：扫描对象换成
**解析后的 GAV 坐标**，条目数 **252**（`.jar 242 / .dll 9 / .json 1`），其中**取得 CPE 的 242 条
（96%）**，报出 **141 条漏洞**（CRITICAL 19 / HIGH 45 / MEDIUM 75 / LOW 2，去重后 13 个 CRITICAL CVE）
—— 对比旧路径 **0 / 54** 条可取 CPE：**这才是可参与 NVD 比对的真覆盖**。

| 指标 | 旧 docker（`36784537663`） | 新插件（`36803239132`） |
|------|---------------------------|------------------------|
| 条目数 | 54 | **252** |
| 取得 CPE | **0** | **242** |
| 漏洞数 | 0 | **141** |
| 覆盖对象 | 仓库文件（37 个 `.js`） | **19 个模块的 runtimeClasspath** |

> **重要**：**首次运行 red 是预期结果，不是迁移失败** —— `failBuildOnCVSS=9.0f` 被 13 个 CRITICAL
> 触发（详见审计 §13.4）。这说明门禁**第一次就抓到了真问题**；整改清单（netty/kotlin 升版、
> `nexus-sdk/java` 补 `ext['tomcat.version']`、quartz 证据化抑制）见审计 §13.5。

#### 模块级 BOM 覆盖的坑（2026-10-01 实证，必须记住）

`io.spring.dependency-management` 的 `ext['tomcat.version']` 覆盖**只在本项目内生效、不跨模块传播**。
仓库里的 tomcat 修复只加在 5 个模块，`nexus-sdk/java`（`java-library`，**不产出镜像**）因此
按自己导入的 Boot BOM 解析回 **11.0.24** —— 而 **Trivy 镜像扫描结构上看不到它**（没有镜像）。
**规则：抬版/覆盖必须逐个模块核查；"+1 个新模块"就意味着"+1 次核查"。**


#### 覆盖度自检的语义（2026-10-01 PR #17 起**收紧**）

`security-scan.yml` 的**「扫描覆盖度自检」**步骤每次运行都把关键数字（条目数 / 已识别 /
含漏洞条目 / `NVD API Last Checked`）打印到日志与 Job Summary，并作如下判定：

| 情形 | 旧（PR #16） | 新（PR #17） |
|------|-------------|-------------|
| 报告缺失，且扫描步骤本身失败/跳过 | `::warning::` | `::warning::`（job 已红，不重复制造噪声） |
| 报告缺失，但扫描步骤自称 `success` | `::warning::` | **`::error::` + 非零退出**（自称成功却没产出报告 = 没真跑） |
| 条目数 = 0 | `::warning::` | **`::error::` + 非零退出**（未解析到任何依赖） |
| 已识别（CPE/漏洞 ID）= 0 | `::warning::` | **`::error::` + 非零退出**（扫描能力回退） |
| 识别率 < 50%（但非 0） | 无 | `::warning::`（能力指标偏低，先不阻断） |
| 正常 | 打印 | 打印 |

**关键区分**：升级为失败的只有**覆盖度**，**不是漏洞数** —— 本步骤不会因为"有漏洞"而失败
（那是 `failBuildOnCVSS = 9.0f` 的职责），它保证的是"绿"绝不可能是"什么都没扫到"。

### PR / push 路径改为「只读缓存库」（2026-10-22，本 PR 提案）

**背景**：2026-10-21 ~ 10-22，NVD 侧持续拥塞（引擎对同一条分页请求反复重试、
单次请求 33 分钟仍取不完），导致本 job 连续多次以 `rc=124` 收场。它是
**required context**，于是**拥塞期间所有 PR 都被阻塞**（同期 master 的 push 流水线
同样红）—— 这是外部服务问题，却由每个 PR 承担代价。

**改动**：PR / push 路径给引擎加 `-Dodc.autoupdate=false`（引擎设置 `odc.autoupdate`，
已在 dependency-check-core 13.0.0 的 `Settings$KEYS` 中核对），即**只使用缓存库、
不做在线更新**；`schedule`（周 cron）与 `workflow_dispatch` 仍做在线更新，负责刷新缓存库。

| 路径 | 是否在线取 NVD | 失败影响 |
|------|----------------|----------|
| PR / push | 否（只读缓存库） | 只受"缓存缺失"影响 ⇒ 明确报错，要求先跑一次刷新 |
| schedule（周）/ workflow_dispatch | 是（刷新缓存库） | 只红那一次定时任务，**不卡任何人**；缓存保留上一次成功版本 |

**新鲜度口径（必须如实理解，不要夸大）**：PR 门禁用的是**缓存库的新鲜度**（周级），
而不是"每次扫描即取最新"。这与本文件既有表述一致（「首次全量拉取 NVD 约 20 分钟，
**7 天内复用只需数秒**」）。报告里的 `NVD API Last Checked` 会如实打出该库的时间戳，
运维据此判断新鲜度；覆盖度自检照常打印。

**代价（明确记录）**：漏洞库比"每次即取"最多旧 7 天 ⇒ 这 7 天内新披露的 CVE
可能不在本门禁的判定范围内。这是**用检测新鲜度换门禁可用性**的取舍，需安全负责人确认；
若不接受，退回"只做重试预算减压"（PR #174）并接受"拥塞时全员被阻塞"。

**未做**：把刷新改成每日（多一次定时 run 与 NVD 配额消耗）、
缓存缺失时自动降级为"用旧库并告警"（会让"覆盖度为 0"的红失去意义）。

### NVD 取数长尾与「重试预算」（2026-10-22 实测加固，承接缺陷 #53）

**背景**：缺陷 #53 已把 job 级上限从 25 分钟放宽到 40 分钟，并给「取数慢」与「真有漏洞」
分了红因。但 2026-10-21 ~ 10-22 在 master push 上仍连续 3 次以 `rc=124`（33 分钟步骤级
截断）收场，且**日志里从头到尾没有出现真实的 API 错误**——只有重复的
`Retrying request ... 2nd time` … `10th time`。

**机制（已在 dependency-check-core 13.0.0 的字节码与常量池中核对）**：

1. 引擎的增量更新窗口是「缓存库 lastUpdate **+ 120 天**」
   （`NvdApiDataSource` 里的 `ZonedDateTime.plusDays(120)`）——恰好顶在 NVD API
   「单次最多 120 天」的上限，实测请求形如
   `lastModStartDate=2026-10-19T10:19:50Z&lastModEndDate=2027-02-16T10:19:50Z`。
2. 该窗口按 `resultsPerPage=2000` 分页，失败发生在第二页（`startIndex=2000`）。
3. 引擎的 **HTTP 重试预算默认 10 次**，每次间隔 1~2 分钟 ⇒ 光重试就烧掉约 20 分钟，
   最终被 33 分钟的步骤上限截断，**真实错误被埋在重试噪音里**。

**改动**：把引擎的 NVD HTTP 重试预算从 10 降到 **3**
（`nvd { maxRetryCount = 3 }`，引擎设置键 `nvd.api.max.retry.count`；
另在根 `gradle.properties` 用 `systemProp.nvd.api.max.retry.count=3` 直达引擎进程，
两条通路同值、互为兜底）。

- 效果（**2026-10-22 PR #174 实测更正**）：单条请求的**重试深度**确实被压到 3
  ——失败日志里重试序号最大为 **4**（= 初始 1 次 + 3 次重试），全文不再出现
  `10th time`；成功路径不受影响（正常取数本就不需要重试——PR #170 实测 9 分钟、
  2026-10-22 master 重跑 10 分 41 秒均一次过）。
  **但原假设（"几分钟内以真实错误收场"）不成立**：该 run 仍烧满 33 分钟、仍以
  `rc=124` 收场，且引擎这条失败分支**不打 URL / HTTP 状态码 / 异常栈**
  （`HTTP xxx`/`429`/`503`/`IOException` 全部 0 命中）⇒ **真实 API 错误仍然看不到**。
  原因是总耗时由「**多条独立请求** × 3 次重试 × 1~2 分钟」主导，而不是单条请求重试 10 次。
  同期 master 的 4 个 run 里，重试序号最高到 **13** ⇒ 引擎那个计数器**本就没有
  「10 次」硬顶**（此前"默认 10 次"的表述不准确，一并更正）。
- **怎么确认生效**：失败时重试序号最大为 4（初始 + 3 次重试），不再出现 `10th time`。
- **本项只是"减压阀"，不是"修复"**：NVD 侧拥塞时的"红因不可归因"症状原样复现。
  真正的解法是**架构级**的：PR/push 流水线使用**定期刷新的缓存库**、不在每次扫描时
  打 NVD API（成功路径本就在用缓存，实测 9 分钟）。但那会把 SCA 数据新鲜度口径
  从"每次扫描即取"改成"缓存库的新鲜度（周级）"，**属安全策略决策，须安全负责人拍板**，
  不在本项范围内。

**明确不做（避免用"更快"换"更弱"）**：

| 不做 | 原因 |
|------|------|
| 不改 `failBuildOnCVSS = 9.0f` | 判定阈值是门禁语义，不属于性能问题 |
| 不关 `autoUpdate` / 不改成只读缓存库 | 那会用「漏洞数据变旧」换速度，属于**削弱 SCA**，须安全负责人另行决策 |
| 不在失败时保存 NVD 缓存 | 引擎的 lastUpdate 只在**成功**时推进；失败时存的是半成品，下轮仍要重拉同一窗口，且半成品 DB 有污染风险 |
| 不改 `resultsPerPage` | 失败页并非因分页大小非法（2000 是 API 上限），改它属未经验证的猜测 |

**已知覆盖缺口（诚实登记，非本次引入）**：2026-10-22 的成功扫描日志显示
`No lock file exists - this will result in false negatives` 与
`Analyzing '.../nexus-sdk/package.json' - however, the node_modules directory does not exist`，
即 **npm 侧（nexus-sdk）实际未被扫描**，本次有效覆盖来自 239 个 `.jar`。
补法（提交 lock file / 在构建产物上扫描）属独立事项，见 `docs/roadmap-unresolved.md`。

### 命中 CRITICAL（CVSS≥9）时的处置

`failBuildOnCVSS = 9.0f` 一旦触发，job 变红并阻断 workflow。处置顺序：

1. 取 artifact `owasp-dependency-check-report`（HTML/JSON）定位条目
   （插件路径下报告位于 `build/reports/dependency-check/`）；
2. 能修则升版依赖（最低可用修复版本，不跨大版本）；
3. 确属**误报 / 无利用路径**，再写 `config/dependency-check-suppressions.xml`
   （路径由 `dependencyCheck.suppressionFiles` 显式指定，**不会**自动加载），
   附证据与**到期日**；
4. **不要用 `continue-on-error` 兜底** —— 那等于关闭门禁。

#### 首次真实处置（2026-10-01，PR #18）—— 可直接照抄的判定顺序

run `36803239132` 报出的 13 个 CRITICAL 全部按上表流程处理完，结论分两类：

| 类别 | 判据 | 例（首次处置） |
|------|------|---------------|
| **可修** → 升级 | CVE 描述给出修复版本，且该版本在仓库源（如 repo1）**真实存在** | `netty-all 4.1.115.Final → 4.1.137.Final`（7 条）、`kotlin-stdlib 2.2.21 → 2.4.20`、`tomcat-embed-core 11.0.24 → 11.0.25` |
| **不可修** → 证据化抑制 | CVE 的**受影响制品**与依赖图里的制品**不是同一个** | `quartz-2.3.2` 命中 CVE-2023-39017，但该 CVE 属于 **`quartz-jobs`**（组件 `org.quartz.jobs.ee.jms.SendQueueMessageJob`），依赖图里**没有**该制品 |

**"是不是误报"的判定方法（不要凭感觉）**：把 CVE 描述里的**受影响坐标/组件名**与
**扫描报告里的 `packages` 列表**逐字比对 —— 前者出现在后者的制品牌照里才可用；
否则优先怀疑 **CPE 过度匹配**（NVD 把某一坐标的漏洞挂到了同名的核心制品上）。

**升级时的两条硬约束**

1. **版本必须先核实存在**：写进 `build.gradle` 的版本号要能在仓库源（Maven Central 元数据）
   查到；"看起来像修复版"不等于存在。同一修复线通常有多个补丁版，**优先取 CVE 明示的修复版**
   （让"为什么是这个版本"可追溯），并注意**同 minor 不跨线**；跨模块共享的坐标（如 tomcat）
   还要**与既有模块的目标值一致**，否则同一制品会在依赖图里出现两个版本。
2. **覆盖机制要选对**：`io.spring.dependency-management` 的 `ext['x.version']` **只对应用了该插件的
   项目生效**；只用 `platform(...)` 的模块（如 `nexus-sdk/java`）必须用 Gradle 原生 `constraints{}`；
   **根 `resolutionStrategy force` 对本仓库的 Boot BOM 无效**（已实测两次）。
   → 抬版后**必须**用 `dependencyInsight --configuration runtimeClasspath` 验证**实际解析结果**，
   而不是只看文件里写的那一行（`11.0.24 -> 11.0.25` 这类"被别处拉回"的坑，见审计 §13.5①）。

### 为什么必须配 key

NVD 自 **2023-12** 起强制要求 API key，**匿名访问返回 403**。
限速参数（CLI `--nvdApiDelay` / 插件 `nvd.delay`）只管限速，**无 key 连 403 都过不去**
（run 34541896852 实证：客户端报 `Invalid API Key, length of 0`）。

### 配置步骤

1. 到 <https://nvd.nist.gov/developers/request-an-api-key> 申请（**免费**，
   只需邮箱；个人邮箱即可，无需企业邮箱）
2. 邮件收到 key 后，在仓库 **Settings → Secrets and variables → Actions**
   新建 secret，名称必须是 **`NVD_API_KEY`**（与 workflow 中的 `${{ secrets.NVD_API_KEY }}` 一致）
3. **无需改代码** —— 配好 key 后 job 自动恢复正常运行；
   摘除 `continue-on-error` 恢复阻断语义的动作已于 **2026-10-01** 执行
   （由用户确认后落地，见 `.github/workflows/security-scan.yml` 该 job 头部注释）

### JVM 依赖的真实覆盖来源（2026-10-01 取证）

| 扫描器 | 覆盖 Gradle/JVM 依赖？ | 依据 |
|--------|------------------------|------|
| Trivy **fs**（`trivy-fs-sbom`） | **否** | Trivy 对 Java 只识别 `pom.xml`(Maven) 与 `gradle.lockfile`；本仓库 `git ls-files` 显示**两者均不存在**，且 Trivy **不解析 `build.gradle`**（仓库跟踪 19 个 `build.gradle`，不在其识别范围）。fs 侧实际覆盖的是 `yarn.lock` 等 npm 类锁文件。 |
| Trivy **镜像**（`trivy-image-*`） | **是** | 扫描打包进镜像的 jar，输出 `Java (jar)` 台账；PR #15 的 jackson `2.21.7/3.1.7` 修复即在该层由红转绿（run `36780102329`）。**局限**：只覆盖"会被打进镜像"的依赖，仅测试期/未部署模块的依赖看不到。 |
| **OWASP DC（本 job，插件路径）** | **是（PR #17 起）** | 直接消费 `runtimeClasspath` 的**解析结果（GAV 坐标）**，不再依赖归档文件识别；覆盖所有模块（含未部署模块）的运行时依赖。实测见审计 §13。 |

**结论**：JVM 依赖漏洞现有**两条互补的真门禁** —— Trivy 镜像扫描（部署面，含镜像内其它生态）
+ OWASP DC 插件（依赖图全量面）。此前"未打进镜像的依赖无人覆盖"的缺口，由 PR #17 补上。

### 常见误解（避免走弯路）

- ❌ 「加 `--nvdApiDelay` 就能匿名跑」—— 该参数只控制请求频率，不能绕过鉴权
- ❌ 「用企业邮箱才能申请」—— 个人邮箱即可，免费
- ❌ 「不配 key 就等于没扫描」—— 见上，Trivy 镜像扫描仍在覆盖 JVM 依赖
- ❌ 「Trivy fs 覆盖 Gradle 依赖」—— 仓库无 `gradle.lockfile`/`pom.xml`，
  fs 侧并不覆盖 Gradle；JVM 覆盖在**镜像扫描**与**OWASP DC 插件**两层
- ❌ 「摘了 `continue-on-error` 就是强门禁」—— **阻断语义 ≠ 检测能力**；
  PR #16 之前的 docker 路径正是"阻断但零覆盖"（CPE 命中 0/54）
- ❌ 「换成官方插件就万事大吉」—— 插件只保证"喂给引擎的是依赖图坐标"；
  若 `-PowaspScan` 没生效、或 `scanConfigurations` 配错，照样是零覆盖 ——
  这正是覆盖度自检存在的意义（为 0 现在**直接失败**）
- ❌ 「覆盖度自检失败 = 发现漏洞」—— 相反：它失败说明**扫描能力坏了**（0 条 / 0 已识别）；
  发现漏洞由 `failBuildOnCVSS` 负责，两者不要混为一谈

## 相关文档

- `docs/security-sla.md` — 安全漏洞 SLA 策略
- `.github/workflows/security-scan.yml` — 安全扫描流水线
- `config/dependency-check-suppressions.xml` — 抑制基线（当前为空，策略写在文件头）
- `docs/audit/2026-09-29-ci-gate-and-mpc-default-findings.md` §10（空心绿根因）/ §13（本次迁移取证）
- [OWASP Dependency-Check Gradle 插件（官方）](https://github.com/dependency-check/OWASP-Dependency-Check-Gradle-Plugin)
- [NVD API Key 申请](https://nvd.nist.gov/developers/request-an-api-key)