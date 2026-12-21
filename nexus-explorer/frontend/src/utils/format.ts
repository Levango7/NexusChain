import { EMPTY_PLACEHOLDER } from "./value";

/**
 * 数字 / 时间格式化工具（统一入口）。
 *
 * <h3>为什么要有这个文件</h3>
 * <p>修复前，同一个「数字加千分位」在四处各写一遍，且**语言来源不一致**：
 * HomePage 的链高用裸 `toLocaleString()`（不传 locale ⇒ 跟随浏览器/系统默认，
 * 中文界面下可能按 en-US 分组），其余三处各写一份 `fmtAmount` / `fmtTime`。
 * 这类复制粘贴的格式化函数一旦有一处忘了传 locale，用户看到的就是
 * 「界面是中文、数字是英文格式」。</p>
 *
 * <p>统一后：<b>locale 由调用方从 `i18n.language` 显式传入</b>，不再依赖运行环境
 * 默认值；非法 / 缺失值一律渲染 {@link EMPTY_PLACEHOLDER}（`—`），
 * 不渲染 `NaN` / `Invalid Date` / 字面量 `undefined`。</p>
 */

/**
 * 按 locale 格式化数字（千分位分组）。
 *
 * @param value  数字或可转成数字的字符串；`null` / `undefined` / 空串视为缺失
 * @param locale BCP-47 语言标签（调用方传 `i18n.language`，如 `"zh"` / `"en"`）
 * @return 分组后的十进制字符串；非有限数值返回 `"—"`
 */
export function formatNumber(value: number | string | null | undefined, locale: string): string {
  if (value === null || value === undefined || value === "") return EMPTY_PLACEHOLDER;
  const num = typeof value === "number" ? value : Number(value);
  if (!Number.isFinite(num)) return EMPTY_PLACEHOLDER;
  return new Intl.NumberFormat(locale, { style: "decimal", useGrouping: true }).format(num);
}

/**
 * 按 locale 格式化绝对时间。
 *
 * @param value  ISO-8601 字符串 / epoch 毫秒 / `Date`；`null` / `undefined` / 空串视为缺失
 * @param locale BCP-47 语言标签（调用方传 `i18n.language`）
 * @return `toLocaleString(locale)` 结果；无效时间（含 `Invalid Date`）返回 `"—"`
 */
export function formatDateTime(
  value: string | number | Date | null | undefined,
  locale: string,
): string {
  if (value === null || value === undefined || value === "") return EMPTY_PLACEHOLDER;
  const date = value instanceof Date ? value : new Date(value);
  // getTime() 为 NaN 即 Invalid Date（`new Date("bad")` 不抛异常，只会得到它）
  if (!Number.isFinite(date.getTime())) return EMPTY_PLACEHOLDER;
  return date.toLocaleString(locale);
}
