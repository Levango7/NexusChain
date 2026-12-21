/**
 * 跨进程 API 契约常量。
 *
 * <p>背景（2026-12-17）：BFF 与前端之间的字段名只靠人工约定。若某次改动把
 * `txCount` 改名，前后端各自的测试都会绿（各自只认自己那一侧的假设），
 * 运行期才会表现为「页面空白」。这里把响应字段收敛为常量：</p>
 *
 * <ul>
 *   <li>路由用 `satisfies` 绑定，漏字段/多字段在编译期即失败；</li>
 *   <li>`test/addressContract.test.ts` 断言该常量、前端 `REQUIRED_FIELDS.account`
 *       与 `AccountInfo` 接口三者一致，覆盖「两侧同时改名」的盲区。</li>
 * </ul>
 */
export const ADDRESS_RESPONSE_FIELDS = ["address", "balance", "txCount"] as const;

export type AddressResponseField = (typeof ADDRESS_RESPONSE_FIELDS)[number];
