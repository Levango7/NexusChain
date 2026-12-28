import { describe, it, expect, vi, afterEach, beforeEach } from "vitest";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { waitFor } from "@testing-library/react";
import { render, screen } from "../test-utils";

/**
 * Settings 保存失败文案本地化。
 *
 * setCredentials 现在向 BFF 发请求；网络失败（TypeError: Failed to fetch）必须映射为
 * 本地化文案，不把英文原始错误暴露到中文界面。
 */

vi.mock("../../auth/useAuth", () => ({
  useAuth: () => ({
    apiKey: "test-api-key-1234",
    isAuthenticated: true,
    setCredentials: () => Promise.reject(new TypeError("Failed to fetch")),
    clearCredentials: vi.fn(async () => undefined),
  }),
}));

function ensureLocalStorage() {
  const store = new Map<string, string>();
  Object.defineProperty(globalThis, "localStorage", {
    value: {
      getItem: (key: string) => (store.has(key) ? store.get(key)! : null),
      setItem: (key: string, value: string) => store.set(key, String(value)),
      removeItem: (key: string) => store.delete(key),
      clear: () => store.clear(),
      key: (i: number) => Array.from(store.keys())[i] ?? null,
      get length() {
        return store.size;
      },
    },
    writable: true,
    configurable: true,
  });
}

beforeEach(() => {
  ensureLocalStorage();
  localStorage.clear();
});

afterEach(() => {
  vi.clearAllMocks();
});

describe("Settings 保存失败文案", () => {
  it("TypeError 渲染本地化文案，不透传 Failed to fetch", async () => {
    const Settings = (await import("../../pages/Settings")).default;
    render(
      <MemoryRouter>
        <Settings />
      </MemoryRouter>,
    );

    const user = userEvent.setup();
    const keyInput = screen.getByLabelText("API Key") as HTMLInputElement;
    await waitFor(() => expect(keyInput.value).toBe("test-api-key-1234"));
    await user.type(screen.getByLabelText("API Secret"), "test-secret-1234567890");
    await user.click(screen.getByRole("button", { name: /保存凭证/ }));

    const alert = await screen.findByRole("alert");
    expect(alert.textContent).toMatch(/无法连接到服务|保存凭证失败/);
    expect(alert.textContent).not.toContain("Failed to fetch");
  });
});
