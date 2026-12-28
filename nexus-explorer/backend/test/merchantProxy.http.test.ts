import { randomBytes } from "node:crypto";
import request from "supertest";
import { afterEach, describe, expect, it, vi } from "vitest";

/**
 * 商户控制台只读代理的 HTTP 接线测试（生产入口 `src/index.ts`）。
 *
 * <p>合并 master 后，生产 app 是 `src/index.ts` 里的 monolith，而
 * `src/app.ts` 的 `createApp()` 只被旧 node:test 使用。分支的
 * `/api/merchant/*` 四条路由最初只加到了 `createApp()`，导致测试通过、
 * 生产 404。本文件验证生产 app 真的挂载了这四条只读路由，并且
 * fail-closed / 服务端签名行为保持不变。</p>
 */

// 运行时随机生成测试密钥，避免把高熵凭据字面量写进仓库触发 Gitleaks。
const TEST_SIGNING_SECRET = randomBytes(24).toString("hex");
const TEST_MERCHANT_SECRET = randomBytes(16).toString("hex");

const BASE_ENV: Record<string, string | undefined> = {
  NODE_ENV: "test",
  NEXUS_RPC_URL: "http://127.0.0.1:1/rpc",
  NEXUS_GATEWAY_URL: "http://gateway.test",
  NEXUS_REQUEST_SIGNING_SECRET: TEST_SIGNING_SECRET,
};

/** 设置环境变量后重新加载生产 app（配置在模块加载时读取）。 */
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

interface SeenCall {
  url: string;
  init: RequestInit;
  headers: Record<string, string>;
}

function stubFetch(handler: (url: string, init: RequestInit) => Response | Promise<Response>) {
  const seen: SeenCall[] = [];
  const fn = vi.fn(async (input: unknown, init?: RequestInit) => {
    const headers = Object.fromEntries(
      Object.entries((init?.headers ?? {}) as Record<string, string>).map(([k, v]) => [
        k.toLowerCase(),
        v,
      ]),
    );
    seen.push({ url: String(input), init: init ?? {}, headers });
    return handler(String(input), init ?? {});
  });
  vi.stubGlobal("fetch", fn);
  return { fn, seen };
}

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("BFF HTTP：商户控制台只读代理（生产入口 index.ts）", () => {
  it("未配置 NEXUS_REQUEST_SIGNING_SECRET 时 503 fail-closed，而不是 404", async () => {
    const app = await loadApp({ NEXUS_REQUEST_SIGNING_SECRET: "" });
    const res = await request(app)
      .get("/api/merchant/payments")
      .set("X-NexusChain-ApiKey", "cpk_test_merchant")
      .set("X-NexusChain-ApiSecret", TEST_MERCHANT_SECRET);
    expect(res.status).toBe(503);
    expect(res.body.error).toContain("not configured");
  });

  it("缺少商户凭证时 401，且不会调用 gateway", async () => {
    const app = await loadApp();
    const { fn } = stubFetch(() => jsonResponse({}, 500));
    const res = await request(app).get("/api/merchant/payments");
    expect(res.status).toBe(401);
    expect(fn).not.toHaveBeenCalled();
  });

  it("验证商户 API Key/Secret 后用服务端密钥签名并转发 allowlist 读请求", async () => {
    const app = await loadApp();
    const { fn, seen } = stubFetch((url) => {
      if (url === "http://gateway.test/api/v1/auth/merchant/verify") {
        return new Response(null, { status: 204 });
      }
      if (url === "http://gateway.test/api/v1/payments?limit=20") {
        return jsonResponse({ items: [{ id: "pay-1" }] });
      }
      return jsonResponse({ message: "not found" }, 404);
    });

    const res = await request(app)
      .get("/api/merchant/payments?limit=20")
      .set("X-NexusChain-ApiKey", "cpk_test_merchant")
      .set("X-NexusChain-ApiSecret", TEST_MERCHANT_SECRET);

    expect(res.status).toBe(200);
    expect(res.body).toEqual({ items: [{ id: "pay-1" }] });
    expect(fn).toHaveBeenCalledTimes(2);

    const verify = seen[0];
    expect(verify.url).toBe("http://gateway.test/api/v1/auth/merchant/verify");
    expect(verify.init.method).toBe("POST");
    expect(verify.headers["x-nexuschain-apikey"]).toBe("cpk_test_merchant");

    const data = seen[1];
    expect(data.url).toBe("http://gateway.test/api/v1/payments?limit=20");
    expect(data.init.method).toBe("GET");
    expect(data.headers["x-nexuschain-apikey"]).toBe("cpk_test_merchant");
    expect(data.headers["x-nexuschain-apisecret"]).toBeUndefined();
    expect(data.headers["x-nexuschain-signature"]).toMatch(/^v2:[0-9a-f]{64}$/);
    expect(data.headers["x-nexuschain-timestamp"]).toMatch(/^\d+$/);
    expect(data.headers["x-nexuschain-nonce"]).toMatch(/^[0-9a-f]{32}$/);
  });

  it("bulk：4 条 allowlist 路由都真实挂载（不是 404）", async () => {
    const app = await loadApp();
    const { fn } = stubFetch((url) => {
      if (url === "http://gateway.test/api/v1/auth/merchant/verify") {
        return new Response(null, { status: 204 });
      }
      return jsonResponse({ ok: true });
    });
    for (const route of ["payments", "connectors", "routing-rules", "fund-dashboard"]) {
      const res = await request(app)
        .get(`/api/merchant/${route}`)
        .set("X-NexusChain-ApiKey", "cpk_test_merchant")
        .set("X-NexusChain-ApiSecret", TEST_MERCHANT_SECRET);
      expect(res.status, route).toBe(200);
    }
    expect(fn).toHaveBeenCalled();
  });

  it("不在 allowlist 的 /api/merchant/* 仍是 404", async () => {
    const app = await loadApp();
    const res = await request(app)
      .get("/api/merchant/anything-else")
      .set("X-NexusChain-ApiKey", "cpk_test_merchant")
      .set("X-NexusChain-ApiSecret", TEST_MERCHANT_SECRET);
    expect(res.status).toBe(404);
  });

  it("POST /api/merchant/session 建立 HttpOnly 加密会话，后续请求无需携带 secret 头", async () => {
    const app = await loadApp();
    const { fn, seen } = stubFetch((url) => {
      if (url === "http://gateway.test/api/v1/auth/merchant/verify") {
        return new Response(null, { status: 204 });
      }
      if (url === "http://gateway.test/api/v1/payments?limit=20") {
        return jsonResponse({ items: [{ id: "pay-1" }] });
      }
      return jsonResponse({ message: "not found" }, 404);
    });

    const login = await request(app)
      .post("/api/merchant/session")
      .send({ apiKey: "cpk_test_merchant", apiSecret: TEST_MERCHANT_SECRET });

    expect(login.status).toBe(201);
    expect(login.body.apiKey).toBe("cpk_test_merchant");
    expect(typeof login.body.expiresAt).toBe("number");
    expect(JSON.stringify(login.body)).not.toContain(TEST_MERCHANT_SECRET);
    const setCookie = String(login.headers["set-cookie"] ?? "");
    expect(setCookie).toContain("nx_merchant_session=");
    expect(setCookie).toMatch(/HttpOnly/i);
    expect(setCookie).toMatch(/SameSite=Strict/i);
    expect(setCookie).toMatch(/Path=\/api\/merchant/i);
    expect(setCookie).not.toContain(TEST_MERCHANT_SECRET);
    const cookie = setCookie.split(";")[0];

    const res = await request(app).get("/api/merchant/payments?limit=20").set("Cookie", cookie);
    expect(res.status).toBe(200);
    expect(res.body).toEqual({ items: [{ id: "pay-1" }] });
    // login verify + proxied read；后续代理请求命中 30s 验证缓存，不再重复调用 gateway verify
    expect(fn).toHaveBeenCalledTimes(2);

    const data = seen[1];
    expect(data.url).toBe("http://gateway.test/api/v1/payments?limit=20");
    expect(data.headers["x-nexuschain-apikey"]).toBe("cpk_test_merchant");
    expect(data.headers["x-nexuschain-apisecret"]).toBeUndefined();
    expect(data.headers["x-nexuschain-signature"]).toMatch(/^v2:[0-9a-f]{64}$/);
  });

  it("会话无效凭证不签发 cookie；GET/DELETE session 行为正确", async () => {
    const app = await loadApp();
    stubFetch((url) => {
      if (url === "http://gateway.test/api/v1/auth/merchant/verify") {
        return new Response(null, { status: 401 });
      }
      return jsonResponse({}, 500);
    });

    const bad = await request(app)
      .post("/api/merchant/session")
      .send({ apiKey: "cpk_test_merchant", apiSecret: "wrong-secret" });
    expect(bad.status).toBe(401);
    expect(String(bad.headers["set-cookie"] ?? "")).not.toContain("nx_merchant_session=");

    const noSession = await request(app).get("/api/merchant/session");
    expect(noSession.status).toBe(401);

    const logout = await request(app).delete("/api/merchant/session");
    expect(logout.status).toBe(204);
    expect(String(logout.headers["set-cookie"] ?? "")).toContain("nx_merchant_session=");
  });

  it("过期的会话 cookie 返回 401 而非放行", async () => {
    const app = await loadApp();
    const { sealMerchantSession, MERCHANT_SESSION_TTL_MS } = await import("../src/gatewayProxy");
    const expired = sealMerchantSession(
      "cpk_test_merchant",
      TEST_MERCHANT_SECRET,
      TEST_SIGNING_SECRET,
      Date.now() - MERCHANT_SESSION_TTL_MS - 1000,
    );
    const res = await request(app)
      .get("/api/merchant/payments")
      .set("Cookie", `nx_merchant_session=${expired.token}`);
    expect(res.status).toBe(401);
    expect(res.body.error).toContain("session expired");
  });

  it("GET /api/merchant/session 用有效 cookie 返回 apiKey（不回显 secret）", async () => {
    const app = await loadApp();
    const { sealMerchantSession } = await import("../src/gatewayProxy");
    const token = sealMerchantSession(
      "cpk_test_merchant",
      TEST_MERCHANT_SECRET,
      TEST_SIGNING_SECRET,
    );
    const res = await request(app)
      .get("/api/merchant/session")
      .set("Cookie", `nx_merchant_session=${token.token}`);
    expect(res.status).toBe(200);
    expect(res.body.apiKey).toBe("cpk_test_merchant");
    expect(JSON.stringify(res.body)).not.toContain(TEST_MERCHANT_SECRET);
  });
});
