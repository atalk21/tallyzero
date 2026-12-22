import { describe, expect, it } from "vitest";
import {
  centsToInput,
  formatBpsPercent,
  formatCents,
  formatMonthLabel,
  getZeroBasedStatus,
  parseDollarsToCents,
  shiftMonth,
} from "./money";

describe("parseDollarsToCents", () => {
  it("parses exact dollar amounts without floating-point drift", () => {
    expect(parseDollarsToCents("0.29")).toBe(29);
    expect(parseDollarsToCents("19.99")).toBe(1999);
    expect(parseDollarsToCents("1,234.56")).toBe(123456);
    expect(parseDollarsToCents("$50")).toBe(5000);
    expect(parseDollarsToCents("$0.5")).toBe(50);
    expect(parseDollarsToCents(".05")).toBe(5);
    expect(parseDollarsToCents("0")).toBe(0);
  });

  it("rejects negative values by default and accepts them when allowed", () => {
    expect(parseDollarsToCents("-15.00")).toBeNull();
    expect(parseDollarsToCents("(42.10)")).toBeNull();
    expect(parseDollarsToCents("-15.00", { allowNegative: true })).toBe(-1500);
    expect(parseDollarsToCents("(42.10)", { allowNegative: true })).toBe(-4210);
    expect(parseDollarsToCents("-0.00", { allowNegative: true })).toBe(0);
  });

  it("rejects fractional cents and invalid strings", () => {
    expect(parseDollarsToCents("1.005")).toBeNull();
    expect(parseDollarsToCents("12.345")).toBeNull();
    expect(parseDollarsToCents("")).toBeNull();
    expect(parseDollarsToCents("abc")).toBeNull();
    expect(parseDollarsToCents("1.2.3")).toBeNull();
  });
});

describe("formatCents & centsToInput", () => {
  it("formats positive, zero, and negative cent values", () => {
    expect(formatCents(0)).toBe("$0.00");
    expect(formatCents(123456)).toBe("$1,234.56");
    expect(formatCents(-4210)).toBe("-$42.10");
    expect(formatCents(500, "USD", { showPlus: true })).toBe("+$5.00");
    expect(formatCents(100000000)).toBe("$1,000,000.00");
  });

  it("formats editable input strings", () => {
    expect(centsToInput(0)).toBe("0.00");
    expect(centsToInput(12345)).toBe("123.45");
    expect(centsToInput(-50)).toBe("-0.50");
  });
});

describe("zero-based status, bps & month helpers", () => {
  it("classifies balanced, unassigned, and over-allocated budgets", () => {
    expect(getZeroBasedStatus(0).status).toBe("balanced");
    expect(getZeroBasedStatus(0).subtext).toBe("Every dollar assigned");
    expect(getZeroBasedStatus(25000).status).toBe("unassigned");
    expect(getZeroBasedStatus(-1200).status).toBe("over_allocated");
    expect(getZeroBasedStatus(-1200).headline).toBe("$12.00");
  });

  it("formats basis points cleanly", () => {
    expect(formatBpsPercent(0)).toBe("0.0%");
    expect(formatBpsPercent(4386)).toBe("43.9%");
    expect(formatBpsPercent(10000)).toBe("100.0%");
  });

  it("shifts months across year boundaries", () => {
    expect(shiftMonth(2026, 12, 1)).toEqual({ year: 2027, month: 1 });
    expect(shiftMonth(2026, 1, -1)).toEqual({ year: 2025, month: 12 });
    expect(formatMonthLabel(2026, 12)).toBe("December 2026");
  });
});
