import React, { createContext, useCallback, useEffect, useMemo, useState } from "react";

/**
 * 商户控制台认证状态（2026-12-28 安全迁移）。
 *
 * 安全模型：
 *   - 浏览器不再把 API Key/Secret 持久化到 localStorage（旧 XOR+base64 仅是混淆，
 *     且 Secret 会随每次请求从 JS 读取）；
 *   - 用户输入凭证 → POST /api/merchant/session → BFF 校验后签发 AES-256-GCM
 *     加密的 HttpOnly + SameSite=Strict cookie（无状态、多副本共享）；
 *   - 前端只保存 API Key 用于展示，API Secret 不再进入任何浏览器存储或 JS state；
 *   - 页面刷新时通过 GET /api/merchant/session 恢复认证状态。
 */
export const MERCHANT_SESSION_PATH = "/api/merchant/session";

/** 旧版 localStorage 键：仅用于升级后一次性清理残留，不再写入任何凭证。 */
const LEGACY_API_KEY_STORAGE_KEY = "nexus_api_key";
const LEGACY_API_SECRET_STORAGE_KEY = "nexus_api_secret";

const SESSION_TIMEOUT_MS = 10_000;

export interface AuthContextValue {
  /** Merchant API key，仅用于界面展示（真实凭证保存在 BFF 加密会话 cookie 中）。 */
  apiKey: string;
  /** True when the BFF merchant session cookie is present and valid. */
  isAuthenticated: boolean;
  /** 通过 BFF 建立会话；失败抛出 Error。 */
  setCredentials: (apiKey: string, apiSecret: string) => Promise<void>;
  /** 通知 BFF 清除会话 cookie 并清空本地状态。 */
  clearCredentials: () => Promise<void>;
}

const AuthContext = createContext<AuthContextValue | null>(null);

function clearLegacyLocalStorage(): void {
  try {
    localStorage.removeItem(LEGACY_API_KEY_STORAGE_KEY);
    localStorage.removeItem(LEGACY_API_SECRET_STORAGE_KEY);
  } catch {
    // localStorage 不可用（SSR / 隐私模式）时无需处理
  }
}

async function readErrorBody(res: Response): Promise<string> {
  try {
    const body: unknown = await res.json();
    if (body !== null && typeof body === "object") {
      const err = (body as { error?: unknown }).error;
      if (typeof err === "string") return err;
    }
  } catch {
    /* ignore */
  }
  return "";
}

export interface AuthProviderProps {
  children: React.ReactNode;
}

export const AuthProvider: React.FC<AuthProviderProps> = ({ children }) => {
  const [apiKey, setApiKey] = useState<string>("");
  const [isAuthenticated, setIsAuthenticated] = useState<boolean>(false);

  useEffect(() => {
    let cancelled = false;
    clearLegacyLocalStorage();
    const restoreSession = async () => {
      try {
        const res = await fetch(MERCHANT_SESSION_PATH, {
          method: "GET",
          credentials: "include",
          headers: { Accept: "application/json" },
          signal: AbortSignal.timeout(SESSION_TIMEOUT_MS),
        });
        if (!res.ok) return;
        const body = (await res.json()) as { apiKey?: unknown };
        if (!cancelled && typeof body.apiKey === "string" && body.apiKey) {
          setApiKey(body.apiKey);
          setIsAuthenticated(true);
        }
      } catch {
        // 无会话 / 网络不可用：保持未认证状态，用户可在 Settings 重新登录。
      }
    };
    void restoreSession();
    return () => {
      cancelled = true;
    };
  }, []);

  const setCredentials = useCallback(async (nextKey: string, nextSecret: string) => {
    const key = (nextKey ?? "").trim();
    const secret = nextSecret ?? "";
    const res = await fetch(MERCHANT_SESSION_PATH, {
      method: "POST",
      credentials: "include",
      headers: { Accept: "application/json", "Content-Type": "application/json" },
      body: JSON.stringify({ apiKey: key, apiSecret: secret }),
      signal: AbortSignal.timeout(SESSION_TIMEOUT_MS),
    });
    if (!res.ok) {
      const serverMessage = await readErrorBody(res);
      throw new Error(serverMessage || `Session request failed (${res.status})`);
    }
    const body = (await res.json().catch(() => ({}))) as { apiKey?: unknown };
    setApiKey(typeof body.apiKey === "string" && body.apiKey ? body.apiKey : key);
    setIsAuthenticated(true);
  }, []);

  const clearCredentials = useCallback(async () => {
    try {
      await fetch(MERCHANT_SESSION_PATH, {
        method: "DELETE",
        credentials: "include",
        signal: AbortSignal.timeout(SESSION_TIMEOUT_MS),
      });
    } catch {
      // 网络失败时仍清空本地状态；cookie 到期/重新登录后失效。
    } finally {
      setApiKey("");
      setIsAuthenticated(false);
    }
  }, []);

  const value = useMemo<AuthContextValue>(
    () => ({ apiKey, isAuthenticated, setCredentials, clearCredentials }),
    [apiKey, isAuthenticated, setCredentials, clearCredentials],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
};

export { AuthContext };
