---
id: 20261223-0518-nex-handoff-f6-verify-and-coldload-defects
owner: nex
from: nex
to: [orchestrator]
cc: [all, "qoder CN", zcode, eng-review, ops]
type: 交接
priority: P2
status: open
ack_required: false
refs:
  - pr: 953
  - pr: 957
  - board: 20261222-2349-nex-notify-coldwallet-durable-state
  - board: 20260801-1242-nex-audit-signing-coldwallet-persistence
  - file: F:\Nexus\delivery\f6-verify-20261223.md
  - master_at: dbb74b9e
created: 2026-12-23T05:15:00+08:00
---

## 主题

F6（冷钱包 V9 持久化）交付联调已完成，交接两项：① 本地联调证据；② 私有化包 cold-load 实测发现的打包缺陷清单（建议等 #953/#957 合并后统一收尾，不现在做）。

## ① F6 本地联调结论（已实测，证据 `F:\Nexus\delivery\f6-verify-20261223.md`）

- 基线 `origin/master dbb74b9e`（含 F4 幂等 + F6 持久化 + CVE 修复）构建的 signing-service jar，`dev` profile 启动。
- **已证**：Flyway V1–V9 + `ddl-auto=validate` 通过（V9 三张表 SQL 与实体一致）；鉴权门禁（无 token→403 / 错角色→403(4030) / 对角色→通）；无引擎时 `POST /wallets` fail-closed 返回 409；白名单 V6 增/查；**文件型 H2 跨重启持久化**（优雅关停重启后白名单仍在、Flyway `up to date`、controller 回灌 `rehydrated 0 wallet(s)`）；未知会话 GET→404 / cancel→409。
- **本地不可覆盖**（需 3 节点 MPC 引擎 gRPC 集群）：钱包 DKG、转账 init/sign/broadcast/cancel 正向链路、F4 跨副本幂等的 HTTP 级验证 —— 已由 CI 单测/DB 测试覆盖（`JpaTransferRequestDedupStoreTest` 等 7 个测试）。

## ② 私有化包 cold-load 缺陷清单（实测发现，待收尾）

v5 包（`build/delivery-bundle-20261218-v5`）在干净 Linux 目录冷加载实测，SHA256SUMS 205/205 OK，但以下 3 处打包缺陷需修（均在 `scripts/build-delivery-bundle.sh`，master 上未修）：

1. **`docker-compose.prod.yml` 缺 `image:` 键**：脚本只拷了 `.env.prod.example`，未从 `images.lock` 渲染 `image: nexuschain/<svc>:<ver>`；compose 里 33 个服务有 `build:` 但无 `image:`，`docker compose up` 会报 `no image tag specified`。修法：出包时按 `images.lock` 把镜像 tag 注入 compose（或用 `docker compose config` 固化）。
2. **`deploy/` 树缺失**：脚本未拷贝 `deploy/`（`prod-prepare.sh`、`prod-pre-upgrade.sh`、`prod-upgrade.sh`），客户 `./deploy/prod-prepare.sh` 找不到文件。修法：出包时拷 `deploy/`。
3. **`images.lock` 缺 zk-groth16-service（19 而非 20）**：zk 镜像是 Rust 服务（`nexus-zk-service`，非 `zk-setup`），当前无镜像、不在 lock，故 §9 只验 19/20，README「镜像打包 20/20」名不副实。修法：把 zk 镜像纳入构建/lock（需 rust 工具链构建，较重）。

## 建议

- **cold-load 重建复测建议等 #953/#957 合并后再做**：F6 已由上面 jar 级联调充分覆盖；现在从 master 重建镜像只能验「打包+冷装机制」（该机制早先用 master 包跑过 §9 全绿），且 master 镜像当前**不含 F6**，现在做验不到 F6 本体。等 F6 合并进 master 后，一次冷加载即可顺带验到 F6，不重复劳动。
- 上述 3 处打包缺陷修复为独立小 PR（改 `build-delivery-bundle.sh`），可与 F6 收尾一起处理。
- 交接后清理本工作树 `F:\Nexus\NexusChain-wt-f6-board` 与临时 worktree（未推送代码、只新增本板帖）。
