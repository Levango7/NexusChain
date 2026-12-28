import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ApiError, authenticatedRequest } from "../../api/client";

function res(status: number, body: string): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    statusText: status === 200 ? "OK" : "Error",
    json: async () => JSON.parse(body),
    text: async () => body,
  } as unknown as Response;
}

let fetchMock: ReturnType<typeof vi.fn>;

beforeEach(() => {
  fetchMock = vi.fn();
  vi.stubGlobal("fetch", fetchMock);
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.clearAllMocks();
});

describe("merchant console BFF client", () => {
  it("uses the HttpOnly BFF session cookie; never sends API credentials or browser HMAC", async () => {
    fetchMock.mockResolvedValue(res(200, '{"data":[]}'));

    const result = await authenticatedRequest("/api/v1/payments?limit=20");

    expect(result).toEqual({ data: [] });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(String(url)).toMatch(/\/api\/merchant\/payments\?limit=20$/);
    expect(init.method).toBe("GET");
    expect(init.credentials).toBe("include");
    const headers = init.headers as Record<string, string>;
    expect(headers["X-NexusChain-ApiKey"]).toBeUndefined();
    expect(headers["X-NexusChain-ApiSecret"]).toBeUndefined();
    expect(headers["X-NexusChain-Signature"]).toBeUndefined();
    expect(headers["X-NexusChain-Timestamp"]).toBeUndefined();
  });

  it.each([
    ["/api/v1/payments/connectors", "/api/merchant/connectors"],
    ["/api/v1/payments/routing-rules", "/api/merchant/routing-rules"],
    ["/api/v1/fund-dashboard", "/api/merchant/fund-dashboard"],
  ])("maps allowlisted console read %s to %s", async (source, target) => {
    fetchMock.mockResolvedValue(res(200, "{}"));

    await authenticatedRequest(source);

    const [url] = fetchMock.mock.calls[0] as [string];
    expect(String(url)).toMatch(new RegExp(`${target}$`));
  });

  it("fails closed for non-GET requests until an explicit BFF write route exists", async () => {
    await expect(
      authenticatedRequest("/api/v1/payments/pay_1/refresh", { method: "POST" }),
    ).rejects.toMatchObject({ status: 400 });
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("rejects non-allowlisted paths instead of treating the BFF as an open proxy", async () => {
    await expect(authenticatedRequest("/api/v1/payments/pay_1")).rejects.toMatchObject({
      status: 400,
    });
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("uses the server error message for a 401 from the BFF", async () => {
    fetchMock.mockResolvedValue(res(401, '{"error":"Merchant session expired or invalid"}'));

    const error = await authenticatedRequest("/api/v1/payments").catch((e: unknown) => e);

    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({
      status: 401,
      message: "Merchant session expired or invalid",
      fromServer: true,
    });
  });
});
