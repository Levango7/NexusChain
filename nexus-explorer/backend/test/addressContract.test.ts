import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import request from "supertest";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ADDRESS_RESPONSE_FIELDS } from "../src/contracts";

/**
 * 地址接口的跨端字段契约（离线，必跑）。
 *
 * <p>背景（2026-12-17）：`/api/address/:addr` 的响应字段、前端
 * `REQUIRED_FIELDS.account` 与 `AccountInfo` 接口三处各自维护。若某次改动把
 * `txCount` 改名，前后端**各自的测试都会绿**，运行期才表现为页面空白。
 * 本文件把三者绑在一起，任何单侧改名都会在这里失败。</p>
 *
 * <p>文件缺失时直接失败（不静默 skip），否则契约检查会形同虚设。</p>
 */

const FRONTEND_CLIENT = fileURLToPath(new URL("../../frontend/src/api/client.ts", import.meta.url));
const FRONTEND_TYPES = fileURLToPath(new URL("../../frontend/src/types/index.ts", import.meta.url));

/** 读取契约来源文件；缺失即失败并给出路径。 */
function readSource(path: string): string {
  try {
    return readFileSync(path, "utf8");
  } catch {
    throw new Error(`契约校验文件缺失：${path}`);
  }
}

/** 从 `client.ts` 的 `REQUIRED_FIELDS.account` 提取字段名。 */
function extractAccountRequiredFields(source: string): string[] {
  const block = /account:\s*\[([^\]]*)\]/.exec(source);
  if (!block) {
    throw new Error(`未在 ${FRONTEND_CLIENT} 中找到 REQUIRED_FIELDS.account`);
  }
  return [...block[1].matchAll(/"([^"]+)"/g)].map((m) => m[1]);
}

/** 从 `types/index.ts` 的 `AccountInfo` 接口提取字段名。 */
function extractAccountInfoFields(source: string): string[] {
  const block = /export interface AccountInfo\s*\{([\s\S]*?)\n\}/.exec(source);
  if (!block) {
    throw new Error(`未在 ${FRONTEND_TYPES} 中找到 AccountInfo 接口`);
  }
  return [...block[1].matchAll(/^\s*(\w+)\??\s*:/gm)].map((m) => m[1]);
}

/** 加载 app 前固定环境变量（`src/index.ts` 在模块加载时读取配置）。 */
async function loadApp() {
  vi.resetModules();
  process.env.NODE_ENV = "test";
  process.env.NEXUS_RPC_URL = "http://rpc.test/rpc";
  process.env.EXPLORER_HEAD_POLL_MS = "60000";
  const mod = await import("../src/index");
  return mod.app;
}

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

/** 按 RPC 方法名返回固定 result。 */
function stubRpc(handlers: Record<string, () => unknown>) {
  vi.stubGlobal(
    "fetch",
    vi.fn(async (_input: unknown, init?: RequestInit) => {
      const body = JSON.parse(String(init?.body ?? "{}")) as { method: string };
      const handler = handlers[body.method];
      if (!handler) throw new Error(`未预期的 RPC 方法: ${body.method}`);
      return jsonResponse({ jsonrpc: "2.0", id: 1, result: handler() });
    }),
  );
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.resetModules();
});

describe("地址接口字段契约", () => {
  it("契约常量、前端 REQUIRED_FIELDS 与 AccountInfo 三者一致", () => {
    // 字面量断言是「评审闸门」：改字段名必须同时改到这里，不能悄悄漂移
    expect([...ADDRESS_RESPONSE_FIELDS]).toEqual(["address", "balance", "txCount"]);

    const required = extractAccountRequiredFields(readSource(FRONTEND_CLIENT));
    const typed = extractAccountInfoFields(readSource(FRONTEND_TYPES));

    expect(required, "client.ts 的 REQUIRED_FIELDS.account 与 BFF 响应字段不一致").toEqual([
      ...ADDRESS_RESPONSE_FIELDS,
    ]);
    expect(typed, "types/index.ts 的 AccountInfo 与 BFF 响应字段不一致").toEqual([
      ...ADDRESS_RESPONSE_FIELDS,
    ]);
  });

  it("实际响应键与契约常量完全一致（不多不少）", async () => {
    const app = await loadApp();
    stubRpc({
      nexus_getBalance: () => ({ balance: "1000" }),
      nexus_getTransactionCount: () => ({ count: 7 }),
    });

    const res = await request(app).get("/api/address/0xabc");

    expect(res.status).toBe(200);
    expect(Object.keys(res.body).sort()).toEqual([...ADDRESS_RESPONSE_FIELDS].sort());
  });

  it("交易数失败时响应仍只含契约字段，且 txCount 为 null", async () => {
    const app = await loadApp();
    stubRpc({
      nexus_getBalance: () => ({ balance: "1000" }),
      nexus_getTransactionCount: () => {
        throw new Error("node down");
      },
    });

    const res = await request(app).get("/api/address/0xabc");

    expect(res.status).toBe(200);
    expect(Object.keys(res.body).sort()).toEqual([...ADDRESS_RESPONSE_FIELDS].sort());
    expect(res.body.txCount).toBeNull();
  });
});
