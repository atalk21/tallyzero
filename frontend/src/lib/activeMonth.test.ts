// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  ACTIVE_MONTH_KEY,
  currentLocalMonth,
  getActiveMonth,
  isValidActiveMonth,
  saveActiveMonth,
} from "./activeMonth";

describe("activeMonth", () => {
  beforeEach(() => {
    localStorage.clear();
  });
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it("defaults to today's local month when nothing is stored", () => {
    const now = new Date();
    expect(getActiveMonth()).toEqual({ year: now.getFullYear(), month: now.getMonth() + 1 });
    expect(currentLocalMonth(new Date(2027, 0, 15))).toEqual({ year: 2027, month: 1 });
  });

  it("saves and loads a month", () => {
    saveActiveMonth(2026, 12);
    expect(JSON.parse(localStorage.getItem(ACTIVE_MONTH_KEY)!)).toEqual({ year: 2026, month: 12 });
    expect(getActiveMonth()).toEqual({ year: 2026, month: 12 });
    saveActiveMonth(2027, 1);
    expect(getActiveMonth()).toEqual({ year: 2027, month: 1 });
  });

  it("falls back on invalid stored JSON", () => {
    localStorage.setItem(ACTIVE_MONTH_KEY, "{not json");
    expect(getActiveMonth()).toEqual(currentLocalMonth());
    localStorage.setItem(ACTIVE_MONTH_KEY, JSON.stringify("2026-12"));
    expect(getActiveMonth()).toEqual(currentLocalMonth());
    localStorage.setItem(ACTIVE_MONTH_KEY, JSON.stringify(null));
    expect(getActiveMonth()).toEqual(currentLocalMonth());
  });

  it("falls back on out-of-bounds or non-integer values", () => {
    for (const bad of [
      { year: 2026, month: 0 },
      { year: 2026, month: 13 },
      { year: 1969, month: 5 },
      { year: 2201, month: 5 },
      { year: 2026.5, month: 5 },
      { year: "2026", month: 5 },
      { year: 2026, month: "5" },
      { year: 2026 },
    ]) {
      localStorage.setItem(ACTIVE_MONTH_KEY, JSON.stringify(bad));
      expect(getActiveMonth()).toEqual(currentLocalMonth());
    }
    expect(isValidActiveMonth({ year: 1970, month: 1 })).toBe(true);
    expect(isValidActiveMonth({ year: 2200, month: 12 })).toBe(true);
  });

  it("ignores invalid values when saving", () => {
    saveActiveMonth(2026, 12);
    saveActiveMonth(2026, 13);
    saveActiveMonth(1800, 1);
    expect(getActiveMonth()).toEqual({ year: 2026, month: 12 });
  });

  it("handles storage errors gracefully", () => {
    vi.spyOn(Storage.prototype, "getItem").mockImplementation(() => {
      throw new Error("denied");
    });
    expect(getActiveMonth()).toEqual(currentLocalMonth());
    vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("denied");
    });
    expect(() => saveActiveMonth(2026, 12)).not.toThrow();

    vi.restoreAllMocks();
    vi.stubGlobal("localStorage", undefined);
    expect(getActiveMonth()).toEqual(currentLocalMonth());
    expect(() => saveActiveMonth(2026, 12)).not.toThrow();
  });
});
