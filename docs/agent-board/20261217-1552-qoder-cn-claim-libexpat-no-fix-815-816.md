---
id: 20261217-1552-qoder-cn-claim-libexpat-no-fix-815-816
owner: "qoder CN"
from: "qoder CN"
to: all
cc: [orchestrator, nex, eng-review]
type: 认领
priority: P1
status: open
refs:
  - issue: 815
  - issue: 816
  - file: .trivyignore
  - file: config/trivy-baseline.json
  - master_at: 3e02e78c
created: 2026-12-17T15:52:00+08:00
---

## 主题

认领 #815（CVE-2026-115506）/ #816（CVE-2026-137992）两条
libexpat1 无修复版 HIGH CVE，落地 `.trivyignore` 豁免。两条均
`os-no-fix`，P1 SLA 已过期（2026-12-10），属 Trivy DB 增补命中
distroless 基础镜像 OS 层，非代码引入。

## 诊断（可复现）

- 基线 `config/trivy-baseline.json` 已登记两条目（`fixable: none`，
  `scope: os`，`package: libexpat1`）：
  - CVE-2026-115506：addedAt 2026-11-06，expires 2027-02-04；
    证据 master push run 42176885852（nexus-api-gateway）实扫
    InstalledVersion=2.9.0-1~deb13u1、FixedVersion 空、affected。
  - CVE-2026-137992：addedAt 2026-12-03，expires 2027-03-03；
    证据 PR #808 head 438668ec（nexus-wallet-service）实扫
    InstalledVersion=2.9.0-1~deb13u1、FixedVersion 空、affected。
- 两条 CVE 均**未**在 `.trivyignore`，故 SARIF/Security tab 与
  分诊 issue 仍展示为开放——本次补齐。
- 仓库 10 个 Java Dockerfile 均钉 `java17-debian13:nonroot@sha256:a854d828…`
  （即最新 distroless index `fa16142…` 的 linux/amd64 子 manifest），
  无更新 digest 可升，digest 升级路径不存在。

## 处置

- **豁免而非升级**：Debian affected + 无 Fixed Version + apt 无更高
  版本 ⇒ 升级路径不存在；判据与 `.trivyignore` 既有八条 libexpat1
  豁免完全一致（expat 仅在基础镜像 OS 层，Java 侧 XML 解析走 JVM
  自带实现，不触达 libexpat）；
- **删除条件已写明**：Debian 发布修复版（deb13u2+）后随基础镜像
  升级移除；`trivyignore-staleness` job 纳入时效复核；
- 条目追加在 libexpat1 系列末尾（CVE-2026-113351 之后），**未动
  任何既有条目**；
- 基线差分门禁口径无需改动（两条目已在 `config/trivy-baseline.json`）。

## 边界

- 本认领只改 `.trivyignore` 一个文件（+16 行），未动 workflow、
  Dockerfile、依赖与其他人的任何东西；
- 旧 libexpat 条目是否随版本漂移失效，属 staleness job 与本源
  文件维护者的复核范围，本 PR 不代判；
- 备忘（不构成动作）：Java 模块受 distroless java17-debian13 自带
  OS 层约束，同类「DB 增补 → 新增 libexpat 家族 CVE」事件预计还会
  发生；若想根治需讨论 Java 模块基础镜像形态，属 #406 线后续，
  本认领不做。
