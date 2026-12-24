import { describe, expect, it } from "vitest";
import { budgetItemOptions, designatedBudgetItem, matchBudgetItem } from "./recurringDesignation";
import type { GroupOut } from "./types";

const li = (name: string, archived: string | null = null) =>
  ({ id: name, name, archived_at: archived }) as unknown as GroupOut["line_items"][number];

const groups = [
  { name: "Income", kind: "income", line_items: [li("Pay")] },
  { name: "Living", kind: "expense", line_items: [li("Memberships"), li("Old", "2026-01-01")] },
  { name: "Savings", kind: "savings", line_items: [li("Reserve")] },
] as unknown as GroupOut[];

describe("recurring designation helpers", () => {
  it("lists expense and savings items only, skipping income and archived", () => {
    expect(budgetItemOptions(groups).map((o) => o.label)).toEqual(["Living / Memberships", "Savings / Reserve"]);
  });

  it("matches typed labels case-insensitively", () => {
    const opts = budgetItemOptions(groups);
    expect(matchBudgetItem(opts, " living / memberships ")?.groupName).toBe("Living");
    expect(matchBudgetItem(opts, "Custom")).toBeUndefined();
  });

  it("falls back to the bill's own name and Bills group", () => {
    expect(designatedBudgetItem({ name: "Rent", category_group_name: null, line_item_name: null })).toEqual({
      label: "Bills / Rent",
      designated: false,
    });
    expect(
      designatedBudgetItem({ name: "Club", category_group_name: "Living", line_item_name: "Memberships" })
    ).toEqual({ label: "Living / Memberships", designated: true });
  });
});
