import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { render, screen, waitFor, cleanup, act } from "@testing-library/react";
import "@testing-library/jest-dom";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import "../../i18n";
import type { WithdrawalRequestDto } from "../../api/wallet";

/**
 * 提现审批台测试（FE-017 只读形态）。
 *
 * 浏览器不再直连 wallet-service / 不再持有 JWT：页面通过 BFF `/api/wallet/*` 取
 * 待办、余额与白名单，写操作按钮保持禁用并显示只读说明。
 *
 * 重点盯三处容易静默出错的地方：
 *   1. **写操作必须禁用** —— 按钮可点但后端 403，会让人误以为审批成功；
 *   2. **白名单核对** —— 未加白的收款地址必须显式标红；
 *   3. **错误可观测性** —— 401/403（服务未配置/未开放）与网络错误分开呈现。
 */

vi.mock("../../api/wallet", () => {
  class WalletApiError extends Error {
    readonly status: number;
    readonly code: string | null;
    constructor(status: number, message: string, code: string | null = null) {
      super(message);
      this.name = "WalletApiError";
      this.status = status;
      this.code = code;
    }
  }
  return {
    WalletApiError,
    listPendingWithdrawals: vi.fn(),
    listUnverifiedWithdrawals: vi.fn(),
    getCustodyBalance: vi.fn(),
    checkWhitelist: vi.fn(),
    openApprovalSession: vi.fn(),
    approveWithdrawal: vi.fn(),
    rejectWithdrawal: vi.fn(),
    executeWithdrawal: vi.fn(),
    reconcileWithdrawal: vi.fn(),
  };
});

import * as wallet from "../../api/wallet";

const m = vi.mocked(wallet);

function req(over: Partial<WithdrawalRequestDto> = {}): WithdrawalRequestDto {
  return {
    requestId: "req-1",
    toAddress: "0xpayee0000000000000000000000000000000001",
    amount: "500",
    currency: "NEX",
    status: "PENDING",
    approvers: [],
    requiredApprovers: 2,
    approvedCount: 0,
    chainTxHash: null,
    rejectionReason: null,
    createdAt: "2026-10-24T10:00:00",
    executedAt: null,
    ...over,
  };
}

function stubReads(
  pending: WithdrawalRequestDto[] = [],
  balance: { hot?: unknown; cold?: unknown } | null = { hot: "10", cold: "1000" },
  unverified: WithdrawalRequestDto[] = [],
) {
  m.listPendingWithdrawals.mockResolvedValue(pending);
  m.listUnverifiedWithdrawals.mockResolvedValue(unverified);
  m.getCustodyBalance.mockResolvedValue(balance as never);
  m.checkWhitelist.mockResolvedValue({
    address: "0xpayee0000000000000000000000000000000001",
    whitelisted: true,
    firstTimeDelay: false,
  } as never);
}

/** 开启审批会话（写操作的前提）。 */
async function openSession(user: ReturnType<typeof userEvent.setup>) {
  m.openApprovalSession.mockResolvedValue({
    sessionId: "sess-1",
    approver: "alice",
    expiresAt: Date.now() + 600_000,
  });
  await user.click(screen.getByRole("button", { name: "开启审批会话" }));
  await user.type(screen.getByLabelText("审批人"), "alice");
  await user.type(screen.getByLabelText("操作令牌"), "op-token");
  const submitButtons = screen.getAllByRole("button", { name: "开启审批会话" });
  await user.click(submitButtons[submitButtons.length - 1]);
  await waitFor(() => {
    expect(m.openApprovalSession).toHaveBeenCalledWith("op-token", "alice");
  });
}

/** EXECUTED_UNVERIFIED = 执行腿结果不明，待人工核对。 */
function unverifiedReq(over: Partial<WithdrawalRequestDto> = {}): WithdrawalRequestDto {
  return req({
    requestId: "req-u1",
    amount: "777",
    status: "EXECUTED_UNVERIFIED",
    rejectionReason: "broadcast timeout, hash missing",
    ...over,
  });
}

async function renderPage() {
  const Page = (await import("../../pages/WithdrawalApprovalsPage")).default;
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
  vi.clearAllMocks();
});

afterEach(() => {
  cleanup();
});

describe("审批会话（受控审批）", () => {
  it("未开启会话：写操作禁用，且不渲染 JWT 输入", async () => {
    stubReads([req()]);
    await renderPage();

    await waitFor(() => {
      expect(screen.getByRole("button", { name: /批准/ })).toBeDisabled();
    });
    expect(screen.getByRole("button", { name: /拒绝/ })).toBeDisabled();
    expect(screen.queryByLabelText("访问令牌（JWT）")).not.toBeInTheDocument();
    expect(screen.getByText("只读模式")).toBeInTheDocument();
  });

  it("开启会话后按钮启用，批准携带 sessionId", async () => {
    const user = userEvent.setup();
    stubReads([req()]);
    m.openApprovalSession.mockResolvedValue({
      sessionId: "sess-1",
      approver: "alice",
      expiresAt: Date.now() + 600_000,
    });
    m.approveWithdrawal.mockResolvedValue(req({ status: "APPROVED" }));

    await renderPage();

    await user.click(screen.getByRole("button", { name: "开启审批会话" }));
    await user.type(screen.getByLabelText("审批人"), "alice");
    await user.type(screen.getByLabelText("操作令牌"), "op-token");
    const submitButtons = screen.getAllByRole("button", { name: "开启审批会话" });
    await user.click(submitButtons[submitButtons.length - 1]);

    await waitFor(() => {
      expect(m.openApprovalSession).toHaveBeenCalledWith("op-token", "alice");
    });
    await waitFor(() => {
      expect(screen.getByRole("button", { name: /批准/ })).toBeEnabled();
    });

    await user.click(screen.getByRole("button", { name: /批准/ }));
    await waitFor(() => {
      expect(m.approveWithdrawal).toHaveBeenCalledWith("req-1", "sess-1");
    });
  });
});

describe("待审批队列", () => {
  it("空队列显示空态文案，而不是空白页", async () => {
    stubReads([]);
    await renderPage();
    await waitFor(() => {
      expect(screen.getByText("当前没有待审批的提现")).toBeInTheDocument();
    });
  });

  it("渲染金额/币种/状态/地址与托管余额", async () => {
    stubReads([req()]);
    await renderPage();

    await waitFor(() => {
      expect(screen.getByText(/500/)).toBeInTheDocument();
    });
    expect(screen.getByText(/0xpayee/)).toBeInTheDocument();
    expect(screen.getByText("10")).toBeInTheDocument();
    expect(screen.getByText("1000")).toBeInTheDocument();
  });

  it("已执行完成的提现显示链上交易哈希", async () => {
    stubReads([req({ status: "EXECUTED", chainTxHash: "0xdeadbeef" })]);
    await renderPage();

    await waitFor(() => {
      expect(screen.getByText(/0xdeadbeef/)).toBeInTheDocument();
    });
  });
});

describe("白名单核对", () => {
  it("未加白：标红并给出明确警告", async () => {
    stubReads([req()]);
    m.checkWhitelist.mockResolvedValue({
      address: "0xpayee0000000000000000000000000000000001",
      whitelisted: false,
      firstTimeDelay: false,
    } as never);

    await renderPage();

    await waitFor(() => {
      expect(screen.getByText(/未加白/)).toBeInTheDocument();
    });
  });

  it("白名单查询失败只标记该地址为未知，不炸整页", async () => {
    stubReads([req()]);
    m.checkWhitelist.mockRejectedValue(new Error("boom"));

    await renderPage();

    await waitFor(() => {
      expect(screen.getByText(/白名单未知/)).toBeInTheDocument();
    });
  });
});

describe("待人工核对（EXECUTED_UNVERIFIED）", () => {
  it("列表展示单号/地址/金额/创建时间/结果不明原因", async () => {
    stubReads([], { hot: "10", cold: "1000" }, [unverifiedReq()]);
    await renderPage();

    await waitFor(() => {
      expect(screen.getByText("待人工核对（1 笔）")).toBeInTheDocument();
    });
    expect(screen.getByText(/777/)).toBeInTheDocument();
    expect(screen.getByText(/req-u1/)).toBeInTheDocument();
    expect(screen.getByText(/0xpayee/)).toBeInTheDocument();
    expect(screen.getByText(/broadcast timeout, hash missing/)).toBeInTheDocument();
  });

  it("已出账：提交裁决携带 executed=true 与 txHash", async () => {
    const user = userEvent.setup();
    stubReads([], { hot: "10", cold: "1000" }, [unverifiedReq()]);
    m.reconcileWithdrawal.mockResolvedValue(unverifiedReq({ status: "EXECUTED" }));

    await renderPage();
    await waitFor(() => {
      expect(screen.getByText("待人工核对（1 笔）")).toBeInTheDocument();
    });
    await openSession(user);

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "已出账" })).toBeEnabled();
    });
    await user.click(screen.getByRole("button", { name: "已出账" }));
    await user.type(screen.getByLabelText("链上交易哈希"), " 0xdeadbeef ");
    await user.click(screen.getByRole("button", { name: "提交裁决" }));

    await waitFor(() => {
      expect(m.reconcileWithdrawal).toHaveBeenCalledWith({
        approvalId: "req-u1",
        executed: true,
        txHash: "0xdeadbeef",
        sessionId: "sess-1",
      });
    });
  });

  it("未出账：提交裁决携带 executed=false 与 note", async () => {
    const user = userEvent.setup();
    stubReads([], { hot: "10", cold: "1000" }, [unverifiedReq()]);
    m.reconcileWithdrawal.mockResolvedValue(unverifiedReq({ status: "FAILED" }));

    await renderPage();
    await waitFor(() => {
      expect(screen.getByText("待人工核对（1 笔）")).toBeInTheDocument();
    });
    await openSession(user);

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "未出账" })).toBeEnabled();
    });
    await user.click(screen.getByRole("button", { name: "未出账" }));
    await user.type(screen.getByLabelText("核对说明"), "核对节点无此交易");
    await user.click(screen.getByRole("button", { name: "提交裁决" }));

    await waitFor(() => {
      expect(m.reconcileWithdrawal).toHaveBeenCalledWith({
        approvalId: "req-u1",
        executed: false,
        note: "核对节点无此交易",
        sessionId: "sess-1",
      });
    });
  });

  it("未开启会话：两种裁决按钮均禁用", async () => {
    stubReads([], { hot: "10", cold: "1000" }, [unverifiedReq()]);
    await renderPage();

    await waitFor(() => {
      expect(screen.getByRole("button", { name: "已出账" })).toBeDisabled();
    });
    expect(screen.getByRole("button", { name: "未出账" })).toBeDisabled();
  });
});

describe("错误可观测性", () => {
  it("401/403 统一提示服务未就绪，而不是让用户重新粘贴 JWT", async () => {
    stubReads();
    m.listPendingWithdrawals.mockRejectedValue(new wallet.WalletApiError(403, "forbidden"));

    await renderPage();

    await waitFor(() => {
      expect(screen.getByText(/托管钱包服务未就绪或无访问权限/)).toBeInTheDocument();
    });
    expect(screen.queryByText(/重新配置/)).not.toBeInTheDocument();
  });

  it("网络类错误走 danger 横幅", async () => {
    stubReads();
    m.listPendingWithdrawals.mockRejectedValue(new Error("network down"));

    await renderPage();

    await waitFor(() => {
      expect(screen.getByText(/network down/)).toBeInTheDocument();
    });
  });
});
