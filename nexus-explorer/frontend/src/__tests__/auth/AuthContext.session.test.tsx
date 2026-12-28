import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { act, waitFor } from "@testing-library/react";
import { render } from "../test-utils";
import type { ReactNode } from "react";
import { AuthProvider } from "../../auth/AuthContext";
import { useAuth } from "../../auth/useAuth";

/**
 * AuthContext BFF 会话迁移测试（2026-12-28）。
 *
 * 契约：
 *   - 浏览器 localStorage 不保存任何商户凭证（挂载时清理旧键）；
 *   - 认证状态来自 GET /api/merchant/session（HttpOnly cookie）；
 *   - setCredentials POST 到 BFF，不把 secret 写入 storage/JS 返回对象；
 *   - clearCredentials 调 DELETE 并清空本地状态。
 */

let fetchMock: ReturnType<typeof vi.fn>;

function ensureLocalStorage() {
  const store = new Map<string, string>();
  const ls = {
    getItem: (key: string) => (store.has(key) ? store.get(key)! : null),
    setItem: (key: string, value: string) => store.set(key, String(value)),
    removeItem: (key: string) => store.delete(key),
    clear: () => store.clear(),
    key: (i: number) => Array.from(store.keys())[i] ?? null,
    get length() {
      return store.size;
    },
  };
  Object.defineProperty(globalThis, "localStorage", {
    value: ls,
    writable: true,
    configurable: true,
  });
}

function mockResponse(status: number, body: unknown): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    statusText: "",
    json: async () => body,
    text: async () => JSON.stringify(body),
  } as unknown as Response;
}

let authApi: ReturnType<typeof useAuth> | null = null;

function Probe() {
  authApi = useAuth();
  return null;
}

function renderAuthProvider() {
  return render(
    (
      <AuthProvider>
        <Probe />
      </AuthProvider>
    ) as ReactNode,
  );
}

describe("AuthContext BFF merchant session", () => {
  beforeEach(() => {
    ensureLocalStorage();
    localStorage.clear();
    authApi = null;
    fetchMock = vi.fn();
    vi.stubGlobal("fetch", fetchMock);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.clearAllMocks();
  });

  it("挂载时清理旧 localStorage 凭证，并通过 GET session 恢复认证", async () => {
    localStorage.setItem("nexus_api_key", "old-key");
    localStorage.setItem("nexus_api_secret", "old-secret");
    fetchMock.mockResolvedValueOnce(mockResponse(200, { apiKey: "restored-key", expiresAt: 123 }));

    renderAuthProvider();

    await waitFor(() => expect(authApi?.isAuthenticated).toBe(true));
    expect(authApi?.apiKey).toBe("restored-key");
    expect(localStorage.getItem("nexus_api_key")).toBeNull();
    expect(localStorage.getItem("nexus_api_secret")).toBeNull();
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(String(url)).toBe("/api/merchant/session");
    expect(init.credentials).toBe("include");
  });

  it("无会话（GET 401）时保持未认证", async () => {
    fetchMock.mockResolvedValueOnce(mockResponse(401, { error: "Merchant session required" }));
    renderAuthProvider();

    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));
    expect(authApi?.isAuthenticated).toBe(false);
    expect(authApi?.apiKey).toBe("");
  });

  it("setCredentials POST 到 BFF，不写 localStorage 且不在 JS 状态暴露 secret", async () => {
    fetchMock
      .mockResolvedValueOnce(mockResponse(401, {}))
      .mockResolvedValueOnce(mockResponse(201, { apiKey: "merchant-key", expiresAt: 999 }));
    renderAuthProvider();
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));

    await act(async () => {
      await authApi!.setCredentials("merchant-key", "merchant-secret-123456");
    });

    expect(authApi?.isAuthenticated).toBe(true);
    expect(authApi?.apiKey).toBe("merchant-key");
    const post = fetchMock.mock.calls.find(
      ([url, init]) =>
        String(url) === "/api/merchant/session" &&
        (init as RequestInit | undefined)?.method === "POST",
    ) as [string, RequestInit] | undefined;
    expect(post).toBeTruthy();
    expect(post![1].credentials).toBe("include");
    expect(JSON.parse(String(post![1].body))).toEqual({
      apiKey: "merchant-key",
      apiSecret: "merchant-secret-123456",
    });
    expect(localStorage.getItem("nexus_api_key")).toBeNull();
    expect(localStorage.getItem("nexus_api_secret")).toBeNull();
    expect(JSON.stringify(authApi)).not.toContain("merchant-secret-123456");
  });

  it("setCredentials 被 BFF 拒绝时抛错且保持未认证", async () => {
    fetchMock
      .mockResolvedValueOnce(mockResponse(401, {}))
      .mockResolvedValueOnce(mockResponse(401, { error: "Invalid merchant API credentials" }));
    renderAuthProvider();
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));

    await expect(authApi!.setCredentials("merchant-key", "wrong-secret-123456")).rejects.toThrow(
      "Invalid merchant API credentials",
    );
    expect(authApi?.isAuthenticated).toBe(false);
  });

  it("clearCredentials 调 DELETE 并清空状态", async () => {
    fetchMock.mockResolvedValueOnce(mockResponse(200, { apiKey: "restored-key", expiresAt: 123 }));
    renderAuthProvider();
    await waitFor(() => expect(authApi?.isAuthenticated).toBe(true));
    fetchMock.mockResolvedValueOnce(mockResponse(204, {}));

    await act(async () => {
      await authApi!.clearCredentials();
    });

    const del = fetchMock.mock.calls.find(
      ([url, init]) =>
        String(url) === "/api/merchant/session" &&
        (init as RequestInit | undefined)?.method === "DELETE",
    );
    expect(del).toBeTruthy();
    expect(authApi?.isAuthenticated).toBe(false);
    expect(authApi?.apiKey).toBe("");
  });
});
