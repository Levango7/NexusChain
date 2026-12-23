import { test } from "node:test";
import assert from "node:assert/strict";
import { createHmac } from "node:crypto";
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import type { AddressInfo } from "node:net";
import { createApp } from "../app.js";
import { canonicalV2 } from "../gatewayProxy.js";

interface SeenRequest {
  method: string;
  url: string;
  headers: IncomingMessage["headers"];
  body: string;
}

const SIGNING_SECRET = "bff-test-signing-secret-0123456789";
const API_KEY = "cpk_test_merchant";
const API_SECRET = "merchant-secret-0123456789";

async function listen(
  handler: (req: IncomingMessage, res: ServerResponse, body: string) => void,
): Promise<{ url: string; close: () => Promise<void>; seen: SeenRequest[] }> {
  const seen: SeenRequest[] = [];
  const server = createServer((req, res) => {
    let body = "";
    req.on("data", (chunk) => (body += chunk));
    req.on("end", () => {
      seen.push({ method: req.method ?? "GET", url: req.url ?? "/", headers: req.headers, body });
      handler(req, res, body);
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

async function startBff(options: {
  gatewayUrl: string;
  gatewaySigningSecret: string;
  walletUrl: string;
}): Promise<{ url: string; close: () => Promise<void> }> {
  const app = createApp({ ...options, rpcUrl: "http://127.0.0.1:1/rpc" });
  const server = app.listen(0, "127.0.0.1");
  await new Promise<void>((resolve) => server.once("listening", resolve));
  const port = (server.address() as AddressInfo).port;
  return {
    url: `http://127.0.0.1:${port}`,
    close: () => new Promise<void>((resolve) => server.close(() => resolve())),
  };
}

function startGateway(): Promise<{ url: string; close: () => Promise<void>; seen: SeenRequest[] }> {
  return listen((req, res, body) => {
    if (req.method === "POST" && req.url === "/api/v1/auth/merchant/verify") {
      let parsed: { apiSecret?: string } = {};
      try {
        parsed = JSON.parse(body) as { apiSecret?: string };
      } catch {
        /* invalid JSON behaves like a credential mismatch */
      }
      if (req.headers["x-nexuschain-apikey"] === API_KEY && parsed.apiSecret === API_SECRET) {
        res.writeHead(204);
        res.end();
      } else {
        res.writeHead(401, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ code: 40101, message: "Invalid API key or secret" }));
      }
      return;
    }
    if (req.method === "GET" && (req.url?.startsWith("/api/v1/payments") || req.url === "/api/v1/fund-dashboard")) {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ path: req.url }));
      return;
    }
    res.writeHead(404, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ message: "not found" }));
  });
}

test("BFF signs allowlisted gateway read with server key after verifying merchant pair", async () => {
  const gateway = await startGateway();
  const bff = await startBff({
    gatewayUrl: gateway.url,
    gatewaySigningSecret: SIGNING_SECRET,
    walletUrl: "http://127.0.0.1:1",
  });
  try {
    const res = await fetch(`${bff.url}/api/merchant/payments?limit=20`, {
      headers: {
        "X-NexusChain-ApiKey": API_KEY,
        "X-NexusChain-ApiSecret": API_SECRET,
      },
    });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), { path: "/api/v1/payments?limit=20" });

    const dataRequest = gateway.seen.find((r) => r.url.startsWith("/api/v1/payments"));
    assert.ok(dataRequest, "gateway must receive the allowlisted data read");
    assert.equal(dataRequest.headers["x-nexuschain-apikey"], API_KEY);
    assert.equal(dataRequest.headers["x-nexuschain-apisecret"], undefined,
      "merchant secret must not be forwarded to the gateway data endpoint");
    const ts = String(dataRequest.headers["x-nexuschain-timestamp"] ?? "");
    const nonce = String(dataRequest.headers["x-nexuschain-nonce"] ?? "");
    const signature = String(dataRequest.headers["x-nexuschain-signature"] ?? "");
    assert.match(ts, /^\d+$/);
    assert.ok(nonce.length >= 32);
    const expected = "v2:" +
      createHmac("sha256", SIGNING_SECRET)
        .update(canonicalV2(ts, nonce, "GET", "/api/v1/payments", ""))
        .digest("hex");
    assert.equal(signature, expected);
  } finally {
    await bff.close();
    await gateway.close();
  }
});

test("BFF rejects invalid merchant credentials before calling a protected gateway read", async () => {
  const gateway = await startGateway();
  const bff = await startBff({
    gatewayUrl: gateway.url,
    gatewaySigningSecret: SIGNING_SECRET,
    walletUrl: "http://127.0.0.1:1",
  });
  try {
    const res = await fetch(`${bff.url}/api/merchant/fund-dashboard`, {
      headers: {
        "X-NexusChain-ApiKey": API_KEY,
        "X-NexusChain-ApiSecret": "wrong-secret",
      },
    });
    assert.equal(res.status, 401);
    assert.equal(gateway.seen.some((r) => r.url === "/api/v1/fund-dashboard"), false);
  } finally {
    await bff.close();
    await gateway.close();
  }
});

test("BFF fails closed when the gateway signing key is not configured", async () => {
  const bff = await startBff({
    gatewayUrl: "http://127.0.0.1:1",
    gatewaySigningSecret: "",
    walletUrl: "http://127.0.0.1:1",
  });
  try {
    const res = await fetch(`${bff.url}/api/merchant/payments`, {
      headers: { "X-NexusChain-ApiKey": API_KEY, "X-NexusChain-ApiSecret": API_SECRET },
    });
    assert.equal(res.status, 503);
  } finally {
    await bff.close();
  }
});

test("BFF wallet proxy forwards only allowed wallet paths to the fixed upstream", async () => {
  const wallet = await listen((req, res) => {
    if (req.method === "GET" && req.url === "/api/v1/wallet/withdrawal/pending") {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify([{ requestId: "w-1" }]));
      return;
    }
    res.writeHead(404, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ message: "not found" }));
  });
  const bff = await startBff({
    gatewayUrl: "http://127.0.0.1:1",
    gatewaySigningSecret: SIGNING_SECRET,
    walletUrl: wallet.url,
  });
  try {
    const ok = await fetch(`${bff.url}/api/wallet/api/v1/wallet/withdrawal/pending`, {
      headers: { Authorization: "Bearer operator-jwt" },
    });
    assert.equal(ok.status, 200);
    assert.deepEqual(await ok.json(), [{ requestId: "w-1" }]);
    const forwarded = wallet.seen[0];
    assert.equal(forwarded.url, "/api/v1/wallet/withdrawal/pending");
    assert.equal(forwarded.headers.authorization, "Bearer operator-jwt");

    const missingJwt = await fetch(`${bff.url}/api/wallet/api/v1/wallet/withdrawal/pending`);
    assert.equal(missingJwt.status, 401);
    const traversal = await fetch(`${bff.url}/api/wallet/api/v1/wallet/../admin`, {
      headers: { Authorization: "Bearer operator-jwt" },
    });
    assert.equal(traversal.status, 404);
  } finally {
    await bff.close();
    await wallet.close();
  }
});

test("BFF does not expose an open gateway proxy", async () => {
  const bff = await startBff({
    gatewayUrl: "http://127.0.0.1:1",
    gatewaySigningSecret: SIGNING_SECRET,
    walletUrl: "http://127.0.0.1:1",
  });
  try {
    const res = await fetch(`${bff.url}/api/merchant/anything-else`, {
      headers: { "X-NexusChain-ApiKey": API_KEY, "X-NexusChain-ApiSecret": API_SECRET },
    });
    assert.equal(res.status, 404);
  } finally {
    await bff.close();
  }
});
