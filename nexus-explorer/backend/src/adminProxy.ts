/**
 * ADMIN 人工打款台账 BFF 代理（same-origin）。
 *
 * <p>历史（2026-12-31 审计 P1）：前端 `ManualPayoutsPage` 直连 nexus-gateway 的
 * `/api/v1/auto-withdraw/manual-payouts*`（ADMIN JWT 存 sessionStorage、默认
 * gateway 地址 localhost:8080）——绕过同源 BFF，且 token 暴露给任何页面脚本。</p>
 *
 * <p>现状：JWT 只经 `POST /api/admin/manual-payouts/session` 一次性提交，由 BFF 以
 * AES-256-GCM 密封进 HttpOnly + SameSite=Strict cookie（密钥由
 * `NEXUS_REQUEST_SIGNING_SECRET` 派生，无新增 secret）；浏览器侧不再持久化 JWT。
 * 列表/核销请求走同源 `/api/admin/manual-payouts*`，BFF 从 cookie 解封 JWT 后
 * 加上 `Authorization: Bearer` 转发给 gateway（`NEXUS_GATEWAY_URL`）。</p>
 */
import { createCipheriv, createDecipheriv, createHash, randomBytes } from "node:crypto";
import type { Express, Request, Response } from "express";

export const MANUAL_PAYOUT_ADMIN_COOKIE = "nx_manual_payout_admin";
export const MANUAL_PAYOUT_ADMIN_TTL_MS = 30 * 60 * 1000;
const SESSION_VERSION = 1;
const DEFAULT_TIMEOUT_MS = 15_000;

export interface ManualPayoutAdminProxyOptions {
  gatewayUrl: string;
  /** 仅用于派生密封 cookie 的密钥（复用 NEXUS_REQUEST_SIGNING_SECRET）。 */
  signingSecret: string;
  timeoutMs?: number;
}

function sessionKey(signingSecret: string): Buffer {
  return createHash("sha256")
    .update("nexus-manual-payout-admin-session-v1:")
    .update(signingSecret)
    .digest();
}

export function sealManualPayoutAdminJwt(
  jwt: string,
  signingSecret: string,
  now = Date.now(),
): { token: string; expiresAt: number } {
  const expiresAt = now + MANUAL_PAYOUT_ADMIN_TTL_MS;
  const payload = JSON.stringify({ v: SESSION_VERSION, jwt, expiresAt });
  const iv = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", sessionKey(signingSecret), iv);
  const encrypted = Buffer.concat([cipher.update(payload, "utf8"), cipher.final()]);
  const tag = cipher.getAuthTag();
  return {
    token: [iv.toString("base64url"), tag.toString("base64url"), encrypted.toString("base64url")].join("."),
    expiresAt,
  };
}

export function openManualPayoutAdminToken(
  token: string,
  signingSecret: string,
  now = Date.now(),
): { jwt: string; expiresAt: number } | null {
  if (!token || !signingSecret) return null;
  try {
    const parts = token.split(".");
    if (parts.length !== 3) return null;
    const iv = Buffer.from(parts[0], "base64url");
    const tag = Buffer.from(parts[1], "base64url");
    const data = Buffer.from(parts[2], "base64url");
    if (iv.length !== 12 || tag.length !== 16) return null;
    const decipher = createDecipheriv("aes-256-gcm", sessionKey(signingSecret), iv);
    decipher.setAuthTag(tag);
    const plain = Buffer.concat([decipher.update(data), decipher.final()]).toString("utf8");
    const parsed = JSON.parse(plain) as { v?: unknown; jwt?: unknown; expiresAt?: unknown };
    if (
      parsed.v !== SESSION_VERSION ||
      typeof parsed.jwt !== "string" ||
      !parsed.jwt.trim() ||
      typeof parsed.expiresAt !== "number" ||
      parsed.expiresAt <= now
    ) {
      return null;
    }
    return { jwt: parsed.jwt, expiresAt: parsed.expiresAt };
  } catch {
    return null;
  }
}

function readCookie(cookieHeader: string | undefined, name: string): string {
  if (!cookieHeader) return "";
  for (const part of cookieHeader.split(";")) {
    const index = part.indexOf("=");
    if (index < 0) continue;
    if (part.slice(0, index).trim() !== name) continue;
    return decodeURIComponent(part.slice(index + 1).trim());
  }
  return "";
}

function sessionFromRequest(
  req: Pick<Request, "headers">,
  signingSecret: string,
): { jwt: string; expiresAt: number } | null {
  const header = req.headers.cookie;
  const cookieHeader = Array.isArray(header) ? header.join("; ") : header;
  const token = readCookie(cookieHeader, MANUAL_PAYOUT_ADMIN_COOKIE);
  if (!token) return null;
  return openManualPayoutAdminToken(token, signingSecret);
}

function cookieNameValue(token: string, maxAgeSeconds: number): string {
  return `${MANUAL_PAYOUT_ADMIN_COOKIE}=${encodeURIComponent(token)}; Path=/api/admin; HttpOnly; SameSite=Strict; Max-Age=${maxAgeSeconds}`;
}

/**
 * 注册 `/api/admin/manual-payouts*` 路由。必须在 `app.use(express.json())` 之后调用。
 */
export function registerManualPayoutAdminRoutes(
  app: Express,
  options: ManualPayoutAdminProxyOptions,
): void {
  const gatewayUrl = options.gatewayUrl.replace(/\/+$/, "");
  const timeoutMs = options.timeoutMs ?? DEFAULT_TIMEOUT_MS;
  const secret = options.signingSecret;

  app.post("/api/admin/manual-payouts/session", (req: Request, res: Response) => {
    if (!secret) {
      res.status(503).json({ code: "ADMIN_PROXY_NOT_CONFIGURED", message: "BFF 未配置签名密钥" });
      return;
    }
    const raw = (req.body as { jwt?: unknown } | undefined)?.jwt;
    const jwt = typeof raw === "string" ? raw.trim() : "";
    if (!jwt) {
      res.status(400).json({ code: "INVALID_PARAMETER", message: "jwt 必填" });
      return;
    }
    const { token, expiresAt } = sealManualPayoutAdminJwt(jwt, secret);
    res.setHeader("Set-Cookie", cookieNameValue(token, Math.floor(MANUAL_PAYOUT_ADMIN_TTL_MS / 1000)));
    res.json({ ok: true, expiresAt });
  });

  app.delete("/api/admin/manual-payouts/session", (_req: Request, res: Response) => {
    res.setHeader(
      "Set-Cookie",
      `${MANUAL_PAYOUT_ADMIN_COOKIE}=; Path=/api/admin; HttpOnly; SameSite=Strict; Max-Age=0`,
    );
    res.status(204).end();
  });

  app.get("/api/admin/manual-payouts/session", (req: Request, res: Response) => {
    const session = secret ? sessionFromRequest(req, secret) : null;
    res.json({ configured: session !== null });
  });

  async function forward(
    req: Request,
    res: Response,
    path: string,
    method: "GET" | "POST",
    body?: string,
  ): Promise<void> {
    if (!secret) {
      res.status(503).json({ code: "ADMIN_PROXY_NOT_CONFIGURED", message: "BFF 未配置签名密钥" });
      return;
    }
    const session = sessionFromRequest(req, secret);
    if (!session) {
      res
        .status(401)
        .json({ code: "ADMIN_SESSION_REQUIRED", message: "未建立管理员会话或会话已过期" });
      return;
    }
    const headers: Record<string, string> = {
      Accept: "application/json",
      Authorization: `Bearer ${session.jwt}`,
    };
    if (body !== undefined) headers["Content-Type"] = "application/json";
    try {
      const upstream = await fetch(`${gatewayUrl}${path}`, {
        method,
        headers,
        body,
        signal: AbortSignal.timeout(timeoutMs),
      });
      const text = await upstream.text();
      res.status(upstream.status);
      res.type(upstream.headers.get("content-type") ?? "application/json");
      res.send(text);
    } catch (e) {
      res.status(502).json({
        code: "GATEWAY_UNAVAILABLE",
        message: e instanceof Error ? e.message : "gateway request failed",
      });
    }
  }

  app.get("/api/admin/manual-payouts", (req: Request, res: Response) => {
    const status = typeof req.query.status === "string" && req.query.status ? req.query.status : "ALL";
    void forward(req, res, `/api/v1/auto-withdraw/manual-payouts?status=${encodeURIComponent(status)}`, "GET");
  });

  app.post("/api/admin/manual-payouts/:reference/confirm", (req: Request, res: Response) => {
    const reference = encodeURIComponent(String(req.params.reference ?? ""));
    void forward(
      req,
      res,
      `/api/v1/auto-withdraw/manual-payouts/${reference}/confirm`,
      "POST",
      JSON.stringify(req.body ?? {}),
    );
  });
}
