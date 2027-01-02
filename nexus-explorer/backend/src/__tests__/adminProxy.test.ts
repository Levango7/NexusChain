import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import type { AddressInfo } from "node:net";
import express from "express";
import { registerManualPayoutAdminRoutes, MANUAL_PAYOUT_ADMIN_COOKIE } from "../adminProxy.js";

const SIGNING_SECRET = "bff-test-signing-secret-0123456789";

interface Seen {
  method?: string;
  url?: string;
  auth?: string;
  body?: string;
}

async function startGateway(): Promise<{
  url: string;
  close: () => Promise<void>;
  seen: Seen[];
}> {
  const seen: Seen[] = [];
  const server = createServer((req: IncomingMessage, res: ServerResponse) => {
    let body = "";
    req.on("data", (c) => (body += c));
    req.on("end", () => {
      seen.push({
        method: req.method,
        url: req.url,
        auth: String(req.headers["authorization"] ?? ""),
        body,
      });
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ status: "PENDING", count: 0, tasks: [] }));
    });
  });
  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const port = (server.address() as AddressInfo).port;
  return {
    url: `http://127.0.0.1:${port}`,
    close: () => new Promise<void>((resolve) => server.close(() => resolve())),
    seen,
  };
}

async function startBff(gatewayUrl: string): Promise<{ url: string; close: () => Promise<void> }> {
  const app = express();
  app.use(express.json());
  registerManualPayoutAdminRoutes(app, { gatewayUrl, signingSecret: SIGNING_SECRET });
  const server = app.listen(0, "127.0.0.1");
  await new Promise<void>((resolve) => server.once("listening", resolve));
  const port = (server.address() as AddressInfo).port;
  return {
    url: `http://127.0.0.1:${port}`,
    close: () => new Promise<void>((resolve) => server.close(() => resolve())),
  };
}

function cookieFrom(setCookie: string | null): string {
  assert.ok(setCookie, "expected Set-Cookie header");
  assert.match(setCookie, new RegExp(`^${MANUAL_PAYOUT_ADMIN_COOKIE}=`));
  assert.match(setCookie, /HttpOnly/);
  assert.match(setCookie, /SameSite=Strict/);
  return setCookie.split(";")[0];
}

test("manual-payout admin session: JWT sealed in HttpOnly cookie, proxied with Bearer", async () => {
  const gateway = await startGateway();
  const bff = await startBff(gateway.url);
  try {
    // 1) 建立会话：JWT 交给 BFF，cookie 为 HttpOnly+SameSite=Strict，且响应不回显 JWT
    const sessionRes = await fetch(`${bff.url}/api/admin/manual-payouts/session`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ jwt: "admin-jwt-1" }),
    });
    assert.equal(sessionRes.status, 200);
    const sessionBody = await sessionRes.text();
    assert.ok(!sessionBody.includes("admin-jwt-1"), "JWT must not be echoed to the browser");
    const cookie = cookieFrom(sessionRes.headers.get("set-cookie"));

    // 2) 带 cookie 的列表请求被 BFF 加上 Authorization 头转发到 gateway
    const listRes = await fetch(`${bff.url}/api/admin/manual-payouts?status=PENDING`, {
      headers: { cookie },
    });
    assert.equal(listRes.status, 200);
    assert.equal(gateway.seen.at(-1)?.url, "/api/v1/auto-withdraw/manual-payouts?status=PENDING");
    assert.equal(gateway.seen.at(-1)?.auth, "Bearer admin-jwt-1");

    // 3) 不带 cookie 直接 401，不打 gateway
    const before = gateway.seen.length;
    const noCookie = await fetch(`${bff.url}/api/admin/manual-payouts?status=ALL`);
    assert.equal(noCookie.status, 401);
    assert.equal(gateway.seen.length, before);

    // 4) 核销请求转发路径与 body 正确
    const confirmRes = await fetch(`${bff.url}/api/admin/manual-payouts/ref-1/confirm`, {
      method: "POST",
      headers: { cookie, "Content-Type": "application/json" },
      body: JSON.stringify({ bankRef: "BANK-9" }),
    });
    assert.equal(confirmRes.status, 200);
    assert.equal(
      gateway.seen.at(-1)?.url,
      "/api/v1/auto-withdraw/manual-payouts/ref-1/confirm",
    );
    assert.equal(gateway.seen.at(-1)?.method, "POST");
    assert.deepEqual(JSON.parse(gateway.seen.at(-1)?.body ?? "{}"), { bankRef: "BANK-9" });

    // 5) DELETE session 清 cookie
    const del = await fetch(`${bff.url}/api/admin/manual-payouts/session`, {
      method: "DELETE",
      headers: { cookie },
    });
    assert.equal(del.status, 204);
    assert.match(del.headers.get("set-cookie") ?? "", /Max-Age=0/);
  } finally {
    await bff.close();
    await gateway.close();
  }
});
