/**
 * 路由入参解析（严格版）。
 *
 * <p>背景：原实现直接用 `parseInt(...)`，会把 `12abc` 解析成 `12`、把 `5abc` 解析成 `5`，
 * 并对负 limit 只做上限钳制（`Math.min(-5, 100) === -5`），负数会原样透传给节点。
 * 输入校验属于边界职责，这里集中成可单测的纯函数。</p>
 */

/** 未指定 limit 时的默认条数。 */
export const DEFAULT_LIST_LIMIT = 20;

/** limit 上限，防止一次拉爆节点。 */
export const MAX_LIST_LIMIT = 100;

/**
 * 解析列表 `limit` 查询参数。
 *
 * <p>只接受纯十进制正整数；空值、非数字、小数、科学计数法、负数、0 一律回落默认值，
 * 超过上限则钳到 {@link MAX_LIST_LIMIT}。</p>
 *
 * @param raw 查询参数原值（Express 的 `req.query.limit`，可能是数组/对象）
 * @returns 安全的 limit（恒为正整数且不超过上限）
 */
export function parseListLimit(raw: unknown): number {
  const text = typeof raw === "string" ? raw.trim() : "";
  if (!/^\d+$/.test(text)) return DEFAULT_LIST_LIMIT;
  const value = Number.parseInt(text, 10);
  if (!Number.isSafeInteger(value) || value <= 0) return DEFAULT_LIST_LIMIT;
  return Math.min(value, MAX_LIST_LIMIT);
}

/**
 * 解析路径中的区块高度。
 *
 * @param raw 路径参数原值
 * @returns 合法高度；非法（含 `12abc`、负数、超出安全整数）返回 null，由调用方回 400
 */
export function parseBlockHeight(raw: string): number | null {
  if (!/^\d+$/.test(raw)) return null;
  const height = Number.parseInt(raw, 10);
  return Number.isSafeInteger(height) ? height : null;
}
