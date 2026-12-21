import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { render, screen, waitFor, cleanup, act } from "@testing-library/react";
import "@testing-library/jest-dom";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import "../../i18n";
import type { ManualPayoutTaskDto } from "../../api/manualPayout";

const JWT_KEY = "nexus.gatewayAdmin.jwt";
const BASE_KEY = "nexus.gatewayAdmin.baseUrl";

vi.mock("../../api/manualPayout", () => {
  class ManualPayoutApiError extends Error {
    readonly status: number;
    constructor(status: number, message: string) {
      super(message);
      this.name = "ManualPayoutApiError";
      this.status = status;
    }
  }
  return {
    DEFAULT_GATEWAY_ADMIN_BASE: "http://localhost:8080",
    ManualPayoutApiError,
    loadGatewayAdminConnection: vi.fn(() => ({
      baseUrl: window.sessionStorage.getItem(BASE_KEY) || "http://localhost:8080",
      jwt: window.sessionStorage.getItem(JWT_KEY) || "",
    })),
    saveGatewayAdminConnection: vi.fn((c: { baseUrl: string; jwt: string }) => {
      window.sessionStorage.setItem(BASE_KEY, c.baseUrl);
      if (c.jwt) window.sessionStorage.setItem(JWT_KEY, c.jwt);
      else window.sessionStorage.removeItem(JWT_KEY);
    }),
    isGatewayAdminConfigured: vi.fn((c: { jwt: string }) => c.jwt.trim().length > 0),
    listManualPayouts: vi.fn(),
    confirmManualPayout: vi.fn(),
  };
});

import * as api from "../../api/manualPayout";

const m = vi.mocked(api);

function task(over: Partial<ManualPayoutTaskDto> = {}): ManualPayoutTaskDto {
  return {
    reference: "AUTO_WITHDRAW_2026-12-20_7",
    ticket: "MANUAL_PAYOUT_AUTO_WITHDRAW_2026-12-20_7",
    merchantId: 7,
    accountType: "BANK_CARD",
    accountNoMasked: "****8888",
    accountName: "测试商户有限公司",
    amount: "100.00",
    status: "PENDING",
    bankRef: null,
    settledBy: null,
    createdAt: "2026-12-20T01:00:00",
    settledAt: null,
    ...over,
  };
}

async function renderPage() {
  const Page = (await import("../../pages/ManualPayoutsPage")).default;
  let utils!: ReturnType<typeof render>;
  await act(async () => {
    utils = render(
      <MemoryRouter>
        <Page />
      </MemoryRouter>,
    );
  });
  return utils;
}

beforeEach(() => {
  window.sessionStorage.clear();
  window.sessionStorage.setItem(JWT_KEY, "admin-tok");
  window.sessionStorage.setItem(BASE_KEY, "http://localhost:8080");
  vi.clearAllMocks();
  m.listManualPayouts.mockResolvedValue({ status: "PENDING", count: 0, tasks: [] });
});

afterEach(() => {
  cleanup();
});

describe("ManualPayoutsPage", () => {
  it("未配置连接时展示连接表单，且不请求列表", async () => {
    window.sessionStorage.removeItem(JWT_KEY);
    await renderPage();

    expect(screen.getByText("连接 nexus-gateway 管理端")).toBeInTheDocument();
    expect(m.listManualPayouts).not.toHaveBeenCalled();
  });

  it("展示待打款任务，并通过核销弹窗提交 bankRef", async () => {
    m.listManualPayouts.mockResolvedValue({ status: "PENDING", count: 1, tasks: [task()] });
    m.confirmManualPayout.mockResolvedValue(task({ status: "SETTLED", bankRef: "BANK-001" }));
    const user = userEvent.setup();
    await renderPage();

    await waitFor(() => expect(screen.getByText(/AUTO_WITHDRAW_2026-12-20_7/)).toBeInTheDocument());
    await user.click(screen.getByRole("button", { name: /确认核销/ }));

    const input = screen.getByLabelText("银行/渠道流水号");
    await user.type(input, "BANK-001");
    const buttons = screen.getAllByRole("button", { name: /确认核销/ });
    await user.click(buttons[buttons.length - 1]);

    await waitFor(() =>
      expect(m.confirmManualPayout).toHaveBeenCalledWith(
        expect.objectContaining({ jwt: "admin-tok" }),
        "AUTO_WITHDRAW_2026-12-20_7",
        "BANK-001",
      ),
    );
    await waitFor(() => expect(m.listManualPayouts.mock.calls.length).toBeGreaterThanOrEqual(2));
  });

  it("401/403 给出不同指引", async () => {
    m.listManualPayouts.mockRejectedValueOnce(new api.ManualPayoutApiError(401, "expired"));
    await renderPage();
    await waitFor(() => expect(screen.getByText(/JWT 无效或已过期/)).toBeInTheDocument());
    cleanup();

    m.listManualPayouts.mockRejectedValueOnce(new api.ManualPayoutApiError(403, "denied"));
    await renderPage();
    await waitFor(() => expect(screen.getByText(/缺少 ADMIN 角色/)).toBeInTheDocument());
  });
});
