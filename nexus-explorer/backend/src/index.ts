/**
 * NexusChain Explorer — 后端 Express 服务器骨架
 *
 * 提供 REST API 路由，代理查询 nexus-core 节点的 RPC 数据。
 * 路由列表：
 *   GET  /api/blocks          — 获取最新区块列表
 *   GET  /api/blocks/:height  — 获取指定区块详情
 *   GET  /api/tx              — 获取最新交易列表
 *   GET  /api/tx/:hash        — 获取指定交易详情
 *   GET  /api/address/:addr   — 获取地址信息（余额、交易数）
 *   GET  /api/contracts       — 获取已部署合约列表
 *   GET  /api/contracts/:addr — 获取合约详情
 *   GET  /api/node/status     — 获取节点状态
 *   GET  /api/events/head     — 链头 SSE 实时推送（event: init/head）
 *   GET  /api/crosschain      — 获取跨链交易列表
 *
 * 静态资源（2026-10-12 新增）：当 `FRONTEND_DIR` 指向已构建的前端产物时，
 * 本服务同时托管该目录（单容器部署形态，见 nexus-explorer/Dockerfile）。
 */

import express, { Request, Response } from "express";
import cors from "cors";
import { existsSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { NexusChainRpcClient } from "./rpc.js";
import { HeadBroadcaster, type HeadEvent } from "./headStream.js";
import {
  buildWalletUpstreamRequest,
  classifyWalletRoute,
  openApprovalSession,
  resolveApprovalSession,
  safeEqual,
  signApproverJwt,
} from "./walletProxy.js";
import { proxyGatewayGet, registerMerchantSessionRoutes } from "./gatewayProxy.js";
import { registerManualPayoutAdminRoutes } from "./adminProxy.js";
import { parseBlockHeight, parseListLimit } from "./params.js";
import type { AddressResponseField } from "./contracts.js";

/** 服务监听端口 */
const PORT = process.env.PORT ? parseInt(process.env.PORT, 10) : 3000;

/**
 * 前端构建产物目录（可选）。
 *
 * 默认回落到 monorepo 内的 `frontend/dist`（本地 `npm run build:frontend` 之后
 * 即可用 `npm start --workspace @nexus/explorer-backend` 单进程联调）；
 * 容器镜像里由 Dockerfile 显式设为 `/app/frontend/dist`。
 * 目录不存在时**静默跳过**静态托管 —— 后端独立运行时不应因此启动失败
 * （开发态通常只用 Vite dev server 代理 /api）。
 */
const FRONTEND_DIR = process.env.FRONTEND_DIR
  ? resolve(process.env.FRONTEND_DIR)
  : resolve(dirname(fileURLToPath(import.meta.url)), "../../frontend/dist");

/**
 * nexus-core 节点 JSON-RPC 地址
 * 指向 core 的 JsonRpcController（POST /rpc）。core RPC 端口为 19585，
 * 故默认 http://localhost:19585/rpc；生产通过 NEXUS_RPC_URL 覆盖
 * （如 k8s 内 http://nexus-core:19585/rpc）。
 */
const RPC_URL = process.env.NEXUS_RPC_URL ?? "http://localhost:19585/rpc";

/** Express 应用实例 */
const app = express();

/** RPC 客户端 */
const rpcClient = new NexusChainRpcClient(RPC_URL);

/**
 * CORS 白名单（P1，2026-09-17 修复）。
 *
 * 原实现 `app.use(cors())` 允许**任意源**跨站访问本 BFF 的全部接口。
 * 该 BFF 暴露区块/交易/地址查询，虽为公开数据，但开放 CORS 会让任意第三方
 * 站点在用户浏览器中直接读取响应（可被用于流量探测与数据聚合），
 * 也掩盖了真实调用方。改为显式白名单：由 `CORS_ALLOWED_ORIGINS`
 * （逗号分隔）提供，默认仅本地前端开发源。
 */
const CORS_ALLOWED_ORIGINS = (process.env.CORS_ALLOWED_ORIGINS ?? "http://localhost:5173")
  .split(",")
  .map((s) => s.trim())
  .filter(Boolean);

app.use(
  cors({
    origin: (origin, callback) => {
      // 无 Origin 头：同源请求或服务端到服务端调用，放行
      if (!origin) return callback(null, true);
      // 未命中白名单：不放行（不抛错，避免 500；浏览器侧会拦截响应）
      return callback(null, CORS_ALLOWED_ORIGINS.includes(origin));
    },
    // 商户会话使用 HttpOnly cookie；仅对显式白名单 Origin 放行凭据（同源无 Origin 也放行）
    credentials: true,
  }),
);
app.use(express.json());

// ---- 路由：区块 ----

/**
 * GET /api/blocks
 * 查询参数：limit（默认 20）
 * 返回最新区块列表
 */
app.get("/api/blocks", async (req: Request, res: Response) => {
  try {
    const limit = parseListLimit(req.query.limit);
    const blocks = await rpcClient.getLatestBlocks(limit);
    res.json(blocks);
  } catch (err) {
    console.error("获取区块列表失败:", err);
    res.status(500).json({ error: "获取区块列表失败" });
  }
});

/**
 * GET /api/blocks/:height
 * 返回指定高度的区块详情
 */
app.get("/api/blocks/:height", async (req: Request, res: Response) => {
  try {
    const height = parseBlockHeight(req.params.height);
    if (height === null) {
      return res.status(400).json({ error: "无效的区块高度" });
    }
    const block = await rpcClient.getBlockByHeight(height);
    if (!block) {
      return res.status(404).json({ error: "区块不存在" });
    }
    res.json(block);
  } catch (err) {
    console.error("获取区块详情失败:", err);
    res.status(500).json({ error: "获取区块详情失败" });
  }
});

// ---- 路由：交易 ----

/**
 * GET /api/tx
 * 查询参数：limit、address（按地址过滤）
 * 返回最新交易列表
 */
app.get("/api/tx", async (req: Request, res: Response) => {
  try {
    const limit = parseListLimit(req.query.limit);
    const address = req.query.address as string | undefined;
    const transactions = address
      ? await rpcClient.getTransactionsByAddress(address, limit)
      : await rpcClient.getLatestTransactions(limit);
    res.json(transactions);
  } catch (err) {
    console.error("获取交易列表失败:", err);
    res.status(500).json({ error: "获取交易列表失败" });
  }
});

/**
 * GET /api/tx/:hash
 * 返回指定交易哈希的交易详情
 */
app.get("/api/tx/:hash", async (req: Request, res: Response) => {
  try {
    const tx = await rpcClient.getTransactionByHash(req.params.hash);
    if (!tx) {
      return res.status(404).json({ error: "交易不存在" });
    }
    res.json(tx);
  } catch (err) {
    console.error("获取交易详情失败:", err);
    res.status(500).json({ error: "获取交易详情失败" });
  }
});

// ---- 路由：地址 ----

/**
 * GET /api/address/:addr
 * 返回地址余额、交易数等信息
 */
app.get("/api/address/:addr", async (req: Request, res: Response) => {
  const address = req.params.addr;
  // 余额与交易数互不依赖：并行发起，总耗时取两者的较大值而不是相加
  // （2026-12-17：原先串行 await，节点慢时地址页 RTT 翻倍，更容易撞上前端超时）。
  //
  // 部分成功语义（2026-12-17）：余额是地址页主数据，失败则整页不可用 → 500；
  // 交易数是附加数据，失败时降级为 null 并仍返回 200 —— 节点抖动不应让已经
  // 取到的余额一起被丢弃（原先 Promise.all 快速失败，用户只看到「加载失败」）。
  // 前端据 txCount === null 渲染「暂不可用」，与「0 笔」区分。
  const [balanceResult, txCountResult] = await Promise.allSettled([
    rpcClient.getBalance(address),
    rpcClient.getTransactionCount(address),
  ]);

  if (balanceResult.status === "rejected") {
    console.error("获取地址余额失败:", balanceResult.reason);
    res.status(500).json({ error: "获取地址信息失败" });
    return;
  }
  if (txCountResult.status === "rejected") {
    console.warn("获取地址交易数失败，降级返回 null:", txCountResult.reason);
  }

  const payload = {
    address,
    balance: balanceResult.value,
    txCount: txCountResult.status === "fulfilled" ? txCountResult.value : null,
  } satisfies Record<AddressResponseField, unknown>;
  res.json(payload);
});

// ---- 路由：合约 ----

/**
 * GET /api/contracts
 * 返回已部署的 WASM 智能合约列表
 */
app.get("/api/contracts", async (_req: Request, res: Response) => {
  try {
    const contracts = await rpcClient.getContractList();
    res.json(contracts);
  } catch (err) {
    console.error("获取合约列表失败:", err);
    res.status(500).json({ error: "获取合约列表失败" });
  }
});

/**
 * GET /api/contracts/:addr
 * 返回指定合约的代码与元信息
 */
app.get("/api/contracts/:addr", async (req: Request, res: Response) => {
  try {
    const contract = await rpcClient.getContract(req.params.addr);
    if (!contract) {
      return res.status(404).json({ error: "合约不存在" });
    }
    res.json(contract);
  } catch (err) {
    console.error("获取合约详情失败:", err);
    res.status(500).json({ error: "获取合约详情失败" });
  }
});

// ---- 路由：节点状态 ----

/**
 * GET /api/node/status
 * 返回当前节点同步状态、最新高度、peers 等信息
 */
app.get("/api/node/status", async (_req: Request, res: Response) => {
  try {
    const status = await rpcClient.getNodeStatus();
    res.json(status);
  } catch (err) {
    console.error("获取节点状态失败:", err);
    res.status(500).json({ error: "获取节点状态失败" });
  }
});

// ---- 链头 SSE 实时通道（桶 A6 后端件，2026-11-17） ----

/**
 * 链头广播器：单实例轮询节点、变化才广播。
 * 不管多少浏览器订阅，节点侧始终只有一条轮询流。
 */
const headBroadcaster = new HeadBroadcaster(rpcClient);

/**
 * GET /api/events/head — Server-Sent Events 链头推送
 *
 * 事件流：
 *   event: head        data: {"height":N,"hash":"0x…","ts":…}   链头变化
 *   event: init        data: 同上                                接入时的当前链头（可能暂无）
 *   （注释行以 `: ` 开头，每 15s 一条，供代理/浏览器保活）
 *
 * 断线由浏览器 EventSource 自动重连；前端仍有 10s 轮询兜底，
 * 两条通路并存（SSE 正常时前端可跳过冗余拉取）。
 */
app.get("/api/events/head", (req: Request, res: Response) => {
  // SSE 需要禁用缓冲 + 保持连接；`text/event-stream` 是规范规定的 MIME
  res.writeHead(200, {
    "Content-Type": "text/event-stream",
    "Cache-Control": "no-cache, no-transform",
    Connection: "keep-alive",
    "X-Accel-Buffering": "no",
  });
  res.flushHeaders?.();

  const send = (event: string, data: unknown) => {
    res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
  };

  // 接入即发当前链头（可能为 null：节点尚未应答过 —— 前端据此保持既有轮询）
  send("init", headBroadcaster.currentHead());

  const unsubscribe = headBroadcaster.subscribe((e: HeadEvent) => send("head", e));

  // 保活注释：每 15s 一条 `: ping`，防中间层空闲超时断链
  const keepalive = setInterval(() => res.write(": ping\n\n"), 15_000);
  if (typeof keepalive === "object" && "unref" in keepalive) keepalive.unref();

  req.on("close", () => {
    clearInterval(keepalive);
    unsubscribe();
  });
});

// ---- 路由：商户控制台同源只读代理（BFF 服务端验商户密钥并代签） ----
//
// 浏览器不持有 gateway 的请求签名密钥；BFF 先向 gateway 验证商户
// API Key/Secret 配对，再用服务端 NEXUS_REQUEST_SIGNING_SECRET 给固定
// allowlist 内的只读端点代签。这里只挂固定路径，绝不接受浏览器传入的
// 上游 URL（见 gatewayProxy.ts）。缺少签名密钥时 503 fail-closed。
const GATEWAY_URL = (process.env.NEXUS_GATEWAY_URL ?? "http://localhost:8080").replace(/\/+$/, "");
const GATEWAY_SIGNING_SECRET = process.env.NEXUS_REQUEST_SIGNING_SECRET ?? "";
const gatewayProxyOptions = { gatewayUrl: GATEWAY_URL, signingSecret: GATEWAY_SIGNING_SECRET };
registerMerchantSessionRoutes(app, gatewayProxyOptions);
// 人工打款台账 ADMIN 代理（2027-01-02）：JWT 改由 BFF 密封进 HttpOnly cookie，
// 浏览器不再直连 gateway 也不在 sessionStorage 存 JWT（见 adminProxy.ts）。
registerManualPayoutAdminRoutes(app, {
  gatewayUrl: GATEWAY_URL,
  signingSecret: GATEWAY_SIGNING_SECRET,
});
app.get(
  "/api/merchant/payments",
  (req, res) => void proxyGatewayGet(req, res, "/api/v1/payments", gatewayProxyOptions),
);
app.get(
  "/api/merchant/connectors",
  (req, res) => void proxyGatewayGet(req, res, "/api/v1/payments/connectors", gatewayProxyOptions),
);
app.get(
  "/api/merchant/routing-rules",
  (req, res) =>
    void proxyGatewayGet(req, res, "/api/v1/payments/routing-rules", gatewayProxyOptions),
);
app.get(
  "/api/merchant/fund-dashboard",
  (req, res) => void proxyGatewayGet(req, res, "/api/v1/fund-dashboard", gatewayProxyOptions),
);

// ---- 路由：托管钱包只读代理（FE-017） ----

/**
 * wallet-service 地址与服务身份 JWT。
 *
 * <p>JWT 只存在于 BFF 进程环境变量（`WALLET_SERVICE_JWT`），不进入浏览器；
 * 缺失时只读接口返回 503，而不是退回"前端手填 JWT"的旧形态。</p>
 */
const WALLET_SERVICE_URL = (process.env.WALLET_SERVICE_URL ?? "http://localhost:8083").replace(
  /\/+$/,
  "",
);
const WALLET_SERVICE_JWT = process.env.WALLET_SERVICE_JWT ?? "";

/**
 * 审批会话配置（受控审批方案）。
 *
 * <ul>
 *   <li>`WALLET_OPERATOR_TOKEN`：运维在受控终端持有的引导令牌。生产必须显式配置；
 *       非生产环境回落固定的 dev 值，便于本地联调（与 docker-compose 的 dev 密钥同风格）；</li>
 *   <li>`WALLET_JWT_SECRET`：与 wallet-service 共享的 HS256 密钥。默认复用部署里已有的
 *       `JWT_SECRET`（gateway/signing/wallet 共用同一把），无需新增变量；</li>
 * </ul>
 * 两者缺失时审批会话返回 503，页面保持只读。
 */
const WALLET_OPERATOR_TOKEN =
  process.env.WALLET_OPERATOR_TOKEN ??
  (process.env.NODE_ENV === "production" ? "" : "nexus-dev-operator-token");
const WALLET_JWT_SECRET = process.env.WALLET_JWT_SECRET ?? process.env.JWT_SECRET ?? "";

/** 统一转发到 wallet-service，透传状态与响应体。 */
async function forwardToWallet(
  req: Request,
  res: Response,
  authorization: string,
  path: string,
): Promise<Response> {
  try {
    const upstreamRequest = buildWalletUpstreamRequest(
      WALLET_SERVICE_URL,
      req,
      authorization,
      path,
    );
    const upstream = await fetch(upstreamRequest.url, {
      ...upstreamRequest,
      // 与前端 30s 兜底配合：BFF 先一步超时，避免请求悬挂
      signal: AbortSignal.timeout(10_000),
    });
    const body = await upstream.text();
    res.status(upstream.status);
    res.setHeader("Content-Type", upstream.headers.get("content-type") ?? "application/json");
    return res.send(body);
  } catch (err) {
    console.error("wallet 代理失败:", err);
    return res.status(502).json({
      code: "WALLET_SERVICE_UNAVAILABLE",
      message: "wallet-service 不可达",
    });
  }
}

// 审批会话开启：必须放在 app.use("/api/wallet") 之前，否则会被通用代理捕获。
app.post("/api/wallet/session", (req: Request, res: Response) => {
  if (!WALLET_OPERATOR_TOKEN || !WALLET_JWT_SECRET) {
    return res.status(503).json({
      code: "WALLET_APPROVAL_NOT_CONFIGURED",
      message: "BFF 未配置 WALLET_OPERATOR_TOKEN / WALLET_JWT_SECRET，审批会话不可用",
    });
  }
  const provided = req.header("x-operator-token") ?? "";
  if (!safeEqual(provided, WALLET_OPERATOR_TOKEN)) {
    return res.status(401).json({
      code: "WALLET_OPERATOR_TOKEN_INVALID",
      message: "操作令牌无效",
    });
  }
  const approver = typeof req.body?.approver === "string" ? req.body.approver.trim() : "";
  // 审批人标识会写入审计，限制字符集避免日志注入
  if (!/^[\w\u4e00-\u9fa5.@-]{1,64}$/.test(approver)) {
    return res.status(400).json({
      code: "WALLET_APPROVER_INVALID",
      message: "审批人标识不合法（1-64 位字母/数字/中文/._@-）",
    });
  }
  const { sessionId, expiresAt } = openApprovalSession(approver, WALLET_JWT_SECRET);
  console.info(
    JSON.stringify({
      event: "wallet.approval_session_opened",
      approver,
      expiresAt: new Date(expiresAt).toISOString(),
      ts: new Date().toISOString(),
    }),
  );
  return res.status(201).json({ sessionId, approver, expiresAt });
});

app.use("/api/wallet", async (req: Request, res: Response) => {
  const path = req.path.replace(/\/+$/, "") || "/";

  const routeKind = classifyWalletRoute(req.method, path);

  if (routeKind === "admin") {
    const session = resolveApprovalSession(req, res, WALLET_JWT_SECRET, WALLET_OPERATOR_TOKEN);
    if (!session) return;
    console.info(
      JSON.stringify({
        event: "wallet.reconcile",
        approver: session.approver,
        action: `${req.method} ${path}`,
        query: req.originalUrl,
        ts: new Date().toISOString(),
      }),
    );
    return forwardToWallet(
      req,
      res,
      `Bearer ${signApproverJwt(WALLET_JWT_SECRET, session.approver, "ADMIN,APPROVER,OPERATOR")}`,
      path,
    );
  }

  if (routeKind === "write") {
    const session = resolveApprovalSession(req, res, WALLET_JWT_SECRET, WALLET_OPERATOR_TOKEN);
    if (!session) return;
    // 审计：真实审批人 + 动作 + 审批单号（query 原样记录）
    console.info(
      JSON.stringify({
        event: "wallet.approval",
        approver: session.approver,
        action: `${req.method} ${path}`,
        query: req.originalUrl,
        ts: new Date().toISOString(),
      }),
    );
    return forwardToWallet(
      req,
      res,
      `Bearer ${signApproverJwt(WALLET_JWT_SECRET, session.approver)}`,
      path,
    );
  }

  if (routeKind !== "read") {
    return res.status(404).json({
      code: "WALLET_ROUTE_NOT_FOUND",
      message: `不支持的 wallet 代理路径: ${req.method} ${path}`,
    });
  }

  if (!WALLET_SERVICE_JWT) {
    return res.status(503).json({
      code: "WALLET_SERVICE_NOT_CONFIGURED",
      message: "BFF 未配置 WALLET_SERVICE_JWT，wallet 只读接口不可用",
    });
  }

  return forwardToWallet(req, res, `Bearer ${WALLET_SERVICE_JWT}`, path);
});

// ---- 路由：跨链交易 ----

/**
 * GET /api/crosschain
 * 查询参数：limit、status
 * 返回跨链交易列表
 */
app.get("/api/crosschain", async (req: Request, res: Response) => {
  try {
    const limit = parseListLimit(req.query.limit);
    const status = req.query.status as string | undefined;
    const txs = await rpcClient.getCrossChainTransactions(limit, status);
    res.json(txs);
  } catch (err) {
    console.error("获取跨链交易失败:", err);
    res.status(500).json({ error: "获取跨链交易失败" });
  }
});

// ---- 健康检查 ----

app.get("/health", (_req: Request, res: Response) => {
  res.json({ status: "ok", timestamp: Date.now() });
});

// ---- 前端静态资源（单容器部署形态） ----

const indexHtml = join(FRONTEND_DIR, "index.html");
const servingFrontend = existsSync(indexHtml);

if (servingFrontend) {
  app.use(express.static(FRONTEND_DIR));

  /**
   * SPA 兜底：前端用 BrowserRouter，`/crosschain`、`/contracts/0xab…` 这类
   * 深链由浏览器直接请求时服务端并没有对应文件，必须回落 index.html，
   * 否则刷新子页面即 404（前端路由「看起来能用」、刷新就坏）。
   *
   * 判定顺序很关键：
   *   1. 只兜底 GET（POST /api/... 未匹配路由应走 404，不能被吞成 HTML）
   *   2. 带扩展名的路径视为静态资源请求（缺失即 404，不回落 —— 否则
   *      资源 404 会变成「返回 HTML 的 200」，脚本解析失败且难以排查）
   *   3. /api/ 与 /health 前缀一律放行给后续处理（防 API 404 被吞）
   */
  app.use((req: Request, res: Response, next) => {
    if (req.method !== "GET") return next();
    const path = req.path;
    if (path.startsWith("/api/") || path === "/health") return next();
    if (/\.[a-zA-Z0-9]+$/.test(path)) return next();
    res.sendFile(indexHtml);
  });
} else {
  console.warn(
    `未找到前端产物（${indexHtml}）—— 仅提供 API。` +
      `执行 npm run build:frontend 或设置 FRONTEND_DIR 以启用页面托管。`,
  );
}

// ---- 启动服务器 ----

/**
 * 导出 app 供 HTTP 级集成测试使用（supertest）。
 *
 * <p>测试 import 本模块时**不能**真的监听端口，否则端口冲突且进程不退出，
 * 因此只在「直接运行本文件」时才 `listen`。</p>
 */
export { app };

const isDirectRun = (() => {
  const entry = process.argv[1];
  if (!entry) return false;
  try {
    return resolve(entry) === fileURLToPath(import.meta.url);
  } catch {
    return false;
  }
})();

if (isDirectRun) {
  app.listen(PORT, () => {
    console.log(`NexusChain Explorer 后端已启动: http://localhost:${PORT}`);
    console.log(`RPC 节点地址: ${RPC_URL}`);
    if (servingFrontend) {
      console.log(`前端产物目录: ${FRONTEND_DIR}`);
    }
  });
}
