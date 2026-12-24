import type { GroupOut, RecurringBillOut } from "./types";

export interface BudgetItemOption {
  groupName: string;
  lineItemName: string;
  label: string;
}

/** Expense and savings line items from a budget, as "Group / Line Item" choices. */
export function budgetItemOptions(groups: GroupOut[] | undefined): BudgetItemOption[] {
  const out: BudgetItemOption[] = [];
  const seen = new Set<string>();
  for (const g of groups ?? []) {
    if (g.kind === "income") continue;
    for (const li of g.line_items) {
      if (li.archived_at) continue;
      const key = g.name.trim().toLowerCase() + "\u0000" + li.name.trim().toLowerCase();
      if (seen.has(key)) continue;
      seen.add(key);
      out.push({ groupName: g.name, lineItemName: li.name, label: g.name + " / " + li.name });
    }
  }
  return out;
}

/** The "Group / Line Item" a bill is budgeted under (its own name when nothing is designated). */
export function designatedBudgetItem(
  bill: Pick<RecurringBillOut, "name" | "category_group_name" | "line_item_name">
): { label: string; designated: boolean } {
  const group = (bill.category_group_name ?? "").trim() || "Bills";
  const designated = (bill.line_item_name ?? "").trim();
  return { label: group + " / " + (designated || bill.name), designated: designated.length > 0 };
}

/** Match typed text like "Living / Memberships" to an existing option (case-insensitive). */
export function matchBudgetItem(options: BudgetItemOption[], text: string): BudgetItemOption | undefined {
  const t = text.trim().toLowerCase();
  return options.find((o) => o.label.toLowerCase() === t);
}
