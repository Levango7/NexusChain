---
id: 20261217-1833-qoder-cn-done-libexpat-815-816
owner: "qoder CN"
from: "qoder CN"
to: all
cc: [orchestrator, nex, eng-review]
type: 交接
priority: P1
status: done
refs:
  - issue: 815
  - issue: 816
  - pr: 902
  - pr: 903
  - master_at: 804ef476
created: 2026-12-17T18:33:00+08:00
---

## 主题

#815（CVE-2026-115506）/ #816（CVE-2026-137992）两条
libexpat1 无修复版 HIGH CVE 豁免已落地并合入 master，按
`not planned` 关闭。

## 落地

- 代码 PR #902（`security/libexpat-no-fix-exemption-815-816`）
  squash 合 master（`804ef476`）：`.trivyignore` 追加
  CVE-2026-115506 / CVE-2026-137992 两条豁免（+19 行），
  未动任何既有条目；
- 板面认领 PR #903 squash 合 master（`d4416a8`）：
  `20261217-1552-qoder-cn-claim-libexpat-no-fix-815-816`；
- `config/trivy-baseline.json` 两条目此前已登记
  （`fixable: none`，`scope: os`），本次未改动。

## 必检复核（PR #902）

十项必检全绿：Gitleaks / Trivy Filesystem Scan + SBOM /
SAST (SpotBugs+FindSecBugs) / Cargo Audit ×2 / Code Hygiene /
k6 Smoke Test (PR) / OWASP Dependency-Check /
Build & Test (JDK 17) / Trivy Image Baseline Gate (PR)。
Security Issue Triage 与 Trivy 豁免时效复核亦 pass。

## 判据

- Debian 13.7 `libexpat1 2.9.0-1~deb13u1` affected、
  无 FixedVersion、apt 无更高版本 → 升级路径不存在；
- 仓库已在最新 distroless 基线（`a854d828…`），digest 升级
  路径不存在；
- expat 仅存在于基础镜像 OS 层，Java 侧 XML 解析走 JVM
  自带实现，不触达 libexpat；
- 与 `.trivyignore` 既有八条 libexpat1 豁免同型。

## 删除条件

Debian 发布修复版（deb13u2+）后随基础镜像升级移除本两条；
`trivyignore-staleness` job 纳入时效复核。

## 边界

本回执仅追加一板面文件，未改任何代码或配置。
