# MPC 分散式部署指南（K8s StatefulSet）

## 第1章 概述

### 1.1 背景

P0-1 Task 239 将 MPC 密码学引擎从「单节点 docker-compose」升级到「3 节点分散式部署」，实现 2-of-3 阈值签名（CGGMP21 协议，GG20 路径已于 2026-10-08 退役）。本文档描述 Kubernetes 环境下的完整部署流程。

### 1.2 架构

图：MPC 分散式部署架构图

```
┌─────────────────────────────────────────────────────────┐
│                    Kubernetes Cluster                    │
│                                                          │
│  ┌──────────────┐  ┌──────────────┐  ┌──────────────┐  │
│  │ mpc-engine-0 │  │ mpc-engine-1 │  │ mpc-engine-2 │  │
│  │ party_index=0│  │ party_index=1│  │ party_index=2│  │
│  │   :50051     │  │   :50051     │  │   :50051     │  │
│  └──────┬───────┘  └──────┬───────┘  └──────┬───────┘  │
│         │                  │                  │          │
│         └───────── mTLS gRPC (Headless Svc) ─┘          │
│                    Pod 间 P2P 互连                       │
│                         ▲                               │
│                         │                               │
│  ┌──────────────────────┴──────────────────────┐       │
│  │        nexus-signing-service                 │       │
│  │   MpcEngineRouter 按 partyIndex 路由         │       │
│  │   endpoints: mpc-engine-0/1/2:50051         │       │
│  └─────────────────────────────────────────────┘       │
└─────────────────────────────────────────────────────────┘
```

### 1.3 组件说明

表：MPC 分散式部署组件说明表

| 组件 | 类型 | 职责 | 副本数 |
|------|------|------|--------|
| mpc-engine | StatefulSet | Rust gRPC 密码学引擎（DKG/Sign/Aggregate） | 3 |
| mpc-engine-headless | Headless Service | Pod 间 gRPC + mTLS 互连 | - |
| mpc-engine (Client Svc) | ClusterIP Service | signing-service 健康检查 / 调试 | - |
| mpc-engine-config | ConfigMap | node.json 配置模板 + peers 生成脚本 | - |
| mpc-engine-secret | Secret | storage_key / auth_token | - |
| mpc-engine-tls | Secret | TLS 证书（每副本独立） | - |
| mpc-engine PDB | PodDisruptionBudget | 保证 ≥2 副本可用（满足 t=2） | - |

## 第2章 前置条件

### 2.1 集群要求

- Kubernetes ≥ 1.24（支持原生 gRPC probe）
- 每节点 ≥ 2 CPU / 4GiB 内存（mpc-engine 密码学运算资源）
- ≥ 3 个 worker 节点（podAntiAffinity 强制 3 副本调度到不同 Node）
- StorageClass（PVC 持久化会话快照 / WAL）
- Prometheus Operator（ServiceMonitor 抓取指标）

### 2.2 工具

- `helm` ≥ 3.12
- `kubectl` ≥ 1.24
- `openssl` ≥ 1.1.1（证书生成）

## 第3章 证书生成

### 3.1 生成 mTLS 证书

MPC 节点间通过 mTLS 互连，需为每个节点签发独立证书。

命令示例：生成 3 节点 mTLS 证书

```bash
# 使用项目自带脚本生成
bash mpc-engine/scripts/generate-certs.sh -o ./mpc-certs-generated

# 或手动生成（3 节点 + CA）
# 1. 生成 CA
openssl genrsa -out ca.key 4096
openssl req -new -x509 -days 3650 -key ca.key -out ca.crt \
    -subj "/C=CN/O=NexusChain/OU=MPC/CN=NexusChain-MPC-CA" -sha256

# 2. 为每个节点签发证书（SAN 含 Pod DNS 名）
for i in 0 1 2; do
    openssl genrsa -out node-${i}.key 2048
    openssl req -new -key node-${i}.key -out node-${i}.csr \
        -subj "/C=CN/O=NexusChain/OU=MPC/CN=mpc-engine-${i}" -sha256
    openssl x509 -req -days 825 -in node-${i}.csr \
        -CA ca.crt -CAkey ca.key -CAcreateserial \
        -out node-${i}.crt -sha256 \
        -addext "subjectAltName = DNS:mpc-engine-${i}.mpc-engine-headless.nexus.svc.cluster.local,DNS:localhost,IP:127.0.0.1"
    rm -f node-${i}.csr
done
```

### 3.2 创建 Kubernetes Secret

代码示例：创建 TLS 证书 Secret（Shell）

```bash
kubectl create secret generic mpc-engine-tls \
    --namespace nexus \
    --from-file=ca.crt=./ca.crt \
    --from-file=node-0/tls.crt=./node-0.crt \
    --from-file=node-0/tls.key=./node-0.key \
    --from-file=node-1/tls.crt=./node-1.crt \
    --from-file=node-1/tls.key=./node-1.key \
    --from-file=node-2/tls.crt=./node-2.crt \
    --from-file=node-2/tls.key=./node-2.key
```

### 3.3 创建敏感配置 Secret

代码示例：创建 storage_key / auth_token Secret（Shell）

```bash
kubectl create secret generic mpc-engine-secret \
    --namespace nexus \
    --from-literal=storage-key=<64-char-hex> \
    --from-literal=auth-token=<your-bearer-token>
```

## 第4章 Helm 部署

### 4.1 Chart 结构

表：mpc-engine Helm Chart 文件结构

| 文件 | 用途 |
|------|------|
| `Chart.yaml` | Chart 元数据 |
| `values.yaml` | 默认配置 |
| `templates/statefulset.yaml` | StatefulSet（3 副本，pod ordinal = party_index） |
| `templates/service.yaml` | Headless Service + Client Service |
| `templates/configmap.yaml` | node.json 配置模板 + peers 生成脚本 |
| `templates/secret.yaml` | Secret（storage_key / auth_token / TLS 证书） |
| `templates/pdb.yaml` | PodDisruptionBudget（minAvailable=2） |
| `templates/servicemonitor.yaml` | Prometheus ServiceMonitor |

### 4.2 自定义 values

代码示例：生产环境 values 覆盖（YAML）

```yaml
# values-prod-mpc.yaml
mpc-engine:
  replicaCount: 3
  threshold: 2
  usePlaintext: false
  rustLog: info

  # 通过现有 Secret 注入（非明文）
  storageKey: ""  # 留空，从 mpc-engine-secret 读取
  authToken: ""   # 留空，从 mpc-engine-secret 读取

  resources:
    requests:
      memory: 512Mi
      cpu: 1000m
    limits:
      memory: 1Gi
      cpu: 2000m

  podAntiAffinity:
    enabled: true
    mode: hard  # 强制 3 副本调度到不同 Node

  pdb:
    enabled: true
    minAvailable: 2  # 保证 ≥2 副本可用（满足 t=2 阈值）

  global:
    env: prod
    namespace: nexus
    imageRegistry: ghcr.io/levango7/nexuschain
```

### 4.3 部署命令

命令示例：Helm 部署 mpc-engine

```bash
# 部署
helm upgrade --install mpc-engine deploy/helm/charts/mpc-engine \
    --namespace nexus \
    --values deploy/helm/charts/mpc-engine/values.yaml \
    --values values-prod-mpc.yaml

# 验证
kubectl get statefulset -n nexus mpc-engine
kubectl get pods -n nexus -l app.kubernetes.io/name=mpc-engine
kubectl get svc -n nexus | grep mpc-engine
```

### 4.4 期望输出

```
NAME          READY   STATUS    RESTARTS   AGE
mpc-engine-0  1/1     Running   0          2m
mpc-engine-1  1/1     Running   0          2m
mpc-engine-2  1/1     Running   0          2m
```

## 第5章 ConfigMap 注入

### 5.1 node.json 配置模板

每个 Pod 通过 initContainer 从 ConfigMap 读取 `node-json-template`，替换占位符后写入 `/app/config/node.json`。

表：node.json 占位符说明表

| 占位符 | 替换值 | 说明 |
|--------|--------|------|
| `${POD_ORDINAL}` | 0/1/2 | 从 Pod 名解析（mpc-engine-N → N） |
| `${PEERS_JSON}` | JSON 数组 | 由 gen-peers-sh 生成（排除本节点的其他参与方） |
| `${STORAGE_KEY}` | 64-char hex | 从 Secret 读取 |

### 5.2 peers 自动生成

initContainer 调用 `gen-peers-sh` 脚本，根据 `replicaCount` 和 `POD_ORDINAL` 生成 peers JSON 数组：

代码示例：mpc-engine-0 的 peers（JSON）

```json
[
    {"party_index":1,"party_id":"party-1","endpoint":"https://mpc-engine-1.mpc-engine-headless:50051"},
    {"party_index":2,"party_id":"party-2","endpoint":"https://mpc-engine-2.mpc-engine-headless:50051"}
]
```

## 第6章 signing-service 多端点路由

### 6.1 配置

signing-service 通过 `MpcEngineRouter` 按 `partyIndex` 路由到对应 mpc-engine 节点。
P0-1 起生产（`values-prod.yaml`）强制**分布式 CGGMP21** 路径：单个 signing-service
进程为每方持有一个客户端（各绑独立端点、协调器 = endpoint 0），驱动 keygen →
aux → assemble → sign 全流水线；私钥份额加密后永驻各引擎进程磁盘，signing-service
不持有任何份额（B2："无单进程全份额路径"）。

代码示例：signing-service application.yml 配置（YAML）

```yaml
mpc:
  engine:
    # 多端点配置（逗号分隔，优先于 host:port）
    endpoints: mpc-engine-0.mpc-engine-headless:50051,mpc-engine-1.mpc-engine-headless:50051,mpc-engine-2.mpc-engine-headless:50051
    # P0-1：强制分布式（endpoints 必须 >=3；partyIndex 超界 fail-closed）
    distributed-mode: true
    # P0-1：CGGMP21 路径（原生 t-of-n；cggmp-enabled=true 时集群不完整拒绝启动）
    cggmp-enabled: true
    cggmp:
      deadline-ms: 120000        # 单 RPC deadline（aux 安全素数生成慢）
      signers: "0,1"             # 2-of-3 签名方集合；空 = 全体参与方
    # 向后兼容：endpoints 为空时使用 host:port
    host: localhost
    port: 50051
    deadline-timeout: 30000
    use-plaintext: false
    tls:
      trust-cert-path: /etc/mpc/certs/ca/CA.pem
      client-cert-path: /etc/mpc/certs/node-A/cert.pem
      client-key-path: /etc/mpc/certs/node-A/key.pem
      # 证书 SAN 约定 = localhost（scripts/generate-certs.sh，Pod DNS 名不进 SAN）；
      # 若改用含 Pod DNS SAN 的证书，置空本项
      override-authority: localhost
    auth-token: ${NEX_MPC_ENGINE_AUTH_TOKEN}
```

Helm 侧对应 env 键（`deploy/helm/values-prod.yaml`）：
`NEX_MPC_ENGINE_DISTRIBUTED` / `NEX_MPC_ENGINE_CGGMP_ENABLED` /
`NEX_MPC_ENGINE_CGGMP_SIGNERS` / `NEX_MPC_ENGINE_TLS_OVERRIDE_AUTHORITY`；
`NEX_MPC_ENGINE_AUTH_TOKEN` 经 `<chart>-secret`（envFrom）注入，禁止明文入仓。

### 6.2 路由逻辑

- `partyIndex=0` → `mpc-engine-0.mpc-engine-headless:50051`
- `partyIndex=1` → `mpc-engine-1.mpc-engine-headless:50051`
- `partyIndex=2` → `mpc-engine-2.mpc-engine-headless:50051`
- `partyIndex` 超出范围 → `distributed-mode=true` 时 **fail-closed 抛错**（不回退，
  防路由到他方份额）；`false`（dev）回退到 endpoint 0（容错）
- `endpoints` 为空或 <3 → `distributed-mode=true` 时**启动失败**（拒绝单进程全份额路径）；
  `false` 回退到 `host:port` 单端点（向后兼容）

## 第7章 跨 Pod gRPC + mTLS 验证

### 7.1 验证 Pod 间互连

命令示例：验证 Pod 间 gRPC + mTLS 互连

```bash
# 1. 检查 Headless Service DNS 解析
kubectl run dns-test --rm -it --image=busybox --namespace nexus -- \
    nslookup mpc-engine-headless

# 期望输出：3 个 Pod IP
# Name:    mpc-engine-headless.nexus.svc.cluster.local
# Address: 10.244.0.10
# Address: 10.244.0.11
# Address: 10.244.0.12

# 2. 检查 Pod DNS 名解析
kubectl run dns-test --rm -it --image=busybox --namespace nexus -- \
    nslookup mpc-engine-0.mpc-engine-headless

# 期望输出：单个 Pod IP
# Name:    mpc-engine-0.mpc-engine-headless.nexus.svc.cluster.local
# Address: 10.244.0.10

# 3. 从 Pod 内部验证 gRPC + mTLS 互连
kubectl exec -n nexus mpc-engine-0 -- \
    grpcurl -cacert /etc/mpc/tls/ca.crt \
    -cert /etc/mpc/tls/tls.crt \
    -key /etc/mpc/tls/tls.key \
    mpc-engine-1.mpc-engine-headless:50051 \
    nexus.mpc.MpcCryptoService/HealthCheck
```

### 7.2 验证 DKG 2-of-3

命令示例：触发 DKG 2-of-3

```bash
# 通过 signing-service REST API 触发 DKG
curl -X POST http://<signing-service>:8082/api/v1/mpc/dkg \
    -H "Content-Type: application/json" \
    -d '{
        "sessionId": "test-dkg-001",
        "threshold": 2,
        "totalParties": 3,
        "curve": "secp256k1"
    }'

# 期望响应：{"success":true,"publicKey":"...","keyShare":"..."}
```

### 7.3 验证签名

命令示例：触发 Sign 并验证

```bash
# 触发签名
curl -X POST http://<signing-service>:8082/api/v1/mpc/sign \
    -H "Content-Type: application/json" \
    -d '{
        "sessionId": "test-dkg-001",
        "messageHash": "a3f5e8d2b1c4f7e9..."
    }'

# 期望响应：{"success":true,"signature":"...","r":"...","s":"..."}
```

### 7.4 摘要口径（唯一口径，2026-10-09 修复后）

`messageHash` / `message_hash` 一律是**消息的 SHA-256 原值**（32 字节）：引擎把它
**直接**作为 ECDSA 的 z（mod n 归约），不再二次哈希。外部验签者按
`u1 = z·s⁻¹`、`u2 = r·s⁻¹`、`R = u1·G + u2·Q`（判 `R.x mod n == r`）即可验签——
与链节点、`DefaultMpcService#verifyEcdsaSignature` 同一算法。
**业务链实证**：`CggmpMpcE2EClusterTest#coldWalletBusinessChainE2E` 在真实 3 引擎上以
真实 HTTP 广播，链节点桩用聚合公钥独立验签通过才接受上链。

> 历史坑（v2.54.1 修复）：引擎曾用 `DataToSign::from_digest` 构造 z，而该 API 内部会
> 再 `finalize()` 一次 ⇒ 实际签的是 `SHA256(SHA256(msg))`，任何标准外部验签者必拒
> （引擎自验用同一构造，所以长期隐形）。**v2.54.1 之前产出的签名对标准验签者无效，
> 升级后需重新签名。**

## 第8章 监控与运维

### 8.1 Prometheus 指标

ServiceMonitor 自动配置 Prometheus 抓取 mpc-engine gRPC 指标：

- `mpc_dkg_total`：DKG 操作总数
- `mpc_sign_total`：签名操作总数
- `mpc_sign_duration_seconds`：签名耗时
- `mpc_health_status`：节点健康状态

### 8.2 PDB 与滚动维护

PDB（minAvailable=2）确保节点维护时至少 2 副本可用，满足 2-of-3 阈值签名要求。

命令示例：检查 PDB

```bash
kubectl get pdb -n nexus mpc-engine
# 期望：minAvailable=2, allowedDisruptions=1
```

### 8.3 故障恢复

- 单节点故障：剩余 2 节点仍可签名（满足 t=2）
- 双节点故障：无法签名（t=2 不满足），需恢复至少 1 个故障节点
- StatefulSet 滚动更新：`partition` 策略控制更新速率，避免同时下线多个副本

## 第9章 部署就绪验证

使用 `scripts/verify-mpc-distributed.sh` 验证集群部署（3 节点 TCP 就绪 +
gRPC `HealthCheck` + `CgStatus` 驱动线程探测）。**协议级 E2E**（keygen→aux→sign→
验签的真实 2-of-3）由 Java 侧 `CggmpMpcE2EClusterTest` 承担（CI job
`mpc-java-cluster-e2e`），shell 脚本不重复驱动多轮协议。

命令示例：部署就绪验证

```bash
# 完整验证（启动→TCP 就绪→CGGMP21 就绪探测）
bash scripts/verify-mpc-distributed.sh

# 仅 TCP 健康检查
bash scripts/verify-mpc-distributed.sh --health-only

# 跳过启动（假设集群已运行）
bash scripts/verify-mpc-distributed.sh --skip-start

# 验证后清理
bash scripts/verify-mpc-distributed.sh --cleanup
```

协议级 E2E（可选，需 JDK + 本机 mpc-engine 二进制）：

```bash
./gradlew :nexus-signing-service:test -PincludeClusterE2E \
  --tests "org.nexus.signing.mpc.cggmp.CggmpMpcE2EClusterTest"
```

## 第10章 安全注意事项

1. **mTLS 必须启用**：生产环境 `usePlaintext=false`，配置完整 mTLS 证书
2. **Bearer Token**：`MPC_AUTH_TOKEN` 通过 Secret 注入，禁止明文入仓
3. **storage_key**：AES-256-GCM 加密密钥通过 Secret / KMS 注入
4. **证书轮换**：节点证书有效期 825 天，CA 证书 10 年，需定期轮换
5. **NetworkPolicy**：启用 `global.networkPolicy.enabled` 限制只有 signing-service 可访问 mpc-engine
6. **podAntiAffinity**：`mode=hard` 强制 3 副本调度到不同 Node，避免单 Node 故障丢多方

## 第11章 钱包份额仪式（keyshare 供给）— 部署后必做

CGGMP21 的**份额只在引擎进程内**（NXC1 信封加密落盘到 `MPC_ENGINE_SESSION_DIR`），
Java 侧不持份额。因此**每个钱包在首次签名前必须跑一次 DKG 仪式**：

```
keygen(t-of-n) → aux_info(Paillier) → assembleShare → 各引擎落盘 KeyShare
```

未跑仪式的钱包在签名时以 `key_share missing` fail-closed 报错——**这是设计，不静默降级**。

### 11.1 执行

```bash
python3 scripts/mpc-wallet-ceremony.py   --wallet <walletId>   --endpoints mpc-engine-0.mpc-engine-headless:50051,mpc-engine-1.mpc-engine-headless:50051,mpc-engine-2.mpc-engine-headless:50051   --cacert <CA.pem> --client-cert <client.pem> --client-key <key.pem>   --token "$MPC_AUTH_TOKEN"   --sign-probe            # 仪式后当场做一次 2-of-3 签名 + 引擎侧验签
```

- 会话 ID 由钱包派生（`cw-` + SHA-256(walletId) 前 16 字节 hex），与 Java
  `CggmpMpcCryptoEngine.walletSessionId` 逐字节一致——签名时按同一 ID 找回份额。
- `--sign-probe` 成功（`验签 valid=true`）即证明该钱包已可用。

> **等价替代（2026-10-09）**：signing-service 现暴露 `POST /api/v1/mpc/wallets`
> （`ROLE_ADMIN`）——经 Java 驱动层跑同一条 keygen→aux→assemble 并登记钱包，
> 会话 ID 同源（`cw-` + SHA-256(walletId)/16），与本脚本产出的份额完全互通。
> 业务侧建钱包走 HTTP；集群运维侧（signing-service 未起/只在引擎侧操作）走本脚本。
- 日常健康探针（不重跑仪式）：`--sign-only --sign-probe`。

### 11.2 中断与恢复（重要）

- 仪式中断后，该 session 在**引擎内存**里停在半程（半程状态**不落盘**）；
- 同 session 重跑会被 Start 守卫幂等跳过而卡住（`--counter` 递增也不例外）——
  **恢复办法：重启引擎进程**（盘上只保留完整产物），再跑一次仪式即可续上
  （keygen 从 `incomplete.bin` 恢复，不重跑素数生成）；
- 生产建议：仪式中断后若无法重启引擎，改用新钱包 ID 重新走（旧 session 无份额、无残留风险）。

### 11.3 staging 升级到 CGGMP21 的前置清单（2026-10-08 起 staging 与 prod 同口径）

| # | 前置 | 校验 |
|---|---|---|
| 1 | `mpc-engine` 3 副本 Running，PVC 已挂 `/app/sessions` | `kubectl -n <ns> get sts mpc-engine`；Pod env `MPC_ENGINE_SESSION_DIR=/app/sessions` |
| 2 | Secret `mpc-engine-secret`（`storage-key` / `storage-key-version` / `auth-token`） | `kubectl -n <ns> get secret mpc-engine-secret -o jsonpath='{.data}'` |
| 3 | Secret `mpc-engine-tls`（每 Pod `node-{0,1,2}.tls.crt/key` + `ca.tls.crt`） | 引擎日志 `mTLS enabled (server requires client certificate)` |
| 4 | Secret `nexus-mpc-certs`（signing-service 客户端证书 + CA） | signing-service Pod 就绪（`optional: false` 挂载） |
| 5 | signing-service env：`DISTRIBUTED/CGGMP_ENABLED/CGGMP_SIGNERS/DEADLINE_MS/TLS_OVERRIDE_AUTHORITY` | `helm -n <ns> get values nexuschain`；CI 门禁 `scripts/check-mpc-tier-policy.sh` 硬断言 |
| 6 | **每个钱包跑过仪式**（第 11.1 节） | 仪式输出 `验签 valid=true` |

缺任一前置即 **fail-closed**：signing-service 装配期拒起（集群不完整）或签名报
`key_share missing`——不会退化成 skeleton 记账。
