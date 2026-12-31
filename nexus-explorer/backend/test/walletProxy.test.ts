import { createHmac } from "node:crypto";
import type { Response } from "express";
import { afterEach, describe, expect, it, vi } from "vitest";
import {
  APPROVAL_SESSION_TTL_MS,
  buildWalletUpstreamRequest,
  classifyWalletRoute,
  openApprovalSession,
  resolveApprovalSession,
  safeEqual,
  signApproverJwt,
} from "../src/walletProxy";

/** 最小假响应：只实现 resolveApprovalSession 用到的 status/json。 */
function fakeResponse() {
  const captured: { status?: number; payload?: unknown } = {};
  const res = {
    status(code: number) {
      captured.status = code;
      return res;
    },
    json(payload: unknown) {
      captured.payload = payload;
      return res;
    },
  };
  return { res: res as unknown as Pick<Response, "status" | "json">, captured };
}

/** 最小假请求：只实现 header()。 */
function fakeRequest(headers: Record<string, string> = {}) {
  return {
    header(name: string) {
      return headers[name.toLowerCase()];
    },
  } as unknown as Parameters<typeof resolveApprovalSession>[0];
}

/** 解析 JWT payload（不验签，验签另有专用断言）。 */
function decodeJwt(jwt: string): Record<string, unknown> {
  const [, payload] = jwt.split(".");
  return JSON.parse(Buffer.from(payload, "base64url").toString("utf8")) as Record<string, unknown>;
}

afterEach(() => {
  vi.useRealTimers();
});

describe("classifyWalletRoute", () => {
  it("把待核对队列归为只读、reconcile 归为特权写、approve 归为审批写", () => {
    expect(classifyWalletRoute("GET", "/withdrawal/unverified")).toBe("read");
    expect(classifyWalletRoute("GET", "/withdrawal/pending")).toBe("read");
    expect(classifyWalletRoute("GET", "/withdrawal/queue")).toBe("read");
    expect(classifyWalletRoute("POST", "/withdrawal/approve")).toBe("write");
    expect(classifyWalletRoute("POST", "/withdrawal/reconcile")).toBe("admin");
  });

  it("只读路由的 method 必须匹配，未知路径不会被当成只读转发", () => {
    expect(classifyWalletRoute("POST", "/withdrawal/pending")).toBe("unknown");
    expect(classifyWalletRoute("GET", "/withdrawal/approve")).toBe("unknown");
    expect(classifyWalletRoute("GET", "/whitelist/add")).toBe("unknown");
  });

  it("admin 判定优先于 write（防止将来路径重叠时静默降权）", () => {
    // reconcile 同时具备写语义，但必须先判为 admin，否则签发的 JWT 会缺 ADMIN
    expect(classifyWalletRoute("POST", "/withdrawal/reconcile")).toBe("admin");
  });
});

describe("signApproverJwt", () => {
  const secret = "test-jwt-secret-0123456789abcdef";

  it("默认角色只含 APPROVER/OPERATOR，不含 ADMIN", () => {
    const payload = decodeJwt(signApproverJwt(secret, "alice"));
    expect(payload.sub).toBe("alice");
    expect(payload.roles).toBe("APPROVER,OPERATOR");
    expect(String(payload.roles)).not.toContain("ADMIN");
  });

  it("reconcile 显式要求时才带 ADMIN", () => {
    const payload = decodeJwt(signApproverJwt(secret, "alice", "ADMIN,APPROVER,OPERATOR"));
    expect(String(payload.roles)).toContain("ADMIN");
  });

  it("签名为真实 HS256（可用同一密钥复算），有效期 120 秒", () => {
    const jwt = signApproverJwt(secret, "bob");
    const [header, payload, signature] = jwt.split(".");
    const expected = createHmac("sha256", secret)
      .update(`${header}.${payload}`)
      .digest("base64url");
    expect(signature).toBe(expected);
    const claims = decodeJwt(jwt);
    expect(Number(claims.exp) - Number(claims.iat)).toBe(120);
  });
});

describe("resolveApprovalSession", () => {
  const secret = "s".repeat(32);
  const token = "operator-token";

  it("凭证未配置时返回 503 且不转发", () => {
    const { res, captured } = fakeResponse();
    const session = resolveApprovalSession(fakeRequest(), res, "", token);
    expect(session).toBeNull();
    expect(captured.status).toBe(503);
    expect((captured.payload as { code?: string }).code).toBe("WALLET_APPROVAL_NOT_CONFIGURED");
  });

  it("缺少会话头时返回 401", () => {
    const { res, captured } = fakeResponse();
    const session = resolveApprovalSession(fakeRequest(), res, secret, token);
    expect(session).toBeNull();
    expect(captured.status).toBe(401);
    expect((captured.payload as { code?: string }).code).toBe("WALLET_APPROVAL_SESSION_REQUIRED");
  });

  it("有效会话返回审批人身份", () => {
    const opened = openApprovalSession("alice", secret);
    const { res } = fakeResponse();
    const session = resolveApprovalSession(
      fakeRequest({ "x-approval-session": opened.sessionId }),
      res,
      secret,
      token,
    );
    expect(session?.approver).toBe("alice");
  });

  it("过期会话被拒绝，且随后即使再次请求也不会复活", () => {
    const opened = openApprovalSession("alice", secret);
    vi.useFakeTimers();
    vi.setSystemTime(Date.now() + APPROVAL_SESSION_TTL_MS + 1);

    const first = fakeResponse();
    expect(
      resolveApprovalSession(
        fakeRequest({ "x-approval-session": opened.sessionId }),
        first.res,
        secret,
        token,
      ),
    ).toBeNull();
    expect(first.captured.status).toBe(401);

    const second = fakeResponse();
    expect(
      resolveApprovalSession(
        fakeRequest({ "x-approval-session": opened.sessionId }),
        second.res,
        secret,
        token,
      ),
    ).toBeNull();
    expect(second.captured.status).toBe(401);
  });

  it("会话令牌被篡改时拒绝，且不依赖进程内会话表", () => {
    const opened = openApprovalSession("alice", secret);
    const tampered = `${opened.sessionId.slice(0, -1)}${opened.sessionId.endsWith("A") ? "B" : "A"}`;
    const { res, captured } = fakeResponse();
    const session = resolveApprovalSession(
      fakeRequest({ "x-approval-session": tampered }),
      res,
      secret,
      token,
    );
    expect(session).toBeNull();
    expect(captured.status).toBe(401);
  });
});

describe("buildWalletUpstreamRequest", () => {
  const base = "http://localhost:8083";

  it("POST 透传 method/body/Content-Type，并保留原始 query（历史上丢过 method）", () => {
    const upstream = buildWalletUpstreamRequest(
      base,
      {
        originalUrl: "/api/wallet/withdrawal/reconcile?approvalId=WD-1&executed=false&note=x",
        method: "POST",
        body: { reason: "manual" },
      } as unknown as Parameters<typeof buildWalletUpstreamRequest>[1],
      "Bearer signed-jwt",
      "/withdrawal/reconcile",
    );

    expect(upstream.method).toBe("POST");
    expect(upstream.url).toBe(
      `${base}/api/v1/wallet/withdrawal/reconcile?approvalId=WD-1&executed=false&note=x`,
    );
    expect(upstream.headers.Authorization).toBe("Bearer signed-jwt");
    expect(upstream.headers["Content-Type"]).toBe("application/json");
    expect(upstream.body).toBe(JSON.stringify({ reason: "manual" }));
  });

  it("GET 无 body 时不带 Content-Type，且 body 为 undefined", () => {
    const upstream = buildWalletUpstreamRequest(
      base,
      {
        originalUrl: "/api/wallet/withdrawal/unverified",
        method: "GET",
        body: {},
      } as unknown as Parameters<typeof buildWalletUpstreamRequest>[1],
      "Bearer service-jwt",
      "/withdrawal/unverified",
    );

    expect(upstream.method).toBe("GET");
    expect(upstream.url).toBe(`${base}/api/v1/wallet/withdrawal/unverified`);
    expect(upstream.headers["Content-Type"]).toBeUndefined();
    expect(upstream.body).toBeUndefined();
  });
});

describe("safeEqual", () => {
  it("等值返回 true，长度或内容不同返回 false", () => {
    expect(safeEqual("operator-token", "operator-token")).toBe(true);
    expect(safeEqual("operator-token", "operator-tokeN")).toBe(false);
    expect(safeEqual("short", "much-longer-token")).toBe(false);
  });
});
