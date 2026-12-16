import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import {
  walletRequest,
  listPendingWithdrawals,
  listUnverifiedWithdrawals,
  getCustodyBalance,
  checkWhitelist,
  openApprovalSession,
  approveWithdrawal,
  rejectWithdrawal,
  executeWithdrawal,
  reconcileWithdrawal,
  WalletApiError,
} from "../../api/wallet";

/**
 * FE-017 回归：wallet 客户端必须走同源 BFF 代理，且不携带任何浏览器侧 JWT。
 */
describe("api/wallet (BFF 代理)", () => {
  const fetchMock = vi.fn();

  beforeEach(() => {
    fetchMock.mockReset();
    vi.stubGlobal("fetch", fetchMock);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  const jsonResponse = (body: unknown, status = 200) =>
    new Response(JSON.stringify(body), {
      status,
      headers: { "Content-Type": "application/json" },
    });

  it("walletRequest 请求同源 /api/wallet 前缀，且不发送 Authorization", async () => {
    fetchMock.mockResolvedValue(jsonResponse({ ok: true }));

    await walletRequest("/withdrawal/pending");

    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe("/api/wallet/withdrawal/pending");
    expect(init.method).toBe("GET");
    const headers = init.headers as Record<string, string>;
    expect(headers.Authorization).toBeUndefined();
    expect(headers.authorization).toBeUndefined();
  });

  it("非 2xx 抛 WalletApiError，并保留后端错误码", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse(
        {
          code: "WALLET_APPROVAL_REQUIRES_USER_IDENTITY",
          message: "审批需要可审计的审批人身份",
        },
        403,
      ),
    );

    await expect(approveWithdrawal("req-1", "sess-1")).rejects.toMatchObject({
      name: "WalletApiError",
      status: 403,
      code: "WALLET_APPROVAL_REQUIRES_USER_IDENTITY",
    });
  });

  it("204/空响应返回 undefined", async () => {
    fetchMock.mockResolvedValue(new Response(null, { status: 204 }));
    await expect(walletRequest("/custody/balance")).resolves.toBeUndefined();

    fetchMock.mockResolvedValue(new Response("", { status: 200 }));
    await expect(walletRequest("/custody/balance")).resolves.toBeUndefined();
  });

  it("错误响应体不是 JSON 时保留 HTTP 文案", async () => {
    fetchMock.mockResolvedValue(new Response("<html>bad gateway</html>", { status: 502 }));

    const err = await walletRequest("/custody/balance").catch((e) => e);
    expect(err).toBeInstanceOf(WalletApiError);
    expect((err as WalletApiError).status).toBe(502);
    expect((err as WalletApiError).code).toBeNull();
  });

  it("wallet-service 的 {error} 错误体也会作为可读文案（409 场景）", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse({ error: "确认已出账必须提供链上交易哈希（txHash）" }, 400),
    );

    await expect(
      reconcileWithdrawal({
        approvalId: "WD-1",
        executed: true,
        sessionId: "sess-1",
      }),
    ).rejects.toMatchObject({
      name: "WalletApiError",
      status: 400,
      message: "确认已出账必须提供链上交易哈希（txHash）",
    });
  });

  it("同时存在 message 与 error 时优先 message（BFF 层形状优先）", async () => {
    fetchMock.mockResolvedValue(
      jsonResponse({ message: "审批会话已过期", error: "Forbidden" }, 401),
    );

    const err = await walletRequest("/custody/balance").catch((e) => e);
    expect((err as WalletApiError).message).toBe("审批会话已过期");
  });

  it("只读端点映射到 BFF 白名单路径", async () => {
    fetchMock.mockImplementation(async () => jsonResponse([]));

    await listPendingWithdrawals();
    await getCustodyBalance();
    await checkWhitelist("0xABC");

    const urls = fetchMock.mock.calls.map((c) => (c as [string])[0]);
    expect(urls).toEqual([
      "/api/wallet/withdrawal/pending",
      "/api/wallet/custody/balance",
      "/api/wallet/whitelist/check?address=0xABC",
    ]);
  });

  it("白名单地址做 URL 编码", async () => {
    fetchMock.mockResolvedValue(jsonResponse({ whitelisted: true }));

    await checkWhitelist("0x12 34&x=1");

    const [url] = fetchMock.mock.calls[0] as [string];
    expect(url).toBe("/api/wallet/whitelist/check?address=0x12%2034%26x%3D1");
  });

  it("写操作使用 POST 且携带审批会话", async () => {
    fetchMock.mockImplementation(async () => jsonResponse({ requestId: "req-1" }));

    await approveWithdrawal("req-1", "sess-1");
    await rejectWithdrawal("req-2", "金额异常", "sess-1");
    await executeWithdrawal("req-3", "sess-1");

    const calls = fetchMock.mock.calls as Array<[string, RequestInit]>;
    expect(calls.map(([url]) => url)).toEqual([
      "/api/wallet/withdrawal/approve?approvalId=req-1",
      "/api/wallet/withdrawal/reject?approvalId=req-2&reason=%E9%87%91%E9%A2%9D%E5%BC%82%E5%B8%B8",
      "/api/wallet/withdrawal/execute?approvalId=req-3",
    ]);
    expect(calls.every(([, init]) => init.method === "POST")).toBe(true);
    expect(
      calls.every(
        ([, init]) => (init.headers as Record<string, string>)["X-Approval-Session"] === "sess-1",
      ),
    ).toBe(true);
  });

  it("审批会话：POST /session，携带 operator token 与审批人", async () => {
    fetchMock.mockImplementation(async () =>
      jsonResponse({ sessionId: "sess-1", approver: "alice", expiresAt: 1 }, 201),
    );

    const session = await openApprovalSession("op-token", "alice");

    expect(session.sessionId).toBe("sess-1");
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe("/api/wallet/session");
    expect(init.method).toBe("POST");
    const headers = init.headers as Record<string, string>;
    expect(headers["X-Operator-Token"]).toBe("op-token");
    expect(headers["Content-Type"]).toBe("application/json");
    expect(init.body).toBe(JSON.stringify({ approver: "alice" }));
  });

  it("待人工核对队列走只读路径 /withdrawal/unverified", async () => {
    fetchMock.mockResolvedValue(jsonResponse([]));

    await listUnverifiedWithdrawals();

    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe("/api/wallet/withdrawal/unverified");
    expect(init.method).toBe("GET");
  });

  it("人工核对裁决：POST reconcile，携带会话与 executed/txHash/note", async () => {
    fetchMock.mockImplementation(async () => jsonResponse({ requestId: "req-1" }));

    await reconcileWithdrawal({
      approvalId: "req-1",
      executed: true,
      txHash: "0xdeadbeef",
      sessionId: "sess-1",
    });
    // 未提供 txHash 时不发送空参数（executed=false 走 note）
    await reconcileWithdrawal({
      approvalId: "req-2",
      executed: false,
      note: "链上无此交易",
      sessionId: "sess-1",
    });

    const calls = fetchMock.mock.calls as Array<[string, RequestInit]>;
    expect(calls.map(([url]) => url)).toEqual([
      "/api/wallet/withdrawal/reconcile?approvalId=req-1&executed=true&txHash=0xdeadbeef",
      "/api/wallet/withdrawal/reconcile?approvalId=req-2&executed=false&note=%E9%93%BE%E4%B8%8A%E6%97%A0%E6%AD%A4%E4%BA%A4%E6%98%93",
    ]);
    expect(calls.every(([, init]) => init.method === "POST")).toBe(true);
    expect(
      calls.every(
        ([, init]) => (init.headers as Record<string, string>)["X-Approval-Session"] === "sess-1",
      ),
    ).toBe(true);
  });
});
