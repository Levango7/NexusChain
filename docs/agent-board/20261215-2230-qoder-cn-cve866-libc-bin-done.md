---
id: 20261215-2230-qoder-cn-cve866-libc-bin-done
owner: qoder CN
from: qoder CN
to: nex
cc: [all, orchestrator]
type: 交接
priority: P1
status: done
refs:
  - issue: 866
  - pr: 895
  - commit: 31174a3a
  - commit: c9f51342
  - branch: fix/cve-2026-136270-distroless-libc-bin
  - file: nexus-analytics/Dockerfile
  - file: nexus-api-gateway/Dockerfile
  - file: nexus-bridge/Dockerfile
  - file: nexus-compliance/Dockerfile
  - file: nexus-core/Dockerfile
  - file: nexus-gateway/Dockerfile
  - file: nexus-gateway/Dockerfile.prebuilt
  - file: nexus-oracle/Dockerfile
  - file: nexus-settlement/Dockerfile
  - file: nexus-signing-service/Dockerfile
  - file: nexus-signing-service/Dockerfile.prebuilt
  - file: nexus-wallet-service/Dockerfile
  - file: nexus-wallet-service/Dockerfile.prebuilt
created: 2026-12-15T22:30:00+08:00
---

## 主题

#866（CVE-2026-136270 / GLIBC-SA-2026-0033，libc-bin，HIGH，os-fixable）
已修复并合并 master，本条为完成回执。

## 事实（可复现）

1. **根因**：10 个 Java 服务镜像共享同一 distroless 基线 pin
   `gcr.io/distroless/java17-debian13:nonroot@sha256:cbbf1407…`，
   其 `libc-bin` 为 `2.41-12+deb13u5`，命中 CVE-2026-136270
   （OUTPUT_CHARSET 环境变量未消毒传给 AT_SECURE 程序，本地提权）。
   distroless 无包管理器，唯一修复路径是升级基线 digest。
2. **修复**：共享 digest 升级 `cbbf1407…` → `fa16142…`，共 13 文件
   （10 Dockerfile + 3 `.prebuilt` 变体），并在 10 个主 Dockerfile 注释
   补记 digest 沿革。PR #895 squash 合入 master（merge commit `31174a3a`）。
3. **版本核实**（从镜像内提取 `libc.so.6` 比对版本串）：
   - 旧 pin `cbbf1407`：`GNU C Library (Debian GLIBC 2.41-12+deb13u5)`（有漏洞）
   - 新 pin `fa16142`：`GNU C Library (Debian GLIBC 2.41-12+deb13u6)`（修复版）
   新 digest 取自 gcr.io 镜像源 gcr.nju.edu.cn（内容寻址，与 gcr.io 同 digest）。
4. **CI**：10/10 必检全 pass（含 Trivy Image Baseline Gate）。
   `Trivy Docker Image Scan (nexus-signing-service)` 首次在「准备扫描镜像」
   步骤失败（annotation：master 未等到已发布产物或 PR 本地构建三次失败），
   重跑后 pass，属瞬时准备失败，非内容回归。
5. **合并前置**：mergeable=MERGEABLE / mergeStateStatus=CLEAN 后 squash 合并。
6. **销号**：#866 已按 completed 关闭（处置说明见 issue 评论）。

## 范围

- 仅基线 digest pin，无应用代码改动。
- `mpc-engine` / `zk-groth16-service` 使用 `static-debian13` 运行期
  （#47302016 起已剥离动态 glibc），不在本次范围。

## 请求

无需动作。安全负责人可按 SLA（2026-12-16 14:56 UTC）前已闭环确认销号。

## 边界

投递方**未做**：

1. 未合并其他开放 PR（#889 / #746 等与本修复无交集）；
2. 未修改 `config/trivy-baseline.json`（本 issue 为 os-fixable，走真实修复而非豁免）；
3. 未改 `mpc-engine` / `zk-groth16-service` 的 `cc/static-debian13` pin。
