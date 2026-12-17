import { describe, expect, it } from "vitest";

/**
 * wallet-service 真实契约测试（默认整组 skip）。
 *
 * <p>与 `walletContract.test.ts`（读 Java 源码的静态校验）互补：这里**真连一次**
 * wallet-service，用来证明「路由存在、参数名正确、鉴权生效」。因为需要一台
 * 可达的服务 + 一把可用 JWT，默认不参与离线门禁：</p>
 *
 * <pre>
 * NEXUS_WALLET_BASE_URL=http://localhost:8083 \
 * NEXUS_WALLET_JWT=&lt;可选，服务身份 token&gt; \
 * npx vitest run test/walletLive.contract.test.ts
 * </pre>
 *
 * <p>断言原则：只验证**协议层**（状态码 / 是否 JSON / 是否带 code|message），
 * 不校验业务数据（真实数据随时在变）。因此服务里没有待核对记录也能通过。</p>
 */

/** wallet-service 根地址；未设置则整组 skip。 */
const BASE_URL = (process.env.NEXUS_WALLET_BASE_URL ?? "").replace(/\/+$/, "");

/** 服务身份 JWT（可选）：不带时断言 401/403 也视为契约成立。 */
const SERVICE_JWT = process.env.NEXUS_WALLET_JWT ?? "";

/** 单请求超时（按要求 5s）。 */
const REQUEST_TIMEOUT_MS = 5_000;

/** 极简 JSON 解析：返回 undefined 表示响应体不是合法 JSON。 */
function tryParseJson(text: string): unknown {
  try {
    return JSON.parse(text) as unknown;
  } catch {
    return undefined;
  }
}

/** 是否像 Java 未处理异常的堆栈（这类 500 说明路由存在但崩了，不算契约成立）。 */
function looksLikeStackTrace(text: string): boolean {
  return /\n\s*at [a-zA-Z0-9_.$]+\(/.test(text) || text.includes("java.lang.");
}

/** 由于无 BASE_URL 时整组被 skip，这里加一层运行期保险，避免误发请求。 */
function requireBaseUrl(): string {
  if (!BASE_URL) throw new Error("未设置 NEXUS_WALLET_BASE_URL，真实契约测试不应执行");
  return BASE_URL;
}

const liveDescribe = BASE_URL ? describe : describe.skip;

liveDescribe(
  BASE_URL
    ? `wallet-service 真实契约（${BASE_URL}）`
    : "wallet-service 真实契约（已跳过：未设置 NEXUS_WALLET_BASE_URL）",
  () => {
    it(
      "GET /withdrawal/unverified 返回 200/401/403，且响应是 JSON",
      async () => {
        if (!BASE_URL) return;
        const res = await fetch(`${requireBaseUrl()}/api/v1/wallet/withdrawal/unverified`, {
          method: "GET",
          headers: {
            Accept: "application/json",
            ...(SERVICE_JWT ? { Authorization: `Bearer ${SERVICE_JWT}` } : {}),
          },
          signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
        });
        const text = await res.text();
        const parsed = tryParseJson(text);

        // 只读队列：鉴权通过是 200，缺/弱 token 是 401/403 —— 三者都说明端点存在
        expect([200, 401, 403]).toContain(res.status);
        expect(
          parsed,
          `响应不是 JSON（status=${res.status}）：${text.slice(0, 200)}`,
        ).toBeDefined();

        if (res.status === 200) {
          // 契约要求是列表（元素结构不校验）
          expect(Array.isArray(parsed)).toBe(true);
        }
      },
      2 * REQUEST_TIMEOUT_MS,
    );

    it(
      "POST /withdrawal/reconcile 对不存在的单号返回 404（未带身份时至少是 4xx）",
      async () => {
        if (!BASE_URL) return;
        const url =
          `${requireBaseUrl()}/api/v1/wallet/withdrawal/reconcile` +
          "?approvalId=__nonexistent__&executed=false&note=contract";
        const res = await fetch(url, {
          method: "POST",
          headers: {
            Accept: "application/json",
            ...(SERVICE_JWT ? { Authorization: `Bearer ${SERVICE_JWT}` } : {}),
          },
          signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
        });
        const text = await res.text();
        const parsed = tryParseJson(text);

        // 200 说明不存在的单号也被「裁决成功」，属于资金安全的严重缺陷
        expect(res.status, "reconcile 对不存在的单号返回了 200").not.toBe(200);
        expect(res.status).toBeGreaterThanOrEqual(400);
        // 500 说明异常没被映射（2026-12-17 实测曾把所有情况吞成 500「Internal error」）：
        // 4xx 才代表「参数/状态/权限」被正确分类
        expect(
          res.status,
          `reconcile 失败被吞成 500（异常未映射）：${text.slice(0, 200)}`,
        ).toBeLessThan(500);

        // 带服务身份时锁定细分类别：单号不存在必须是 404（2026-12-17 拆分），
        // 不能再和「状态冲突」混成 409——运营据此决定「核对单号」还是「刷新列表」。
        if (SERVICE_JWT) {
          expect(
            res.status,
            `带 ADMIN 身份核对不存在的单号应回 404（实际 ${res.status}）：${text.slice(0, 200)}`,
          ).toBe(404);
        }

        // 必须是结构化错误体：含 code 或 message（证明不是被网关吞掉/改写成 HTML）
        const body = (parsed ?? {}) as { code?: unknown; message?: unknown; error?: unknown };
        const hasCodeOrMessage =
          (typeof body.code === "string" && body.code.length > 0) ||
          (typeof body.message === "string" && body.message.length > 0) ||
          (typeof body.error === "string" && body.error.length > 0);
        expect(hasCodeOrMessage, `错误体缺少 code/message：${text.slice(0, 200)}`).toBe(true);

        // 未处理异常的 500（带 Java 堆栈）不算契约成立
        expect(looksLikeStackTrace(text), `返回了未处理的 500 堆栈：${text.slice(0, 200)}`).toBe(
          false,
        );
      },
      2 * REQUEST_TIMEOUT_MS,
    );
  },
);
