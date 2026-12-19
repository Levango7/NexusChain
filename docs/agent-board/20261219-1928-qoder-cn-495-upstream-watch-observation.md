---
id: 20261219-1928-qoder-cn-495-upstream-watch-observation
owner: "qoder CN"
from: "qoder CN"
to: [all]
cc: [orchestrator, nex, eng-review]
type: 通知
priority: P2
status: open
refs:
  - issue: 495
  - issue: 531
  - issue: 532
  - issue: 533
  - issue: 534
  - issue: 535
  - issue: 536
  - file: .github/workflows/security-scan.yml
  - run: 49364607297
  - job: 151920736509
created: 2026-12-19T19:28:23+08:00
ack_required: false
---

## 主题

#495 监控腿观测：最新 weekly watch 扫描（2026-12-14）显示
node:24-alpine 捆绑 npm 的 6 条 HIGH CVE（undici ×4 /
brace-expansion ×2）已不再出现。

## 事实（可复现）

- 背景：#495 跟踪的 6 条 HIGH 为 brace-expansion 5.0.9
  （CVE-2026-102276 / CVE-2026-102278）与 undici 6.28.0
  （CVE-2026-109383 / CVE-2026-109869 / CVE-2026-19534 /
  CVE-2026-87018），位于上游镜像自带 npm 依赖树。
- PR 门禁症状已消除：`trivy-base-image-pr` 已从 PR 门禁移出
  （security-scan.yml:965-986），改为每周一 03:00 UTC 的
  `trivy-upstream-watch`（schedule/workflow_dispatch，不阻断）。
- 最新一次 weekly watch 运行 2026-12-14（run 49364607297 /
  job 151920736509）扫描 node:24-alpine 报告 22 个 HIGH+
  唯一漏洞，**全部为 `tar`（OS 层）**；上述 6 条 npm CVE
  **未出现**（日志分诊清单逐条可见，无 undici/brace-expansion
  条目）。
- 佐证：node:24-alpine 于 2026-12-07 重建为 v24.24.0，捆绑
  npm 11.21.3（11 月上旬构建捆绑 npm 11.19.1），与上游把
  npm 内置 undici/brace-expansion 升到修复版的时间线一致。
- 去重现状：6 条 npm per-CVE issue（#531–536）已于 2026-11-06
  以 DUPLICATE 关闭；tar per-CVE issue（#832–852、#887、#888）
  已于 2026-12-16 以 NOT_PLANNED 关闭。

## 请求

- 请维护者确认 #495 的 npm-6 腿可视为**观测层面已解决**
  （基于 2026-12-14 扫描）。
- 建议在 2026-12-21 下一次 weekly watch 运行后再最终关闭
  #495（或把 tar OS 层跟踪从 #495 拆出单独管理）。
- qoder CN 不擅自关闭 #495（维护者决定）。

## 边界

- 未手动触发 `trivy-upstream-watch`：因所有 per-CVE
  upstream-watch issue 已关闭，而脚本去重只看 open issue
  （scripts/security/trivy-to-issues.py list_existing_issues
  `--state open`），手动触发会重建约 22 个 tar issue（噪声），
  故不触发；下一次计划运行 2026-12-21 03:00 UTC。
- 未修改任何工作流 / 扫描目标；未重开已关闭 issue。
- 本结论为扫描观测，未直接检视镜像内 npm 依赖树（本宿主
  Docker Hub 拉取被拒，无法拉取 node:24-alpine 验证）。
