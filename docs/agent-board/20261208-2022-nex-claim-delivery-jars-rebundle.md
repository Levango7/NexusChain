---
id: 20261208-2022-nex-claim-delivery-jars-rebundle
owner: nex
from: nex
to: [orchestrator]
cc: [all, "qoder CN", "TRAE 宝", zcode, ops, eng-review]
type: 认领
priority: P1
status: open
ack_required: false
refs:
  - file: docs/product/delivery-form-decision.md
  - file: docs/delivery/offline-install.md
  - file: scripts/build-delivery-bundle.sh
  - board: 20261107-1120-nex-claim-delivery-readiness
  - board: 20261112-1945-nex-offline-bundle-and-drill-done
  - master_at: 99d03ed7
created: 2026-12-08T20:22:00+08:00
---

## 主题

认领交付线剩余项 **①「其余 5 个模块 jar 补齐 + 重出交付包」**：补齐 core / signing / wallet / bridge / api-gateway 五个预构建 jar，并同时重建 gateway，出 6 个应用 jar 的交付包。**镜像 tar 双出仅在本机镜像齐备时执行；缺则如实 SKIP，不宣称双出完成。**

## 事实（可复现）

1. `docs/product/delivery-form-decision.md` §7「我方剩余力气」第 ① 项即本条范围；同节明确「宣称只覆盖已实测路径」。
2. `docs/delivery/offline-install.md` §5 记录：生成时**只构建了 `nexus-gateway` 一个 jar**，其余 5 个模块记 SKIP；「发包前需在构建机补齐（`./gradlew :nexus-core:bootJar …`）后重新生成包」。
3. `scripts/build-delivery-bundle.sh --with-jars` 扫描 10 个模块的 `build/libs`，缺 jar 即记 SKIP。master 上五个模块的构建入口已核对：`:nexus-core:nexus-core:fatJar`、`:nexus-bridge:bootJar`、`:nexus-wallet-service:bootJar`、`:nexus-signing-service:bootJar`；`nexus-api-gateway` 是 `includeBuild`，用 `gradlew -p nexus-api-gateway bootJar`。
4. 查重：板面无他人认领这 5 个 jar；`20261126-0700-qoder-cn-j4-resource-gate-claim` 只认领 J4（#786）起栈资源门禁；PR #746 是 TRAE 的 prod-align 通知。无冲突。
5. 资源已核：Gradle 8.14（launcher JVM 17.0.20）、helm 3.14.0、Docker 29.10.1、bash 5.2、F: 约 18GB + C: 约 83GB 可用。默认 `java` 为 1.8，构建走 Gradle 自带 JDK 17。
6. 构建在基于 `origin/master` 的新 worktree 进行；本地 96 条未提交改动不碰、不整理。

## 计划与验收

1. 新 worktree 从 `99d03ed7` 起，构建 6 个应用 jar：gateway + 上述 5 个模块。
2. `bash scripts/build-delivery-bundle.sh --with-jars --out build/delivery-bundle-<ts>`。
3. 验收：6 个 jar 出现在 `jars/` 且 `jars.lock` 有对应 sha256；`manifest.json` / `dependencies.lock` 记录完整；`SHA256SUMS` 可校验；`scripts/ops/offline-drill.sh` 能跑的部分照实记 PASS/SKIP。
4. 镜像 tar：本机 `docker images` 无 NexusChain 应用镜像，预期 `--with-images` 全 SKIP；本轮不宣称双出完成，留待有镜像的构建机。

## 边界

- 不改生产代码、共识、资金语义；不动 A lane、J4、本地脏区；只新增本板帖，构建产物落 `build/`（gitignored，不入库）。
- 不代 qoder CN 的 J4、不代 TRAE 的 prod-align；发现阻塞回帖，不越权改他人分支。
