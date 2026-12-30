import { describe, expect, it } from "vitest";
import {
  defaultPeriodStartDate,
  formatPeriodStartPill,
  matchLineItemForTargetBudget,
} from "./budgetPeriod";
import type { BudgetDetail } from "./types";

const sampleTargetBudget: BudgetDetail = {
  id: "b-jan",
  year: 2027,
  month: 1,
  currency_code: "USD",
  period_start_date: "2026-12-30",
  version: 1,
  created_at: "2026-12-29T00:00:00Z",
  updated_at: "2026-12-29T00:00:00Z",
  planned_income_cents: 0,
  planned_expense_cents: 0,
  planned_savings_cents: 0,
  planned_outflow_cents: 0,
  left_to_budget_cents: 0,
  status: "balanced",
  starting_checking_balance_cents: 0,
  actual_income_cents: 0,
  actual_spent_cents: 0,
  transfer_in_cents: 0,
  transfer_out_cents: 0,
  net_transfers_cents: 0,
  checking_balance_cents: 0,
  transaction_count: 0,
  groups: [
    {
      id: "g-inc",
      budget_id: "b-jan",
      name: "Income",
      kind: "income",
      sort_order: 0,
      version: 1,
      created_at: "",
      updated_at: "",
      planned_cents: 0,
      actual_cents: 0,
      line_items: [
        {
          id: "li-pay",
          group_id: "g-inc",
          budget_id: "b-jan",
          name: "Paycheck",
          planned_cents: 0,
          actual_cents: 0,
          spent_cents: 0,
          remaining_cents: 0,
          is_sinking_fund: false,
          sinking_target_cents: null,
          sinking_carryover_cents: 0,
          sinking_available_cents: null,
          due_day: null,
          recurring_bill_id: null,
          auto_remainder: false,
          archived_at: null,
          sort_order: 0,
          version: 1,
          created_at: "",
          updated_at: "",
        },
      ],
    },
    {
      id: "g-living",
      budget_id: "b-jan",
      name: "Living",
      kind: "expense",
      sort_order: 1,
      version: 1,
      created_at: "",
      updated_at: "",
      planned_cents: 0,
      actual_cents: 0,
      line_items: [
        {
          id: "li-groc",
          group_id: "g-living",
          budget_id: "b-jan",
          name: "Groceries",
          planned_cents: 0,
          actual_cents: 0,
          spent_cents: 0,
          remaining_cents: 0,
          is_sinking_fund: false,
          sinking_target_cents: null,
          sinking_carryover_cents: 0,
          sinking_available_cents: null,
          due_day: null,
          recurring_bill_id: null,
          auto_remainder: false,
          archived_at: null,
          sort_order: 0,
          version: 1,
          created_at: "",
          updated_at: "",
        },
        {
          id: "li-uncat",
          group_id: "g-living",
          budget_id: "b-jan",
          name: "Uncategorized",
          planned_cents: 0,
          actual_cents: 0,
          spent_cents: 0,
          remaining_cents: 0,
          is_sinking_fund: false,
          sinking_target_cents: null,
          sinking_carryover_cents: 0,
          sinking_available_cents: null,
          due_day: null,
          recurring_bill_id: null,
          auto_remainder: false,
          archived_at: null,
          sort_order: 1,
          version: 1,
          created_at: "",
          updated_at: "",
        },
      ],
    },
  ],
};

describe("budgetPeriod helpers", () => {
  it("computes default period start date", () => {
    expect(defaultPeriodStartDate(2027, 1)).toBe("2027-01-01");
    expect(defaultPeriodStartDate(2026, 12)).toBe("2026-12-01");
  });

  it("formats custom period start pill and hides default 1st", () => {
    expect(formatPeriodStartPill(2027, 1, null)).toBeNull();
    expect(formatPeriodStartPill(2027, 1, "2027-01-01")).toBeNull();
    expect(formatPeriodStartPill(2027, 1, "2026-12-30")).toBe("Starts Dec 30");
  });

  it("matches target budget line items by group+name, name, and fallback", () => {
    expect(matchLineItemForTargetBudget("Groceries", "Living", sampleTargetBudget, "expense")).toBe("li-groc");
    expect(matchLineItemForTargetBudget("groceries", "Other Group", sampleTargetBudget, "expense")).toBe("li-groc");
    expect(matchLineItemForTargetBudget("Holiday Gifts", "Living", sampleTargetBudget, "expense")).toBe("li-uncat");
    expect(matchLineItemForTargetBudget("Bonus", "Income", sampleTargetBudget, "income")).toBe("li-pay");
  });
});
