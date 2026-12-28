import { randomBytes } from "node:crypto";
import { createServer, type IncomingMessage, type ServerResponse, type Server } from "node:http";
import type { AddressInfo } from "node:net";

/**
 * 共享 BFF 验收基座（worker 级单例）。
 *
 * <p>home.spec.ts 与 accessibility.spec.ts 在同一 worker 进程内顺序执行，
 * 而 BFF（backend/src/index.ts）在模块加载时读取 NEXUS_RPC_URL /
 * WALLET_SERVICE_URL 等环境变量并缓存。若两个文件各自 import 一次，
 * 第二个文件的 import 命中模块缓存、BFF 仍指向第一个文件的 mock；
 * 第一个文件 afterAll 关掉自己的 wallet mock 后，第二个文件的 wallet
 * 请求就会 502（实测：accessibility 先跑 → home 提现审批 502）。
 * 因此基座只启动一次：首个调用 startBff() 的文件设置环境变量并 import，
 * 后续文件复用同一 BFF 实例与同一组 mock。基座不随单个文件 afterAll
 * 关闭，随 worker 进程退出释放。</p>
 */

function startRpcMock() {
  const block = {
    height: 42,
    hash: "0xabc",
    parentHash: "0xdef",
    timestamp: 1_700_000_000,
    txCount: 0,
    proposer: "0xproposer",
    transactions: [],
  };
  const transaction = {
    txHash: "0xt1",
    blockHeight: 42,
    from: "0xa",
    to: "0xb",
    amount: "1",
    status: "success",
    timestamp: 1_700_000_000,
    data: null,
  };
  const contract = {
    address: "0xcontract",
    creator: "0xcreator",
    codeHash: "0xcode",
    wasmCode: "0061736d",
    createdAt: 1_700_000_000,
    abi: [],
  };
  const server = createServer((req: IncomingMessage, res: ServerResponse) => {
    let body = "";
    req.on("data", (chunk) => (body += chunk));
    req.on("end", () => {
      const request = JSON.parse(body || "{}") as { method?: string; params?: unknown[] };
      let result: unknown;
      switch (request.method) {
        case "nexus_getLatestBlocks":
          result = [block];
          break;
        case "nexus_getBlockByHeight":
          result = request.params?.[0] === 42 ? block : null;
          break;
        case "nexus_getNodeStatus":
          result = {
            chainId: 1,
            latestHeight: 42,
            latestHash: "0xabc",
            syncing: false,
            peers: 3,
            version: "2.78.1",
          };
          break;
        case "nexus_getLatestTransactions":
        case "nexus_getTransactionsByAddress":
          result = [transaction];
          break;
        case "nexus_getTransactionByHash":
          result = request.params?.[0] === transaction.txHash ? transaction : null;
          break;
        case "nexus_getBalance":
          result = { balance: "12345" };
          break;
        case "nexus_getTransactionCount":
          result = { count: 7 };
          break;
        case "nexus_getContractList":
          result = [contract];
          break;
        case "nexus_getContract":
          result = request.params?.[0] === contract.address ? contract : null;
          break;
        case "nexus_getCrossChainTransactions":
          result = [];
          break;
        default:
          result = null;
      }
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: 1, result }));
    });
  });
  return new Promise<string>((resolve) => {
    server.listen(0, "127.0.0.1", () =>
      resolve(`http://127.0.0.1:${(server.address() as AddressInfo).port}/rpc`),
    );
    server.unref();
  });
}

/** wallet-service 上游 mock 的当前响应处理器（每个用例覆盖）。 */
export const wallet = {
  handler: null as ((req: IncomingMessage, res: ServerResponse) => void) | null,
};

function startWalletMock() {
  const server = createServer((req, res) => {
    if (wallet.handler) return wallet.handler(req, res);
    res.writeHead(404, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ message: "not found" }));
  });
  return new Promise<{ server: Server; url: string }>((resolve) => {
    server.listen(0, "127.0.0.1", () =>
      resolve({
        server,
        url: `http://127.0.0.1:${(server.address() as AddressInfo).port}`,
      }),
    );
    server.unref();
  });
}

/** gateway mock：只接受商户凭证校验（POST /api/v1/auth/merchant/verify → 204）。 */
function startGatewayMock() {
  const server = createServer((req, res) => {
    if (req.method === "POST" && req.url === "/api/v1/auth/merchant/verify") {
      req.on("data", () => undefined);
      req.on("end", () => {
        res.writeHead(204);
        res.end();
      });
      return;
    }
    res.writeHead(404, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ message: "not found" }));
  });
  return new Promise<string>((resolve) => {
    server.listen(0, "127.0.0.1", () =>
      resolve(`http://127.0.0.1:${(server.address() as AddressInfo).port}`),
    );
    server.unref();
  });
}

let started = false;

export async function startBff() {
  if (started) return;
  started = true;
  const rpcUrl = await startRpcMock();
  const walletMock = await startWalletMock();
  const gatewayUrl = await startGatewayMock();
  // BFF 在模块加载时读取这些环境变量：必须在动态 import 之前设好。
  process.env.CORS_ALLOWED_ORIGINS = "http://localhost:3000,http://127.0.0.1:3000";
  process.env.NEXUS_RPC_URL = rpcUrl;
  process.env.NEXUS_GATEWAY_URL = gatewayUrl;
  // 测试进程内随机生成，避免在源码中落任何高熵密钥字面量。
  process.env.NEXUS_REQUEST_SIGNING_SECRET = randomBytes(24).toString("hex");
  process.env.WALLET_SERVICE_URL = walletMock.url;
  process.env.WALLET_SERVICE_JWT = "e2e-wallet-service-jwt";
  process.env.WALLET_OPERATOR_TOKEN = "e2e-operator-token";
  // 测试进程内随机生成，避免在源码中落任何 JWT 密钥形态的字面量。
  process.env.WALLET_JWT_SECRET = randomBytes(32).toString("hex");
  // e2e 用 index.ts 的 app（含 /api/wallet 代理）；createApp 不含这些路由。
  const { app } = await import("../../backend/src/index.js");
  const server = app.listen(3000);
  await new Promise<void>((resolve) => server.once("listening", resolve));
}
