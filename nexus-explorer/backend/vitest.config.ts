import { defineConfig } from "vitest/config";

/**
 * BFF 后端 vitest 配置。
 *
 * 背景：后端有两族测试，不能混跑：
 *  · test/ 目录下的 *.test.ts        —— vitest 族（supertest + HTTP 级集成）
 *  · src/__tests__/ 下的 *.test.ts  —— node:test 族（import { test } from "node:test"）
 *
 * `npm test` 先用 tsx --test 跑 node:test 族，再用 vitest 跑 vitest 族
 * （见 package.json scripts.test）。本配置把 vitest 的 include 限定到
 * test/，避免它把 node:test 族文件当成「无测试套件」而失败
 * （vitest 对无 describe/it 的文件报 "No test suite found"）。
 */
export default defineConfig({
  test: {
    include: ["test/**/*.test.ts"],
    exclude: ["node_modules/**", "dist/**"],
  },
});
