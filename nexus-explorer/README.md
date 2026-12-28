# NexusChain Explorer

NexusChain 区块链浏览器 — 查询 NexusChain（NEX）链上数据的区块浏览器。

## 功能

| 功能 | 页面 | 状态 |
|------|------|------|
| 区块查询 | `/`、`/block/:height` | 已接入 core RPC（最新区块列表 + 区块详情） |
| 交易查询 | `/`、`/tx/:hash` | 已接入 core RPC（最新交易列表 + 交易详情） |
| 地址查询 | `/address/:addr` | 已接入（余额、交易数） |
| 合约查看 | `/contracts`、`/contracts/:addr` | 已接入（合约列表 + 代码/ABI 详情；`abi` 节点不返回时显式说明） |
| 跨链交易追踪 | `/crosschain` | 已接入（含状态筛选；数据源为 core 跨链交易 RPC） |
| 节点状态 | 首页页头 | 已接入（chainId / 最新高度 / 最新哈希） |
| 支付编排控制台 | `/orchestration` | 需商户 API 凭证（走 gateway 认证接口，配置见 `/settings`） |
| 商户资金看板 | `/fund` | 直连 gateway 的 fund-dashboard（需商户 API Key） |
| 提现审批台 | `/wallet/approvals` | 直连 wallet-service（需运维签发的 JWT，页面内配置连接） |
| 设置 | `/settings` | API 凭证、主题（凭证提交至 BFF 加密 HttpOnly 会话 cookie，浏览器不持久化 Secret） |

**历史状态提醒**：合约页与跨链页直到 2026-10-12 才存在 —— 此前后端端点
（`GET /api/contracts`、`GET /api/crosschain`）一直可用、README 也一直宣称支持，
但前端**没有任何页面消费它们**，即「后端有能力、用户不可达」。同类缺陷与该仓
2026-09-16 审查发现的 `/orchestration` 零入口是同一类（端点存在 ≠ 可用）。

## 技术栈

| 层级 | 技术 |
|------|------|
| 前端 | React 18 + TypeScript + Tailwind CSS（Vite 构建） |
| 后端 | Node.js + Express（BFF，透传 nexus-core RPC） |
| 数据源 | nexus-core 节点 RPC（`POST /rpc`，端口 19585） |
| 构建 | npm workspaces (monorepo) |

## 项目结构

```
nexus-explorer/
├── package.json          # monorepo 根配置（workspaces: frontend / backend）
├── Dockerfile            # 单容器镜像（构建上下文 = repo 根，见下「部署」）
├── frontend/             # React 前端
│   └── src/
│       ├── App.tsx       # 路由表（12 条 Route，含 404 兜底）
│       ├── pages/        # 页面（含 ContractsPage / ContractPage / CrossChainPage）
│       ├── api/client.ts # BFF 客户端（每端点声明必需字段，缺失即报契约错误）
│       └── types/        # 与后端逐字对齐的数据模型（字段来源写在注释里）
└── backend/              # Node.js 后端（BFF）
    └── src/
        ├── index.ts      # Express 服务器（REST + 前端静态托管 + SPA 兜底）
        └── rpc.ts        # nexus-core JSON-RPC 客户端
```

## 快速开始（开发）

```bash
# 安装依赖（在 monorepo 根目录，即本目录）
npm install

# 终端 1：启动后端（默认 :3000，代理到 core 的 19585）
npm run dev --workspace @nexus/explorer-backend

# 终端 2：启动前端 dev server（:5173，/api 已代理到 :3000）
npm run dev --workspace @nexus/explorer-frontend
```

质量门禁（前端）：`npm run check --workspace @nexus/explorer-frontend`
= format:check + lint + vitest + build + 构建产物校验 + 设计令牌对比度校验。

## 部署

### 单容器（推荐）

前端产物与 BFF 由**同一个进程**提供：`/` 出页面，`/api/**` 出数据。
链浏览数据面（区块/交易/地址/合约/跨链）由此**同源**提供：
前端 API 基址编译期留空（相对路径），**无需任何跨源配置**；
BrowserRouter 的深链（`/crosschain`、`/contracts/NEX…`）由 BFF 的 SPA 兜底回落
`index.html`，刷新子页面不会 404。

**商户/审批控制台（2026-12-20 起）**：`/orchestration`、`/fund`、`/wallet/approvals`
统一经 Explorer BFF 同源代理，浏览器不再直连内部 gateway/wallet-service：

- 商户 API Key + Secret 由 BFF 调用 gateway 的 `POST /api/v1/auth/merchant/verify`
  校验；随后 BFF 用服务端 `NEXUS_REQUEST_SIGNING_SECRET` 对**允许列表内**的只读 gateway
  端点代签，再转发 API Key。浏览器不持有网关共享密钥，也不需要 gateway CORS。
- wallet 请求由 BFF 转发到固定 `WALLET_SERVICE_URL`（默认同源 `/api/wallet`），按
  `walletProxy.ts` 的只读/写/管理员三类路由白名单处理：只读用 `WALLET_SERVICE_JWT`
  服务身份，写操作必须先 `POST /api/wallet/session` 用 `WALLET_OPERATOR_TOKEN` 换取
  10 分钟审批会话，BFF 再用 `WALLET_JWT_SECRET` 代签；浏览器不持有任何运维 JWT。
- 当前 gateway 代理仅覆盖控制台只读端点（payments / connectors / routing-rules /
  fund-dashboard）；写操作与审批执行仍走各自服务，后续新增必须显式加 route，不存在
  “任意 URL 转发”的开放代理。
- 服务端必须配置与 gateway 相同的 `NEXUS_REQUEST_SIGNING_SECRET`；缺失时商户路由
  返回 503（fail-closed），不会回退到浏览器签名或假成功。

```bash
# 构建（构建上下文必须是 repo 根目录）
docker build -f nexus-explorer/Dockerfile -t nexus-explorer:local .

# 运行（NEXUS_RPC_URL 指向真实的 core 节点；默认 localhost:19585 在容器内指向自身）
docker run --rm -p 3001:3000 \
  -e NEXUS_RPC_URL=http://nexus-core:19585/rpc \
  -e NEXUS_GATEWAY_URL=http://nexus-gateway:8080 \
  -e WALLET_SERVICE_URL=http://nexus-wallet-service:8083 \
  -e NEXUS_REQUEST_SIGNING_SECRET="<与 gateway 相同的密钥>" \
  nexus-explorer:local
```

也可用仓库根目录的 compose：`docker compose up -d nexus-explorer`
（dev：宿主 `127.0.0.1:3001` → 容器 `3000`；prod 见 `docker-compose.prod.yml`）。

镜像由发布链构建并推送 GHCR（`release.yml` / `ci.yml` 的 `nexus-explorer` 条目），
与其他服务同标签口径（`vX.Y.Z` / `latest` / `:sha`）。

**K8s/Helm**：仓库已提供 `deploy/helm/charts/nexus-explorer/` 子 chart 与
`deploy/k8s/28-explorer.yml` 静态清单，并纳入 `k8s-sync-check` 双路径校验；
compose 仍是本地演示路径。

### 配置项

| 环境变量 | 默认值 | 说明 |
|----------|--------|------|
| `PORT` | `3000` | BFF 监听端口 |
| `NEXUS_RPC_URL` | `http://localhost:19585/rpc` | nexus-core JSON-RPC 地址；容器内需改为服务名 |
| `NEXUS_RPC_TOKEN` | 空 | core 启用 `nexus.localonly` 或 incubate RPC 鉴权时，经 secret 注入对应 `token` 请求头；prod 必填、不得写入源码或镜像 |
| `FRONTEND_DIR` | `<repo>/frontend/dist` | 前端产物目录；不存在则**只提供 API**（不阻断启动） |
| `CORS_ALLOWED_ORIGINS` | `http://localhost:5173` | 逗号分隔白名单；同源部署下前端走相对路径，无需放行自身 |
| `NEXUS_GATEWAY_URL` | `http://localhost:8080` | BFF 调用的 gateway 内部地址（容器/compose 用服务名） |
| `WALLET_SERVICE_URL` | `http://localhost:8083` | BFF 调用的 wallet-service 内部地址；浏览器不直连 |
| `WALLET_SERVICE_JWT` | 空 | 只读 wallet 代理使用的服务身份 JWT；缺失时只读接口返回 501（fail-closed） |
| `WALLET_OPERATOR_TOKEN` | dev 下 `nexus-dev-operator-token`，prod 为空 | 运维在受控终端持有的审批会话引导令牌；prod 必须显式注入 |
| `WALLET_JWT_SECRET` | 回退 `JWT_SECRET` | 与 wallet-service 共享的 HS256 密钥，用于签发 10 分钟审批会话 |
| `NEXUS_REQUEST_SIGNING_SECRET` | 空 | **必填**；与 gateway 相同的请求签名共享密钥，缺失时商户路由 503 |
| `VITE_API_BASE` | 空（同源相对 `/api`） | **构建期**变量；仅在 BFF 与前端确实跨源部署时显式设置 |

## 许可证

MIT
