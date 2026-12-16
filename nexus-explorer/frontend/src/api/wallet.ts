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
  init: {
    method?: string;
    signal?: AbortSignal;
    headers?: Record<string, string>;
    body?: string;
  } = {},
): Promise<T> {
  const { method = "GET", signal, headers = {}, body } = init;
  const res = await fetch(`${WALLET_PROXY_PREFIX}${path}`, {
    method,
    headers: { Accept: "application/json", ...headers },
    body,
    // 与 gateway 客户端对齐的 30s 兜底；审批动作不应无限等待
    signal: signal ?? AbortSignal.timeout(30_000),
  });

  if (!res.ok) {
    let message = `Request failed: ${res.status} ${res.statusText}`;
    let code: string | null = null;
    try {
      // wallet-service 的错误体是 {"error": "..."}（GlobalExceptionHandler 的既有形状），
      // BFF 层则是 {"code","message"}；两者都要能取出可读文案，否则用户只看到
      // 「Request failed: 409 Conflict」而看不到「确认已出账必须提供链上交易哈希」。
      const body = (await res.json()) as { message?: string; code?: string; error?: string };
      if (body && typeof body.message === "string") message = body.message;
      else if (body && typeof body.error === "string") message = body.error;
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

/**
 * 待人工核对队列（状态 `EXECUTED_UNVERIFIED`）。
 *
 * <p>执行腿（链上广播）结果不明时，资金可能已转出，只能由人工到链上核对后裁决；
 * 这是该状态唯一的人工入口，因此只读拉取，不需要审批会话。</p>
 */
export function listUnverifiedWithdrawals(signal?: AbortSignal): Promise<WithdrawalRequestDto[]> {
  return walletRequest<WithdrawalRequestDto[]>("/withdrawal/unverified", { signal });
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

// === 审批会话（受控审批方案） ===

/** 审批会话：BFF 用 operator token 换取，写操作凭它转发并记录真实审批人。 */
export interface ApprovalSession {
  sessionId: string;
  approver: string;
  /** epoch millis */
  expiresAt: number;
}

/**
 * 开启审批会话。
 *
 * <p>operator token 由运维在受控终端持有，只发给 BFF；BFF 校验后返回 10 分钟会话。
 * 该 token 不进入 wallet-service，也不会被长期存储（页面仅保存在内存）。</p>
 */
export function openApprovalSession(
  operatorToken: string,
  approver: string,
): Promise<ApprovalSession> {
  return walletRequest<ApprovalSession>("/session", {
    method: "POST",
    headers: { "Content-Type": "application/json", "X-Operator-Token": operatorToken },
    body: JSON.stringify({ approver }),
  });
}

/** 写操作统一携带审批会话。 */
function approvalHeaders(sessionId: string): Record<string, string> {
  return { "X-Approval-Session": sessionId };
}

/**
 * 批准一笔提现。
 *
 * @param sessionId 由 {@link openApprovalSession} 获得；BFF 用它签发短期审批人 JWT
 */
export function approveWithdrawal(
  approvalId: string,
  sessionId: string,
): Promise<WithdrawalRequestDto> {
  return walletRequest<WithdrawalRequestDto>(
    `/withdrawal/approve?approvalId=${encodeURIComponent(approvalId)}`,
    { method: "POST", headers: approvalHeaders(sessionId) },
  );
}

/** 拒绝一笔提现（必须给原因）。 */
export function rejectWithdrawal(
  approvalId: string,
  reason: string,
  sessionId: string,
): Promise<WithdrawalRequestDto> {
  return walletRequest<WithdrawalRequestDto>(
    `/withdrawal/reject?approvalId=${encodeURIComponent(approvalId)}` +
      `&reason=${encodeURIComponent(reason)}`,
    { method: "POST", headers: approvalHeaders(sessionId) },
  );
}

/** 执行一笔已获批的提现（链上广播）。 */
export function executeWithdrawal(
  approvalId: string,
  sessionId: string,
): Promise<WithdrawalRequestDto> {
  return walletRequest<WithdrawalRequestDto>(
    `/withdrawal/execute?approvalId=${encodeURIComponent(approvalId)}`,
    { method: "POST", headers: approvalHeaders(sessionId) },
  );
}

/** 人工核对裁决入参（`EXECUTED_UNVERIFIED` → `EXECUTED` / `FAILED`）。 */
export interface ReconcileWithdrawalInput {
  approvalId: string;
  /** true = 链上已出账（必须给 `txHash`）；false = 未出账（必须给 `note`）。 */
  executed: boolean;
  /** 链上交易哈希，`executed=true` 时必填。 */
  txHash?: string;
  /** 核对说明，`executed=false` 时必填。 */
  note?: string;
  /** 由 {@link openApprovalSession} 获得；该端点要求 ADMIN 角色，BFF 代为签发。 */
  sessionId: string;
}

/**
 * 人工核对裁决：把 `EXECUTED_UNVERIFIED` 落定为已出账或未出账。
 *
 * <p>必填项由 wallet-service 校验（`executed=true` 需 `txHash`，`executed=false` 需
 * `note`）；这里按入参是否提供来拼 query，避免发送 `txHash=` 这样的空值。</p>
 */
export function reconcileWithdrawal({
  approvalId,
  executed,
  txHash,
  note,
  sessionId,
}: ReconcileWithdrawalInput): Promise<WithdrawalRequestDto> {
  let path = `/withdrawal/reconcile?approvalId=${encodeURIComponent(approvalId)}&executed=${executed}`;
  if (txHash) path += `&txHash=${encodeURIComponent(txHash)}`;
  if (note) path += `&note=${encodeURIComponent(note)}`;
  return walletRequest<WithdrawalRequestDto>(path, {
    method: "POST",
    headers: approvalHeaders(sessionId),
  });
}
