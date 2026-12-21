/**
 * nexus-gateway 人工打款台账客户端（ADMIN）。
 *
 * <p>与 `api/wallet.ts` 不同：这些端点在 nexus-gateway（`/api/v1/auto-withdraw/manual-payouts`），
 * 使用管理员 JWT（Authorization: Bearer，角色 ADMIN）；JWT 只存 sessionStorage。</p>
 */

const GATEWAY_ADMIN_BASE_STORAGE_KEY = "nexus.gatewayAdmin.baseUrl";
const GATEWAY_ADMIN_JWT_STORAGE_KEY = "nexus.gatewayAdmin.jwt";

/** 默认 gateway 地址（与 docker-compose / 本地开发约定一致）。 */
export const DEFAULT_GATEWAY_ADMIN_BASE =
  import.meta.env.VITE_GATEWAY_BASE ?? "http://localhost:8080";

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

function safeGet(storage: Storage | null, key: string): string {
  try {
    return storage?.getItem(key) ?? "";
  } catch {
    return "";
  }
}

function safeSet(storage: Storage | null, key: string, value: string): void {
  try {
    if (value) storage?.setItem(key, value);
    else storage?.removeItem(key);
  } catch {
    /* sessionStorage 不可用——降级为仅内存态 */
  }
}

export function loadGatewayAdminConnection(): GatewayAdminConnection {
  const session = typeof window === "undefined" ? null : window.sessionStorage;
  return {
    baseUrl: safeGet(session, GATEWAY_ADMIN_BASE_STORAGE_KEY) || DEFAULT_GATEWAY_ADMIN_BASE,
    jwt: safeGet(session, GATEWAY_ADMIN_JWT_STORAGE_KEY),
  };
}

export function saveGatewayAdminConnection(conn: GatewayAdminConnection): void {
  const session = typeof window === "undefined" ? null : window.sessionStorage;
  safeSet(session, GATEWAY_ADMIN_BASE_STORAGE_KEY, conn.baseUrl.trim());
  safeSet(session, GATEWAY_ADMIN_JWT_STORAGE_KEY, conn.jwt.trim());
}

export function isGatewayAdminConfigured(conn: GatewayAdminConnection): boolean {
  return conn.jwt.trim().length > 0;
}

async function gatewayAdminRequest<T>(
  conn: GatewayAdminConnection,
  path: string,
  init: { method?: string; body?: unknown; signal?: AbortSignal } = {},
): Promise<T> {
  const { method = "GET", body, signal } = init;
  if (!conn.jwt.trim()) {
    throw new ManualPayoutApiError(401, "Missing gateway admin JWT");
  }
  const base = conn.baseUrl.replace(/\/+$/, "");
  const headers: Record<string, string> = {
    Accept: "application/json",
    Authorization: `Bearer ${conn.jwt.trim()}`,
  };
  let payload: string | undefined;
  if (body !== undefined) {
    headers["Content-Type"] = "application/json";
    payload = JSON.stringify(body);
  }
  const res = await fetch(`${base}${path}`, {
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
  conn: GatewayAdminConnection,
  status: ManualPayoutStatus = "ALL",
  signal?: AbortSignal,
): Promise<ManualPayoutListDto> {
  return gatewayAdminRequest<ManualPayoutListDto>(
    conn,
    `/api/v1/auto-withdraw/manual-payouts?status=${encodeURIComponent(status)}`,
    { signal },
  );
}

export function confirmManualPayout(
  conn: GatewayAdminConnection,
  reference: string,
  bankRef: string,
): Promise<ManualPayoutTaskDto> {
  return gatewayAdminRequest<ManualPayoutTaskDto>(
    conn,
    `/api/v1/auto-withdraw/manual-payouts/${encodeURIComponent(reference)}/confirm`,
    { method: "POST", body: { bankRef } },
  );
}
