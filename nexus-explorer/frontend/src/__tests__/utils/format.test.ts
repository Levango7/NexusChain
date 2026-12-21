import { describe, it, expect } from "vitest";
import { formatDateTime, formatNumber } from "../../utils/format";

/**
 * 数字 / 时间格式化统一入口的钉扎（2026-12-17）。
 *
 * 修复前同一类格式化在 4 个页面各写一份，HomePage 的链高甚至用裸
 * `toLocaleString()`（不传 locale ⇒ 跟随运行环境默认值，中文界面可能按 en-US
 * 分组）。本测试要钉住两件事：
 *   1. locale 必须**由调用方传入并生效**（不是固定 en-US）；
 *   2. 非法 / 缺失值一律 `—`，绝不渲染 `NaN` / `Invalid Date` / `undefined`。
 */

describe("formatNumber", () => {
  it("跟随传入的 locale 分组，而不是固定 en-US", () => {
    // de-DE 千分位是「.」，小数点分隔符是「,」——与 en-US 完全相反
    expect(formatNumber(1234567, "de-DE")).toBe("1.234.567");
    expect(formatNumber(1234567, "en-US")).toBe("1,234,567");
    // 两个 locale 的结果必须不同，否则说明 locale 参数被忽略
    expect(formatNumber(1234567, "de-DE")).not.toBe(formatNumber(1234567, "en-US"));
    expect(formatNumber(1234567.5, "de-DE")).toBe("1.234.567,5");
    expect(formatNumber(1234567, "zh")).toBe("1,234,567");
  });

  it("接受字符串形式的数字（后端 BigDecimal 可能序列化为字符串）", () => {
    expect(formatNumber("1234", "zh")).toBe("1,234");
    expect(formatNumber("1234.5", "en-US")).toBe("1,234.5");
  });

  it("非法值一律返回占位符 —", () => {
    expect(formatNumber(null, "zh")).toBe("—");
    expect(formatNumber(undefined, "zh")).toBe("—");
    expect(formatNumber("", "zh")).toBe("—");
    expect(formatNumber(Number.NaN, "zh")).toBe("—");
    expect(formatNumber(Number.POSITIVE_INFINITY, "zh")).toBe("—");
    // 无法转成数字的字符串：旧实现会原样透传（可能渲染出 "N/A" 之类后端原始串）
    expect(formatNumber("not-a-number", "zh")).toBe("—");
  });
});

describe("formatDateTime", () => {
  it("接受 ISO 字符串 / epoch 毫秒 / Date 三种形态", () => {
    const iso = "2026-09-16T10:00:00Z";
    const epochMs = new Date(iso).getTime();
    const expected = new Date(iso).toLocaleString("zh");
    expect(formatDateTime(iso, "zh")).toBe(expected);
    expect(formatDateTime(epochMs, "zh")).toBe(expected);
    expect(formatDateTime(new Date(iso), "zh")).toBe(expected);
  });

  it("跟随传入的 locale", () => {
    const epochMs = 1757000000000;
    expect(formatDateTime(epochMs, "zh")).not.toBe(formatDateTime(epochMs, "en-US"));
    expect(formatDateTime(epochMs, "zh")).toBe(new Date(epochMs).toLocaleString("zh"));
  });

  it("无效值返回占位符 —（含 Invalid Date）", () => {
    expect(formatDateTime(null, "zh")).toBe("—");
    expect(formatDateTime(undefined, "zh")).toBe("—");
    expect(formatDateTime("", "zh")).toBe("—");
    expect(formatDateTime("not-a-date", "zh")).toBe("—");
    expect(formatDateTime(Number.NaN, "zh")).toBe("—");
    // new Date("bad") 不抛异常，只会得到 Invalid Date —— 必须被识别出来
    expect(formatDateTime(new Date("bad"), "zh")).toBe("—");
  });
});
