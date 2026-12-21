import { describe, it, expect, vi, afterEach, beforeEach } from "vitest";
import { render, screen, waitFor, cleanup } from "@testing-library/react";
import "@testing-library/jest-dom";
import { MemoryRouter } from "react-router-dom";
import userEvent from "@testing-library/user-event";
import "../../i18n";

/**
 * OrchestrationDashboard 测试。
 *
 * 2026-09-16 审查背景：本页此前零测试，以下问题逃逸 ——
 *   · 请求带 `merchantId=1`（服务端显式忽略，属误导性冗余）
 *   · 每轮轮询先 setLoading(true) 导致整页闪白
 *   · 缺少竞态守卫
 *   · tab 名 / 元信息 / aria-label 硬编码英文
 *   · 全仓无任何入口指向 /orchestration
 */

const authState = vi.hoisted(() => ({
  apiKey: "",
  apiSecret: "",
  isAuthenticated: false,
}));

vi.mock("../../auth/useAuth", () => ({
  useAuth: () => ({
    apiKey: authState.apiKey,
    apiSecret: authState.apiSecret,
    isAuthenticated: authState.isAuthenticated,
    setCredentials: vi.fn(),
    clearCredentials: vi.fn(),
  }),
}));

const requestMock = vi.hoisted(() => vi.fn());

vi.mock("../../api/client", async () => {
  const fx = await import("../fixtures/backend");
  return {
    ApiError: class ApiError extends Error {
      status = 0;
    },
    authenticatedRequest: requestMock,
    api: {},
    AUTH_HEADERS: {},
    isProtectedPath: () => false,
    __fixtures: fx,
  };
});

afterEach(() => {
  cleanup();
  requestMock.mockReset();
});

beforeEach(() => {
  authState.apiKey = "";
  authState.apiSecret = "";
  authState.isAuthenticated = false;
});

describe("OrchestrationDashboard", () => {
  it("未认证时应该显示认证提示与前往设置的链接", async () => {
    const Dashboard = (await import("../../pages/OrchestrationDashboard")).default;
    render(
      <MemoryRouter>
        <Dashboard />
      </MemoryRouter>,
    );
    await waitFor(() => {
      expect(screen.getByText(/需要商户认证/)).toBeInTheDocument();
    });
    expect(screen.getByRole("link", { name: /前往设置/ })).toHaveAttribute("href", "/settings");
    // 未认证不应发起请求
    expect(requestMock).not.toHaveBeenCalled();
  });

  it("认证后应该按 tab 语义渲染三个页签", async () => {
    authState.apiKey = "k".repeat(8);
    authState.apiSecret = "s".repeat(16);
    authState.isAuthenticated = true;

    const { RPC_BLOCK } = await import("../fixtures/backend");
    void RPC_BLOCK;
    const fx = await import("../fixtures/backend");
    requestMock.mockImplementation(async (path: string) => {
      if (path.startsWith("/api/v1/payments?")) return fx.ORCH_PAYMENT_LIST;
      if (path.includes("/connectors")) return [fx.ORCH_CONNECTOR];
      if (path.includes("/routing-rules")) return [fx.ORCH_RULE];
      throw new Error("unexpected path " + path);
    });

    const Dashboard = (await import("../../pages/OrchestrationDashboard")).default;
    render(
      <MemoryRouter>
        <Dashboard />
      </MemoryRouter>,
    );

    const tablist = await screen.findByRole("tablist");
    expect(tablist).toBeInTheDocument();
    const tabs = screen.getAllByRole("tab");
    expect(tabs).toHaveLength(3);
    // 页签文案应为 i18n 中文（此前硬编码英文 Payments/Connectors/Rules）
    expect(tabs.map((t) => t.textContent)).toEqual(["支付", "连接器", "规则"]);
    expect(tabs[0]).toHaveAttribute("aria-selected", "true");
  });

  it("页签支持方向键/Home/End 与 roving tabindex", async () => {
    authState.apiKey = "k".repeat(8);
    authState.apiSecret = "s".repeat(16);
    authState.isAuthenticated = true;
    const fx = await import("../fixtures/backend");
    requestMock.mockImplementation(async (path: string) => {
      if (path.startsWith("/api/v1/payments?")) return fx.ORCH_PAYMENT_LIST;
      if (path.includes("/connectors")) return [fx.ORCH_CONNECTOR];
      if (path.includes("/routing-rules")) return [fx.ORCH_RULE];
      throw new Error("unexpected path " + path);
    });
    const Dashboard = (await import("../../pages/OrchestrationDashboard")).default;
    render(
      <MemoryRouter>
        <Dashboard />
      </MemoryRouter>,
    );

    const payments = await screen.findByRole("tab", { name: "支付" });
    const connectors = screen.getByRole("tab", { name: "连接器" });
    const rules = screen.getByRole("tab", { name: "规则" });
    payments.focus();
    await userEvent.keyboard("{ArrowRight}");
    expect(connectors).toHaveFocus();
    expect(connectors).toHaveAttribute("aria-selected", "true");
    expect(payments).toHaveAttribute("tabindex", "-1");
    expect(connectors).toHaveAttribute("tabindex", "0");
    await userEvent.keyboard("{End}");
    expect(rules).toHaveFocus();
    expect(rules).toHaveAttribute("aria-selected", "true");
    await userEvent.keyboard("{Home}");
    expect(payments).toHaveFocus();
    expect(payments).toHaveAttribute("aria-selected", "true");
  });

  it("请求路径不应包含服务端已忽略的 merchantId 参数", async () => {
    authState.apiKey = "k".repeat(8);
    authState.apiSecret = "s".repeat(16);
    authState.isAuthenticated = true;

    const fx = await import("../fixtures/backend");
    requestMock.mockImplementation(async (path: string) => {
      if (path.startsWith("/api/v1/payments?")) return fx.ORCH_PAYMENT_LIST;
      if (path.includes("/connectors")) return [fx.ORCH_CONNECTOR];
      if (path.includes("/routing-rules")) return [fx.ORCH_RULE];
      throw new Error("unexpected path " + path);
    });

    const Dashboard = (await import("../../pages/OrchestrationDashboard")).default;
    render(
      <MemoryRouter>
        <Dashboard />
      </MemoryRouter>,
    );

    await waitFor(() => expect(requestMock).toHaveBeenCalled());
    const paths = requestMock.mock.calls.map((c) => String(c[0]));
    expect(paths.some((p) => p.includes("merchantId"))).toBe(false);
  });

  it("支付列表应该渲染后端返回的 snake_case 字段", async () => {
    authState.apiKey = "k".repeat(8);
    authState.apiSecret = "s".repeat(16);
    authState.isAuthenticated = true;

    const fx = await import("../fixtures/backend");
    requestMock.mockImplementation(async (path: string) => {
      if (path.startsWith("/api/v1/payments?")) return fx.ORCH_PAYMENT_LIST;
      if (path.includes("/connectors")) return [fx.ORCH_CONNECTOR];
      if (path.includes("/routing-rules")) return [fx.ORCH_RULE];
      throw new Error("unexpected path " + path);
    });

    const Dashboard = (await import("../../pages/OrchestrationDashboard")).default;
    render(
      <MemoryRouter>
        <Dashboard />
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText(/pay_abc123/)).toBeInTheDocument();
    });
    const text = document.body.textContent ?? "";
    expect(text).toContain("SUCCEEDED");
    expect(text).toContain("100 NEX");
    expect(text, "不应渲染出字面量 undefined").not.toContain("undefined");
  });

  it("应该提供返回首页的入口", async () => {
    const Dashboard = (await import("../../pages/OrchestrationDashboard")).default;
    render(
      <MemoryRouter>
        <Dashboard />
      </MemoryRouter>,
    );
    await waitFor(() => {
      expect(screen.getByRole("link", { name: /返回/ })).toHaveAttribute("href", "/");
    });
  });

  /**
   * 截断提示（2026-12-17）：本页固定 `?limit=20`，此前页面不告诉用户
   * 「你看到的只是最近 20 条」，用户会把它当成全部支付记录。
   */
  it("total 超过一页时应提示仅显示最近 20 条以及总条数", async () => {
    authState.apiKey = "k".repeat(8);
    authState.apiSecret = "s".repeat(16);
    authState.isAuthenticated = true;

    const fx = await import("../fixtures/backend");
    requestMock.mockImplementation(async (path: string) => {
      if (path.startsWith("/api/v1/payments?")) {
        // total=25 > limit=20 ⇒ 才提示总数（否则会出现「最近 20 条，共 1 条」的矛盾文案）
        return { ...fx.ORCH_PAYMENT_LIST, total: 25 };
      }
      if (path.includes("/connectors")) return [fx.ORCH_CONNECTOR];
      if (path.includes("/routing-rules")) return [fx.ORCH_RULE];
      throw new Error("unexpected path " + path);
    });

    const Dashboard = (await import("../../pages/OrchestrationDashboard")).default;
    render(
      <MemoryRouter>
        <Dashboard />
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText("仅显示最近 20 条，共 25 条")).toBeInTheDocument();
    });
    // 请求参数必须与提示中的条数一致
    const paths = requestMock.mock.calls.map((c) => String(c[0]));
    expect(paths.some((p) => p.includes("limit=20"))).toBe(true);
  });

  it("total 未超过一页时只提示截断，不说「共 N 条」", async () => {
    authState.apiKey = "k".repeat(8);
    authState.apiSecret = "s".repeat(16);
    authState.isAuthenticated = true;

    const fx = await import("../fixtures/backend");
    requestMock.mockImplementation(async (path: string) => {
      if (path.startsWith("/api/v1/payments?")) {
        // ORCH_PAYMENT_LIST.total = 1，小于一页 ⇒ 不应出现「共 1 条」
        return fx.ORCH_PAYMENT_LIST;
      }
      if (path.includes("/connectors")) return [fx.ORCH_CONNECTOR];
      if (path.includes("/routing-rules")) return [fx.ORCH_RULE];
      throw new Error("unexpected path " + path);
    });

    const Dashboard = (await import("../../pages/OrchestrationDashboard")).default;
    render(
      <MemoryRouter>
        <Dashboard />
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText("仅显示最近 20 条")).toBeInTheDocument();
    });
    expect(document.body.textContent ?? "").not.toContain("共 1 条");
  });

  it("后端未返回 total 时只提示截断，不臆造总数", async () => {
    authState.apiKey = "k".repeat(8);
    authState.apiSecret = "s".repeat(16);
    authState.isAuthenticated = true;

    const fx = await import("../fixtures/backend");
    requestMock.mockImplementation(async (path: string) => {
      if (path.startsWith("/api/v1/payments?")) {
        // 缺 total / page 字段：提示必须退化为不带总数的版本
        return { data: [fx.ORCH_PAYMENT], limit: 20 };
      }
      if (path.includes("/connectors")) return [fx.ORCH_CONNECTOR];
      if (path.includes("/routing-rules")) return [fx.ORCH_RULE];
      throw new Error("unexpected path " + path);
    });

    const Dashboard = (await import("../../pages/OrchestrationDashboard")).default;
    render(
      <MemoryRouter>
        <Dashboard />
      </MemoryRouter>,
    );

    await waitFor(() => {
      expect(screen.getByText("仅显示最近 20 条")).toBeInTheDocument();
    });
    // 不得出现「共 undefined 条」这类字面量
    expect(document.body.textContent ?? "").not.toContain("共 undefined");
  });
});
