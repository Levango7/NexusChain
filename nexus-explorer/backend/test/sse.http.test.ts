import { once } from "node:events";
import type { Server } from "node:http";
import type { AddressInfo } from "node:net";
import { afterEach, describe, expect, it, vi } from "vitest";

/**
 * 链头 SSE 通道（`GET /api/events/head`）的 HTTP 级测试。
 *
 * <p>supertest 会等响应结束才回调，而 SSE 是**永不结束**的长连接，所以这里改用
 * `app.listen(0)` 起临时端口 + 原生 `fetch` 直接读流。端口由系统分配（0），
 * 不用固定端口，也不会与外部服务冲突。</p>
 *
 * <p>注意：本文件会把全局 `fetch` stub 成节点 RPC 的假应答，因此客户端侧必须
 * 使用模块加载时捕获的原生 fetch（`nativeFetch`），否则自己也会被 stub 掉。</p>
 */

/** 模块加载时捕获原生 fetch：后面的 `vi.stubGlobal("fetch", …)` 只影响 RPC 客户端。 */
const nativeFetch = globalThis.fetch;

/** 节点 RPC 地址（不会被真正访问，fetch 已 stub）。 */
const RPC_URL = "http://rpc.test/rpc";

/** 固定的节点状态：用于让链头轮询拿到确定的 latestHeight/latestHash。 */
const NODE_STATUS = {
  chainId: 7777,
  latestHeight: 42,
  latestHash: "0xhead42",
  syncing: false,
  peers: 5,
  version: "0.1.0",
};

/** 本轮用例启动的服务器，`afterEach` 统一回收。 */
const servers: Server[] = [];

/** 等待客户端读取流的最长时间（防止用例挂住）。 */
const READ_TIMEOUT_MS = 2_000;

/** 设置环境变量后重新加载 app（配置在模块加载时读取）。 */
async function loadApp(overrides: Record<string, string | undefined> = {}) {
  vi.resetModules();
  const env: Record<string, string | undefined> = {
    NODE_ENV: "test",
    NEXUS_RPC_URL: RPC_URL,
    // 轮询周期拉到 60s：只要首轮探测结果，避免用例期间反复打节点
    EXPLORER_HEAD_POLL_MS: "60000",
    ...overrides,
  };
  for (const [key, value] of Object.entries(env)) {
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

/** 把全局 fetch 换成节点 RPC 假应答（按方法名返回固定结果）。 */
function stubNodeRpc(handlers: Record<string, (params: unknown[]) => unknown>) {
  const fn = vi.fn(async (_input: unknown, init?: RequestInit) => {
    const body = JSON.parse(String(init?.body ?? "{}")) as {
      method: string;
      params?: unknown[];
    };
    const handler = handlers[body.method];
    if (!handler) throw new Error(`未预期的 RPC 方法: ${body.method}`);
    return jsonResponse({ jsonrpc: "2.0", id: 1, result: handler(body.params ?? []) });
  });
  vi.stubGlobal("fetch", fn);
  return fn;
}

/** 起临时端口，返回 SSE 端点 URL 与 server 实例。 */
async function startSseServer(overrides: Record<string, string | undefined> = {}) {
  const app = await loadApp(overrides);
  const server = app.listen(0);
  servers.push(server);
  await once(server, "listening");
  const { port } = server.address() as AddressInfo;
  return { server, url: `http://127.0.0.1:${port}/api/events/head` };
}

/**
 * 读取 SSE 流直到 `until` 成立，返回已收到的原始文本。
 *
 * <p>超时保护：2s 内没拿到目标内容就失败（而不是一直挂着）；
 * 读完后主动 cancel 读端，避免连接残留。</p>
 */
async function readUntil(
  res: Response,
  until: (buffer: string) => boolean,
  timeoutMs: number = READ_TIMEOUT_MS,
): Promise<string> {
  const body = res.body;
  if (!body) throw new Error("SSE 响应没有 body");
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<never>((_resolve, reject) => {
    timer = setTimeout(() => {
      reject(new Error(`等待 SSE 数据超时（${timeoutMs}ms），已收到：${JSON.stringify(buffer)}`));
    }, timeoutMs);
  });
  try {
    for (;;) {
      const { value, done } = await Promise.race([reader.read(), timeout]);
      if (done) throw new Error(`SSE 流在满足条件前结束，已收到：${JSON.stringify(buffer)}`);
      buffer += decoder.decode(value, { stream: true });
      if (until(buffer)) return buffer;
    }
  } finally {
    if (timer) clearTimeout(timer);
    await reader.cancel().catch(() => undefined);
  }
}

/** 解析 SSE 文本为 `{event, data}` 列表（忽略保活注释行）。 */
function parseEvents(raw: string): Array<{ event: string; data: string }> {
  return raw
    .split("\n\n")
    .filter((block) => block.includes("event:"))
    .map((block) => ({
      event: /^event: (.*)$/m.exec(block)?.[1] ?? "",
      data: /^data: (.*)$/m.exec(block)?.[1] ?? "",
    }));
}

/** 把 server.close 包成带超时的 Promise（超时即失败，暴露连接泄漏）。 */
function closeServer(server: Server, timeoutMs: number = READ_TIMEOUT_MS): Promise<void> {
  return new Promise<void>((resolve, reject) => {
    const timer = setTimeout(
      () => reject(new Error(`server.close 超时（${timeoutMs}ms）`)),
      timeoutMs,
    );
    server.close(() => {
      clearTimeout(timer);
      resolve();
    });
  });
}

afterEach(async () => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  // 回收所有临时服务器；已关闭的忽略（close 回调会带 ERR_SERVER_NOT_RUNNING）
  await Promise.all(
    servers
      .splice(0)
      .map((server) => new Promise<void>((resolve) => server.close(() => resolve()))),
  );
});

describe("SSE：/api/events/head", () => {
  it("返回 text/event-stream，且第一条消息是 init（data 可 JSON 解析）", async () => {
    const { url } = await startSseServer();
    stubNodeRpc({ nexus_getNodeStatus: () => NODE_STATUS });

    const controller = new AbortController();
    const res = await nativeFetch(url, { signal: controller.signal });

    expect(res.status).toBe(200);
    // 必须是规范 MIME；带 charset 也算正确，故用包含匹配
    expect(res.headers.get("content-type")).toContain("text/event-stream");

    const raw = await readUntil(res, (buf) => buf.includes("\n\n"));
    controller.abort();

    const events = parseEvents(raw);
    expect(events.length).toBeGreaterThan(0);
    expect(events[0].event).toBe("init");
    // 接入瞬间链头可能尚未探测到（null），但 data 必须是合法 JSON
    expect(() => JSON.parse(events[0].data)).not.toThrow();
  });

  it("节点返回固定链头时会推送 head 事件，字段与节点一致", async () => {
    const { url } = await startSseServer();
    stubNodeRpc({ nexus_getNodeStatus: () => NODE_STATUS });

    const controller = new AbortController();
    const res = await nativeFetch(url, { signal: controller.signal });
    // 首个订阅者到达即触发一次探测 → 链头从 null 变成 42/0xhead42，必然广播
    const raw = await readUntil(res, (buf) => buf.includes("event: head"));
    controller.abort();

    const head = parseEvents(raw).find((e) => e.event === "head");
    expect(head).toBeDefined();
    const payload = JSON.parse(head!.data) as { height: number; hash: string; ts: number };
    expect(payload.height).toBe(NODE_STATUS.latestHeight);
    expect(payload.hash).toBe(NODE_STATUS.latestHash);
    expect(typeof payload.ts).toBe("number");
  });

  it("客户端 abort 后服务器不报错，且 server.close 能正常退出", async () => {
    const { server, url } = await startSseServer();
    stubNodeRpc({ nexus_getNodeStatus: () => NODE_STATUS });
    const consoleError = vi.spyOn(console, "error").mockImplementation(() => undefined);

    const controller = new AbortController();
    const res = await nativeFetch(url, { signal: controller.signal });
    await readUntil(res, (buf) => buf.includes("event: init"));

    // 主动断开：等价于浏览器关闭标签页
    controller.abort();

    // 连接已断开 ⇒ 没有活跃 socket，close 必须能在超时内完成（不挂住）
    await expect(closeServer(server)).resolves.toBeUndefined();
    expect(consoleError).not.toHaveBeenCalled();
  });
});
