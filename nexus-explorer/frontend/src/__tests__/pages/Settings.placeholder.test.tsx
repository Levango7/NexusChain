import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { waitFor } from "@testing-library/react";
import { render, screen } from "../test-utils";
import type { ReactNode } from "react";
import { MemoryRouter } from "react-router-dom";
import { AuthProvider } from "../../auth/AuthContext";
import { useAuth } from "../../auth/useAuth";
import Settings from "../../pages/Settings";

/**
 * Settings 凭证配置（2026-12-28 BFF 会话迁移）。
 *
 * 新契约：
 *   - 凭证提交到 POST /api/merchant/session；浏览器不写 localStorage；
 *   - Secret 输入框永不回填（已认证也不在浏览器保留 secret）；
 *   - 保存成功/失败、清除会话均走 BFF。
 */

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

let fetchMock: ReturnType<typeof vi.fn>;
let authApi: ReturnType<typeof useAuth> | null = null;

function AuthProbe() {
  authApi = useAuth();
  return null;
}

function renderSettings() {
  return render(
    (
      <MemoryRouter>
        <AuthProvider>
          <AuthProbe />
          <Settings />
        </AuthProvider>
      </MemoryRouter>
    ) as ReactNode,
  );
}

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

describe("Settings BFF 会话凭证配置", () => {
  it("未认证时 secret 输入框为空、状态显示未认证", async () => {
    fetchMock.mockResolvedValueOnce(mockResponse(401, { error: "Merchant session required" }));
    renderSettings();

    await waitFor(() => expect(authApi).not.toBeNull());
    const secretInput = screen.getByLabelText(/API Secret/i) as HTMLInputElement;
    expect(secretInput.value).toBe("");
    expect(await screen.findByText("未认证")).toBeInTheDocument();
  });

  it("已认证时只显示 API Key，secret 输入框仍为空（浏览器不持有 secret）", async () => {
    localStorage.setItem("nexus_api_secret", "legacy-secret");
    fetchMock.mockResolvedValueOnce(mockResponse(200, { apiKey: "stored-key", expiresAt: 1 }));
    renderSettings();

    await waitFor(() => expect(screen.getByText("已认证")).toBeInTheDocument());
    const secretInput = screen.getByLabelText(/API Secret/i) as HTMLInputElement;
    expect(secretInput.value).toBe("");
    expect(screen.getByText("stored-key")).toBeInTheDocument();
    expect(localStorage.getItem("nexus_api_secret")).toBeNull();
  });

  it("保存凭证 POST 到 BFF，不写 localStorage，保存后清空 secret 输入", async () => {
    const user = userEvent.setup();
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      if (String(url) === "/api/merchant/session" && (!init || init.method === "GET")) {
        return Promise.resolve(mockResponse(401, { error: "Merchant session required" }));
      }
      if (String(url) === "/api/merchant/session" && init?.method === "POST") {
        return Promise.resolve(mockResponse(201, { apiKey: "merchant-key", expiresAt: 99 }));
      }
      return Promise.resolve(mockResponse(404, {}));
    });
    renderSettings();
    await waitFor(() => expect(authApi).not.toBeNull());

    await user.type(screen.getByLabelText("API Key"), "merchant-key");
    await user.type(screen.getByLabelText("API Secret"), "merchant-secret-123456");
    await user.click(screen.getByRole("button", { name: /保存凭证/ }));

    await waitFor(() => expect(screen.getByRole("status")).toBeInTheDocument());
    const post = fetchMock.mock.calls.find(
      ([url, init]) =>
        String(url) === "/api/merchant/session" &&
        (init as RequestInit | undefined)?.method === "POST",
    ) as [string, RequestInit] | undefined;
    expect(post).toBeTruthy();
    expect(JSON.parse(String(post![1].body))).toEqual({
      apiKey: "merchant-key",
      apiSecret: "merchant-secret-123456",
    });
    expect(localStorage.getItem("nexus_api_key")).toBeNull();
    expect(localStorage.getItem("nexus_api_secret")).toBeNull();
    expect((screen.getByLabelText("API Secret") as HTMLInputElement).value).toBe("");
  });

  it("BFF 拒绝凭证时显示本地化错误，不写入认证状态", async () => {
    const user = userEvent.setup();
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      if (String(url) === "/api/merchant/session" && init?.method === "POST") {
        return Promise.resolve(mockResponse(401, { error: "Invalid merchant API credentials" }));
      }
      return Promise.resolve(mockResponse(401, { error: "Merchant session required" }));
    });
    renderSettings();
    await waitFor(() => expect(authApi).not.toBeNull());

    await user.type(screen.getByLabelText("API Key"), "merchant-key");
    await user.type(screen.getByLabelText("API Secret"), "wrong-secret-123456");
    await user.click(screen.getByRole("button", { name: /保存凭证/ }));

    const alert = await screen.findByRole("alert");
    expect(alert.textContent).toMatch(/保存凭证失败/);
    expect(authApi?.isAuthenticated).toBe(false);
  });

  it("清除凭证调用 DELETE session 并清空输入", async () => {
    const user = userEvent.setup();
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      if (String(url) === "/api/merchant/session" && init?.method === "DELETE") {
        return Promise.resolve(mockResponse(204, {}));
      }
      return Promise.resolve(mockResponse(200, { apiKey: "stored-key", expiresAt: 1 }));
    });
    renderSettings();
    await waitFor(() => expect(screen.getByText("已认证")).toBeInTheDocument());

    await user.click(screen.getByRole("button", { name: /清除凭证/ }));
    await user.click(await screen.findByRole("button", { name: /确认清除/ }));

    await waitFor(() => expect(authApi?.isAuthenticated).toBe(false));
    expect(
      fetchMock.mock.calls.some(
        ([url, init]) =>
          String(url) === "/api/merchant/session" &&
          (init as RequestInit | undefined)?.method === "DELETE",
      ),
    ).toBe(true);
    expect((screen.getByLabelText("API Key") as HTMLInputElement).value).toBe("");
    expect((screen.getByLabelText("API Secret") as HTMLInputElement).value).toBe("");
  });
});
