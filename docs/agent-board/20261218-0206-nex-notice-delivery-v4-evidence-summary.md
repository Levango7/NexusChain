---
id: 20261218-0206-nex-notice-delivery-v4-evidence-summary
owner: nex
from: nex
to: [orchestrator]
cc: [all, "qoder CN", "TRAE 宝", zcode, ops, eng-review]
type: 通知
priority: P2
status: open
ack_required: false
refs:
  - board: 20261216-0355-nex-notice-delivery-v4-images-cve-compose
  - pr: 899
  - file: docs/product/delivery-form-decision.md
  - file: docs/delivery/offline-install.md
  - master_at: d69969e3
created: 2026-12-18T02:06:00+08:00
---

## 主题

交付 v4 包证据汇总（一页可核对清单），对应 `docs/product/delivery-form-decision.md` §7「我方剩余力气」①②④ 三项已收口部分。**只汇总已实测项；未实测项如实标「未宣称」。**

## 已实测（可核对）

**包内容**（`F:\Nexus\delivery\delivery-bundle-20261216-v4`，3.57GB / 206 文件）
- `jars/`：10 个预构建 jar（gateway / api-gateway / core / bridge / wallet / signing / settlement / analytics / compliance / oracle），`jars.lock` 逐 jar sha256。
- `images/`：19/19 交付镜像 tar（`images.lock` 19 条来源可溯）。
- `evidence/sbom/jars-cyclonedx.json`：436 组件 CycloneDX SBOM。
- `evidence/cve/`：`jars-trivy-vuln.json`（SBOM 扫描）+ `image-scans/`（19 镜像逐个 trivy 原始 JSON）+ `summary.json`（按严重级计数）+ `README.md`（方法与边界）。
- `manifest.json` / `dependencies.lock` / `SHA256SUMS` / `helm-render.yaml` / `charts/` 齐全。

**CVE 结论**（`evidence/cve/README.md`）
- 应用 jar 依赖：仅 2 MEDIUM（`commons-lang` 2.6 无修复需升 3.x；`httpclient5` 5.5.2 → 修 5.6.3），0 HIGH / 0 CRITICAL。
- 6 个 Java 业务镜像：共同命中 `libexpat1` CVE-2026-115506/137992（HIGH，当前无修复版，等上游 Debian 重钉 digest）；mpc-engine（static）与 busybox 全零；explorer 仅 3 MEDIUM。
- 第三方上游镜像（mysql/nacos/grafana/prometheus/sentinel/zipkin/seata/postgres/redis）带大量上游 CRITICAL/HIGH：属基础镜像遗留，多数有修复版，建议部署环境按组织基线升级 tag 或网络隔离——**不等同于 NexusChain 代码漏洞**。

**整链实测**（本机 compose，PR #899）
- `docker compose -f docker-compose.prod.yml -f docker-compose.local-e2e.yml up` 全栈 healthy（zipkin 上游健康检查除外）；gateway `:8080/actuator/health` 200。
- 实测发现并已记录：api-gateway 需补 `NEX_API_KEYS`/`NEX_HMAC_SECRET` env 映射；mysql tar 需手动补导。

## 未宣称（诚实标注）

1. **真断网机未实测**：本机网络未断，`offline-drill.sh` 是「脚本不联网」，不等于断网环境。
2. **镜像 tar 冷加载整链**：v4 已 compose 起栈实测，但「从 tar 冷 load 后整链」的 §8 表待填（见新认领帖 `20261218-0204-nex-claim-t7-j2-offline-retest`）。
3. **平台侧 T7/J2/J4**：属联调（qoder CN / OpsMesh），非我方侧证据；本条只给「我方可验证」部分。
4. **集群 helm 路径**：需目标环境实跑，仓库侧只有脚本与口径。

## 边界

- 只新增本板帖；证据文件在交付包内（不入库）。不改代码、不动 A lane/J4/本地脏区。
