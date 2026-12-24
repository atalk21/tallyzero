import { describe, expect, it } from "vitest";
import {
  describeAutoSync,
  isBankBalanceStale,
  isCurrentCalendarMonth,
  summarizePending,
} from "./bankStatus";

describe("bank status helpers", () => {
  it("detects the current calendar month", () => {
    const now = new Date(2026, 11, 23, 8, 0, 0);
    expect(isCurrentCalendarMonth({ year: 2026, month: 12 }, now)).toBe(true);
    expect(isCurrentCalendarMonth({ year: 2026, month: 11 }, now)).toBe(false);
    expect(isCurrentCalendarMonth({ year: 2027, month: 1 }, now)).toBe(false);
  });

  it("flags stale or missing bank balances", () => {
    const now = new Date("2026-12-23T15:00:00Z");
    expect(isBankBalanceStale(null, now)).toBe(true);
    expect(isBankBalanceStale("not a date", now)).toBe(true);
    expect(isBankBalanceStale("2026-12-23T10:00:00Z", now)).toBe(false);
    expect(isBankBalanceStale("2026-12-22T10:00:00Z", now)).toBe(true);
  });

  it("summarizes pending holds", () => {
    const s = summarizePending([
      { kind: "expense", total_cents: 2500, is_pending: true },
      { kind: "expense", total_cents: 1000, is_pending: true },
      { kind: "income", total_cents: 500, is_pending: true },
      { kind: "expense", total_cents: 9999, is_pending: false },
    ]);
    expect(s).toEqual({ count: 3, net_cents: -3000, holds_cents: 3500 });
    expect(summarizePending([])).toEqual({ count: 0, net_cents: 0, holds_cents: 0 });
  });

  it("describes automatic sync", () => {
    const base = { connected: true, selected_account_id: "CHK1", auto_sync_enabled: true, sync_interval_hours: 6 };
    expect(describeAutoSync(base)).toContain("Automatic sync is on");
    expect(describeAutoSync(base)).toContain("every 6 hours");
    expect(describeAutoSync({ ...base, auto_sync_enabled: false })).toContain("Automatic sync is off");
    expect(describeAutoSync({ ...base, selected_account_id: null })).toContain("Choose a checking account");
    expect(describeAutoSync({ ...base, connected: false })).toContain("not connected");
  });
});
