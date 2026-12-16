import { existsSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import { WALLET_ADMIN_ROUTES, WALLET_READ_ROUTES, WALLET_WRITE_ROUTES } from "../src/walletProxy";

/**
 * BFF ↔ wallet-service 的**静态**契约校验（离线，必跑）。
 *
 * <p>背景：BFF 是 wallet-service 的薄代理，参数名/HTTP 方法靠约定而非类型系统保证。
 * 历史上上游改过端点或参数名时，BFF 侧只在运行期拿到 400/404，且错误被当成
 * 「用户输入不合法」——很难发现。这里直接读 Java 控制器源码做断言，把
 * 跨语言契约加入回归门禁。</p>
 *
 * <p>注意：本文件**只读** Java 源码，不修改；路径可用
 * `NEXUS_WALLET_CONTROLLER_JAVA` 覆盖。文件缺失时测试失败（不静默 skip），
 * 否则契约检查会被静默跳过而失去意义。</p>
 */

/** wallet-service 控制器源码路径：默认按 monorepo 相对位置推导。 */
const CONTROLLER_PATH =
  process.env.NEXUS_WALLET_CONTROLLER_JAVA ??
  fileURLToPath(
    new URL(
      "../../../nexus-wallet-service/src/main/java/org/nexus/walletsvc/controller/WalletController.java",
      import.meta.url,
    ),
  );

/** 失败信息里统一出现的提示语，便于定位「该改哪一侧」。 */
const SYNC_HINT = "BFF 代理参数需同步";

/**
 * 断言 Java 侧与 BFF 侧保持一致；不满足时抛出带提示语的错误。
 *
 * @param ok     断言条件
 * @param detail 具体差异描述（含端点/参数名）
 */
function assertSynced(ok: boolean, detail: string): void {
  if (!ok) {
    throw new Error(`${SYNC_HINT}：${detail}（对照文件：${CONTROLLER_PATH}）`);
  }
}

/** 读取控制器源码；文件不存在时直接失败并给出路径。 */
function readController(): string {
  assertSynced(existsSync(CONTROLLER_PATH), `未找到 wallet-service 控制器文件 ${CONTROLLER_PATH}`);
  return readFileSync(CONTROLLER_PATH, "utf8");
}

/**
 * 截取某个注解起始的方法片段（到方法体结束的 `    }` 为止）。
 *
 * @param source Java 源码
 * @param needle 起始标记（如 `@PostMapping("/withdrawal/reconcile")`）
 */
function methodSlice(source: string, needle: string): string {
  const start = source.indexOf(needle);
  assertSynced(start >= 0, `wallet-service 控制器中缺少 ${needle}`);
  const end = source.indexOf("\n    }", start);
  return source.slice(start, end < 0 ? start + 1200 : end);
}

describe("wallet-service 契约：只读队列端点", () => {
  it("控制器文件可读（缺失即失败，不静默跳过）", () => {
    const source = readController();
    expect(source).toContain('@RequestMapping("/api/v1/wallet")');
    expect(source).toContain("class WalletController");
  });

  it("待核对队列 / 待审批队列都是 GET 映射", () => {
    const source = readController();
    for (const path of ["/withdrawal/unverified", "/withdrawal/pending"]) {
      assertSynced(
        source.includes(`@GetMapping("${path}")`),
        `BFF 代理的只读路径 ${path} 在 wallet-service 中不是 @GetMapping`,
      );
    }
  });
});

describe("wallet-service 契约：提现决策端点", () => {
  it("approve / reject / execute / reconcile 都是 POST 映射", () => {
    const source = readController();
    for (const path of [
      "/withdrawal/approve",
      "/withdrawal/reject",
      "/withdrawal/execute",
      "/withdrawal/reconcile",
    ]) {
      assertSynced(
        source.includes(`@PostMapping("${path}")`),
        `BFF 代理的写路径 ${path} 在 wallet-service 中不是 @PostMapping`,
      );
    }
  });

  it("reconcile 的参数名与必填性和 BFF 一致（approvalId/executed 必填，txHash/note 可选）", () => {
    const reconcile = methodSlice(readController(), '@PostMapping("/withdrawal/reconcile")');

    // approvalId / executed：必填（无 required = false）
    assertSynced(
      reconcile.includes('@RequestParam("approvalId") String approvalId'),
      'reconcile 的 approvalId 不是必填的 @RequestParam("approvalId")',
    );
    assertSynced(
      reconcile.includes('@RequestParam("executed") boolean executed'),
      'reconcile 的 executed 不是必填的 @RequestParam("executed") boolean（BFF 传的是 true/false 字面量）',
    );

    // txHash / note：可选（Java 侧 required = false）
    for (const optional of ["txHash", "note"]) {
      assertSynced(
        reconcile.includes(`@RequestParam(value = "${optional}", required = false)`),
        `reconcile 的 ${optional} 不是可选参数（BFF 允许缺省，Java 侧若改必填会 400）`,
      );
    }
  });

  it("reconcile 的裁决调用把四个参数按位置透传（参数名之外的顺序校验）", () => {
    const reconcile = methodSlice(readController(), '@PostMapping("/withdrawal/reconcile")');
    assertSynced(
      /reconcileUnverified\(\s*approvalId\s*,\s*executed\s*,\s*txHash\s*,\s*note\s*,/.test(
        reconcile,
      ),
      "reconcileUnverified 的实参顺序不再是 (approvalId, executed, txHash, note, …)",
    );
  });
});

describe("wallet-service 契约：BFF 路由白名单一一对应", () => {
  it("BFF 只读白名单的每条路由都在 wallet-service 中按同名方法存在", () => {
    const source = readController();
    for (const route of WALLET_READ_ROUTES) {
      const annotation = `@${route.method === "GET" ? "Get" : "Post"}Mapping("${route.path}")`;
      assertSynced(
        source.includes(annotation),
        `BFF 只读白名单声明 ${route.method} ${route.path}，但 wallet-service 中找不到 ${annotation}`,
      );
    }
  });

  it("BFF 写 / 特权写白名单的每条路由都是 wallet-service 的 POST 端点", () => {
    const source = readController();
    for (const path of [...WALLET_WRITE_ROUTES, ...WALLET_ADMIN_ROUTES]) {
      const annotation = `@PostMapping("${path}")`;
      assertSynced(
        source.includes(annotation),
        `BFF 写白名单声明 POST ${path}，但 wallet-service 中找不到 ${annotation}`,
      );
    }
  });
});
