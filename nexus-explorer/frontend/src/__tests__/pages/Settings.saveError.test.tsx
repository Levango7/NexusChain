import { describe, it, expect, vi, afterEach, beforeEach } from "vitest";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { render, screen } from "../test-utils";

/**
 * Settings 保存失败文案本地化（2026-12-17）。
 *
 * 修复前：`setError(err instanceof Error ? err.message : t("settings.errSaveFailed"))`
 * —— localStorage 写入失败、隐私模式等抛出的都是 Error 实例，于是中文界面里
 * 直接冒出浏览器原始英文串。修复后统一走 displayErrorMessage：
 * TypeError（网络/环境类）→ common.errorNetwork，未知错误 → settings.errSaveFailed。
 */

// 保存时抛 TypeError("Failed to fetch")，模拟 fetch / 环境层失败
vi.mock("../../auth/useAuth", () => ({
  useAuth: () => ({
    apiKey: "test-api-key-1234",
    apiSecret: "test-secret-1234567890",
    isAuthenticated: true,
    setCredentials: () => {
      throw new TypeError("Failed to fetch");
    },
    clearCredentials: vi.fn(),
  }),
}));

/**
 * jsdom（Node 26）默认不提供 localStorage，`useTheme` 与 AuthContext 会读它。
 * 这里给出最小可用的内存实现（与 Settings.placeholder.test 同构）。
 */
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

    // 已认证状态下输入框预填（secret 为遮罩占位），直接保存即触发异常分支
    await userEvent.setup().click(screen.getByRole("button", { name: /保存凭证/ }));

    const alert = await screen.findByRole("alert");
    expect(alert.textContent).toMatch(/无法连接到服务|保存凭证失败/);
    expect(alert.textContent).not.toContain("Failed to fetch");
  });
});
