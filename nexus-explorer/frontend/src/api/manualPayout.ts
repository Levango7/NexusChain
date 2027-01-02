/**
 * nexus-gateway 人工打款台账客户端（ADMIN）——同源 BFF 代理。
 *
 * <p>2027-01-02 安全收口（审计 P1）：此前直连 nexus-gateway 的
 * `/api/v1/auto-withdraw/manual-payouts*`，ADMIN JWT 存 sessionStorage、默认地址
 * localhost:8080。现在改走同源 `/api/admin/manual-payouts*`：JWT 通过
 * `POST /api/admin/manual-payouts/session` 一次性交给 BFF，由 BFF 密封进
 * HttpOnly + SameSite=Strict cookie 并代为加 Authorization 头转发；浏览器
 * 不再持久化 JWT，也不在页面脚本里持有它。</p>
 */

/** 兼容旧引用：连接表单的占位符（实际 gateway 地址由 BFF 的 NEXUS_GATEWAY_URL 决定）。 */
export const DEFAULT_GATEWAY_ADMIN_BASE = "http://gateway.bff.invalid";

export type ManualPayoutStatus = "PENDING" | "SETTLED" | "ALL";

export interface ManualPayoutTaskDto {
  reference: string;
  ticket: string;
  merchantId: number;
  accountType: string;
  accountNoMasked: string;
  accountName: string;
  amount: string | number;
  status: "PENDING" | "SETTLED";
  bankRef: string | null;
  settledBy: string | null;
  createdAt: string | null;
  settledAt: string | null;
}

export interface ManualPayoutListDto {
  status: ManualPayoutStatus;
  count: number;
  tasks: ManualPayoutTaskDto[];
}

export class ManualPayoutApiError extends Error {
  readonly status: number;

  constructor(status: number, message: string) {
    super(message);
    this.name = "ManualPayoutApiError";
    this.status = status;
  }
}

export interface GatewayAdminConnection {
  baseUrl: string;
  jwt: string;
}

/**
 * 页面初始态：不再从存储读取 JWT（刷新后重新粘贴一次，换取"不落盘"）。
 */
export function loadGatewayAdminConnection(): GatewayAdminConnection {
  return { baseUrl: DEFAULT_GATEWAY_ADMIN_BASE, jwt: "" };
}

/**
 * 建立/清除 ADMIN 会话：JWT 交给 BFF 密封进 HttpOnly cookie，浏览器不留存。
 * 空 jwt 表示断开连接（DELETE session）。
 */
export async function saveGatewayAdminConnection(conn: GatewayAdminConnection): Promise<void> {
  const jwt = conn.jwt.trim();
  if (!jwt) {
    await fetch("/api/admin/manual-payouts/session", { method: "DELETE" });
    return;
  }
  const res = await fetch("/api/admin/manual-payouts/session", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ jwt }),
  });
  if (!res.ok) {
    let message = `Request failed: ${res.status} ${res.statusText}`;
    try {
      const err = (await res.json()) as { code?: string; message?: string };
      if (err && typeof err.message === "string") message = err.message;
    } catch {
      /* 保留默认文案 */
    }
    throw new ManualPayoutApiError(res.status, message);
  }
}

export function isGatewayAdminConfigured(conn: GatewayAdminConnection): boolean {
  return conn.jwt.trim().length > 0;
}

async function gatewayAdminRequest<T>(
  path: string,
  init: { method?: string; body?: unknown; signal?: AbortSignal } = {},
): Promise<T> {
  const { method = "GET", body, signal } = init;
  const headers: Record<string, string> = { Accept: "application/json" };
  let payload: string | undefined;
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
    payload = JSON.stringify(body);
  }
  const res = await fetch(path, {
    method,
    headers,
    body: payload,
    signal: signal ?? AbortSignal.timeout(30_000),
  });
  if (!res.ok) {
    let message = `Request failed: ${res.status} ${res.statusText}`;
    try {
      const err = (await res.json()) as { code?: string; message?: string };
      if (err && typeof err.message === "string") message = err.message;
    } catch {
      /* 保留默认文案 */
    }
    throw new ManualPayoutApiError(res.status, message);
  }
  if (res.status === 204) return undefined as unknown as T;
  const text = await res.text();
  if (!text) return undefined as unknown as T;
  return JSON.parse(text) as T;
}

export function listManualPayouts(
  _conn: GatewayAdminConnection,
  status: ManualPayoutStatus = "ALL",
  signal?: AbortSignal,
): Promise<ManualPayoutListDto> {
  // 同源 BFF（/api/admin/...）用 cookie 会话校验；conn 仅保留签名兼容。
  return gatewayAdminRequest<ManualPayoutListDto>(
    `/api/admin/manual-payouts?status=${encodeURIComponent(status)}`,
    { signal },
  );
}

export function confirmManualPayout(
  _conn: GatewayAdminConnection,
  reference: string,
  bankRef: string,
): Promise<ManualPayoutTaskDto> {
  return gatewayAdminRequest<ManualPayoutTaskDto>(
    `/api/admin/manual-payouts/${encodeURIComponent(reference)}/confirm`,
    { method: "POST", body: { bankRef } },
  );
}
