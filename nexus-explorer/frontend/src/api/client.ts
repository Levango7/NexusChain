import type {
  BlockInfo,
  TransactionInfo,
  AccountInfo,
  ChainStatus,
  ContractInfo,
  CrossChainTransfer,
} from "../types";
import { AUTH_HEADERS, isProtectedPath } from "./auth";

// 默认同源相对路径：Vite 开发时由 proxy 转到 BFF，生产由 BFF 同源托管 dist。
// 不再默认硬编码 http://localhost:3000——那会在 index.html 的 CSP `connect-src 'self' https:` 下
// 直接把页面自己的 API 调用拦掉（真浏览器实测复现）。需要跨源时显式设 VITE_API_BASE，
// 并在 CSP/部署白名单中同步声明。
const API_BASE = import.meta.env.VITE_API_BASE ?? "";
const MERCHANT_API_KEY_HEADER = "X-NexusChain-ApiKey";
const MERCHANT_API_SECRET_HEADER = "X-NexusChain-ApiSecret";

export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
    /**
     * 该 message 是否来自**服务端响应体**（BFF 的 `{error}` / 网关的 `{code,message}`）。
     *
     * <p>`true` ⇒ 文案已经是服务端给的中文且具体，可直接展示给用户；
     * `false` ⇒ 只是本地兜底文本（如 `Request failed: 500 Internal Server Error`），
     * 展示层应改用 i18n 文案，避免把英文技术串暴露到中文界面
     * （2026-11-07 审计发现 B5）。见 {@code utils/displayError.ts}。</p>
     */
    public fromServer = false,
  ) {
    super(message);
    this.name = "ApiError";
  }
}

/**
 * 尽力从错误响应体里取出**服务端文案**（BFF `{error}` / 网关 `{code,message}`）。
 *
 * <p>取不到（非 JSON / 空体 / 字段缺失）一律返回 `null`，由调用方回落到本地文案 ——
 * "取文案"这件事本身绝不能再把错误路径炸一次。</p>
 */
async function readServerErrorMessage(res: Response): Promise<string | null> {
  try {
    const body: unknown = await res.json();
    if (body !== null && typeof body === "object") {
      const obj = body as { error?: unknown; message?: unknown };
      if (typeof obj.message === "string" && obj.message.trim() !== "") {
        return obj.message;
      }
      if (typeof obj.error === "string" && obj.error.trim() !== "") {
        return obj.error;
      }
    }
  } catch {
    /* 非 JSON / 空体 ⇒ 用本地兜底文案 */
  }
  return null;
}

/**
 * Lightweight BFF request helper. Used for the explorer's own backend
 * (/api/blocks, /api/tx, ...) which does NOT require ApiKey/HMAC auth.
 *
 * 超时兜底（质量审查 2026-09-10）：裸 fetch 无 timeout——后端挂起时首页
 * 永远 Loading（且 10s 轮询会堆积请求）。8s 超时对局域/公网 BFF 均宽裕。
 *
 * 运行时字段校验（2026-09-16 审查 P0）：`request<T>()` 本质是**类型断言**，
 * 无运行时校验 —— 后端字段名一变，类型系统不会报错，页面会拿到 `undefined`
 * 并在渲染期崩溃（实例：`status.height.toLocaleString()` 导致首页整页被
 * ErrorBoundary 替换）。故对每个端点声明必需字段，缺失即抛出可诊断的错误，
 * 把「静默渲染 undefined」提前为「明确的契约错误」。
 */
const REQUEST_TIMEOUT_MS = 8_000;

/**
 * 断言响应对象包含指定字段。
 *
 * @param value   响应体（数组时逐元素检查）
 * @param required 必需字段名
 * @param label   错误信息中显示的端点标识
 */
function assertShape<T>(value: unknown, required: readonly string[], label: string): T {
  const items: unknown[] = Array.isArray(value) ? value : [value];
  for (let i = 0; i < items.length; i++) {
    const item = items[i];
    if (item === null || typeof item !== "object") {
      throw new ApiError(0, `${label}: 响应第 ${i} 项不是对象`);
    }
    const missing = required.filter((k) => !(k in (item as Record<string, unknown>)));
    if (missing.length > 0) {
      throw new ApiError(0, `${label}: 响应缺少字段 [${missing.join(", ")}]（后端契约可能已变更）`);
    }
  }
  return value as T;
}

async function request<T>(path: string, requiredFields?: readonly string[]): Promise<T> {
  const res = await fetch(`${API_BASE}${path}`, {
    signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
  });
  if (!res.ok) {
    // 优先采用服务端的说明文案（BFF 返回 {"error":"获取区块列表失败"} 这类中文），
    // 取不到才回落到本地兜底；两者用 fromServer 区分，展示层据此决定是否走 i18n。
    const serverMessage = await readServerErrorMessage(res);
    throw serverMessage !== null
      ? new ApiError(res.status, serverMessage, true)
      : new ApiError(res.status, `Request failed: ${res.status} ${res.statusText}`);
  }
  const body: unknown = await res.json();
  return requiredFields ? assertShape<T>(body, requiredFields, path) : (body as T);
}

/** 各端点的必需字段（与后端实际返回对齐，见 types/index.ts 的来源注释）。 */
const REQUIRED_FIELDS = {
  chainStatus: ["chainId", "latestHeight", "latestHash", "peers", "version"],
  block: ["height", "hash", "parentHash", "timestamp", "txCount", "proposer"],
  transaction: ["txHash", "blockHeight", "from", "to", "amount", "status", "timestamp"],
  account: ["address", "balance", "txCount"],
  // 合约：abi 为可选字段（core 当前不返回），故不列入必需字段。
  contract: ["address", "creator", "codeHash", "wasmCode", "createdAt"],
  crossChain: ["txId", "sourceChain", "targetChain", "amount", "status", "timestamp", "from", "to"],
} as const;

export interface AuthenticatedRequestOptions {
  /** HTTP method. Defaults to "GET". */
  method?: string;
  /** JSON-serialisable request body. */
  body?: unknown;
  /** Merchant API key (X-NexusChain-ApiKey). */
  apiKey: string;
  /** Merchant API secret (verified by the BFF; never used as the gateway HMAC key in the browser). */
  apiSecret: string;
  /** Optional BFF base URL; defaults to the same-origin VITE_API_BASE. */
  baseUrl?: string;
  /** Extra headers to merge in (e.g. Accept, Content-Type). */
  headers?: Record<string, string>;
}

/**
 * Merchant-console read request. The browser sends API key + secret to the
 * same-origin Explorer BFF, which verifies the pair and signs the allowlisted
 * gateway call with the server-side request-signing key. Shipping a merchant
 * secret as the browser HMAC key was incompatible with the gateway's shared
 * signing secret and made /orchestration fail with 40107 in every real setup.
 *
 * Only the allowlisted read endpoints used by the console are accepted; write
 * operations must be added deliberately with an explicit BFF route later.
 */
function toMerchantProxyPath(path: string): string {
  const queryIndex = path.indexOf("?");
  const pathname = queryIndex >= 0 ? path.slice(0, queryIndex) : path;
  const query = queryIndex >= 0 ? path.slice(queryIndex) : "";
  const mapping: Record<string, string> = {
    "/api/v1/payments": "/api/merchant/payments",
    "/api/v1/payments/connectors": "/api/merchant/connectors",
    "/api/v1/payments/routing-rules": "/api/merchant/routing-rules",
    "/api/v1/fund-dashboard": "/api/merchant/fund-dashboard",
  };
  const target = mapping[pathname];
  if (!target) {
    throw new ApiError(400, `Merchant console endpoint is not proxied: ${pathname}`);
  }
  return `${target}${query}`;
}

export async function authenticatedRequest<T>(
  path: string,
  options: AuthenticatedRequestOptions,
): Promise<T> {
  const { method = "GET", apiKey, apiSecret, baseUrl = API_BASE, headers: extraHeaders } = options;

  if (!apiKey || !apiSecret) {
    // Fail closed with a 401-shaped error so callers can uniformly detect
    // "needs credentials" via `err.status === 401`.
    throw new ApiError(401, "Missing merchant API credentials");
  }
  if (method !== "GET") {
    throw new ApiError(400, "Merchant console write requests are not proxied yet");
  }

  const headers: Record<string, string> = {
    Accept: "application/json",
    [MERCHANT_API_KEY_HEADER]: apiKey,
    [MERCHANT_API_SECRET_HEADER]: apiSecret,
    ...(extraHeaders ?? {}),
  };

  const res = await fetch(`${baseUrl}${toMerchantProxyPath(path)}`, {
    method,
    headers,
    // Gateway read via BFF can hit connector health/signing; keep a wider
    // budget than chain-browsing requests.
    signal: AbortSignal.timeout(30_000),
  });

  if (!res.ok) {
    const serverMessage = await readServerErrorMessage(res);
    throw serverMessage !== null
      ? new ApiError(res.status, serverMessage, true)
      : new ApiError(res.status, `Request failed: ${res.status} ${res.statusText}`);
  }

  // 204 No Content / empty body → undefined (typed as T by caller).
  if (res.status === 204) {
    return undefined as unknown as T;
  }
  const text = await res.text();
  if (!text) {
    return undefined as unknown as T;
  }
  return JSON.parse(text) as T;
}

export const api = {
  // Blocks
  getBlocks: (limit = 20) =>
    request<BlockInfo[]>(`/api/blocks?limit=${limit}`, REQUIRED_FIELDS.block),
  getBlock: (height: number) => request<BlockInfo>(`/api/blocks/${height}`, REQUIRED_FIELDS.block),

  // Transactions
  getTransactions: (limit = 20) =>
    request<TransactionInfo[]>(`/api/tx?limit=${limit}`, REQUIRED_FIELDS.transaction),
  getTransaction: (hash: string) =>
    request<TransactionInfo>(`/api/tx/${hash}`, REQUIRED_FIELDS.transaction),

  // Account
  getAccount: (address: string) =>
    request<AccountInfo>(`/api/address/${address}`, REQUIRED_FIELDS.account),

  // Chain status
  getStatus: () => request<ChainStatus>(`/api/node/status`, REQUIRED_FIELDS.chainStatus),

  // Contracts（已部署的 WASM 合约）
  getContracts: () => request<ContractInfo[]>(`/api/contracts`, REQUIRED_FIELDS.contract),
  getContract: (address: string) =>
    request<ContractInfo>(`/api/contracts/${address}`, REQUIRED_FIELDS.contract),

  // Cross-chain（跨链桥交易）
  getCrossChain: (limit = 20, status?: string) =>
    request<CrossChainTransfer[]>(
      `/api/crosschain?limit=${limit}${status ? `&status=${status}` : ""}`,
      REQUIRED_FIELDS.crossChain,
    ),
};

export { AUTH_HEADERS, isProtectedPath };
