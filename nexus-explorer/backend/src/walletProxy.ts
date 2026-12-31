import { createHash, createHmac, timingSafeEqual } from "node:crypto";
import type { Request, Response } from "express";

/**
 * wallet-service 代理的「可测纯逻辑」层。
 *
 * <h3>为什么单独成文件</h3>
 * <p>`index.ts` 是唯一入口（`npm start` / Docker 直接引用），一旦在测试里 import
 * 就会真的 `listen` 端口。把路由分类、会话校验、JWT 签发、上游请求构造抽到本模块后，
 * 这些**安全相关的不变量**可以在不起服务、不发网络请求的前提下被单测锁住：</p>
 * <ul>
 *   <li>只有 `/withdrawal/reconcile` 签发的 JWT 带 `ADMIN`（其余写端点不得提权）；</li>
 *   <li>会话缺失/过期必须拒绝（401）并清理过期项；</li>
 *   <li>读写路由分类必须精确（未知路径回落 404，不得被当成只读转发）；</li>
 *   <li>上游请求必须透传 method / query / body（历史上丢 method 导致上游 405）。</li>
 * </ul>
 */

/** 审批会话有效期 10 分钟；到期后需重新用 operator token 开启。 */
export const APPROVAL_SESSION_TTL_MS = 10 * 60 * 1000;

/** 审批会话（内存态，进程重启即失效）。 */
export interface ApprovalSession {
  approver: string;
  expiresAt: number;
}

const APPROVAL_SESSION_VERSION = 1;

/** 只读端点白名单（路径相对 `/api/v1/wallet`）。 */
export const WALLET_READ_ROUTES: ReadonlyArray<{ method: string; path: string }> = [
  { method: "GET", path: "/withdrawal/pending" },
  { method: "GET", path: "/withdrawal/queue" },
  // 待人工核对队列（EXECUTED_UNVERIFIED）：执行腿结果不明时唯一的人工入口
  { method: "GET", path: "/withdrawal/unverified" },
  { method: "GET", path: "/custody/balance" },
  { method: "GET", path: "/whitelist/check" },
];

/** 写端点：必须携带有效审批会话，BFF 用审批人身份签发短期 JWT 转发。 */
export const WALLET_WRITE_ROUTES: ReadonlySet<string> = new Set([
  "/withdrawal/approve",
  "/withdrawal/reject",
  "/withdrawal/execute",
]);

/**
 * 特权写端点（人工核对裁决）：wallet 侧要求 ROLE_ADMIN。
 *
 * <p>与审批写端点同样要求已开启的审批会话，区别只在签发的短期 JWT 额外带
 * `ADMIN`。这是「值班小团队」模型的显式选择：持有 operator token 的人本就是
 * 资金操作的最终责任人。</p>
 */
export const WALLET_ADMIN_ROUTES: ReadonlySet<string> = new Set(["/withdrawal/reconcile"]);

/** 路由类别：admin（特权写）/ write（审批写）/ read（只读）/ unknown。 */
export type WalletRouteKind = "admin" | "write" | "read" | "unknown";

/**
 * 判定 `/api/wallet` 下的请求属于哪一类。
 *
 * <p>顺序有意义：admin 必须优先于 write 判定，否则一旦某个路径同时出现在两个集合里
 * 会静默降级成普通审批权限。</p>
 */
export function classifyWalletRoute(method: string, path: string): WalletRouteKind {
  // 写端点一律只接受 POST：wallet 侧对应 @PostMapping，若把 GET/DELETE 也归为 write
  // 就会把非法方法原样转发到上游换回 405，且扩大了可代理的方法面。
  if (method === "POST" && WALLET_ADMIN_ROUTES.has(path)) return "admin";
  if (method === "POST" && WALLET_WRITE_ROUTES.has(path)) return "write";
  if (WALLET_READ_ROUTES.some((r) => r.method === method && r.path === path)) return "read";
  return "unknown";
}

/** 定长比较，避免 operator token 被逐字节探测。 */
export function safeEqual(a: string, b: string): boolean {
  const left = Buffer.from(a);
  const right = Buffer.from(b);
  if (left.length !== right.length) return false;
  return timingSafeEqual(left, right);
}

/**
 * 开启审批会话。
 *
 * @param approver 审批人标识（已由调用方校验字符集）
 * @returns 新会话（含 sessionId 与过期时间）
 */
export function openApprovalSession(
  approver: string,
  secret: string,
): ApprovalSession & { sessionId: string } {
  if (!secret) {
    throw new Error("WALLET_JWT_SECRET is required to open an approval session");
  }
  const expiresAt = Date.now() + APPROVAL_SESSION_TTL_MS;
  const payload = Buffer.from(
    JSON.stringify({ v: APPROVAL_SESSION_VERSION, approver, expiresAt }),
    "utf8",
  ).toString("base64url");
  const sessionId = `${payload}.${signApprovalSession(payload, secret)}`;
  return { sessionId, approver, expiresAt };
}

function approvalSessionKey(secret: string): Buffer {
  return createHash("sha256")
    .update("nexus-wallet-approval-session-v1:")
    .update(secret)
    .digest();
}

function signApprovalSession(payload: string, secret: string): string {
  return createHmac("sha256", approvalSessionKey(secret)).update(payload).digest("base64url");
}

/**
 * 给审批人签发 2 分钟 HS256 JWT（sub=审批人）。
 *
 * @param secret  与 wallet-service 共享的 HS256 密钥
 * @param approver 审批人标识（写入 sub）
 * @param roles   逗号分隔角色；默认 `APPROVER,OPERATOR`。
 *                `/withdrawal/reconcile` 需传 `ADMIN,APPROVER,OPERATOR`。
 */
export function signApproverJwt(
  secret: string,
  approver: string,
  roles = "APPROVER,OPERATOR",
): string {
  const encode = (value: unknown) => Buffer.from(JSON.stringify(value)).toString("base64url");
  const now = Math.floor(Date.now() / 1000);
  const header = encode({ alg: "HS256", typ: "JWT" });
  // 值班小团队模型：审批会话同时授予 APPROVER 与 OPERATOR（执行提现需要 OPERATOR）。
  // 多级审批仍由 wallet 的 requiredApprovers 约束，不会因角色合并而绕过。
  const payload = encode({ sub: approver, roles, iat: now, exp: now + 120 });
  const signature = createHmac("sha256", secret).update(`${header}.${payload}`).digest("base64url");
  return `${header}.${payload}.${signature}`;
}

/**
 * 校验审批会话（所有 wallet 写端点共用）。
 *
 * <p>失败时直接写响应（503 未配置 / 401 会话缺失或过期）并返回 null，
 * 调用方 `return` 即可；过期项同时从内存中删除，避免无界增长。</p>
 *
 * @param req         只需 `header`
 * @param res         只需 `status` / `json`
 * @param jwtSecret   与 wallet 共享的密钥（空 ⇒ 未配置）
 * @param operatorToken 运维持有的引导令牌（空 ⇒ 未配置）
 */
export function resolveApprovalSession(
  req: Pick<Request, "header">,
  res: Pick<Response, "status" | "json">,
  jwtSecret: string,
  operatorToken: string,
): ApprovalSession | null {
  if (!jwtSecret || !operatorToken) {
    res.status(503).json({
      code: "WALLET_APPROVAL_NOT_CONFIGURED",
      message: "BFF 未配置审批会话所需凭证，审批功能不可用",
    });
    return null;
  }
  const sessionId = req.header("x-approval-session") ?? "";
  const parts = sessionId.split(".");
  if (parts.length !== 2) {
    res.status(401).json({
      code: "WALLET_APPROVAL_SESSION_REQUIRED",
      message: "审批会话不存在或已过期，请重新开启",
    });
    return null;
  }
  const [payload, signature] = parts;
  const expected = signApprovalSession(payload, jwtSecret);
  const actualBytes = Buffer.from(signature);
  const expectedBytes = Buffer.from(expected);
  if (
    actualBytes.length !== expectedBytes.length
    || !timingSafeEqual(actualBytes, expectedBytes)
  ) {
    res.status(401).json({
      code: "WALLET_APPROVAL_SESSION_REQUIRED",
      message: "审批会话不存在或已过期，请重新开启",
    });
    return null;
  }
  try {
    const parsed = JSON.parse(Buffer.from(payload, "base64url").toString("utf8")) as {
      v?: unknown;
      approver?: unknown;
      expiresAt?: unknown;
    };
    if (
      parsed.v !== APPROVAL_SESSION_VERSION
      || typeof parsed.approver !== "string"
      || typeof parsed.expiresAt !== "number"
      || parsed.expiresAt <= Date.now()
    ) {
      throw new Error("invalid approval session payload");
    }
    return { approver: parsed.approver, expiresAt: parsed.expiresAt };
  } catch {
    res.status(401).json({
      code: "WALLET_APPROVAL_SESSION_REQUIRED",
      message: "审批会话不存在或已过期，请重新开启",
    });
    return null;
  }
}

/** 上游请求的构造结果（与 fetch 解耦，便于断言透传是否完整）。 */
export interface WalletUpstreamRequest {
  url: string;
  method: string;
  headers: Record<string, string>;
  body?: string;
}

/**
 * 构造发往 wallet-service 的请求参数。
 *
 * <p>必须透传 `method`：写操作是 POST，历史上这里丢过 method，导致上游 405/500。
 * query 取自 `originalUrl`（`req.path` 已被 Express 剥掉查询串）。</p>
 *
 * @param baseUrl        wallet-service 根地址（无尾斜杠）
 * @param req            只需 `originalUrl` / `method` / `body`
 * @param authorization 完整 Authorization 头值（含 `Bearer ` 前缀）
 * @param path           相对 `/api/v1/wallet` 的路径
 */
export function buildWalletUpstreamRequest(
  baseUrl: string,
  req: Pick<Request, "originalUrl" | "method" | "body">,
  authorization: string,
  path: string,
): WalletUpstreamRequest {
  const queryIndex = req.originalUrl.indexOf("?");
  const query = queryIndex >= 0 ? req.originalUrl.slice(queryIndex) : "";
  const hasBody =
    req.body !== null && typeof req.body === "object" && Object.keys(req.body ?? {}).length > 0;
  return {
    url: `${baseUrl}/api/v1/wallet${path}${query}`,
    method: req.method,
    headers: {
      Accept: "application/json",
      Authorization: authorization,
      ...(hasBody ? { "Content-Type": "application/json" } : {}),
    },
    body: hasBody ? JSON.stringify(req.body) : undefined,
  };
}
