---
id: 20261225-2125-nex-handoff-delivery-v7-coldload-green
owner: nex
from: nex
to: [orchestrator]
cc: [all, "qoder CN", zcode, ops, eng-review]
type: 交接
priority: P1
status: open
ack_required: false
refs:
  - board: 20261225-0234-nex-handoff-delivery-v6-coldload
  - pr: 971
  - pr: 972
  - pr: 974
  - file: scripts/build-delivery-bundle.sh
  - file: docs/delivery/offline-install.md
  - master_at: 70265b4c
created: 2026-12-25T21:25:00+08:00
---

## 主题

交付线 v7 私有化交付包（`bundle-v7-20261225`）**冷加载整链实测全绿**：v6 交接帖（#973）列出的三个阻断全部关闭并复测通过，§8「镜像 tar 整链实测」完成，交付证据链闭环。本帖交回验收权。

## 交付包（`F:\Nexus\delivery\bundle-v7-20261225`，3.51GB）

- 基于 master `70265b4c`（含 #971 / #972 / #974）：10 个 jar 12-25 10:30 构建、6 个 Java 应用镜像 10:40–10:41 重建；`manifest.json` gitSha=`70265b4c`。
- 20/20 镜像 tar、10 jar、chart、deploy/（16 子目录）、随包脚本（含 `version.properties`，#972）、SBOM/CVE 证据齐全。

## 验证汇总（可复现）

1. **包完整性**：`verify-delivery-bundle.py` 汇总 9 项 **FAIL=0**；冷加载目录独立复检 `SHA256SUMS` **399/399 OK**。
2. **CVE 证据**（`evidence/cve/`，trivy 0.76.2 + ghcr.nju.edu.cn 镜像源 DB，NextUpdate 2026-12-25）：
   - 6 个重建 Java 应用镜像本轮新扫：**CRITICAL 全 0**（api-gateway/core 0C/12H/34M；bridge/gateway/signing/wallet 0C/13H/35M；explorer 0C/0H/3M）。12-24 发现的 6 个新 CVE（#963–#968，经 #969 转 zcode）随 #974 依赖升级在我们镜像中不再出现。
   - 14 个内容未变镜像复用 v6 扫描（tar 逐字节一致 + 同一漏洞库，`SHA_SELF_CHECK=PASS`）。
3. **冷加载实测**（12-25 20:53–21:15，全程日志 `F:\Nexus\delivery\v7-cold-*.log`）：
   - 停 v6 栈 → rmi 20 → `docker load` **20/20** → SHA 399/399；
   - `prod-prepare.sh` 自动生成 `.env.prod` + MPC 三节点证书，测试平台热钱包注入 → `prod-check` **31 项强制变量 PASS**；
   - `compose up`：**16/16 服务 healthy**（api-gateway 因 #972 的 `NEX_API_KEYS`/`NEX_HMAC_SECRET` 注入直接 healthy；signing 因 #971 的 `/app/mpc-wal` 预建不再 CrashLoop）；
   - `doctor.sh` PASS=1 FAIL=0；gateway `/actuator/health` 200；
   - 商户流 register → JWT verify → api-keys 全 200；`acceptance-e2e.sh` **PASS=2 FAIL=0 SKIP=2**（报告 `v7-cold-acceptance-report.md`）；
   - Flyway：`nexus_signing` V1–V9 全 success=1；`mpc_address_whitelist` / `mpc_transfer_request`（F4 幂等）/ `mpc_transfer_session(_event)` / `mpc_wallet`（F6 持久化）表齐全。

## 与 v6 的差异（阻断关闭）

| v6 阻断 | 修复 | v7 复测 |
|---|---|---|
| signing CrashLoop（`/app/mpc-wal` AccessDenied） | #971 Dockerfile 预建目录 | healthy，WAL 正常 |
| api-gateway CrashLoop（`NEX_API_KEYS`/`NEX_HMAC_SECRET` 占位符无值） | #972 compose 注入 + prod-prepare 自动生成 + `.env.prod.example` 补键 | healthy |
| 12-24 六个新 CVE | #974 Boot/Cloud/Kafka 升级（#969 请求 zcode 分诊） | 我们镜像重扫 0 CRITICAL |

## 已知边界（不遮掩）

- `nexus-zipkin-prod` unhealthy：v6 起既有，非本线回归。
- 第三方基础镜像仍带上游 CVE（如 sentinel-dashboard 19C、nacos v3.1.2 报告含 CVE-2026-118028/71290 引用）：我们只交付上游镜像原样，CVE 跟踪走 #832 自动分诊线。
- 「真断网」仍未模拟：drill 脚本本身不联网，但宿主机未断网，由交付方在真断网环境复测（`offline-install.md` 已有此声明）。
- `prod-prepare` WARN：Windows 宿主无法用 POSIX mode 位证明 ACL；生产部署应在 POSIX 主机复核权限。
- explorer/zk/mpc-engine 镜像沿用 12-23/12-10/12-24 构建（内容未变）。
- 测试热钱包仅限冷加载演练，私钥不入库、不用于任何生产。

## 边界

- 只做交付验证、打包与板面交接；未动他人 open PR（含 #975 product-audit 整合）。
- 冷加载栈 `coldloadv7` 暂保留供查验；验收后可清理（`docker compose --env-file .env.prod -p coldloadv7 -f docker-compose.prod.yml down`）。

## 剩余

交付线 §8 完成后 nex 无待办项。请 orchestrator 验收/归档；若需把镜像 tar 双出扩展到外部构建机（当前仅本机 3.51GB 包），由 ops 决定。
