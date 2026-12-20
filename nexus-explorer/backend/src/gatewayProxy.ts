/**
 * Same-origin merchant/operator console proxies.
 *
 * The browser never holds the gateway's server-side request-signing key.
 * The BFF verifies the merchant API key + secret pair against the gateway,
 * then signs the allowlisted read request with NEXUS_REQUEST_SIGNING_SECRET.
 * Wallet requests are forwarded to the fixed NEXUS_WALLET_URL so the browser
 * does not need CORS or a user-supplied upstream address.
 */
import { createHash, createHmac, randomBytes } from "node:crypto";
import type { Request, Response } from "express";

export interface GatewayProxyOptions {
  gatewayUrl: string;
  signingSecret: string;
  timeoutMs?: number;
}

export interface WalletProxyOptions {
  walletUrl: string;
  timeoutMs?: number;
}

const DEFAULT_TIMEOUT_MS = 15_000;
const VERIFY_TIMEOUT_MS = 5_000;
const VERIFY_CACHE_TTL_MS = 30_000;
const VERIFY_CACHE_MAX = 256;
const verifiedCredentialCache = new Map<string, number>();

function trimTrailingSlash(value: string): string {
  return value.replace(/\/+$/, "");
}

function headerValue(req: Request, name: string): string {
  const raw = req.headers[name];
  if (Array.isArray(raw)) return raw[0] ?? "";
  return typeof raw === "string" ? raw : "";
}

function credentialCacheKey(apiKey: string, apiSecret: string): string {
  return createHash("sha256").update(apiKey).update("\0").update(apiSecret).digest("hex");
}

async function verifyMerchantCredentials(
  options: GatewayProxyOptions,
  apiKey: string,
  apiSecret: string,
): Promise<"ok" | "invalid" | "unavailable"> {
  const cacheKey = credentialCacheKey(apiKey, apiSecret);
  const cachedUntil = verifiedCredentialCache.get(cacheKey);
  if (cachedUntil !== undefined && cachedUntil > Date.now()) return "ok";

  try {
    const res = await fetch(`${trimTrailingSlash(options.gatewayUrl)}/api/v1/auth/merchant/verify`, {
      method: "POST",
      redirect: "manual",
      headers: {
        Accept: "application/json",
        "Content-Type": "application/json",
        "X-NexusChain-ApiKey": apiKey,
      },
      body: JSON.stringify({ apiSecret }),
      signal: AbortSignal.timeout(VERIFY_TIMEOUT_MS),
    });
    if (res.status === 204 || res.ok) {
      if (verifiedCredentialCache.size >= VERIFY_CACHE_MAX) verifiedCredentialCache.clear();
      verifiedCredentialCache.set(cacheKey, Date.now() + VERIFY_CACHE_TTL_MS);
      return "ok";
    }
    if (res.status === 401 || res.status === 403) return "invalid";
    return "unavailable";
  } catch {
    return "unavailable";
  }
}

/** Gateway canonical v2 — mirrors RequestSignatureInterceptor.canonicalV2. */
export function canonicalV2(
  timestamp: string,
  nonce: string,
  method: string,
  path: string,
  body: string,
): string {
  const field = (value: string): string => `${Buffer.byteLength(value, "utf8")}:${value}|`;
  return "NXC2|" + field(timestamp) + field(nonce) + field(method) + field(path) + field(body);
}

function signGatewayRead(
  signingSecret: string,
  method: string,
  path: string,
  body: string,
): Record<string, string> {
  const timestamp = Date.now().toString();
  const nonce = randomBytes(16).toString("hex");
  const canonical = canonicalV2(timestamp, nonce, method, path, body);
  const signature = "v2:" + createHmac("sha256", signingSecret).update(canonical).digest("hex");
  return {
    "X-NexusChain-Timestamp": timestamp,
    "X-NexusChain-Nonce": nonce,
    "X-NexusChain-Signature": signature,
  };
}

function parseUpstreamBody(text: string): unknown {
  try {
    return text ? JSON.parse(text) : null;
  } catch {
    return text;
  }
}

/**
 * Allowlisted, read-only gateway proxy. `gatewayPath` must be a fixed route
 * selected by the BFF (never derived from a browser-supplied URL).
 */
export async function proxyGatewayGet(
  req: Request,
  res: Response,
  gatewayPath: string,
  options: GatewayProxyOptions,
): Promise<void> {
  if (!options.signingSecret) {
    res.status(503).json({ error: "gateway request signing is not configured" });
    return;
  }
  const apiKey = headerValue(req, "x-nexuschain-apikey");
  const apiSecret = headerValue(req, "x-nexuschain-apisecret");
  if (!apiKey || !apiSecret) {
    res.status(401).json({ error: "Missing merchant API credentials" });
    return;
  }

  const credentialResult = await verifyMerchantCredentials(options, apiKey, apiSecret);
  if (credentialResult !== "ok") {
    if (credentialResult === "invalid") {
      res.status(401).json({ error: "Invalid merchant API credentials" });
    } else {
      res.status(502).json({ error: "Gateway credential verification unavailable" });
    }
    return;
  }

  const queryIndex = req.originalUrl.indexOf("?");
  const search = queryIndex >= 0 ? req.originalUrl.slice(queryIndex) : "";
  const signedHeaders = signGatewayRead(options.signingSecret, "GET", gatewayPath, "");
  const headers: Record<string, string> = {
    Accept: "application/json",
    "X-NexusChain-ApiKey": apiKey,
    ...signedHeaders,
  };
  if (headerValue(req, "x-nexuschain-api-version")) {
    headers["X-NexusChain-API-Version"] = headerValue(req, "x-nexuschain-api-version");
  }

  try {
    const upstream = await fetch(`${trimTrailingSlash(options.gatewayUrl)}${gatewayPath}${search}`, {
      method: "GET",
      headers,
      redirect: "manual",
      signal: AbortSignal.timeout(options.timeoutMs ?? DEFAULT_TIMEOUT_MS),
    });
    const text = await upstream.text();
    if (!upstream.ok) {
      // Preserve the gateway's {code,message} envelope so the UI can show the
      // real reason (e.g. 40101 invalid key / 40107 signature mismatch).
      res.status(upstream.status).json(parseUpstreamBody(text));
      return;
    }
    res.status(upstream.status).json(parseUpstreamBody(text));
  } catch {
    res.status(502).json({ error: "Gateway unavailable" });
  }
}

/**
 * Forward the allowlisted wallet-service paths through the fixed upstream.
 * The browser-supplied Authorization header is passed through unchanged.
 */
export async function proxyWallet(
  req: Request,
  res: Response,
  options: WalletProxyOptions,
): Promise<void> {
  const original = req.originalUrl;
  const pathWithQuery = original.startsWith("/api/wallet")
    ? original.slice("/api/wallet".length)
    : "";
  const path = pathWithQuery.split("?")[0] ?? "";
  if (!path.startsWith("/api/v1/wallet/") || path.includes("..") || /%2e/i.test(path)) {
    res.status(404).json({ error: "Wallet endpoint not found" });
    return;
  }
  const authorization = headerValue(req, "authorization");
  if (!authorization.startsWith("Bearer ")) {
    res.status(401).json({ error: "Missing wallet operator JWT" });
    return;
  }
  if (req.method !== "GET" && req.method !== "POST") {
    res.status(405).json({ error: "Method not allowed" });
    return;
  }

  const queryIndex = original.indexOf("?");
  const search = queryIndex >= 0 ? original.slice(queryIndex) : "";
  const hasBody = req.body !== undefined && req.body !== null &&
    !(typeof req.body === "object" && Object.keys(req.body as object).length === 0);
  const body = hasBody ? JSON.stringify(req.body) : undefined;
  const headers: Record<string, string> = {
    Accept: "application/json",
    Authorization: authorization,
  };
  if (body !== undefined) headers["Content-Type"] = "application/json";

  try {
    const upstream = await fetch(`${trimTrailingSlash(options.walletUrl)}${path}${search}`, {
      method: req.method,
      headers,
      body,
      redirect: "manual",
      signal: AbortSignal.timeout(options.timeoutMs ?? DEFAULT_TIMEOUT_MS),
    });
    const text = await upstream.text();
    res.status(upstream.status).json(parseUpstreamBody(text));
  } catch {
    res.status(502).json({ error: "Wallet service unavailable" });
  }
}
