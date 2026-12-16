import request from "supertest";
import { afterEach, describe, expect, it, vi } from "vitest";

/**
 * wallet 代理的 HTTP 级集成测试（supertest）。
 *
 * <p>与 `walletProxy.test.ts` 的纯函数单测互补：这里验证**接线**是否正确——
 * 中间件顺序（`/api/wallet/session` 必须先于通用代理）、路由分类落到正确的分支、
 * 会话校验失败时**不会**发起上游请求、转发时 method/query/Authorization 完整、
 * 上游响应原样回传。上游 fetch 全部用 stub 替换，不发真实网络请求。</p>
 */

const BASE_ENV: Record<string, string | undefined> = {
  NODE_ENV: "test",
  WALLET_SERVICE_URL: "http://wallet.test",
  WALLET_SERVICE_JWT: "service-jwt",
  WALLET_OPERATOR_TOKEN: "operator-token",
  WALLET_JWT_SECRET: "unit-test-jwt-secret-0123456789ab",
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

/** 用 stub 替换全局 fetch，返回 mock 以便断言调用参数。 */
function stubFetch(handler: (url: string, init: RequestInit) => Response | Promise<Response>) {
  const fn = vi.fn(async (input: unknown, init?: RequestInit) =>
    handler(String(input), init ?? {}),
  );
  vi.stubGlobal("fetch", fn);
  return fn;
}

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

/** 解码 JWT payload（用于断言签发角色）。 */
function decodeJwtRoles(authorization: string): string {
  const jwt = authorization.replace(/^Bearer /, "");
  const payload = JSON.parse(Buffer.from(jwt.split(".")[1], "base64url").toString("utf8")) as {
    roles?: string;
  };
  return payload.roles ?? "";
}

/** 开启审批会话，返回 sessionId。 */
async function openSession(app: Awaited<ReturnType<typeof loadApp>>) {
  const res = await request(app)
    .post("/api/wallet/session")
    .set("x-operator-token", "operator-token")
    .send({ approver: "alice" });
  expect(res.status).toBe(201);
  return res.body.sessionId as string;
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("BFF HTTP：审批会话端点", () => {
  it("未携带 operator token 时返回 401", async () => {
    const app = await loadApp();
    const res = await request(app).post("/api/wallet/session").send({ approver: "alice" });
    expect(res.status).toBe(401);
    expect(res.body.code).toBe("WALLET_OPERATOR_TOKEN_INVALID");
  });

  it("未配置 operator token / jwt secret 时返回 503", async () => {
    const app = await loadApp({ WALLET_OPERATOR_TOKEN: "", WALLET_JWT_SECRET: "" });
    const res = await request(app)
      .post("/api/wallet/session")
      .set("x-operator-token", "operator-token")
      .send({ approver: "alice" });
    expect(res.status).toBe(503);
    expect(res.body.code).toBe("WALLET_APPROVAL_NOT_CONFIGURED");
  });

  it("审批人标识非法时返回 400", async () => {
    const app = await loadApp();
    const res = await request(app)
      .post("/api/wallet/session")
      .set("x-operator-token", "operator-token")
      .send({ approver: "bad name!" });
    expect(res.status).toBe(400);
    expect(res.body.code).toBe("WALLET_APPROVER_INVALID");
  });
});

describe("BFF HTTP：/api/wallet 代理接线", () => {
  it("无会话调用 reconcile 返回 401，且不会发起上游请求", async () => {
    const app = await loadApp();
    const fetchMock = stubFetch(() => jsonResponse({}));

    const res = await request(app).post(
      "/api/wallet/withdrawal/reconcile?approvalId=WD-1&executed=false&note=x",
    );

    expect(res.status).toBe(401);
    expect(res.body.code).toBe("WALLET_APPROVAL_SESSION_REQUIRED");
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("有会话调用 reconcile：透传 POST/query，并签发带 ADMIN 的 JWT", async () => {
    const app = await loadApp();
    const sessionId = await openSession(app);
    const fetchMock = stubFetch(() => jsonResponse({ requestId: "WD-1", status: "FAILED" }, 200));

    const res = await request(app)
      .post("/api/wallet/withdrawal/reconcile?approvalId=WD-1&executed=false&note=x")
      .set("x-approval-session", sessionId);

    expect(res.status).toBe(200);
    expect(res.body).toEqual({ requestId: "WD-1", status: "FAILED" });

    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0];
    expect(String(url)).toBe(
      "http://wallet.test/api/v1/wallet/withdrawal/reconcile?approvalId=WD-1&executed=false&note=x",
    );
    expect((init as RequestInit).method).toBe("POST");
    const authorization = String(
      ((init as RequestInit).headers as Record<string, string>).Authorization,
    );
    expect(authorization).toMatch(/^Bearer /);
    // 关键安全不变量：只有 reconcile 这条路径签发的 JWT 才带 ADMIN
    expect(decodeJwtRoles(authorization)).toContain("ADMIN");
  });

  it("有会话调用 approve：签发的 JWT 不得带 ADMIN", async () => {
    const app = await loadApp();
    const sessionId = await openSession(app);
    const fetchMock = stubFetch(() => jsonResponse({ ok: true }));

    const res = await request(app)
      .post("/api/wallet/withdrawal/approve?approvalId=WD-1")
      .set("x-approval-session", sessionId);

    expect(res.status).toBe(200);
    const [, init] = fetchMock.mock.calls[0];
    const authorization = String(
      ((init as RequestInit).headers as Record<string, string>).Authorization,
    );
    expect(decodeJwtRoles(authorization)).toBe("APPROVER,OPERATOR");
    expect(decodeJwtRoles(authorization)).not.toContain("ADMIN");
  });

  it("只读队列：不需要审批会话，用服务 JWT 转发 GET", async () => {
    const app = await loadApp();
    const fetchMock = stubFetch(() => jsonResponse([{ requestId: "WD-1" }]));

    const res = await request(app).get("/api/wallet/withdrawal/unverified");

    expect(res.status).toBe(200);
    expect(res.body).toEqual([{ requestId: "WD-1" }]);
    const [url, init] = fetchMock.mock.calls[0];
    expect(String(url)).toBe("http://wallet.test/api/v1/wallet/withdrawal/unverified");
    expect((init as RequestInit).method).toBe("GET");
    expect(((init as RequestInit).headers as Record<string, string>).Authorization).toBe(
      "Bearer service-jwt",
    );
  });

  it("未知路径返回 404，且不会发起上游请求", async () => {
    const app = await loadApp();
    const fetchMock = stubFetch(() => jsonResponse({}));

    const res = await request(app).get("/api/wallet/withdrawal/nope");

    expect(res.status).toBe(404);
    expect(res.body.code).toBe("WALLET_ROUTE_NOT_FOUND");
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("用 GET 访问写路径返回 404（方法不匹配不再转发）", async () => {
    const app = await loadApp();
    const fetchMock = stubFetch(() => jsonResponse({}));

    const res = await request(app).get("/api/wallet/withdrawal/approve");

    expect(res.status).toBe(404);
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("上游不可达时返回 502 而不是 500", async () => {
    const app = await loadApp();
    stubFetch(() => {
      throw new TypeError("fetch failed");
    });

    const res = await request(app).get("/api/wallet/withdrawal/unverified");

    expect(res.status).toBe(502);
    expect(res.body.code).toBe("WALLET_SERVICE_UNAVAILABLE");
  });

  it("上游 4xx/5xx 状态码与响应体原样回传", async () => {
    const app = await loadApp();
    stubFetch(() => jsonResponse({ code: "WITHDRAWAL_NOT_FOUND", message: "不存在" }, 404));

    const res = await request(app).get("/api/wallet/withdrawal/unverified");

    expect(res.status).toBe(404);
    expect(res.body.code).toBe("WITHDRAWAL_NOT_FOUND");
  });
});
