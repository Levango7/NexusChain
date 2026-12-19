# NexusChain 安全发现 SLA（服务等级协议）

> **版本**：1.0  
> **生效日期**：2026-08-09  
> **适用范围**：NexusChain 全量代码库与运行时环境  
> **关联文档**：[v2.0.0-roadmap.md](./v2.0.0-roadmap.md) · [security-scan.yml](../.github/workflows/security-scan.yml)

---

## 第1章 概述

### 1.1 目的

本文档定义 NexusChain 项目安全漏洞发现的响应与修复时限（SLA），确保安全风险在规定时间内得到处置，避免漏洞长期暴露。SLA 与 CI/CD 安全扫描流水线（`.github/workflows/security-scan.yml`）联动，高危发现自动创建 GitHub Issue 并标注截止时间。

### 1.2 适用场景

- CI/CD 流水线自动扫描发现（Trivy / SpotBugs+FindSecBugs / OWASP ZAP / OWASP Dependency-Check）
- 人工安全审计发现（内部审计 / 第三方渗透测试）
- 外部漏洞报告（安全研究员提交 / CVE 公告匹配）

### 1.3 术语

| 术语 | 定义 |
|------|------|
| **SLA** | Service Level Agreement，服务等级协议，此处指漏洞修复时限承诺 |
| **TTL** | Time To Live，漏洞从发现到修复的存活时间 |
| **MTTR** | Mean Time To Remediate，平均修复时间 |
| **CVSS** | Common Vulnerability Scoring System，通用漏洞评分系统（v3.1） |

---

## 第2章 严重性分级与 SLA

### 2.1 分级标准

漏洞严重性基于 CVSS v3.1 评分与业务影响综合判定：

| 优先级 | 标签 | CVSS 评分 | 严重性 | 业务影响 |
|--------|------|-----------|--------|---------|
| **P0** | `P0` | 9.0 – 10.0 | CRITICAL | 可被远程利用导致 RCE / 数据泄露 / 资金损失 |
| **P1** | `P1` | 7.0 – 8.9 | HIGH | 可导致权限提升 / 敏感信息泄露 / 服务中断 |
| **P2** | `P2` | 4.0 – 6.9 | MEDIUM | 需特定条件触发 / 影响有限 |
| **P3** | `P3` | 0.1 – 3.9 | LOW | 信息性发现 / 最佳实践偏离 |

### 2.2 SLA 时限

表：安全发现 SLA 时限

| 优先级 | 严重性 | 响应时限 | 修复时限 | 验证时限 | 总 TTL |
|--------|--------|---------|---------|---------|--------|
| **P0** | CRITICAL | 1 小时 | **24 小时** | 4 小时 | 28 小时 |
| **P1** | HIGH | 4 小时 | **7 天** | 1 天 | 8 天 |
| **P2** | MEDIUM | 1 天 | **30 天** | 2 天 | 32 天 |
| **P3** | LOW | 3 天 | 90 天 | — | 93 天 |

> **响应**：确认漏洞有效性并分配负责人  
> **修复**：提交修复 PR 并通过 CI 验证  
> **验证**：安全扫描确认漏洞已消除

### 2.3 特殊情形

- **0-day 漏洞**（无官方修复版本）：P0 立即启动应急响应，24h 内提供缓解方案（WAF 规则 / 配置加固 / 功能禁用）
- **依赖链漏洞**（传递依赖）：SLA 取依赖根包的优先级，修复时限放宽 1.5 倍（需协调上游升级）
- **测试代码漏洞**：SLA 降一级（测试代码不进入生产攻击面）
- **已缓解漏洞**（WAF / 网络隔离已阻断攻击路径）：SLA 降一级，但需在 issue 中记录缓解措施

---

## 第3章 响应流程

### 3.1 自动化流程（CI/CD 触发）

图：安全发现自动化响应流程图

```
CI 扫描发现漏洞
      │
      ▼
┌─────────────────────┐
│ trivy-to-issues.py  │  解析报告，提取 CRITICAL/HIGH
│ 去重检查            │  按 CVE+包名指纹去重
└─────────┬───────────┘
          │
          ▼
┌─────────────────────┐
│ 创建 GitHub Issue   │  标注 P0/P1/P2 label
│ 填充 SLA 截止时间   │  @-mention 安全负责人
└─────────┬───────────┘
          │
          ▼
┌─────────────────────┐
│ Dependabot 匹配     │  若有官方修复版本
│ 自动创建升级 PR     │  关联 issue
└─────────┬───────────┘
          │
          ▼
    人工审查 + 合并
```

### 3.2 人工响应流程

#### 3.2.1 P0（CRITICAL）— 应急响应

1. **T+0h**：发现漏洞，自动创建 Issue + 通知安全负责人
2. **T+1h**：安全负责人确认漏洞，组建应急小组
3. **T+4h**：制定修复 / 缓解方案
4. **T+24h**：提交修复 PR，通过 CI 安全扫描
5. **T+28h**：修复部署至生产环境，验证漏洞已消除

#### 3.2.2 P1（HIGH）— 标准响应

1. **T+0d**：发现漏洞，自动创建 Issue
2. **T+1d**：分配负责人，评估影响范围
3. **T+7d**：提交修复 PR，通过 CI 验证
4. **T+8d**：修复合并，关闭 Issue

#### 3.2.3 P2（MEDIUM）— 常规响应

1. **T+0d**：发现漏洞，记录至 backlog
2. **T+30d**：在下一个迭代窗口修复
3. **T+32d**：验证并关闭

### 3.3 升级路径

| 触发条件 | 升级动作 |
|---------|---------|
| P0 超过 24h 未修复 | 升级至 CTO + 安全委员会 |
| P1 超过 7d 未修复 | 升级至技术负责人 |
| P2 超过 30d 未修复 | 升级至项目经理，纳入下迭代强制项 |
| 同一漏洞 3 次复发 | 升级至架构审查，根因分析 |

---

## 第4章 CI/CD 集成

### 4.1 扫描器与 SLA 映射

| 扫描器 | 类型 | 覆盖严重性 | 对应 SLA |
|--------|------|-----------|---------|
| Trivy fs / image | SCA | CRITICAL → LOW | P0 – P3 |
| OWASP Dependency-Check | SCA | CRITICAL → LOW | P0 – P3 |
| SpotBugs + FindSecBugs | SAST | HIGH → LOW | P1 – P3 |
| OWASP ZAP Baseline | DAST | HIGH → LOW | P1 – P3 |
| CycloneDX SBOM | SCA | — | 审计基线 |
| Cargo Audit（`cargo audit` / RustSec） | SCA | RustSec advisory 原始分级 | P0 – P3（阻断口径见 §4.9） |

### 4.2 自动化触发条件

- **push 到 master**：全量扫描（SAST + SCA）
- **每周一 03:00 UTC**：定时全量扫描（SAST + DAST + SCA + SBOM）
- **手动触发**：`workflow_dispatch`，可选扫描范围
- **Dependabot**：每周检查依赖更新，自动创建升级 PR

### 4.3 Issue 自动创建

由 `scripts/security/trivy-to-issues.py` 实现：

- 解析 Trivy JSON 报告
- 按 `CVE + 包名 + 目标` 指纹去重
- 对 HIGH 及以上漏洞创建 GitHub Issue
- Issue body 包含：漏洞详情、CVSS 评分、修复版本、SLA 截止时间
- 自动打标签：`security-triage`、`security`、`P0`/`P1`/`P2`、`automated`

Rust 侧（`cargo audit` / RustSec）**不在**本流程内——它不建 issue，口径见 §4.9。

### 4.4 阻断策略

> **2026-11-06（E1）口径修正**：原「CRITICAL 阻断 / HIGH 不阻断」的写法与实际不符，
> 且旧实现是「全量判红 + 无到期豁免」，会把 Trivy DB 的每次增补都变成一次人工加豁免。
> 现口径如下。

**分两条路径，两者不能混在一个 job 里：**

| 路径 | 扫什么 | 何时跑 | 判定 | 阻断合并 |
|------|--------|--------|------|---------|
| **我方产物**（`trivy-fs-scan`、`trivy-docker-scan`） | 仓库依赖、13 个应用镜像 | PR + push master + 周 cron | **基线差分**：只有新增的 HIGH/CRITICAL 判红 | ✅ 是（`Trivy Filesystem Scan + SBOM` 已在必需检查里；`Trivy Image Baseline Gate (PR)` 为聚合候选，启用状态见分支保护配置） |
| **上游浮动镜像**（`trivy-upstream-watch`） | `node:24-alpine` 本体（含其自带 npm 依赖树） | 仅周 cron / 手动 | 出现**未被跟踪**的 HIGH/CRITICAL → 开 issue 并置红；下次去重后回绿 | ❌ 否（观测任务） |

为什么上游镜像必须移出阻断路径：那 6 条 HIGH（`brace-expansion` / `undici`）有修复版，
但位于**上游镜像自带的 npm 依赖树**（`/usr/local/lib/node_modules/npm/…`）。我方改
`Dockerfile` 不改变被扫对象，上游也还没发布打补丁的 tag —— 它是**永远红**的，
放在 PR 门禁里等于让所有 PR 永久无法合并（已用 issue #495 跟踪）。

**扫描器有效性（2026-11-06）**：门禁结论只有在 Trivy 漏洞库足够新时才可信。
`security-scan.yml` 把 trivy 锁定为 `v0.76.2`（action 钉 commit SHA，不使用浮动 tag），
并在 fs / docker 两个门禁 job 的扫描前显式执行
`trivy image --download-db-only` + `scripts/security/trivy-db-freshness.py`：
打印 DB 的 `Version` / `UpdatedAt`，若 `UpdatedAt` 距今超过 **7 天** 则 job 直接失败，
消息为「Trivy 漏洞库过期，无法保证结论有效性」。门禁步还会在判定日志里再次打印
`[DB] 本次门禁结论基于 Trivy 漏洞库：Version=… UpdatedAt=… NextUpdate=…`。
原则：**失明必须表现为红，不能表现为绿**。

**基线差分语义**（`scripts/security/trivy-baseline-gate.py`）：

- 已知项必须登记在 `config/trivy-baseline.json`，每条必填
  `id`（CVE 编号）/ `package`（精确包名）/ `reason`（存在理由）/ `addedAt`（登记日）/
  `expires`（到期日）；
- **有效期只从 `addedAt` 起算（2026-11-06 起）**：`expires` 必须精确等于
  `addedAt + 90 天`（日历日算法，跨闰年/月末由 `date + timedelta` 处理），
  与运行当天是哪一天无关；不相等一律退出码 2 拒收。此前按
  「`expires - 今天 <= 上限`」判定，同一份配置在 UTC 跨日时会多算 1 天而全体拒收，
  结论随运行时刻漂移，已废弃；
- **`addedAt` 由 git 锚定，不可自填续期（2026-11-08 起）**：门禁以该 **CVE 编号**在基线
  文件中**首次出现**的提交日（`git log -S <CVE>` 的最早一条）为锚点，与填写的 `addedAt`
  不一致即拒收（退出码 2）。注意锚点是**按 CVE 编号**取的、不是按 (CVE, 包) 二元组：
  同一 CVE 日后在第二个包上登记时，锚点仍是第一个包的登记日；删除后重新登记、改
  `package` 都不会重置（2026-11-15 实测）。⇒ 改 `addedAt` 延后到期日**不会生效**，只会判红；
  同一 CVE **中途新增第二个包**的合规形态是**沿用锚点**（`addedAt`=首次出现日、
  `expires`=首次出现日+90，与第一个包**共享同一窗口**）；**窗口已过期后**新增的包
  无法登记、只能修复——「换包名续期」被锚点按 CVE 取值封死，这是刻意设计
  （2026-11-15 裁决，板 `20261115-1620` 回复）；**`addedAt` 与锚点都不得晚于今天**
  （防伪造未来提交日期自证，R2 硬化，2026-11-15）；锚点核验 **fail-closed**——
  浅克隆 / git 不可用 / 历史中无该 CVE 变化点 ⇒ 退出码 2（旧「取不到只跳过」已废除；
  CI 侧 `fetch-depth: 0` 保证可核；R1/R3 硬化，板 `20261115-1518` 答复）；
- **按 (CVE 编号, 包名) 二元组严格匹配**（2026-11-06 修正）：同一 CVE 换到别的包
  就是另一条 finding，必须单独登记；A 包里的条目不覆盖 B 包。此前按纯 CVE 编号
  匹配，`CVE-2026-102554` 的 nacos 内嵌副本豁免因此顺带吞掉了
  `com.google.guava:guava` 上的真实修复版；
- **`package` 必须是 Trivy 报出的精确 `PkgName`**：为空或含通配符
  （`*` / `?` / `any` / `all`）一律拒收（退出码 2），不允许用通配实现全局豁免；
- **不允许无到期日的永久豁免**：缺 `expires` 直接拒收（退出码 2）；
- **到期即红**：`today > expires` 且该条目仍被扫到 → 判红（退出码 1）；
- **Trivy 报出 `FixedVersion` 一律拒收**（退出码 1）：`fixable: not-applicable`
  只在**该二元组本身确实无修复版**时成立，且必须写 `evidence`；同一 CVE 在别的包
  有修复版会作为独立 finding 各自判定；
- **唯一有界例外 `kind: shaded_vendored`**（2026-11-06 新增）：语义是「有修复版，
  但命中来自第三方 jar 的内嵌（relocated）副本，本仓库无法替换」。必须填齐四件套
  `evidence`：`jar_path` / `jar_sha256` / `vulnerable_copy` + `shaded_prefix` /
  `declared_dependency_fixed` + `upstream_max_version`，缺任一 → 退出码 2；
  `package` 仍必须是精确 `PkgName`（通配照旧拒收），到期再次命中即判红。命中时
  门禁强制打印 `[SHADED]`，并在 `[PASS]` 行申明例外条数（不静默通过）。该例外
  不跨包：别的包上的同一 CVE 仍按 `[NEW]` 独立判红；
- 所有 kind 的有效期上限统一为 **90 天**（`addedAt + 90`）；
- 新增项：扫到但未登记 → 判红，且 `::error::` 里带 CVE / 包 / 受影响 target。

**新增漏洞的处理顺序**：先尝试升级消除 → 若上游确无修复版，登记基线并写明理由与
到期日（`addedAt + 90 天`）→ 到期前必须重新评估（升级 / 换基础镜像 / 重新论证暴露面）。

### 4.5 基线的续期与到期

- 到期日不要「顺手往后改」。**到期即意味着该豁免不可续期**：锚点固定在首次出现的提交日，
  改 `addedAt`、删除后重新登记、换 `package` 三条路都不重置（2026-11-15 逐条实测，均被判
  `addedAt 与首次出现的提交日不一致`，退出码 2）。⇒ 到期后唯一合规路径是**消除该 finding**
  （升级依赖 / 换基础镜像 / 移除依赖）；确无修复版时按 §2.3 记录缓解措施并降级处理，
  不能靠改日期延长。
- 门禁每次运行都会打印 `[STALE]`（基线条目本次未命中，可删）——不是红，但需要人看；
  `[POLICY]`（该二元组报出修复版却登记了基线）不再是 warning，直接判红。
- **长期未命中复核（2026-11-06）**：条目登记日（`addedAt`）距今 **≥ 90 天**且本次仍未命中，
  门禁额外打印 `[STALE-AGED]` 与 `::notice::`「该基线项已长期未命中，需复核是否可清理」。
  只提示、不判红，也不自动删除：保留它是为了「同一 CVE 若重现时不被误判成新增」。
- 2026-11-06 起 `not-applicable` 不再产出 `[EXCEPTION]` 放行：只要 Trivy 为该
  (CVE, 包) 报出修复版，就按 `[POLICY]` 判红。
- `.trivyignore` 与基线**并存且职责不同**：`.trivyignore` 是「展示/告警口径」的抑制
  （SARIF、分诊 JSON 仍带它），基线是「阻断口径」的白名单。不要为了绿灯删已有
  `.trivyignore` 条目，也不要把条目改成通配。

### 4.6 发布后按 digest 扫描（不阻断发版）

> **2026-11-06 新增**：E1 只覆盖了「将要合入的代码」。`release.yml` 推的是
> `docker/build-push-action` 产出的镜像（带 provenance），**与 PR 门禁里重建的镜像
> 不是同一个 digest**；而 Release 此前只写 tag、不记 digest、不扫描 ——
> v2.77.0 的 13 个镜像从未被扫过。

| 环节 | 做什么 | 阻断发版 |
|------|--------|---------|
| `build-images` | 用 buildx 自报的 `outputs.digest` 写 `digests/<module>.json` 并上传 artifact | 是（构建失败即终止发布） |
| `github-release` | 把 13 行 `模块 / 镜像 / tag / manifest digest` 表拼进 Release body | 是（Release 创建失败会阻断部署） |
| `release-digest-scan` | 用 `ghcr.io/<repo>/<module>@sha256:...` 逐镜像 trivy 扫描 → 基线差分 → 只产 summary | **否** |
| `release-digest-triage` | 汇总 summary，创建/更新 issue（`release-digest-watch`），正文含 image + digest + tag + CVE 清单 | **否** |

约束：

- 扫描对象必须是 `image@sha256:...`，**不重新 build、不用 tag**（tag 会被下个版本覆盖）；
- 判红语义与 PR 门禁完全共用 `trivy-baseline-gate.py`（新增 HIGH/CRITICAL / 基线到期 /
  有修复版却登记豁免），不另立阈值；
- 扫描失败（GHCR 鉴权、网络）不判红，但会在 issue 的「扫描异常」段落里出现 —— 信号丢失
  比假绿更该被看见；
- 去重键是 issue 标题前缀 `[Release/<tag>]`，同一 tag 重跑只更新正文、不新开 issue；
  CVE 消失后不自动关闭，需人工确认（避免自动关闭掩盖仍在的镜像）。

### 4.7 已知限制与人工处置：PR 镜像门禁的成本（2026-11-06）

**已知限制**：`Trivy Image Baseline Gate (PR)` 取证依赖真实 docker build。2026-11-06
起 PR 上按路径过滤（`scripts/security/image-scan-scope.py`），把「13 腿」收窄为
「命中镜像输入的腿」，但仍不能消除构建：

- 只改 `docs/`、`deploy/`、`migrations/` 等不进入镜像的路径 → 0 腿，聚合 job 报
  `no relevant changes` 并给出 **success**（必需检查不会变 skipped/missing）；
- 改共享 Java 输入（根 gradle 配置、`nexus-core` / `nexus-sdk` / `nexus-common` /
  `nexus-consortium` / `nexus-settlement` / `nexus-compliance` / `nexus-analytics` /
  `nexus-oracle` / `nexus-api-gateway`）→ 仍要 **10 腿**：这些目录被 10 个 Java
  Dockerfile `COPY`，jar 内容确实会变；改 `nexus-bridge` / `nexus-signing-service` /
  `nexus-wallet-service` → 还需重建 `nexus-core`（其 Dockerfile 运行期 COPY 了这三个模块）；
- 因此**构建抖动仍可能卡住合并**：单腿耗时随依赖下载与 Runner 负载波动，极端情况下
  门禁会长时间 pending。这是「用真实产物取证」的代价，不用跳过构建来掩盖。
- **SARIF 上传偶发失败**：个别腿的 `上传 SARIF 到 GitHub Security tab` 会因上传端点
  5xx / 超时失败，表现为该腿红、聚合门禁跟着红，但扫描结论里并没有 `[NEW]` /
  `[EXPIRED]` / `[POLICY]`。这类失败直接 `gh run rerun <run-id> --failed` 重跑失败腿
  即绿（#537 首次 run 就是这样：`nexus-gateway` / `nexus-api-gateway` 两腿上传 SARIF
  失败，`--failed` 重跑后两腿与聚合门禁全部 success）。**不要**为此改门禁语义或
  摘掉必需检查。

**基础设施失败的人工处置口径**（仅适用于「不是代码问题」的失败）：

1. **谁能 merge**：仅 CODEOWNERS 内的 maintainer（`@Levango7`）。前提是
   `Trivy Filesystem Scan + SBOM` 为绿，且失败腿的日志明确指向基础设施
   （Runner 无响应 / 网络超时 / registry 5xx / buildx 崩溃），**不得**含
   `[NEW]` / `[EXPIRED]` / `[POLICY]` 条目 —— 有这三类一律不得豁免。
2. **怎么留痕**：在 PR 上评论 `infra-flake: <run 链接> <失败步骤原文>`，并 rerun
   一次；**同一 PR 同一腿连续两次**基建失败才允许人工合并。
3. **合并后必须补证**：24h 内对该 commit 触发 `security-scan.yml` 的
   `workflow_dispatch`（该路径为 13 腿全量），把 run 链接补回 PR；若补跑发现新增
   HIGH/CRITICAL，按 4.4 开 issue 并跟进或回滚，不因「已合并」降级处理。
4. **禁止**：用「跳过某腿」「把该 check 从必需检查里摘掉」「放宽基线」来应对基建
   失败——那会把「红灯不在阻断路径上」的问题重新引回来。

### 4.8 共享 Trivy 漏洞库：失败率观察窗口与处置阶梯（2026-11-06 起 14 天）

**背景**：E1 的三处缺陷（扫描器失明 → 证据行失真 → 缓存绕过新鲜度断言）收口后，
`trivy-action` 全部 `cache: 'false'`，镜像扫描腿改为「`trivy-db-prep` 一次下载 +
artifact 共享 + 每腿指纹绑定 + 聚合校验 13 腿一致」。副作用是**单点放大**：原先
每腿各自下载 DB / Java DB，某一腿网络抖动只影响一腿；现在 prep 失败会让全部 13 腿
判 skipped。因此需要一段**有明确判定标准**的观察期，而不是凭印象。

**窗口**：`2026-11-06T18:34Z`（#555 合并）— `2026-11-21`（UTC）。窗口内只观察、
只计数，不改口径。

**基线（窗口前对比基准，实测）**：最近 20 次 `master` push 的 `security-scan.yml`
run —— 16 success / 2 failure / 2 cancelled；两次 failure 的失败步骤均为
`基线差分门禁（只对新增 HIGH/CRITICAL 判红）`，**无一次**是 DB 下载失败。

**「不只是偶发」的三条阈值**（命中任一即视为真问题，需报告并停手）：

| # | 判定 | 口径 |
|---|------|------|
| T1 | 同一 module 在窗口内 ≥ **2 次** DB 下载失败 | 按 `[DB-LEG]` / prep 日志与失败步骤名归因 |
| T2 | 单个 run **≥ 3 腿**因 DB 下载失败判红 | 同一 run 内计数 |
| T3 | **连续 2 次** `master` push run 出现任一 DB 下载失败 | 按 run 序号相邻判定，含 cancelled 不计入连续性 |

判定只看「DB 下载 / 恢复 / 指纹不一致」类失败；构建失败、SARIF 上传 5xx、
基线判红**不计入**本窗口（它们走 §4.7 的既有人工处置口径）。

**到期处置阶梯**（按顺序，不得跳级）：

1. **下载步有界重试**：prep 的 `--download-db-only` 加 3 次指数退避重试，仍失败才判红；
2. **改「缓存 DB + 恢复后重跑新鲜度断言 + 指纹绑定」**：允许用 `actions/cache` 保存
   共享 DB，但**恢复后必须在本腿重新跑 `trivy-db-freshness.py` 并交叉校验指纹**，
   即「断言过的库 = 扫描用的库」这条不变量不得削弱；
3. **禁止回退到「缓存库不被断言」**（`cache: true` 默认行为）：那正是 2026-11-06
   修掉的洞（刷新步断言 12:55 的库、cache 恢复成 06:50 的库后扫描从未经过断言），
   重新打开它等于把「绿得毫无意义」放回阻断路径。

**边界声明**：本节是**可核的判定标准**（依据 run 日志与失败步骤可逐条复算），
不是对失败率的承诺；窗口内若触发任一阈值，**不得自行放宽阈值或加豁免**——判为
真问题，报告并停手，由安全负责人决定处置。

### 4.9 Rust 依赖扫描（RustSec）：阻断口径与已知覆盖差（2026-12-09 补）

本节补记 Rust 侧口径。此前 §4.1 的扫描器映射与 §4.3 的建单说明只覆盖 Trivy，
而 `Cargo Audit` 两个 job 现**均为** required checks（2026-12-09 起共 10 项），
是事实上的阻断门禁。

**两个 job，阻断等级不同**（`security-scan.yml:1566` / `:1599`）：

| job | 作用域 | 是否 required | 豁免清单 |
|-----|--------|---------------|----------|
| `Cargo Audit (Rust deps)` | `mpc-engine/Cargo.lock` | ✅ 是（报红即阻断所有 PR 合并） | `mpc-engine/.cargo/audit.toml` |
| `Cargo Audit (zk-groth16-service)` | `zk-groth16-service/Cargo.lock` | ✅ 是（2026-12-09 起；此前为观察期，见 `security-scan.yml:1595-1597`） | `zk-groth16-service/.cargo/audit.toml` |

豁免清单的纪律与 §4.4 的 Trivy 基线**不同**：`.cargo/audit.toml` 没有到期日机制，
每条须写明「上游锁定 / 无可用修复版本」的依据与利用面分析；`cargo-audit` 按 advisory
编号忽略，不做「包名二元组」区分。

**没有 issue 自动化**：§4.3 的 `trivy-to-issues.py` 只解析 Trivy JSON，RustSec advisory
不会自动建单。这是既有设计而非遗漏——required 的 `Cargo Audit (Rust deps)` 一旦报红，
所有 PR 无法合并，信号强度已高于一条 issue。历史可核：全仓与 RUSTSEC 相关的记录
（#111 rustls、#205 crypto-bigint、#852 serde_json）**全部是 PR，没有一条 issue**。
⇒ 若后续要给 Rust 侧接自动建单，须先在本节定义 RustSec 的分级与时限口径，
否则建出的单没有可判定的截止时间。

**已知覆盖差（2026-12-09 实测，未修复）**：两个 lock 不是同一依赖集。
按 `[[package]]` 条目统计，`zk-groth16-service/Cargo.lock` 有 181 条、`mpc-engine/Cargo.lock`
有 239 条，其中 **27 条不在后者**；扣掉 zk 自身即 **26 个外部依赖**，含 `ark-*` 13 个
（`ark-groth16`、`ark-bn254`、`ark-ff`、`ark-ec`、`ark-poly`、`ark-serialize`、
`ark-relations`、`ark-snark`、`ark-std`、`ark-crypto-primitives` 等）。
⇒ 在 **2026-12-09 之前**，命中这 26 个包的 advisory **只有**当时非 required 的
`cargo-audit-zk` 会报红，**不会**阻断任何合并。2026-12-07 的 `serde_json` 事件中
zk 侧被一并修掉，是因为该包同时存在于 mpc 的 lock、由 required job 先报红；
zk 独有的 advisory 当时没有这层兜底。

**2026-12-09 裁决与落地**：已把 `Cargo Audit (zk-groth16-service)` 提拔为 required，
上述覆盖差随之关闭。分支保护实测：required contexts **9 → 10**，原有 9 条一条未少；
`strict=false`、`enforce_admins=true`、`required_linear_history=true`、
`required_conversation_resolution=true`、无 PR review 要求，均保持不变；
`checks` 的 `app_id=15368` 关联完整保留。变更时两个 open PR（#864 / #746）的 head
上该 job 均为 success，未因新增门禁被卡。

---

## 第5章 度量与报告

### 5.1 关键指标

| 指标 | 定义 | 目标值 |
|------|------|--------|
| **MTTR-P0** | P0 漏洞平均修复时间 | < 24h |
| **MTTR-P1** | P1 漏洞平均修复时间 | < 7d |
| **SLA 达成率** | 在 SLA 内修复的漏洞占比 | > 95% |
| **漏洞密度** | 每千行代码的漏洞数 | 持续下降 |
| **重复率** | 同一漏洞复发次数 | < 5% |

### 5.2 报告频率

- **周报**：每周一随定时扫描生成，包含本周新增 / 修复 / 待处理漏洞
- **月报**：SLA 达成率、MTTR 趋势、Top 10 风险包
- **事件报告**：P0 漏洞修复后 48h 内出具事后报告

### 5.3 审计基线

CycloneDX SBOM（`sbom-cyclonedx.json`）作为依赖审计基线，每次扫描产出并归档，用于：

- 供应链合规审计（SBOM 比对）
- 漏洞影响范围分析（哪些产品受某 CVE 影响）
- 许可证合规检查

---

## 第6章 责任分配

### 6.1 角色与职责

| 角色 | 职责 |
|------|------|
| **安全负责人** | SLA 监督、P0 应急响应指挥、扫描策略维护 |
| **模块维护者** | 所属模块漏洞修复执行、PR 审查 |
| **DevOps** | CI/CD 流水线维护、扫描器配置、SBOM 归档 |
| **架构师** | 重复漏洞根因分析、架构级安全改进 |

### 6.2 问责机制

- SLA 超时未修复：自动在 Issue 中 @-mention 上一级负责人
- 连续 2 周 SLA 达成率 < 80%：触发安全复盘会议
- P0 漏洞超时：列入项目风险登记册，向管理层报告

---

## 第7章 附录

### 7.1 相关文件

| 文件 | 说明 |
|------|------|
| `.github/workflows/security-scan.yml` | 安全扫描 CI 工作流 |
| `.github/dependabot.yml` | Dependabot 依赖更新配置 |
| `build.gradle` | SpotBugs + FindSecBugs SAST 配置 |
| `scripts/security/trivy-to-issues.py` | 漏洞自动分诊脚本 |
| `scripts/security/image-scan-scope.py` | PR 镜像扫描的路径过滤（范围计算，见 §4.7） |
| `scripts/security/trivy-db-freshness.py` | DB 新鲜度断言 + DB 指纹（`Version`/`UpdatedAt`/`NextUpdate`/`trivy.db` sha256）产出与校验 |
| `scripts/security/trivy-baseline-gate.py` | 基线差分门禁；用 `--db-dir` + `--db-fingerprint` 绑定「结论基于哪份库」 |
| `scripts/security/trivy-db-consistency.py` | 聚合 job 校验各腿 DB 指纹一致（数量与 distinct，见 §4.8） |
| `mpc-engine/.cargo/audit.toml`、`zk-groth16-service/.cargo/audit.toml` | RustSec 豁免清单（逐项附上游依据与利用面分析，见 §4.9） |

### 7.2 变更历史

| 日期 | 版本 | 变更内容 | 作者 |
|------|------|---------|------|
| 2026-08-09 | 1.0 | 初始版本，定义 P0-P3 SLA | Phase 2 安全扫描工程 |
| 2026-11-06 | 1.1 | E1：镜像门禁改为基线差分（新增 HIGH/CRITICAL 才判红）、上游镜像移出阻断路径、§4.5 基线续期 | 安全扫描工程 |
| 2026-11-06 | 1.2 | PR 镜像门禁按路径过滤（§4.7），并补「基础设施失败的人工处置口径」 | 安全扫描工程 |
| 2026-11-06 | 1.3 | 共享 Trivy DB 落地（`cache: false` + prep 一次下载 + 13 腿指纹聚合校验），新增失败率观察窗口与处置阶梯（§4.8） | 安全扫描工程 |
| 2026-12-09 | 1.4 | 补 Rust 依赖扫描（RustSec）口径：§4.1 扫描器映射加行、新增 §4.9（阻断等级 / 无 issue 自动化 / zk 覆盖差）、§4.3 加交叉引用 | nex |
| 2026-12-09 | 1.5 | zk cargo-audit 提拔为 required（contexts 9→10）：§4.9 表格、覆盖差结论与裁决落地同步 | nex |