import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import {
  walletRequest,
  listPendingWithdrawals,
  getCustodyBalance,
  checkWhitelist,
  approveWithdrawal,
  rejectWithdrawal,
  executeWithdrawal,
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

    await expect(approveWithdrawal("req-1")).rejects.toMatchObject({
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

  it("写操作使用 POST（由 BFF 决定是否放行）", async () => {
    fetchMock.mockImplementation(async () => jsonResponse({ requestId: "req-1" }));

    await approveWithdrawal("req-1");
    await rejectWithdrawal("req-2", "金额异常");
    await executeWithdrawal("req-3");

    const calls = fetchMock.mock.calls as Array<[string, RequestInit]>;
    expect(calls.map(([url]) => url)).toEqual([
      "/api/wallet/withdrawal/approve?approvalId=req-1",
      "/api/wallet/withdrawal/reject?approvalId=req-2&reason=%E9%87%91%E9%A2%9D%E5%BC%82%E5%B8%B8",
      "/api/wallet/withdrawal/execute?approvalId=req-3",
    ]);
    expect(calls.every(([, init]) => init.method === "POST")).toBe(true);
  });
});
