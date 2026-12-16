/**
 * 托管钱包（wallet-service）客户端 —— 只读，经 Explorer BFF 同源代理。
 *
 * <h3>安全边界（FE-017）</h3>
 * <ul>
 *   <li>浏览器<b>不再直连</b> wallet-service（8083），也不再持有/手填 JWT；</li>
 *   <li>统一请求同源 <code>/api/wallet/*</code>，JWT 由 BFF 服务端注入
 *       （<code>WALLET_SERVICE_JWT</code>），不会出现在表单、sessionStorage 或 localStorage；</li>
 *   <li>BFF 仅放行只读端点（待办队列 / 托管余额 / 白名单查询）；
 *       批准、拒绝、执行属于写操作，需要可审计的<b>真实审批人身份</b>，
 *       在统一登录（BE-016）落地前由 BFF 返回 403
 *       <code>WALLET_APPROVAL_REQUIRES_USER_IDENTITY</code>。</li>
 * </ul>
 *
 * 该取舍是刻意的：让网关或 BFF 以固定 APPROVER 身份代所有人批准，会让审批流形同虚设。
 */

/** 提现状态（与 SDK `WithdrawalRequest.WithdrawalStatus` 的 8 个值一致，2026-10-27 (c)-lite）。 */
export type WithdrawalStatus =
  | "PENDING"
  | "APPROVED"
  | "REJECTED"
  | "EXECUTING"
  | "EXECUTED"
  | "AWAITING_APPROVAL"
  | "EXECUTED_UNVERIFIED"
  | "FAILED";

/** 提现请求 DTO（对齐 `org.nexus.sdk.wallet.WithdrawalRequest`）。 */
export interface WithdrawalRequestDto {
  requestId: string;
  toAddress: string;
  amount: string | number;
  currency: string;
  status: WithdrawalStatus;
  approvers: string[];
  requiredApprovers: number | null;
  approvedCount: number;
  chainTxHash: string | null;
  rejectionReason: string | null;
  createdAt: string | null;
  executedAt: string | null;
}

/** 托管余额（`GET /custody/balance` 返回 `{hot, cold}`）。 */
export interface CustodyBalanceDto {
  hot?: unknown;
  cold?: unknown;
}

/** 白名单检查结果（`GET /whitelist/check`）。 */
export interface WhitelistCheckDto {
  address: string;
  whitelisted: boolean;
  firstTimeDelay: boolean;
}

/** wallet 调用错误：保留 HTTP 状态与后端错误码，便于区分 401/403/503。 */
export class WalletApiError extends Error {
  readonly status: number;
  /** BFF/wallet-service 返回的稳定错误码（如 WALLET_APPROVAL_REQUIRES_USER_IDENTITY）。 */
  readonly code: string | null;

  constructor(status: number, message: string, code: string | null = null) {
    super(message);
    this.name = "WalletApiError";
    this.status = status;
    this.code = code;
  }
}

/** BFF 代理前缀（同源，JWT 由服务端注入）。 */
const WALLET_PROXY_PREFIX = "/api/wallet";

/**
 * 调 BFF 的 wallet 代理。
 *
 * @param path  代理内路径（如 `/withdrawal/pending`）
 * @param init  额外 fetch 选项（method 等）
 * @throws {WalletApiError} 非 2xx；401 表示 BFF 未配置服务凭证，403 表示写操作未开放
 */
export async function walletRequest<T>(
  path: string,
  init: { method?: string; signal?: AbortSignal } = {},
): Promise<T> {
  const { method = "GET", signal } = init;
  const res = await fetch(`${WALLET_PROXY_PREFIX}${path}`, {
    method,
    headers: { Accept: "application/json" },
    // 与 gateway 客户端对齐的 30s 兜底；审批动作不应无限等待
    signal: signal ?? AbortSignal.timeout(30_000),
  });

  if (!res.ok) {
    let message = `Request failed: ${res.status} ${res.statusText}`;
    let code: string | null = null;
    try {
      const body = (await res.json()) as { message?: string; code?: string };
      if (body && typeof body.message === "string") message = body.message;
      if (body && typeof body.code === "string") code = body.code;
    } catch {
      /* 保留默认文案 */
    }
    throw new WalletApiError(res.status, message, code);
  }

  if (res.status === 204) return undefined as unknown as T;
  const text = await res.text();
  if (!text) return undefined as unknown as T;
  return JSON.parse(text) as T;
}

// === 端点封装（失败语义与 BFF 白名单一致） ===

/** 待审批队列（按创建时间倒序）。 */
export function listPendingWithdrawals(signal?: AbortSignal): Promise<WithdrawalRequestDto[]> {
  return walletRequest<WithdrawalRequestDto[]>("/withdrawal/pending", { signal });
}

/** 托管余额（热/冷钱包）。 */
export function getCustodyBalance(signal?: AbortSignal): Promise<CustodyBalanceDto> {
  return walletRequest<CustodyBalanceDto>("/custody/balance", { signal });
}

/** 单个地址的白名单状态。 */
export function checkWhitelist(address: string, signal?: AbortSignal): Promise<WhitelistCheckDto> {
  return walletRequest<WhitelistCheckDto>(
    `/whitelist/check?address=${encodeURIComponent(address)}`,
    { signal },
  );
}

/**
 * 批准一笔提现。
 *
 * <p>统一登录落地前 BFF 会返回 403（WALLET_APPROVAL_REQUIRES_USER_IDENTITY），
 * 调用方应把该错误原样呈现给用户，而不是重试。</p>
 */
export function approveWithdrawal(approvalId: string): Promise<WithdrawalRequestDto> {
  return walletRequest<WithdrawalRequestDto>(
    `/withdrawal/approve?approvalId=${encodeURIComponent(approvalId)}`,
    { method: "POST" },
  );
}

/** 拒绝一笔提现（必须给原因）。 */
export function rejectWithdrawal(
  approvalId: string,
  reason: string,
): Promise<WithdrawalRequestDto> {
  return walletRequest<WithdrawalRequestDto>(
    `/withdrawal/reject?approvalId=${encodeURIComponent(approvalId)}` +
      `&reason=${encodeURIComponent(reason)}`,
    { method: "POST" },
  );
}

/** 执行一笔已获批的提现（链上广播）。 */
export function executeWithdrawal(approvalId: string): Promise<WithdrawalRequestDto> {
  return walletRequest<WithdrawalRequestDto>(
    `/withdrawal/execute?approvalId=${encodeURIComponent(approvalId)}`,
    { method: "POST" },
  );
}
