import { test, expect, type Page } from "@playwright/test";
import { randomUUID } from "node:crypto";
import type { IncomingMessage, ServerResponse } from "node:http";
import { startBff, wallet } from "./bff-harness";

test.beforeAll(async () => {
  await startBff();
});

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "http://127.0.0.1:3000",
  "Access-Control-Allow-Methods": "GET,POST,OPTIONS",
  "Access-Control-Allow-Headers": "*",
};

async function expectMobileNoOverflow(page: Page) {
  await page.setViewportSize({ width: 390, height: 844 });
  expect(
    await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1),
  ).toBe(true);
  await expect(page.locator("body")).not.toContainText("undefined");
  await page.setViewportSize({ width: 1280, height: 800 });
}

async function saveTestCredentials(page: Page) {
  await page.goto("/settings");
  await page.locator("#api-key").fill(randomUUID().replace(/-/g, ""));
  await page.locator("#api-secret").fill(randomUUID().replace(/-/g, ""));
  await page.getByRole("button", { name: "保存凭证" }).click();
  await expect(page.getByText("凭证已保存到会话")).toBeVisible();
}

test("首页真渲染：core 数据落到页面，且没有 undefined 契约泄漏", async ({ page }) => {
  await page.goto("/");
  const firstBlock = page.locator("main section").first().locator("div[role=button]").first();
  await expect(firstBlock).toContainText("#42");
  await expect(firstBlock).toContainText("0xabc");
  const firstTx = page.locator("main section").nth(1).locator("div[role=button]").first();
  await expect(firstTx).toContainText("0xt1");
  await expect(page.locator("body")).not.toContainText("undefined");
});

test("桌面几何：主内容居中、双栏同顶同高、gap-6，无横向溢出", async ({ page }) => {
  await page.goto("/");
  const main = page.locator("main");
  const sections = main.locator("section");
  await expect(sections).toHaveCount(2);
  const mainBox = await main.boundingBox();
  expect(mainBox).not.toBeNull();
  // HomePage 明确使用 max-w-6xl mx-auto：1280 视口下应水平居中（±1px）。
  expect(Math.abs(mainBox!.x + mainBox!.width / 2 - 640)).toBeLessThanOrEqual(1);
  const a = await sections.nth(0).boundingBox();
  const b = await sections.nth(1).boundingBox();
  expect(Math.abs(a!.y - b!.y)).toBeLessThanOrEqual(1);
  expect(Math.abs(a!.height - b!.height)).toBeLessThanOrEqual(2);
  // Tailwind gap-6 = 24px；首栏右边到次栏左边的距离应恰为 24px（±1px）。
  expect(Math.abs(a!.x + a!.width + 24 - b!.x)).toBeLessThanOrEqual(1);
  expect(
    await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1),
  ).toBe(true);
});

test("移动视口：双栏退化为单栏，仍无横向溢出", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto("/");
  const sections = page.locator("main section");
  const a = await sections.nth(0).boundingBox();
  const b = await sections.nth(1).boundingBox();
  expect(b!.y).toBeGreaterThanOrEqual(a!.y + a!.height - 1);
  expect(
    await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1),
  ).toBe(true);
});

test("搜索联调：输入高度回车 → /block/42；块卡键盘 Enter 也可达", async ({ page }) => {
  await page.goto("/");
  await page.locator('input[type="text"]').fill("42");
  await page.locator('input[type="text"]').press("Enter");
  await expect(page).toHaveURL(/\/block\/42$/);
  await page.goto("/");
  const firstBlock = page.locator("main section").first().locator("div[role=button]").first();
  await firstBlock.focus();
  await page.keyboard.press("Enter");
  await expect(page).toHaveURL(/\/block\/42$/);
});

test("资金看板：三张长表实际滚动后表头仍钉在各自容器顶部", async ({ page }) => {
  const rows = Array.from({ length: 30 }, (_, i) => ({
    txNo: `TX-${i}`,
    operationType: "PAYMENT_IN",
    direction: "CREDIT",
    amount: 1000 + i,
    balanceBefore: 11000 + i,
    balanceAfter: 12000 + i,
    reference: `ORD-${i}`,
    createdAt: "2026-10-24T10:00:00",
  }));
  const payload = {
    merchantId: 1,
    fundOverview: {
      balance: 12000,
      frozen: 0,
      reserve: 100,
      totalAssets: 12100,
      balanceStatus: "ACTIVE",
      alertFlag: null,
    },
    transactionTrend: Array.from({ length: 30 }, (_, i) => ({
      date: `2026-10-${String((i % 28) + 1).padStart(2, "0")}`,
      totalCredit: 1000 + i,
      totalDebit: 100,
      netFlow: 900 + i,
      creditCount: 2,
      debitCount: 1,
    })),
    recentTransactions: rows,
    anomalyMonitor: {
      hasAlert: true,
      alertLevel: "NEGATIVE_BALANCE",
      anomalyCount: rows.length,
      anomalies: rows.map((row) => ({ ...row, operationType: "REFUND" })),
    },
    generatedAt: "2026-10-24T12:00:00",
  };
  const corsHeaders = {
    "Access-Control-Allow-Origin": "http://127.0.0.1:3000",
    "Access-Control-Allow-Methods": "GET,OPTIONS",
    "Access-Control-Allow-Headers": "*",
  };
  await page.route("**/api/merchant/fund-dashboard", async (route) => {
    if (route.request().method() === "OPTIONS") {
      await route.fulfill({ status: 200, headers: corsHeaders, body: "" });
      return;
    }
    await route.fulfill({
      status: 200,
      headers: { ...corsHeaders, "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
  });

  await page.goto("/settings");
  await page.locator("#api-key").fill(randomUUID().replace(/-/g, ""));
  await page.locator("#api-secret").fill(randomUUID().replace(/-/g, ""));
  await page.getByRole("button", { name: "保存凭证" }).click();
  await expect(page.getByText("凭证已保存到会话")).toBeVisible();
  await page.goto("/fund");
  const tables = page.locator("table");
  await expect(tables).toHaveCount(3);

  for (let i = 0; i < 3; i++) {
    const container = tables.nth(i).locator("..");
    await container.focus();
    await expect(container).toBeFocused();
    await page.keyboard.press("PageDown");
    await expect.poll(() => container.evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
    await container.evaluate((el) => {
      el.scrollTop = el.scrollHeight;
    });
    await expect.poll(() => container.evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
    const containerBox = await container.boundingBox();
    const headerBox = await tables.nth(i).locator("thead th").first().boundingBox();
    expect(Math.abs(headerBox!.y - containerBox!.y)).toBeLessThanOrEqual(2);
  }
});

test("只读详情、合约与跨链页：真实 BFF 数据可见且移动端无溢出", async ({ page }) => {
  const cases = [
    { path: "/block/42", proof: "0xabc" },
    { path: "/tx/0xt1", proof: "0xt1" },
    { path: "/address/0xa", proof: "12345" },
    { path: "/contracts", proof: "0xcontract" },
    { path: "/contracts/0xcontract", proof: "0xcode" },
    { path: "/crosschain", proof: "跨链桥功能保留未启用" },
  ];
  for (const item of cases) {
    await page.goto(item.path);
    await expect(page.locator("body")).toContainText(item.proof);
    await expectMobileNoOverflow(page);
  }
});

test("设置页：凭证保存后为已认证态且不持久化 secret、主题切换与移动布局都生效", async ({
  page,
}) => {
  await saveTestCredentials(page);
  await expect(page.locator("#api-secret")).toHaveValue("");
  await expect(page.getByText("已认证")).toBeVisible();
  expect(await page.evaluate(() => localStorage.getItem("nexus_api_secret"))).toBeNull();
  await page.getByRole("button", { name: "亮色" }).click();
  await expect(page.locator("html")).toHaveAttribute("data-theme", "light");
  await expectMobileNoOverflow(page);
});

test("支付编排：未配置时先引导，配置后支付/连接器/规则真数据可达", async ({ page }) => {
  await page.goto("/orchestration");
  await expect(page.getByText("需要商户认证 — 请在设置中配置 API Key")).toBeVisible();
  await expect(page.getByRole("link", { name: "前往设置" })).toHaveAttribute("href", "/settings");

  await page.route("**/api/merchant/**", async (route) => {
    const request = route.request();
    if (request.method() === "OPTIONS") {
      await route.fulfill({ status: 200, headers: CORS_HEADERS, body: "" });
      return;
    }
    const url = new URL(request.url());
    if (url.pathname === "/api/merchant/session") {
      await route.continue();
      return;
    }
    let payload: unknown = { message: "not found" };
    let status = 404;
    if (url.pathname === "/api/merchant/payments" && url.search === "?limit=20") {
      status = 200;
      payload = {
        data: [
          {
            id: "pay-e2e-1",
            amount: "12.50",
            currency: "NEX",
            status: "SUCCEEDED",
            connector: "chain",
            created_at: "2026-10-24T10:00:00",
          },
        ],
      };
    } else if (url.pathname === "/api/merchant/connectors") {
      status = 200;
      payload = [
        {
          id: "connector-e2e",
          display_name: "Chain Sandbox",
          active: true,
          type: "chain",
          fee_bps: 25,
          currencies: ["NEX"],
        },
      ];
    } else if (url.pathname === "/api/merchant/routing-rules") {
      status = 200;
      payload = [
        {
          id: "rule-e2e",
          name: "Priority Rule",
          strategy: "priority",
          connectors: ["connector-e2e"],
          priority: 1,
        },
      ];
    }
    await route.fulfill({
      status,
      headers: { ...CORS_HEADERS, "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
  });
  await saveTestCredentials(page);
  await page.goto("/orchestration");
  await expect(page.getByText("pay-e2e-1")).toBeVisible();
  await page.getByRole("tab", { name: "连接器" }).click();
  await expect(page.getByText("Chain Sandbox")).toBeVisible();
  await page.getByRole("tab", { name: "规则" }).click();
  await expect(page.getByText("Priority Rule")).toBeVisible();
  const paymentsTab = page.getByRole("tab", { name: "支付" });
  await paymentsTab.focus();
  await page.keyboard.press("ArrowRight");
  await expect(page.getByRole("tab", { name: "连接器" })).toBeFocused();
  await expect(page.getByRole("tab", { name: "连接器" })).toHaveAttribute("aria-selected", "true");
  await page.keyboard.press("End");
  await expect(page.getByRole("tab", { name: "规则" })).toBeFocused();
  await page.keyboard.press("Home");
  await expect(paymentsTab).toBeFocused();
  await expect(paymentsTab).toHaveAttribute("aria-selected", "true");
  await expectMobileNoOverflow(page);
});

test("提现审批：开启审批会话 → 余额/队列/白名单真实 HTTP 数据可见", async ({ page }) => {
  const payee = "0xpayee0000000000000000000000000000000001";
  wallet.handler = (req, res) => {
    const url = new URL(req.url ?? "/", "http://127.0.0.1");
    let payload: unknown = { message: "not found" };
    let status = 404;
    if (url.pathname === "/api/v1/wallet/withdrawal/pending" ||
        url.pathname === "/api/v1/wallet/withdrawal/queue") {
      status = 200;
      payload = [
        {
          requestId: "wd-e2e-1",
          toAddress: payee,
          amount: "50",
          currency: "NEX",
          status: "PENDING",
          approvers: [],
          requiredApprovers: 2,
          approvedCount: 0,
          chainTxHash: null,
          rejectionReason: null,
          createdAt: "2026-10-24T10:00:00",
          executedAt: null,
        },
      ];
    } else if (url.pathname === "/api/v1/wallet/withdrawal/unverified") {
      status = 200;
      payload = [];
    } else if (url.pathname === "/api/v1/wallet/custody/balance") {
      status = 200;
      payload = { hot: "10", cold: "1000" };
    } else if (url.pathname === "/api/v1/wallet/whitelist/check") {
      status = 200;
      payload = { address: payee, whitelisted: true, firstTimeDelay: false };
    }
    res.writeHead(status, { "Content-Type": "application/json" });
    res.end(JSON.stringify(payload));
  };
  await page.goto("/wallet/approvals");
  await expect(page.getByText("只读模式")).toBeVisible();
  await page.getByRole("button", { name: "开启审批会话" }).click();
  await page.locator("#operator-token").fill("e2e-operator-token");
  await page.locator("#approver-name").fill("审批人A");
  await page.locator("form").getByRole("button", { name: "开启审批会话" }).click();
  await expect(page.getByText("审批会话已开启 · 审批人：审批人A")).toBeVisible();
  await expect(page.getByText("待审批（1 笔）")).toBeVisible();
  await expect(page.getByText("50 NEX")).toBeVisible();
  await expect(page.getByText(payee)).toBeVisible();
  await expect(page.getByText("热钱包余额")).toBeVisible();
  await expectMobileNoOverflow(page);
});

test("404：未知路由有明确空态与回首页出口", async ({ page }) => {
  await page.goto("/definitely-not-a-page");
  await expect(page.getByRole("heading", { name: "页面不存在" })).toBeVisible();
  await expect(page.getByRole("link", { name: "返回首页" })).toHaveAttribute("href", "/");
  await expectMobileNoOverflow(page);
});

test("合约页：加载、空态、错误、重试四态都可辨且可恢复", async ({ page }) => {
  let release!: () => void;
  await page.route("**/api/contracts", async (route) => {
    await new Promise<void>((resolve) => {
      release = resolve;
    });
    await route.fulfill({
      status: 200,
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify([
        {
          address: "0xcontract",
          creator: "0xcreator",
          codeHash: "0xcode",
          wasmCode: "0061736d",
          createdAt: 1_700_000_000,
        },
      ]),
    });
  });
  await page.goto("/contracts", { waitUntil: "domcontentloaded" });
  await expect(page.getByText("加载合约中...")).toBeVisible();
  await expect.poll(() => release !== undefined).toBe(true);
  release();
  await expect(page.getByText("0xcontract")).toBeVisible();
  await page.unroute("**/api/contracts");

  await page.route("**/api/contracts", async (route) => {
    await route.fulfill({
      status: 200,
      headers: { "Content-Type": "application/json" },
      body: "[]",
    });
  });
  await page.goto("/contracts");
  await expect(page.getByText("暂无已部署合约")).toBeVisible();
  await page.unroute("**/api/contracts");

  await page.route("**/api/contracts", async (route) => {
    await route.fulfill({
      status: 500,
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ error: "加载合约失败" }),
    });
  });
  await page.goto("/contracts");
  await expect(page.getByRole("alert")).toContainText("加载合约失败");
  await page.unroute("**/api/contracts");
  await page.getByRole("button", { name: "重试" }).click();
  await expect(page.getByText("0xcontract")).toBeVisible();
});

test("支付编排：401 与 500 分别映射，旧数据不会残留", async ({ page }) => {
  let failureStatus = 401;
  await page.route("**/api/merchant/**", async (route) => {
    const request = route.request();
    if (request.method() === "OPTIONS") {
      await route.fulfill({ status: 200, headers: CORS_HEADERS, body: "" });
      return;
    }
    if (new URL(request.url()).pathname === "/api/merchant/session") {
      await route.continue();
      return;
    }
    await route.fulfill({
      status: failureStatus,
      headers: { ...CORS_HEADERS, "Content-Type": "application/json" },
      body: JSON.stringify({
        code: failureStatus,
        message: failureStatus === 401 ? "Missing API key" : "服务异常",
      }),
    });
  });
  await saveTestCredentials(page);
  await page.goto("/orchestration");
  await expect(page.getByText("需要商户认证 — 请在设置中配置 API Key")).toBeVisible();
  failureStatus = 500;
  await page.goto("/orchestration");
  await expect(page.locator("main")).toContainText("请求失败 (500): 服务异常");
  await expect(page.locator("main")).not.toContainText("pay-e2e-1");
});

test("提现审批：鉴权失败与上游不可达明确分流且可重取", async ({ page }) => {
  const payee = "0xpayee0000000000000000000000000000001";
  const pendingOk = (req: IncomingMessage, res: ServerResponse) => {
    const url = new URL(req.url ?? "/", "http://127.0.0.1");
    let payload: unknown = { message: "not found" };
    let status = 404;
    if (url.pathname === "/api/v1/wallet/withdrawal/pending" ||
        url.pathname === "/api/v1/wallet/withdrawal/queue") {
      status = 200;
      payload = [
        {
          requestId: "wd-e2e-1",
          toAddress: payee,
          amount: "50",
          currency: "NEX",
          status: "PENDING",
          approvers: [],
          requiredApprovers: 2,
          approvedCount: 0,
          chainTxHash: null,
          rejectionReason: null,
          createdAt: "2026-10-24T10:00:00",
          executedAt: null,
        },
      ];
    } else if (url.pathname === "/api/v1/wallet/withdrawal/unverified") {
      status = 200;
      payload = [];
    } else if (url.pathname === "/api/v1/wallet/custody/balance") {
      status = 200;
      payload = { hot: "10", cold: "1000" };
    } else if (url.pathname === "/api/v1/wallet/whitelist/check") {
      status = 200;
      payload = { address: payee, whitelisted: true, firstTimeDelay: false };
    }
    res.writeHead(status, { "Content-Type": "application/json" });
    res.end(JSON.stringify(payload));
  };

  // 鉴权类失败：上游 401 → BFF 透传 401 → 页面归一为「托管钱包服务未就绪」。
  wallet.handler = (_req, res) => {
    res.writeHead(401, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ message: "expired" }));
  };
  await page.goto("/wallet/approvals");
  await expect(page.getByText("托管钱包服务未就绪或无访问权限")).toBeVisible();

  // 可用性类失败：上游连接被销毁 → BFF fetch 失败 → 502 → 页面显示「请求失败 (502)」。
  wallet.handler = (req) => {
    req.socket.destroy();
  };
  await page.getByRole("button", { name: "刷新" }).click();
  await expect(page.getByText("请求失败 (502)")).toBeVisible();

  // 恢复上游后手动重取成功。
  wallet.handler = pendingOk;
  await page.getByRole("button", { name: "刷新" }).click();
  await expect(page.getByText("待审批（1 笔）")).toBeVisible();
  await expect(page.getByText("50 NEX")).toBeVisible();
});

test("清除凭证弹窗：Escape 关闭并把焦点还给触发按钮", async ({ page }) => {
  await saveTestCredentials(page);
  const clear = page.getByRole("button", { name: "清除凭证" });
  await clear.focus();
  await clear.click();
  await expect(page.getByRole("dialog")).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(clear).toBeFocused();
});
