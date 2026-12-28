import { test, expect, type Page } from "@playwright/test";
import AxeBuilder from "@axe-core/playwright";
import { randomUUID } from "node:crypto";
import { startBff, wallet } from "./bff-harness";

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "http://127.0.0.1:3000",
  "Access-Control-Allow-Methods": "GET,POST,OPTIONS",
  "Access-Control-Allow-Headers": "*",
};

test.beforeAll(async () => {
  await startBff();
});

async function expectNoViolations(page: Page, label: string) {
  const result = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"])
    .analyze();
  expect(
    result.violations.map((violation) => ({
      id: violation.id,
      impact: violation.impact,
      nodes: violation.nodes.map((node) => ({ target: node.target, summary: node.failureSummary })),
    })),
    label,
  ).toEqual([]);
}

async function saveTestCredentials(page: Page) {
  await page.goto("/settings");
  await page.locator("#api-key").fill(randomUUID().replace(/-/g, ""));
  await page.locator("#api-secret").fill(randomUUID().replace(/-/g, ""));
  await page.getByRole("button", { name: "保存凭证" }).click();
  await expect(page.getByText("凭证已保存到会话")).toBeVisible();
}

test("axe WCAG A/AA：全部公开页面零违规", async ({ page }) => {
  test.setTimeout(120_000);
  const paths = [
    "/",
    "/block/42",
    "/tx/0xt1",
    "/address/0xa",
    "/contracts",
    "/contracts/0xcontract",
    "/crosschain",
    "/definitely-not-a-page",
  ];
  for (const path of paths) {
    await page.goto(path);
    await expect(page.locator("main")).toBeVisible();
    await expectNoViolations(page, `WCAG violations on ${path}`);
  }
  await page.goto("/settings");
  await expect(page.locator("main")).toBeVisible();
  await expectNoViolations(page, "WCAG violations on /settings");
});

test("axe WCAG A/AA：资金、编排、提现保护页数据态零违规", async ({ page }) => {
  test.setTimeout(120_000);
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
    let payload: unknown = {};
    if (url.pathname === "/api/merchant/fund-dashboard") {
      payload = {
        merchantId: 1,
        fundOverview: {
          balance: 100,
          frozen: 0,
          reserve: 10,
          totalAssets: 110,
          balanceStatus: "ACTIVE",
          alertFlag: null,
        },
        transactionTrend: [],
        recentTransactions: [],
        anomalyMonitor: { hasAlert: false, alertLevel: null, anomalyCount: 0, anomalies: [] },
        generatedAt: "2026-10-24T12:00:00",
      };
    } else if (url.pathname === "/api/merchant/payments" && url.search === "?limit=20") {
      payload = {
        data: [
          {
            id: "pay-a11y",
            amount: "1",
            currency: "NEX",
            status: "SUCCEEDED",
            connector: "chain",
            created_at: "2026-10-24T10:00:00",
          },
        ],
      };
    } else if (url.pathname === "/api/merchant/connectors") {
      payload = [
        {
          id: "connector-a11y",
          display_name: "Chain Sandbox",
          active: true,
          type: "chain",
          fee_bps: 25,
          currencies: ["NEX"],
        },
      ];
    } else if (url.pathname === "/api/merchant/routing-rules") {
      payload = [
        {
          id: "rule-a11y",
          name: "Priority Rule",
          strategy: "priority",
          connectors: ["connector-a11y"],
          priority: 1,
        },
      ];
    }
    await route.fulfill({
      status: 200,
      headers: { ...CORS_HEADERS, "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });
  });
  await saveTestCredentials(page);
  for (const path of ["/fund", "/orchestration"]) {
    await page.goto(path);
    await expect(page.locator("main")).toBeVisible();
    await expectNoViolations(page, `WCAG violations on ${path}`);
  }

  wallet.handler = (req, res) => {
    const url = new URL(req.url ?? "/", "http://127.0.0.1");
    let payload: unknown = [];
    if (url.pathname === "/api/v1/wallet/custody/balance") payload = { hot: "10", cold: "1000" };
    if (url.pathname === "/api/v1/wallet/whitelist/check") {
      payload = { address: "0xpayee", whitelisted: true, firstTimeDelay: false };
    }
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(JSON.stringify(payload));
  };
  await page.goto("/wallet/approvals");
  await expect(page.getByText("只读模式")).toBeVisible();
  await expectNoViolations(page, "WCAG violations on wallet connection form");
});

test("设置页亮色主题 axe WCAG A/AA 零违规", async ({ page }) => {
  await page.goto("/settings");
  await page.getByRole("button", { name: "亮色" }).click();
  await expect(page.locator("html")).toHaveAttribute("data-theme", "light");
  await expectNoViolations(page, "WCAG violations on light settings");
  const darkThemeButton = page.getByRole("button", { name: "暗色" });
  await darkThemeButton.hover();
  await expectNoViolations(page, "WCAG violations on light settings ghost hover");
  const transitionProperty = await darkThemeButton.evaluate(
    (element) => getComputedStyle(element).transitionProperty,
  );
  expect(transitionProperty).not.toContain("color");
});

test("设置页系统亮色首屏：返回链接无颜色过渡", async ({ page }) => {
  await page.emulateMedia({ colorScheme: "light" });
  await page.goto("/settings");
  await expect(page.locator("html")).toHaveAttribute("data-theme", "light");
  const backLink = page.getByRole("link", { name: "返回" });
  await expect(backLink).toBeVisible();
  const transitionProperty = await backLink.evaluate(
    (element) => getComputedStyle(element).transitionProperty,
  );
  expect(transitionProperty).not.toContain("color");
});
