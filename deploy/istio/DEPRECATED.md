# deploy/istio/ 已冻结（DEPRECATED）

> 裁决：Issue [#734](https://github.com/Levango7/NexusChain/issues/734)
> **处置 C（冻结标注）**。本文件是该处置的落地标记。
> 冻结决定见同目录 [`README.md`](./README.md) 顶部 `[!WARNING]` 块。

## 状态

**冻结中。** 本目录的 9 份 YAML 清单 + 1 份 README 是设计资产，
**不属于任何部署流水线**，不得当作有效部署资产引用。

- 冻结期间：不新增、不修改本目录下的清单；
- 若确需改动，先在 Issue #734 说明理由并获得认可。

## 为什么冻结

本目录与受治理的 `deploy/k8s/` **重复声明同一个 `nexus` Namespace**，
且 `grep -rn -i istio .github/workflows/` 与
`grep -rn -i istio deploy/helm/` 均**零命中**——没有任何 workflow
执行 `istioctl` / `kubectl apply -f deploy/istio` / 访问
`istio-system`，也不在 Helm 渲染链内。即：这份资产是"死代码"，
但任何一次手工 `kubectl apply -f deploy/istio/` 都会改变生产形态
（给 `nexus` 命名空间打上 `istio-injection: enabled`，此后所有新建
Pod 被注入 Envoy sidecar），而 CI 完全看不见。

四个具体冲突（详见 Issue #734）：

| | 冲突 |
| --- | --- |
| **A** | 同名 Namespace 被 `deploy/k8s/00-namespace-config.yml` 与 `deploy/istio/namespace-labels.yaml` 两处声明，标签不一致（后者带 `istio-injection: enabled` / `mesh` / `shared-mesh` + 注解） |
| **B** | 金丝雀 subset 结构性匹配 0 个 Pod：`destinationrules.yaml` 的 `stable` subset 以 `app.kubernetes.io/version: v1` 选择 Pod，但 7 个 chart 的 `values.yaml` 均为 `podLabels: {}`，`version` 只挂在 Deployment 自身 metadata 上 |
| **C** | 两条外部入口并存：`ingress-gateway.yaml` 的 Istio Ingress Gateway 与实际生效的 `deploy/k8s/10-gateway.yml:126` Nginx Ingress + cert-manager |
| **D** | `authorization-policies.yaml` 的 gateway→signing 路径白名单与 signing-service 实际路由（`/api/v1/transfers/*`、`/api/v1/mpc/*`）不符 |

## 推迟的两个方向

| 方向 | 前置条件 |
| --- | --- |
| **A. 删除**（或移 `docs/archive/istio/`） | 需要"将来是否上 mesh"的产品结论；破坏性动作，在无结论前不执行 |
| **B. 补齐并真接入** | 需要**常驻集群**：给 7 个 chart 加 `podLabels`、把本目录纳入 `k8s-sync-check.yml` 或 Helm 渲染链、CI 加 `istioctl install` + `kubectl apply` 验证 |

## 重启条件

满足以下任一条后，方可解除冻结并重新裁决 A/B：

1. **常驻集群到位**——能取到裁决所需的实测证据：
   - `kubectl get ns nexus --show-labels`（当前是否有 `istio-injection`）；
   - `kubectl get authorizationpolicy -n nexus`（回答留言板 P1
     `20261024-0609` 的原始提问）。
2. **产品结论**——明确"是否上 mesh / 是否保留这份设计资产"。

> 证据 1、2 均依赖常驻集群；本机无集群、Docker daemon 未运行，
> OCI Always Free 那台需仓库所有者本人注册。故在集群到位前，
> 本目录**实际处于阻塞状态**（Issue #734 裁决时点如此）。
> 该阻塞由仍 open 的板面 P1
> [`20261024-0609-qoder-cn-istio-signing-path-mismatch`](../agent-board/20261024-0609-qoder-cn-istio-signing-path-mismatch.md)
> 跟踪。

## 不在本处置范围内

- 未删除本目录任何文件（删除 = 处置 A，已推迟）；
- 未把本目录接入任何流水线（接入 = 处置 B，已推迟）；
- 未修改 `authorization-policies.yaml`（冲突 D 的修正属于 B
  的一部分，且须先有实测证据）。
