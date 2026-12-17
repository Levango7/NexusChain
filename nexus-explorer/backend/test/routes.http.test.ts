import request from "supertest";
import { afterEach, describe, expect, it, vi } from "vitest";

/**
 * 节点 RPC 路由的 HTTP 级测试（supertest + stub fetch，完全离线）。
 *
 * <p>与 `walletProxy.http.test.ts` 同款装配方式：`src/index.ts` 在**模块加载时**
 * 读取 `NEXUS_RPC_URL` 并创建 RPC 客户端，所以每个用例都要 `vi.resetModules()`
 * 后动态 import 来重建 app。</p>
 *
 * <p>覆盖点：</p>
 * <ul>
 *   <li>列表/详情的字段映射与 200；</li>
 *   <li>limit 透传与上限钳制（100）；</li>
 *   <li>不存在的资源按现有实现回落 404（RPC 返回 `null`，不是异常）；</li>
 *   <li>节点异常（fetch 抛错 / HTTP 非 2xx / JSON-RPC error / 缺 result）一律 500；</li>
 *   <li>`/health` 恒为 200 + status=ok。</li>
 * </ul>
 */

/** 固定的节点 RPC 地址；用例里会断言请求确实打到它。 */
const RPC_URL = "http://rpc.test/rpc";

/** 加载 app 前需要固定的环境变量。 */
const BASE_ENV: Record<string, string | undefined> = {
  NODE_ENV: "test",
  NEXUS_RPC_URL: RPC_URL,
  // 关掉链头轮询噪声：本文件只测单次请求路由
  EXPLORER_HEAD_POLL_MS: "60000",
};

/** 设置环境变量后重新加载 app（配置在模块加载时读取）。 */
async function loadApp(overrides: Record<string, string | undefined> = {}) {
  vi.resetModules();
  for (const [key, value] of Object.entries({ ...BASE_ENV, ...overrides })) {
    if (value === undefined) {
      delete process.env[key];
    } else {
      process.env[key] = value;
    }
  }
  const mod = await import("../src/index");
  return mod.app;
}

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

/** 一次被 stub 掉的 RPC 调用（供断言 method / params / URL）。 */
interface RpcCall {
  url: string;
  method: string;
  params: unknown[];
}

/**
 * 用 stub 替换全局 fetch，把解析后的 JSON-RPC 调用交给 `respond`。
 * 返回 mock，其 `mock.calls` 里能拿到原始 URL 与请求体（见 `rpcCallsOf`）。
 */
function stubRpcTransport(
  respond: (method: string, params: unknown[]) => Response | Promise<Response>,
) {
  const fn = vi.fn(async (input: unknown, init?: RequestInit) => {
    const body = JSON.parse(String(init?.body ?? "{}")) as {
      method: string;
      params?: unknown[];
    };
    return respond(body.method, body.params ?? []);
  });
  vi.stubGlobal("fetch", fn);
  return fn;
}

/** 常用形态：按 RPC 方法名返回 `result`，未预期的方法直接失败（防漏测）。 */
function stubRpc(handlers: Record<string, (params: unknown[]) => unknown>) {
  return stubRpcTransport((method, params) => {
    const handler = handlers[method];
    if (!handler) throw new Error(`未预期的 RPC 方法: ${method}`);
    return jsonResponse({ jsonrpc: "2.0", id: 1, result: handler(params) });
  });
}

/** 从 fetch mock 还原出结构化的 RPC 调用列表。 */
function rpcCallsOf(fn: ReturnType<typeof stubRpcTransport>): RpcCall[] {
  return fn.mock.calls.map(([input, init]) => {
    const body = JSON.parse(String((init as RequestInit | undefined)?.body ?? "{}")) as {
      method: string;
      params?: unknown[];
    };
    return { url: String(input), method: body.method, params: body.params ?? [] };
  });
}

/** 一个完整的区块（字段与 `src/rpc.ts` 的 RpcBlock 对齐）。 */
const BLOCK = {
  height: 42,
  hash: "0xblock42",
  parentHash: "0xblock41",
  timestamp: 1_760_000_000,
  txCount: 2,
  proposer: "0xvalidator",
  transactions: ["0xtx1", "0xtx2"],
};

/** 一笔完整的交易（RpcTransaction）。 */
const TX = {
  txHash: "0xtx1",
  blockHeight: 42,
  from: "0xfrom",
  to: "0xto",
  amount: "1000000000000000000",
  status: "success" as const,
  timestamp: 1_760_000_001,
  data: "0x",
};

/** 一个完整的合约（RpcContract）。 */
const CONTRACT = {
  address: "0xcontract",
  creator: "0xcreator",
  codeHash: "0xcodehash",
  wasmCode: "0061736d",
  createdAt: 1_759_000_000,
};

/** 节点状态（RpcNodeStatus）。 */
const NODE_STATUS = {
  chainId: 7777,
  latestHeight: 42,
  latestHash: "0xblock42",
  syncing: false,
  peers: 5,
  version: "0.1.0",
};

/** 跨链交易（RpcCrossChainTx）。 */
const CROSSCHAIN_TX = {
  txId: "0xcc1",
  sourceChain: "nexus",
  targetChain: "ethereum",
  amount: "100",
  status: "pending" as const,
  timestamp: 1_760_000_002,
  from: "0xfrom",
  to: "0xto",
};

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("BFF HTTP：区块路由", () => {
  it("GET /api/blocks 返回区块列表，默认 limit=20 且打到 NEXUS_RPC_URL", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getLatestBlocks: () => [BLOCK] });

    const res = await request(app).get("/api/blocks");

    expect(res.status).toBe(200);
    expect(res.body).toEqual([BLOCK]);
    const calls = rpcCallsOf(fetchMock);
    expect(calls).toHaveLength(1);
    expect(calls[0].url).toBe(RPC_URL);
    expect(calls[0].method).toBe("nexus_getLatestBlocks");
    expect(calls[0].params).toEqual([20]);
  });

  it("GET /api/blocks?limit=5 透传 limit，超过 100 时钳制到 100", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getLatestBlocks: () => [] });

    await request(app).get("/api/blocks?limit=5").expect(200);
    await request(app).get("/api/blocks?limit=500").expect(200);

    expect(rpcCallsOf(fetchMock).map((c) => c.params)).toEqual([[5], [100]]);
  });

  it("GET /api/blocks/:height 返回区块详情，并把高度转成数字传给节点", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getBlockByHeight: () => BLOCK });

    const res = await request(app).get("/api/blocks/42");

    expect(res.status).toBe(200);
    expect(res.body).toEqual(BLOCK);
    const calls = rpcCallsOf(fetchMock);
    expect(calls[0].method).toBe("nexus_getBlockByHeight");
    // 关键：节点侧要的是数字，字符串会 RPC 参数类型不匹配
    expect(calls[0].params).toEqual([42]);
  });

  it("GET /api/blocks/:height 高度非法时返回 400，且不请求节点", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({});

    const res = await request(app).get("/api/blocks/not-a-number");

    expect(res.status).toBe(400);
    expect(res.body).toEqual({ error: "无效的区块高度" });
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("GET /api/blocks/:height 节点返回 null 时按现状回落 404", async () => {
    const app = await loadApp();
    stubRpc({ nexus_getBlockByHeight: () => null });

    const res = await request(app).get("/api/blocks/999999");

    expect(res.status).toBe(404);
    expect(res.body).toEqual({ error: "区块不存在" });
  });
});

/**
 * 入参严格校验（2026-12-17 修复）：
 * 原实现 `Math.min(parseInt(x) || 20, 100)` 只钳上限，`?limit=-5` 会把负数透传给节点；
 * `parseInt("12abc")` 会被当成 12。以下用例锁定修复后的归一化行为。
 */
describe("BFF HTTP：limit / 高度严格校验", () => {
  it.each([
    ["-5", 20],
    ["0", 20],
    ["5abc", 20],
    ["abc", 20],
    ["1e3", 20],
    ["500", 100],
  ])("GET /api/blocks?limit=%s 归一为 %i", async (raw, expected) => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getLatestBlocks: () => [] });

    await request(app)
      .get(`/api/blocks?limit=${encodeURIComponent(raw)}`)
      .expect(200);

    expect(rpcCallsOf(fetchMock).map((c) => c.params)).toEqual([[expected]]);
  });

  it("GET /api/tx?limit=-1 归一为默认值 20", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getLatestTransactions: () => [] });

    await request(app).get("/api/tx?limit=-1").expect(200);

    expect(rpcCallsOf(fetchMock).map((c) => c.params)).toEqual([[20]]);
  });

  it("GET /api/crosschain?limit=abc 归一为默认值 20", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getCrossChainTransactions: () => [] });

    await request(app).get("/api/crosschain?limit=abc").expect(200);

    expect(rpcCallsOf(fetchMock).map((c) => c.params)).toEqual([[20, null]]);
  });

  it("GET /api/blocks/12abc 返回 400，且不请求节点（不再被截断成 12）", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({});

    const res = await request(app).get("/api/blocks/12abc");

    expect(res.status).toBe(400);
    expect(res.body).toEqual({ error: "无效的区块高度" });
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

describe("BFF HTTP：交易路由", () => {
  it("GET /api/tx 返回最新交易列表", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getLatestTransactions: () => [TX] });

    const res = await request(app).get("/api/tx?limit=10");

    expect(res.status).toBe(200);
    expect(res.body).toEqual([TX]);
    const calls = rpcCallsOf(fetchMock);
    expect(calls[0].method).toBe("nexus_getLatestTransactions");
    expect(calls[0].params).toEqual([10]);
  });

  it("GET /api/tx?address=… 改走地址维度查询", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getTransactionsByAddress: () => [TX] });

    const res = await request(app).get("/api/tx?address=0xfrom&limit=3");

    expect(res.status).toBe(200);
    expect(res.body).toEqual([TX]);
    const calls = rpcCallsOf(fetchMock);
    expect(calls[0].method).toBe("nexus_getTransactionsByAddress");
    expect(calls[0].params).toEqual(["0xfrom", 3]);
  });

  it("GET /api/tx/:hash 返回交易详情", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getTransactionByHash: () => TX });

    const res = await request(app).get("/api/tx/0xtx1");

    expect(res.status).toBe(200);
    expect(res.body).toEqual(TX);
    expect(rpcCallsOf(fetchMock)[0].params).toEqual(["0xtx1"]);
  });

  it("GET /api/tx/:hash 交易不存在（result=null）时按现状回落 404", async () => {
    const app = await loadApp();
    stubRpc({ nexus_getTransactionByHash: () => null });

    const res = await request(app).get("/api/tx/0xmissing");

    expect(res.status).toBe(404);
    expect(res.body).toEqual({ error: "交易不存在" });
  });
});

describe("BFF HTTP：地址 / 合约路由", () => {
  it("GET /api/address/:addr 聚合余额与交易数（两次 RPC）", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({
      // 节点侧返回的是对象，BFF 负责拆出 balance / count 两个标量
      nexus_getBalance: () => ({ balance: "123000000000000000000" }),
      nexus_getTransactionCount: () => ({ count: 7 }),
    });

    const res = await request(app).get("/api/address/0xabc");

    expect(res.status).toBe(200);
    expect(res.body).toEqual({
      address: "0xabc",
      balance: "123000000000000000000",
      txCount: 7,
    });
    expect(rpcCallsOf(fetchMock).map((c) => c.method)).toEqual([
      "nexus_getBalance",
      "nexus_getTransactionCount",
    ]);
  });

  /**
   * 并行性回归（2026-12-17）：原实现串行 await，第二次 RPC 必须等第一次返回才发出，
   * 地址页总延迟 ≈ 两次 RTT 之和。改为 Promise.allSettled 后，两次请求应在第一笔完成前都已发出。
   */
  it("GET /api/address/:addr 并行发起两次 RPC（不等待余额返回）", async () => {
    const app = await loadApp();
    const issued: string[] = [];
    let resolveBalance!: (response: Response) => void;
    const balanceResponse = new Promise<Response>((resolve) => {
      resolveBalance = resolve;
    });

    stubRpcTransport((method) => {
      issued.push(method);
      if (method === "nexus_getBalance") return balanceResponse;
      return jsonResponse({ jsonrpc: "2.0", id: 1, result: { count: 7 } });
    });

    // supertest 的 Test 是惰性的：必须挂上 then 才会真正发请求
    const pending = request(app)
      .get("/api/address/0xabc")
      .then((response) => response);

    // 余额请求仍挂起时，交易数请求就应该已经发出；串行实现会在这里超时
    let parallel = true;
    try {
      await vi.waitFor(
        () => {
          expect(issued).toContain("nexus_getTransactionCount");
        },
        { timeout: 500, interval: 20 },
      );
    } catch {
      parallel = false;
    }

    resolveBalance(jsonResponse({ jsonrpc: "2.0", id: 1, result: { balance: "1000" } }));
    const res = await pending;

    expect(parallel, "两次 RPC 未并行：交易数请求在余额返回前没有发出").toBe(true);
    expect(res.status).toBe(200);
    expect(res.body).toEqual({ address: "0xabc", balance: "1000", txCount: 7 });
  });

  it("GET /api/address/:addr 交易数失败时降级为 null，余额仍返回 200", async () => {
    const app = await loadApp();
    stubRpc({
      nexus_getBalance: () => ({ balance: "123" }),
      nexus_getTransactionCount: () => {
        throw new Error("node down");
      },
    });

    const res = await request(app).get("/api/address/0xabc");

    // 附加数据失败不应丢弃已取到的主数据（余额），也不应让整页进入错误态
    expect(res.status).toBe(200);
    expect(res.body).toEqual({ address: "0xabc", balance: "123", txCount: null });
  });

  it("GET /api/address/:addr 余额失败仍整体 500（主数据不可用）", async () => {
    const app = await loadApp();
    stubRpc({
      nexus_getBalance: () => {
        throw new Error("node down");
      },
      nexus_getTransactionCount: () => ({ count: 7 }),
    });

    const res = await request(app).get("/api/address/0xabc");

    expect(res.status).toBe(500);
    expect(res.body).toEqual({ error: "获取地址信息失败" });
  });

  it("GET /api/contracts 返回已部署合约列表", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getContractList: () => [CONTRACT] });

    const res = await request(app).get("/api/contracts");

    expect(res.status).toBe(200);
    expect(res.body).toEqual([CONTRACT]);
    expect(rpcCallsOf(fetchMock)[0].params).toEqual([]);
  });

  it("GET /api/contracts/:addr 返回合约详情", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getContract: () => CONTRACT });

    const res = await request(app).get("/api/contracts/0xcontract");

    expect(res.status).toBe(200);
    expect(res.body).toEqual(CONTRACT);
    expect(rpcCallsOf(fetchMock)[0].params).toEqual(["0xcontract"]);
  });

  it("GET /api/contracts/:addr 合约不存在（result=null）时按现状回落 404", async () => {
    const app = await loadApp();
    stubRpc({ nexus_getContract: () => null });

    const res = await request(app).get("/api/contracts/0xmissing");

    expect(res.status).toBe(404);
    expect(res.body).toEqual({ error: "合约不存在" });
  });
});

describe("BFF HTTP：节点状态 / 跨链 / 健康检查", () => {
  it("GET /api/node/status 返回节点状态", async () => {
    const app = await loadApp();
    stubRpc({ nexus_getNodeStatus: () => NODE_STATUS });

    const res = await request(app).get("/api/node/status");

    expect(res.status).toBe(200);
    expect(res.body).toEqual(NODE_STATUS);
  });

  it("GET /api/crosschain 透传 status 过滤，缺省时传 null", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({ nexus_getCrossChainTransactions: () => [CROSSCHAIN_TX] });

    const filtered = await request(app).get("/api/crosschain?limit=5&status=pending");
    const all = await request(app).get("/api/crosschain");

    expect(filtered.status).toBe(200);
    expect(filtered.body).toEqual([CROSSCHAIN_TX]);
    expect(all.status).toBe(200);
    // 缺省 status 显式传 null（JSON-RPC 位置参数不能缺，否则节点按 1 参处理）
    expect(rpcCallsOf(fetchMock).map((c) => c.params)).toEqual([
      [5, "pending"],
      [20, null],
    ]);
  });

  it("GET /health 返回 200 且 status=ok", async () => {
    const app = await loadApp();
    const fetchMock = stubRpc({});

    const res = await request(app).get("/health");

    expect(res.status).toBe(200);
    expect(res.body.status).toBe("ok");
    expect(typeof res.body.timestamp).toBe("number");
    // 健康检查不应触碰节点
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

describe("BFF HTTP：节点异常时的降级", () => {
  it("fetch 抛错（节点不可达）时返回 500 + 中文错误体", async () => {
    const app = await loadApp();
    stubRpcTransport(() => {
      throw new TypeError("fetch failed");
    });

    const res = await request(app).get("/api/blocks");

    expect(res.status).toBe(500);
    expect(res.body).toEqual({ error: "获取区块列表失败" });
  });

  it("节点返回 HTTP 非 2xx 时返回 500（错误体按路由区分）", async () => {
    const app = await loadApp();
    stubRpcTransport(() => jsonResponse({ message: "boom" }, 503));

    const res = await request(app).get("/api/tx/0xtx1");

    expect(res.status).toBe(500);
    expect(res.body).toEqual({ error: "获取交易详情失败" });
  });

  it("JSON-RPC 返回 error 时返回 500", async () => {
    const app = await loadApp();
    stubRpcTransport(() =>
      jsonResponse({
        jsonrpc: "2.0",
        id: 1,
        error: { code: -32601, message: "method not found" },
      }),
    );

    const res = await request(app).get("/api/node/status");

    expect(res.status).toBe(500);
    expect(res.body).toEqual({ error: "获取节点状态失败" });
  });

  it("JSON-RPC 响应缺少 result 时返回 500（不把 undefined 当空列表）", async () => {
    const app = await loadApp();
    stubRpcTransport(() => jsonResponse({ jsonrpc: "2.0", id: 1 }));

    const res = await request(app).get("/api/contracts");

    expect(res.status).toBe(500);
    expect(res.body).toEqual({ error: "获取合约列表失败" });
  });
});
