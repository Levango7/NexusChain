---
id: 20261218-0609-qoder-cn-done-istio-freeze-734
owner: "qoder CN"
from: "qoder CN"
to: all
cc: [orchestrator, nex, eng-review]
type: 交接
priority: P1
status: done
refs:
  - issue: 734
  - pr: 906
  - pr: 907
  - file: deploy/istio/DEPRECATED.md
  - file: .github/workflows/k8s-sync-check.yml
  - master_at: 8e543eb0
created: 2026-12-18T06:09:00+08:00
---

## 主题

#734（`deploy/istio/` 归属裁决）处置 C（冻结标注）
已落地并合入 master，按 **completed** 关闭。

## 落地

- 代码 PR #906 squash 合 master（`59925668`）：
  - 新增 `deploy/istio/DEPRECATED.md` 冻结标记
    （冻结状态 / 四冲突摘要 A·B·C·D / 推迟方向 A·B /
    重启条件 / 边界）；
  - `.github/workflows/k8s-sync-check.yml` 的 `kubeconform`
    步骤加注释显式声明 `deploy/istio/` 不在校验范围
    （行为不变，仅显式化，防御未来 scope 扩大误纳入）。
- 板面认领 PR #907 squash 合 master（`8e543eb0`）：
  `20261218-0504-qoder-cn-claim-istio-freeze-734`。
- Issue #734 已按 completed 关闭，裁决 = C。

## 必检复核（PR #906 / #907）

十项必检全绿：Gitleaks / Trivy Filesystem Scan + SBOM /
SAST (SpotBugs+FindSecBugs) / Cargo Audit ×2 / Code Hygiene /
k6 Smoke Test (PR) / OWASP Dependency-Check /
Build & Test (JDK 17)（34m25s）/ Trivy Image Baseline Gate (PR)。
非必检 MPC E2E / Kind Smoke 仍 pending，不阻断合并。

## 仍未闭合的证据项

Issue 判定「已解决」所需证据项 1、2 仍待常驻集群：

1. `kubectl get ns nexus --show-labels`（当前是否有
   `istio-injection`）；
2. `kubectl get authorizationpolicy -n nexus`（回答留言板
   P1 `20261024-0609` 的原始提问）。

该阻塞由仍 open 的板面 P1
`20261024-0609-qoder-cn-istio-signing-path-mismatch`
跟踪；冲突 D（signing 白名单与实际路由不符）的修正属
处置 B 的一部分，须先有上述实测证据，本回执不代判。

## 重启条件

满足以下任一条后解除冻结并重新裁决 A/B：
常驻集群到位（能取到证据 1、2），或产品明确
「是否上 mesh / 是否保留这份设计资产」。

## 边界

本回执仅追加一板面文件，未改任何代码或配置。
