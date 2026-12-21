import { describe, expect, it } from "vitest";
import {
  DEFAULT_LIST_LIMIT,
  MAX_LIST_LIMIT,
  parseBlockHeight,
  parseListLimit,
} from "../src/params";

/**
 * 路由入参解析单测。
 *
 * <p>背景（2026-12-17）：原实现 `Math.min(parseInt(limit) || 20, 100)` 只钳上限，
 * `?limit=-5` 会把负数透传给节点；`parseInt("12abc") === 12` 让非法高度返回 200。
 * 这里锁住归一化规则，HTTP 层另有用例验证实际行为。</p>
 */
describe("parseListLimit", () => {
  it("合法正整数原样返回", () => {
    expect(parseListLimit("1")).toBe(1);
    expect(parseListLimit("20")).toBe(20);
    expect(parseListLimit("100")).toBe(100);
  });

  it("超过上限钳到 100", () => {
    expect(parseListLimit("101")).toBe(MAX_LIST_LIMIT);
    expect(parseListLimit("999999")).toBe(MAX_LIST_LIMIT);
  });

  it("负数不再透传（历史缺陷：Math.min(-5,100) === -5）", () => {
    expect(parseListLimit("-5")).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit("-1")).toBe(DEFAULT_LIST_LIMIT);
  });

  it("零、空值、非数字、小数、科学计数法一律回落默认值", () => {
    expect(parseListLimit("0")).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit("")).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit("   ")).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit("abc")).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit("5abc")).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit("1.5")).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit("1e3")).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit("0x10")).toBe(DEFAULT_LIST_LIMIT);
  });

  it("非字符串（数组/对象/undefined）按缺失处理", () => {
    expect(parseListLimit(undefined)).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit(["10", "20"])).toBe(DEFAULT_LIST_LIMIT);
    expect(parseListLimit({})).toBe(DEFAULT_LIST_LIMIT);
  });

  it("允许前后空白（Express 不做 trim）", () => {
    expect(parseListLimit(" 15 ")).toBe(15);
  });
});

describe("parseBlockHeight", () => {
  it("合法高度返回数字", () => {
    expect(parseBlockHeight("0")).toBe(0);
    expect(parseBlockHeight("42")).toBe(42);
  });

  it("带后缀不再被截断（历史缺陷：12abc → 12）", () => {
    expect(parseBlockHeight("12abc")).toBeNull();
    expect(parseBlockHeight("42 ")).toBeNull();
  });

  it("负数、小数、空串、非数字返回 null", () => {
    expect(parseBlockHeight("-1")).toBeNull();
    expect(parseBlockHeight("1.5")).toBeNull();
    expect(parseBlockHeight("")).toBeNull();
    expect(parseBlockHeight("abc")).toBeNull();
  });

  it("超出安全整数范围返回 null", () => {
    expect(parseBlockHeight("9007199254740993")).toBeNull();
  });
});
