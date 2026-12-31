# Kubernetes Secret 管理指南

<!-- 说明（2026-10-18 批次④定稿）：本指南为跨版本通用文档，标题不绑定发布版本号——当前发布版本以根 README.md「版本口径」头注为准。历史形态曾是「标题含版本（vX.Y.Z）+ scripts/bump-version.sh 第 6 步随归版 sed 同步」；为终结该维护面（每版必改、sed 目标易漂移），自本次起去版本化，bump-version.sh 对应步骤已移除。 -->

本目录的 `00-namespace-config.yml` 中定义了一个 `nexus-secrets` Secret，
其中 `stringData` 字段的值（`CHANGE_ME_IN_PRODUCTION`、`BASE64_ENCODED_32_BYTE_AES_KEY_HERE` 等）
**仅为仓库内的占位模板**，不代表可直接部署的配置。本文档说明生产环境的正确做法。

## 核心原则

1. **禁止把真实凭据明文提交进 git**。占位符可以，真实值不行。
2. Secret 通过**加密注入**方式在部署时生成，而非在仓库中维护明文。
3. 所有 Secret 值定期轮换，轮换后需重启引用它们的 Pod。

## 生产注入方案（三选一）

### 方案 A：Sealed Secrets（推荐，GitOps 友好）

1. 集群安装 [bitnami/sealed-secrets](https://github.com/bitnami-labs/sealed-secrets) 控制器。
2. 本地用 `kubeseal` 将真实 Secret 加密为 `SealedSecret`：

   ```bash
   kubeseal --controller-name sealed-secrets-controller \
            --controller-namespace kube-system \
            --format yaml < local-real-secret.yaml > 00-sealed-secrets.yml
   ```
3. 将生成的 `00-sealed-secrets.yml` 提交进 git（密文可安全入库）。
4. 集群内控制器自动解密还原为真实 Secret。**删除** `00-namespace-config.yml` 中的明文 `stringData` 段。

### 方案 B：External Secrets（对接云厂商 KMS/Vault）

适合已有 Vault / AWS Secrets Manager / GCP Secret Manager / Azure Key Vault 的环境：

1. 集群安装 [external-secrets](https://external-secrets.io)。
2. 编写 `SecretStore`（指向你的密钥后端）与 `ExternalSecret`（声明要拉取的键）。
3. external-secrets 控制器在部署时从密钥后端拉取并创建 Secret。

### 方案 C：kubectl create secret（最简单，适合小规模）

```bash
kubectl -n nexus create secret generic nexus-secrets \
  --from-literal=NEX_DB_USERNAME=nexus \
  --from-literal=NEX_DB_PASSWORD='<真实密码>' \
  --from-literal=NEX_MASTER_KEY='<base64 32 字节 AES key>' \
  --from-literal=NEX_WEBHOOK_SECRET='<真实 webhook secret>' \
  --dry-run=client -o yaml > /tmp/nexus-secrets.yml
# 不要提交该文件；直接 apply
kubectl apply -f /tmp/nexus-secrets.yml && rm /tmp/nexus-secrets.yml
```

## Secret 字段说明

| 键 | 用途 | 要求 |
|----|------|------|
| `NEX_DB_USERNAME` | MySQL 用户名（2026-10-12 起数据库族为 MySQL 8） | 生产建议按库分账号，勿用 `root` |
| `NEX_DB_PASSWORD` | MySQL 密码（同时作为内置 MySQL StatefulSet 的 root 口令） | 强随机密码，定期轮换 |
| `NEX_MASTER_KEY` | 主密钥（AES-256） | **必须 32 字节 BASE64**，用于钱包密钥加密 |
| `NEX_WEBHOOK_SECRET` | Webhook 回调签名密钥 | 网关与商户共享，强随机字符串 |
| `NEXUS_JWT_APP_SECRET` | core RPC 应用层 JWT 的共享密钥（core `LocalRpcInterceptor` 验签、signing `NodeAuthTokenProvider` 签发） | 强随机，core 与 signing **同值**（均经 envFrom `nexus-secrets` 注入）。缺失/不一致 ⇒ signing→core `/sendNonce`、`/transactionConfirmed` 401 → `nonce_fetch_failed` → 支付卡 `EXECUTION_UNKNOWN`。配套的非密 env `NEXUS_JWT_APP_ID`（`"nexus-core"`，必须与 core 同值）与 `NEX_NODE_NET`（`nexus-core:19585`，core headless Service 地址）由 signing chart / `25-signing.yml` 直接注入，不放 Secret（2026-12-31 v10 冷加载附录未做项补齐） |
| `JWT_SECRET` | gateway / wallet / signing 服务间 JWT 共享密钥（`JwtTokenProvider` 签发/验签；explorer BFF 的 `WALLET_JWT_SECRET` 回退复用） | **≥32 字节**强随机，三服务同值（均经 envFrom `nexus-secrets` 注入）。prod 档 `require-secret: true`，缺失/过短即**启动 fail-fast**（2026-12-31 env 对照盘点：此前模板与本文档均未列该键，按模板部署 helm/k8s prod 起不来）。compose 路径在 `.env.prod` 的 `JWT_SECRET`（`${JWT_SECRET:?}`） |
| `NEXUS_RPC_TOKEN` | core 本地 RPC（`LocalRpcInterceptor`，`LOCALONLY=true`）的 `token` 头：HS256 JWT，由 `NEXUS_JWT_APP_ID` / `NEXUS_JWT_APP_SECRET` 签发（explorer BFF 与 gateway 共用） | 与 core JWT 配置同源、有效期 90 天（prod-prepare 生成；compose 路径在 `.env.prod` 的 `NEXUS_RPC_TOKEN`，`${NEXUS_RPC_TOKEN:?}`）。gateway 经 `envFrom: nexus-secrets` 注入（chart / `10-gateway.yml` 无需单独列 env）；缺失则 gateway→core `/rpc/v1/*` 401（v11 冷加载实测 `GET /rpc/v1/transaction/{hash}/status` 401），确认数推进/最终确认状态拿不到 |
| `NEXUS_MPC_KEK` | signing-service 本地 MPC 份额加密主钥（AES-256-GCM） | **必须 32 字节 BASE64**；`EncryptedFileKeyShareStore` **构造期**校验，缺失即拒绝启动（2026-12-18 实测 `BeanCreationException: MPC KEK not configured`）。与 mpc-engine 的 `MPC_STORAGE_KEY` **不是同一把**。compose 路径经 `.env.prod` 的 `NEXUS_MPC_KEK`，helm 路径经本 Secret（chart `envFrom: nexus-secrets`） |
| `WALLET_KEYSTORE_JSON` / `WALLET_KEYSTORE_PASSWORD` | signing-service 平台热钱包 keystore（链上出款的唯一签名密钥；JSON 可内联或填容器内文件路径 + 解密口令） | **prod 必填**：缺失时 `/api/v1/transfers/sign`、结算/退款/TCC 出款全部 500 `No signing key available`。`PlatformKeystore` 按 prod 档 fail-closed（2026-12-18）：未配置、文件读不出、口令错均拒绝启动；确实不做链上出款的部署置 `WALLET_KEYSTORE_REQUIRED=false`。值由平台热钱包持有方提供，**不入仓**；compose 路径经 `.env.prod`，helm 路径经本 Secret（chart `envFrom: nexus-secrets`）或 Nacos `nexus-signing-service.yaml` |
| `NEXUS_MPC_TRANSPORT_AUTH_TOKEN` | signing-service P2P gRPC 传输层 Bearer token | `mpc.transport.use-plaintext=false`（prod 常态）时**必填**：缺失则 `MpcTransportGrpcServer` 拒绝启动（2026-12-18 由 WARN 升级为 fail-closed）。helm 经本 Secret 注入；**勿与 `MPC_AUTH_TOKEN`（engine 侧）复用同一值** |
| `NEX_MPC_ENGINE_AUTH_TOKEN` | signing-service → mpc-engine 的应用层 Bearer token（gRPC metadata `Authorization: Bearer`） | **与 mpc-engine 集群的 `MPC_AUTH_TOKEN` 同值**（PR #923 复审 F2 收口：此前文档称经 `<chart>-secret` 注入但无模板键，实际缺失时 `MpcEngineRouter` 仅 WARN，signing→engine 的 keygen/sign/refresh 全部不带 Authorization，只剩 mTLS 一层）。helm 经本 Secret（`envFrom: nexus-secrets`）注入；compose 路径在 `.env.prod` 的 `MPC_AUTH_TOKEN`（`:?` fail-closed） |
| `NACOS_AUTH_TOKEN` | Nacos 3.x 服务端 token 签名密钥（Base64） | **Base64 字符串**；`nacos-ha-statefulset` 启动脚本强制校验非空 |
| `NACOS_AUTH_IDENTITY_KEY` / `NACOS_AUTH_IDENTITY_VALUE` | Nacos 服务端 identity（服务器间鉴权） | 强随机，三键缺一启动脚本 exit 255 |
| `NEX_NACOS_USERNAME` / `NEX_NACOS_PASSWORD` | **Nacos 客户端**凭据（应用注册/配置拉取） | L3 预演缺陷 #23：`nacos.core.auth.enabled=true` 后必填，否则应用 401 `User not found` 起不来。服务端用户初始化：空用户表时 `POST /nacos/v3/auth/user/admin`（控制台 API，返回自动生成口令）后填入 |
| `SPRING_DATA_REDIS_PASSWORD` | Redis requirepass（业务 Pod 经 envFrom 自动获得） | 强随机；须与 `30-infrastructure.yml` 的 Redis 一致 |
| `NEX_API_KEYS` | API Gateway 商户 API Key 白名单 | 逗号分隔；缺失则 api-gateway 启动即 `PlaceholderResolutionException`（缺陷 #18） |

### 平台热钱包 keystore 派生与交付（2026-12-18）

平台热钱包只有一份 keystore（私钥只在 signing），而 gateway/wallet 需要的是**由它派生**
的公钥与地址。持有方只需交付「keystore 文件 + 口令」，其余值不要手抄——用离线工具一次性
派生并自校验（不生成/不轮换密钥、不联网、不落盘、不回显口令）：

```bash
./gradlew :nexus-sdk:java:platformWalletEnv \
  --args="--keystore /secure/platform-keystore.json --password-file /secure/password.txt"
```

输出即为可直接粘贴进 `.env.prod` / `nexus-secrets` 的键值块，覆盖：
`WALLET_KEYSTORE_JSON`、`WALLET_KEYSTORE_REQUIRED`、`NEX_GATEWAY_PLATFORM_PUBKEY`、
`NEX_WALLET_PLATFORM_PUBKEY`、`NEX_GATEWAY_REFUND_PLATFORM_ADDRESS`、
`NEX_WALLET_PLATFORM_ADDRESS`、`NEX_SETTLEMENT_PLATFORM_ADDRESS`
（`WALLET_KEYSTORE_PASSWORD` 故意留空，由持有方填回）。

> 不要自动生成/轮换平台热钱包：地址由 keystore 派生，换钥 = 资金迁移仪式（板 20261114-2228 §四）。
> 若希望连公钥都不用下发，可落该板「机制 A：运行时发现」（signing 暴露只读
> `platform-pubkey`，wallet/gateway 启动期拉取）——属独立排期，不替代本交付口径。
> dev/staging 没有持有方密钥时，可用同任务的 `--generate --out-keystore <文件>` 自举一套
> **一次性新地址**（无余额、无历史，输出带 DEV/STAGING ONLY 横幅）；生产禁止用它替换平台钱包。

## 检查清单

- [ ] 生产集群中 `nexus-secrets` 由上述方案之一注入，非仓库明文
- [ ] `NEX_MASTER_KEY` 为合法 32 字节 BASE64
- [ ] `NEXUS_MPC_KEK` 为合法 32 字节 BASE64（缺失则 signing-service 启动失败；compose 路径在 `.env.prod`）
- [ ] `WALLET_KEYSTORE_JSON` + `WALLET_KEYSTORE_PASSWORD` 已注入且能解出平台热钱包私钥（缺失/口令错则 signing-service 启动失败；compose 路径在 `.env.prod`）
- [ ] gateway/wallet 的平台公钥与地址由 keystore 派生（`platformWalletEnv` 任务），三处同源、非手抄
- [ ] `NEXUS_MPC_TRANSPORT_AUTH_TOKEN` 非空且与 `MPC_AUTH_TOKEN` 不同（缺失则 signing-service 启动失败）
- [ ] `NEX_MPC_ENGINE_AUTH_TOKEN` 已注入且与 mpc-engine 的 `MPC_AUTH_TOKEN` 同值（缺失仅 WARN：signing→engine 调用不带 Authorization）
- [ ] `NEXUS_JWT_APP_SECRET` 已注入 `nexus-secrets`（core 与 signing 同值）；signing 的 `NEXUS_JWT_APP_ID` / `NEX_NODE_NET` 由 chart / `25-signing.yml` 注入（缺失则 signing→core RPC 401）
- [ ] `JWT_SECRET` 已注入 `nexus-secrets`（≥32 字节；gateway / wallet / signing 同值，缺失则三者 prod 启动 fail-fast）
- [ ] `NEXUS_RPC_TOKEN` 已注入 `nexus-secrets`（由 core 的 `NEXUS_JWT_APP_ID` / `NEXUS_JWT_APP_SECRET` 签发、90 天；缺失则 gateway→core `/rpc/v1/*` 401，确认数推进拿不到）
- [ ] 轮换 Secret 后已重启相关 Pod
- [ ] git 历史中无真实凭据（若有，用 `git filter-repo` 清理）
