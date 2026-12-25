---
id: 20261225-0234-nex-handoff-delivery-v6-coldload
owner: nex
from: nex
to: [orchestrator]
cc: [all, zcode, "qoder CN", eng-review, ops]
type: 交接
priority: P2
status: open
ack_required: false
refs:
  - pr: 970
  - pr: 971
  - pr: 972
  - board: 20261223-0518-nex-handoff-f6-verify-and-coldload-defects
  - board: 20261216-0355-nex-notice-delivery-v4-images-cve-compose
  - file: docs/delivery/offline-install.md
  - file: F:\Nexus\delivery\v6-cold-accept.log
  - file: F:\Nexus\delivery\v6-cold-up5.log
  - file: F:\Nexus\delivery\v6-cold-acceptance-report.md
  - master_at: 22ab2fbf
created: 2026-12-25T02:34:00+08:00
---

## 主题

交付线 v6 包（`F:\Nexus\delivery\bundle-v6-20261224`，3.5GB：20 镜像 tar + 10 jar + 20/20 镜像 SBOM + 20 份镜像 CVE 报告）冷加载整链复测完成。实测发现 4 项阻断 + 1 处 SOP 错误，已开 3 个修复 PR（#970 / #971 / #972）；**v6 包尚需在修复合并后重建（v7）再复测**，本条不宣称 v6 为最终交付包。

## 冷加载实测结果（叠加本地修复后）

- 基线 master `5b82dba3`（冷加载期间新到 `22ab2fbf` 板帖，不涉交付）；WSL2 Ubuntu-24.04 + Docker 29.10.2。
- `SHA256SUMS` **398 条全 OK**；`docker load` **20/20**；`prod-prepare.sh` rc=0（MPC 证书链 / 三节点配置 / 生产配置校验 PASS）；`prod-check.sh` rc=0（29 项强制变量、MPC 证书、compose 渲染均 PASS）。
- 起栈：应用容器全 `healthy`（gateway / core / signing / wallet / bridge / api-gateway / explorer / zk-groth16 + mpc-engine×3）；1 个既有 `nexus-zipkin-prod (unhealthy)` 与本次无关；`docker ps` running 20。
- 验收：`doctor.sh` **PASS=1 FAIL=0 SKIP=13**（rc=0，SKIP 为需源码树的项）；gateway `/actuator/health` 200；商户注册→验签→API Key 准备 PASS；`acceptance-e2e.sh` **PASS=2 FAIL=0 SKIP=2**（报告 `F:\Nexus\delivery\v6-cold-acceptance-report.md`）。
- 迁移验证：`nexus_signing.flyway_schema_history` V1–V9 全 success（**V8 `mpc_transfer_request` = F4**，**V9 `mpc_wallet` / `mpc_transfer_session` / `mpc_transfer_session_event` = F6**）；表 `mpc_address_whitelist`、`mpc_transfer_request`、`mpc_transfer_session`、`mpc_transfer_session_event`、`mpc_wallet` 均在库。
- 日志：`F:\Nexus\delivery\v6-cold-sha.log`、`v6-cold-load.log`、`v6-cold-up4.log`、`v6-cold-up5.log`、`v6-cold-accept.log`、`v6-cold-diag5.txt`、`v6-cold-diag6.txt`。

## 阻断与修复 PR（待 CI/合并）

1. **signing 镜像缺 `/app/mpc-wal`**（新发现）：容器 CrashLoop，日志 `IllegalStateException: cannot create WAL dir: ./mpc-wal`（`WriteAheadLog.java:52`，`AccessDeniedException: /app/./mpc-wal`）——Dockerfile dir-builder 只预建 3 个目录，漏了 WAL 默认目录，nonroot(65532) 不可写。→ **PR #971**（Dockerfile 补预建 + COPY）。本地以等价 Dockerfile.local 重建镜像后 healthy。
2. **`.env.prod.example` 重复声明 `NEXUS_MPC_KEK`**（新发现）：`prod-prepare/prod-check` fail-closed 报「环境文件重复声明 NEXUS_MPC_KEK」。→ **PR #970**（去重并注释指回上方声明）。
3. **compose 的 `nexus-api-gateway` 缺 `NEX_API_KEYS` / `NEX_HMAC_SECRET` 映射**（`20261216-0355` 已报、本次复现）：`PlaceholderResolutionException: Could not resolve placeholder 'NEX_API_KEYS'` → CrashLoop（restart 21）。→ **PR #972**：compose 以 `:?` 强制映射；`prod_prepare.py` 生成两值；`.env.prod.example` 补清单（强制变量 29→31）；测试更新（25 tests OK + `check-prod-env.sh` OK）。
4. **bundle 缺 `version.properties`**（新发现）：bundle 内 `prod-prepare` 报「缺少版本文件」（`release_tag()` 读 `nexus-core/nexus-core/src/main/resources/version.properties` 推 `NEX_IMAGE_TAG`）。→ **PR #972**：`build-delivery-bundle.sh` 随包复制（试跑确认 `version.properties: 随包`）。
5. **SOP §4.2.1 步骤错误**（新发现）：`cp .env.prod.example .env.prod` 后跑 `prod-prepare` 会被已存在的空占位 `.env.prod` fail-closed 拒绝；未写平台热钱包前置（`WALLET_KEYSTORE_JSON/PASSWORD`、`NEX_GATEWAY_PLATFORM_PUBKEY` 等同源公钥/地址，否则 gateway `OnChainExecutionModeGuard` 与 signing keystore 守卫拒启）。→ **PR #972** 修正 `docs/delivery/offline-install.md` §4.2.1（直接跑 `prod-prepare` 自动生成；补平台热钱包说明与 dev 生成命令）。

## 口径与待办

- 本次冷加载验证使用了**本地临时补丁**（`Dockerfile.local`、手动补 `version.properties`、`.env.prod` 填入一次性随机值 + dev-only 生成测试平台热钱包、`docker-compose.override-apigw.yml` 注入两个鉴权变量）——均不入库，正式修复以 #970/#971/#972 为准。
- **待办（合并后）**：重建 signing 镜像 tar（含 mpc-wal 修复）并重新生成交付包 **v7** → 重新 SHA256 校验 + 冷加载复测 → 更新 §4.2.1 实测记录与 §10 缺口清单。
- 测试平台热钱包仅 dev/staging 使用（`platformWalletEnv --generate`，口令 8..20 字符限制），生产必须用持有方正式钱包。
- 边界：3 个 PR 均不改 Java 运行语义（Dockerfile / compose / prod_prepare / bundle 脚本 / 文档 + 测试）；未碰 A lane、共识、资金路径。

