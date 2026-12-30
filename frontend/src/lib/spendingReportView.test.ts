import { describe, expect, it } from "vitest";
import { allocateBps, buildSpendingView } from "./spendingReportView";
import type { ReportGroup } from "./types";

function line(id: string, name: string, planned: number, actual: number, share = 0) {
  return {
    line_item_id: id,
    name,
    planned_cents: planned,
    actual_cents: actual,
    remaining_cents: planned - actual,
    share_bps: share,
  };
}

const groups: ReportGroup[] = [
  {
    group_id: "g-house",
    name: "Housing",
    kind: "expense",
    planned_cents: 150_000,
    actual_cents: 150_000,
    share_bps: 6000,
    line_items: [line("rent", "Rent", 150_000, 150_000, 6000)],
  },
  {
    group_id: "g-food",
    name: "Food",
    kind: "expense",
    planned_cents: 80_000,
    actual_cents: 20_000,
    share_bps: 800,
    line_items: [
      line("groc", "Groceries", 60_000, 25_000, 1000),
      line("dine", "Dining", 20_000, -5_000, 0),
      line("snack", "Snacks", 0, 0, 0),
    ],
  },
  {
    group_id: "g-save",
    name: "Savings",
    kind: "savings",
    planned_cents: 270_000,
    actual_cents: 0,
    share_bps: 0,
    line_items: [line("ef", "Emergency", 270_000, 0, 0)],
  },
  {
    group_id: "g-uncat",
    name: "Uncategorized",
    kind: "expense",
    planned_cents: 0,
    actual_cents: 80_000,
    share_bps: 3200,
    line_items: [line("unc", "Uncategorized", 0, 80_000, 3200)],
  },
];

describe("buildSpendingView", () => {
  it("actual mode keeps server order, rows, shares, and total", () => {
    const view = buildSpendingView(groups, "actual");
    expect(view.mode).toBe("actual");
    expect(view.groups.map((g) => g.name)).toEqual(["Housing", "Food", "Savings", "Uncategorized"]);
    expect(view.groups.map((g) => g.share_bps)).toEqual([6000, 800, 0, 3200]);
    expect(view.groups.map((g) => g.amount_cents)).toEqual([150_000, 20_000, 0, 80_000]);
    expect(view.groups[1].line_items.map((li) => li.name)).toEqual(["Groceries", "Dining", "Snacks"]);
    expect(view.total_cents).toBe(250_000);
  });

  it("planned mode sorts by planned descending and drops zero-planned groups and items", () => {
    const view = buildSpendingView(groups, "planned");
    expect(view.groups.map((g) => g.name)).toEqual(["Savings", "Housing", "Food"]);
    expect(view.groups.map((g) => g.amount_cents)).toEqual([270_000, 150_000, 80_000]);
    expect(view.groups.some((g) => g.name === "Uncategorized")).toBe(false);
    const food = view.groups.find((g) => g.name === "Food")!;
    expect(food.line_items.map((li) => li.name)).toEqual(["Groceries", "Dining"]);
    expect(view.total_cents).toBe(500_000);
  });

  it("planned mode computes shares from planned amounts", () => {
    const view = buildSpendingView(groups, "planned");
    expect(view.groups.map((g) => g.share_bps)).toEqual([5400, 3000, 1600]);
    const food = view.groups.find((g) => g.name === "Food")!;
    expect(food.line_items.map((li) => li.share_bps)).toEqual([1200, 400]);
    expect(view.groups.reduce((s, g) => s + g.share_bps, 0)).toBe(10000);
  });

  it("planned mode returns an empty view when nothing is planned", () => {
    const none = groups.map((g) => ({
      ...g,
      planned_cents: 0,
      line_items: g.line_items.map((li) => ({ ...li, planned_cents: 0 })),
    }));
    const view = buildSpendingView(none, "planned");
    expect(view.groups).toEqual([]);
    expect(view.total_cents).toBe(0);
  });

  it("allocateBps distributes rounding remainders to exactly 10000", () => {
    expect(allocateBps([3333, 3333, 3334], 10_000).reduce((a, b) => a + b, 0)).toBe(10000);
    expect(allocateBps([100, -50], 50)).toEqual([10000, 0]);
    expect(allocateBps([0, 0], 0)).toEqual([0, 0]);
  });
});
