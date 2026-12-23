import { beforeEach, describe, expect, it, vi } from "vitest";
import { initializeTheme } from "../../hooks/useTheme";

function createMemoryStorage(): Storage {
  const data = new Map<string, string>();
  return {
    get length() {
      return data.size;
    },
    clear: () => data.clear(),
    getItem: (key: string) => data.get(key) ?? null,
    key: (index: number) => Array.from(data.keys())[index] ?? null,
    removeItem: (key: string) => {
      data.delete(key);
    },
    setItem: (key: string, value: string) => {
      data.set(key, String(value));
    },
  };
}

describe("initializeTheme", () => {
  let storage: Storage;

  beforeEach(() => {
    storage = createMemoryStorage();
    Object.defineProperty(window, "localStorage", { configurable: true, value: storage });
    delete document.documentElement.dataset.theme;
  });

  it("applies a persisted light theme before the first render", () => {
    storage.setItem("nexus-theme", "light");

    expect(initializeTheme()).toBe("light");
    expect(document.documentElement.dataset.theme).toBe("light");
  });

  it("removes data-theme when the persisted preference is dark", () => {
    storage.setItem("nexus-theme", "dark");
    document.documentElement.dataset.theme = "light";

    expect(initializeTheme()).toBe("dark");
    expect(document.documentElement.dataset.theme).toBeUndefined();
  });

  it("falls back to dark when storage is empty and matchMedia is unavailable", () => {
    vi.stubGlobal("matchMedia", undefined);
    expect(initializeTheme()).toBe("dark");
    expect(document.documentElement.dataset.theme).toBeUndefined();
  });
});
