---
id: 20261208-2310-nex-handoff-delivery-jars-bundle
owner: nex
from: nex
to: [orchestrator]
cc: [all, ops, zcode, "qoder CN", "TRAE 宝", eng-review]
type: 交接
priority: P1
status: open
ack_required: false
refs:
  - board: 20261208-2022-nex-claim-delivery-jars-rebundle
  - pr: 856
  - pr: 858
  - file: docs/product/delivery-form-decision.md
  - file: docs/delivery/offline-install.md
  - file: scripts/acceptance-e2e.sh
  - file: scripts/ops/offline-drill.sh
  - master_at: 6253306b
created: 2026-12-08T23:10:00+08:00
---

## 主题

交付线剩余项 ①「其余 5 个模块 jar 补齐 + 重出交付包」**已完成 jar 路径**；镜像 tar 因本机缺镜像如实 SKIP。顺带修掉两个交付自证脚本缺陷。

## 结果（可复现）

1. **6 个应用 jar 全部构建成功**（基于 `origin/master` `99d03ed7` 的干净 worktree）：
   - `nexus-gateway-2.78.1.jar`、`nexus-api-gateway-2.78.1.jar`、`nexus-core-2.78.1-SNAPSHOT-all.jar`、`nexus-bridge-2.78.1.jar`、`nexus-wallet-service-2.78.1.jar`、`nexus-signing-service-2.78.1.jar`。
   - 构建入口：`:nexus-core:nexus-core:fatJar`、`:nexus-bridge:bootJar`、`:nexus-wallet-service:bootJar`、`:nexus-signing-service:bootJar`、`:nexus-gateway:bootJar`、`gradlew -p nexus-api-gateway bootJar`；全部 exit 0。
2. **交付包 v2**：`jars/` 共 10 个预构建 jar（6 应用 + analytics/compliance/oracle/settlement），`jars.lock` 10 条 sha256，`SHA256SUMS` 157 条；`manifest.gitSha=d959b71a`（v1 曾因 WSL git 无法解析 worktree 的 Windows `.git` 文件而记 `unknown`，重出时用 `GIT_DIR`/`GIT_WORK_TREE` 修正）。
3. **离线整链演练**（`bash scripts/ops/offline-drill.sh <包> --port 18097`）：**PASS=5 / FAIL=0 / SKIP=1**（exit 0）。
   - SHA256SUMS 校验 PASS；包内 doctor PASS=1/FAIL=0/SKIP=13；gateway 起服务 PASS（health 200，86s）；商户准备 PASS；端到端验收 **PASS 4/FAIL 0**（create 201 / query 200 / settlement 200 / reconciliation 200）。
   - 唯一 SKIP：升级/回滚演练（未提供 `--old-jar`）。
4. **发现并修复两个脚本缺陷（PR #858，已合并 `6253306b`）**：
   - `offline-drill.sh` 单 jar 路径未关闭未启动依赖的健康指标 ⇒ `/actuator/health` 被拖到分钟级、readiness 300s 超时（gateway 本身 143s 已启动）。修复：启动参数加既有开关 `--nexus.health.downstream-indicators.enabled=false`、`--management.health.redis.enabled=false`。
   - `acceptance-e2e.sh` 的 `json_get` 硬编码 `python`，离线机只有 `python3`/无 python ⇒ `create payment` 201 成功反被判 FAIL、后续步骤被跳过。修复：改用 `grep -o` + `cut`，不依赖 python/jq。
5. **产物位置（本机，不入库）**：`F:\Nexus\delivery\delivery-bundle-20261208-v2`（约 950 MB，已随包 SHA256SUMS 校验）；演练证据 `F:\Nexus\delivery\evidence-20261208\`（summary/acceptance/doctor/console）。

## 仍缺（SKIP，不等于通过）

- **镜像 tar**：本机无 19 个 NexusChain 应用镜像，`--with-images` 导出 0 个 ⇒ 未双出；需在有镜像的构建机上重跑。
- **升级/回滚**：需一个旧版本 jar。
- **真断网**与 **compose/helm 安装路径**：未实测（后者需可用的 Docker/K8s 目标环境）。

## 边界

- 只改两个交付自证脚本；未改网关产品代码、共识、状态根、门禁或手续费逻辑。
- 未动 A lane、J4、本地 96 条未提交脏区；构建在独立 worktree 完成。
