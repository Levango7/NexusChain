/**
 * Same-origin merchant/operator console proxies.
 *
 * The browser never holds the gateway's server-side request-signing key.
 * The BFF verifies the merchant API key + secret pair against the gateway,
 * then signs the allowlisted read request with NEXUS_REQUEST_SIGNING_SECRET.
 *
 * Merchant credentials are exchanged once at POST /api/merchant/session and
 * carried in an AES-256-GCM encrypted HttpOnly cookie (stateless, multi-replica
 * safe). Legacy per-request headers remain accepted for API/test compatibility.
 *
 * Wallet traffic is deliberately NOT handled here: it goes through
 * walletProxy.ts, which enforces the read-only allowlist and injects the
 * operator JWT server-side (see the FE-017 notes there).
 */
import { createCipheriv, createDecipheriv, createHash, createHmac, randomBytes } from "node:crypto";
import type { Express, Request, Response } from "express";

export interface GatewayProxyOptions {
  gatewayUrl: string;
  signingSecret: string;
  timeoutMs?: number;
}

export const MERCHANT_SESSION_COOKIE = "nx_merchant_session";
export const MERCHANT_SESSION_TTL_MS = 30 * 60 * 1000;
const MERCHANT_SESSION_VERSION = 1;

export interface MerchantSessionPayload {
  apiKey: string;
  apiSecret: string;
  expiresAt: number;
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

export async function verifyMerchantCredentials(
  options: GatewayProxyOptions,
  apiKey: string,
  apiSecret: string,
): Promise<"ok" | "invalid" | "unavailable"> {
  const cacheKey = credentialCacheKey(apiKey, apiSecret);
  const cachedUntil = verifiedCredentialCache.get(cacheKey);
  if (cachedUntil !== undefined && cachedUntil > Date.now()) return "ok";

  try {
    const res = await fetch(
      `${trimTrailingSlash(options.gatewayUrl)}/api/v1/auth/merchant/verify`,
      {
        method: "POST",
        redirect: "manual",
        headers: {
          Accept: "application/json",
          "Content-Type": "application/json",
          "X-NexusChain-ApiKey": apiKey,
        },
        body: JSON.stringify({ apiSecret }),
        signal: AbortSignal.timeout(VERIFY_TIMEOUT_MS),
      },
    );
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

function merchantSessionKey(signingSecret: string): Buffer {
  return createHash("sha256").update("nexus-merchant-session-v1:").update(signingSecret).digest();
}

/**
 * 把商户凭证密封进 HttpOnly cookie 的 token（AES-256-GCM）。
 * 密钥由 BFF 已有的 NEXUS_REQUEST_SIGNING_SECRET 派生 ⇒ 多副本共享、无需新增 secret。
 */
export function sealMerchantSession(
  apiKey: string,
  apiSecret: string,
  signingSecret: string,
  now = Date.now(),
): { token: string; expiresAt: number } {
  const expiresAt = now + MERCHANT_SESSION_TTL_MS;
  const payload = JSON.stringify({
    v: MERCHANT_SESSION_VERSION,
    apiKey,
    apiSecret,
    expiresAt,
  });
  const iv = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", merchantSessionKey(signingSecret), iv);
  const encrypted = Buffer.concat([cipher.update(payload, "utf8"), cipher.final()]);
  const tag = cipher.getAuthTag();
  return {
    token: [
      iv.toString("base64url"),
      tag.toString("base64url"),
      encrypted.toString("base64url"),
    ].join("."),
    expiresAt,
  };
}

/** 校验并解封会话 token；无效、过期或密钥不匹配一律返回 null。 */
export function openMerchantSessionToken(
  token: string,
  signingSecret: string,
  now = Date.now(),
): MerchantSessionPayload | null {
  if (!token || !signingSecret) return null;
  try {
    const parts = token.split(".");
    if (parts.length !== 3) return null;
    const iv = Buffer.from(parts[0], "base64url");
    const tag = Buffer.from(parts[1], "base64url");
    const data = Buffer.from(parts[2], "base64url");
    if (iv.length !== 12 || tag.length !== 16) return null;
    const decipher = createDecipheriv("aes-256-gcm", merchantSessionKey(signingSecret), iv);
    decipher.setAuthTag(tag);
    const plain = Buffer.concat([decipher.update(data), decipher.final()]).toString("utf8");
    const parsed = JSON.parse(plain) as {
      v?: unknown;
      apiKey?: unknown;
      apiSecret?: unknown;
      expiresAt?: unknown;
    };
    if (
      parsed.v !== MERCHANT_SESSION_VERSION ||
      typeof parsed.apiKey !== "string" ||
      typeof parsed.apiSecret !== "string" ||
      typeof parsed.expiresAt !== "number" ||
      parsed.expiresAt <= now
    ) {
      return null;
    }
    return { apiKey: parsed.apiKey, apiSecret: parsed.apiSecret, expiresAt: parsed.expiresAt };
  } catch {
    return null;
  }
}

export function readCookie(cookieHeader: string | undefined, name: string): string {
  if (!cookieHeader) return "";
  for (const part of cookieHeader.split(";")) {
    const index = part.indexOf("=");
    if (index < 0) continue;
    if (part.slice(0, index).trim() !== name) continue;
    const raw = part.slice(index + 1).trim();
    try {
      return decodeURIComponent(raw);
    } catch {
      return raw;
    }
  }
  return "";
}

export function merchantSessionFromRequest(
  req: Pick<Request, "headers">,
  signingSecret: string,
  now = Date.now(),
): MerchantSessionPayload | null {
  const header = req.headers.cookie;
  const cookieHeader = Array.isArray(header) ? header.join("; ") : header;
  const token = readCookie(cookieHeader, MERCHANT_SESSION_COOKIE);
  if (!token) return null;
  return openMerchantSessionToken(token, signingSecret, now);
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
  const session = merchantSessionFromRequest(req, options.signingSecret);
  let apiKey = session?.apiKey ?? "";
  let apiSecret = session?.apiSecret ?? "";
  if (!session) {
    apiKey = headerValue(req, "x-nexuschain-apikey");
    apiSecret = headerValue(req, "x-nexuschain-apisecret");
    const rawCookie = req.headers.cookie;
    const hasSessionCookie = Boolean(
      readCookie(
        Array.isArray(rawCookie) ? rawCookie.join("; ") : rawCookie,
        MERCHANT_SESSION_COOKIE,
      ),
    );
    if (!apiKey || !apiSecret) {
      res.status(401).json({
        error: hasSessionCookie
          ? "Merchant session expired or invalid"
          : "Missing merchant API credentials",
      });
      return;
    }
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
    const upstream = await fetch(
      `${trimTrailingSlash(options.gatewayUrl)}${gatewayPath}${search}`,
      {
        method: "GET",
        headers,
        redirect: "manual",
        signal: AbortSignal.timeout(options.timeoutMs ?? DEFAULT_TIMEOUT_MS),
      },
    );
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

function isSecureRequest(req: Request): boolean {
  const raw = req.headers["x-forwarded-proto"];
  const proto = Array.isArray(raw) ? raw[0] : raw;
  return (
    req.secure ||
    (typeof proto === "string" && proto.split(",")[0].trim().toLowerCase() === "https") ||
    process.env.COOKIE_SECURE === "true"
  );
}

/**
 * 注册商户 BFF 会话端点（无状态 HttpOnly cookie）。
 *
 * - POST /api/merchant/session：校验凭证 → 密封进 AES-256-GCM cookie，不在响应中回显 secret；
 * - GET  /api/merchant/session：供前端刷新时确认会话是否仍有效（只回 apiKey/expiresAt）；
 * - DELETE /api/merchant/session：清除 cookie（无服务端会话表，退出即弃 token）。
 *
 * 多副本部署安全：cookie 自包含且用同一 NEXUS_REQUEST_SIGNING_SECRET 派生密钥，无需共享会话存储。
 */
export function registerMerchantSessionRoutes(app: Express, options: GatewayProxyOptions): void {
  app.post("/api/merchant/session", async (req: Request, res: Response) => {
    res.set("Cache-Control", "no-store");
    if (!options.signingSecret) {
      res.status(503).json({ error: "gateway request signing is not configured" });
      return;
    }
    const body = req.body as { apiKey?: unknown; apiSecret?: unknown } | undefined;
    const apiKey = typeof body?.apiKey === "string" ? body.apiKey.trim() : "";
    const apiSecret = typeof body?.apiSecret === "string" ? body.apiSecret : "";
    if (!apiKey || !apiSecret) {
      res.status(400).json({ error: "Missing merchant API credentials" });
      return;
    }
    if (apiKey.length > 256 || apiSecret.length > 1024) {
      res.status(400).json({ error: "Merchant credentials too long" });
      return;
    }
    const result = await verifyMerchantCredentials(options, apiKey, apiSecret);
    if (result === "invalid") {
      res.status(401).json({ error: "Invalid merchant API credentials" });
      return;
    }
    if (result !== "ok") {
      res.status(502).json({ error: "Gateway credential verification unavailable" });
      return;
    }
    const { token, expiresAt } = sealMerchantSession(apiKey, apiSecret, options.signingSecret);
    res.cookie(MERCHANT_SESSION_COOKIE, token, {
      httpOnly: true,
      sameSite: "strict",
      secure: isSecureRequest(req),
      path: "/api/merchant",
      maxAge: MERCHANT_SESSION_TTL_MS,
    });
    res.status(201).json({ apiKey, expiresAt });
  });

  app.get("/api/merchant/session", (req: Request, res: Response) => {
    res.set("Cache-Control", "no-store");
    const session = merchantSessionFromRequest(req, options.signingSecret);
    if (!session) {
      res.status(401).json({ error: "Merchant session required" });
      return;
    }
    res.json({ apiKey: session.apiKey, expiresAt: session.expiresAt });
  });

  app.delete("/api/merchant/session", (req: Request, res: Response) => {
    res.clearCookie(MERCHANT_SESSION_COOKIE, {
      httpOnly: true,
      sameSite: "strict",
      secure: isSecureRequest(req),
      path: "/api/merchant",
    });
    res.status(204).end();
  });
}
