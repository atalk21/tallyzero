// @vitest-environment jsdom
import { beforeEach, describe, expect, it } from "vitest";
import {
  BUDGET_METRIC_KEY,
  DEFAULT_BUDGET_METRIC,
  loadBudgetMetric,
  metricLabelForKind,
  metricValueCents,
  saveBudgetMetric,
} from "./budgetMetric";

describe("budget metric toggle persistence", () => {
  beforeEach(() => {
    localStorage.clear();
  });

  it("defaults to remaining when nothing is stored", () => {
    expect(DEFAULT_BUDGET_METRIC).toBe("remaining");
    expect(loadBudgetMetric()).toBe("remaining");
  });

  it("remembers the selected metric under tallyzero_budget_metric", () => {
    saveBudgetMetric("planned");
    expect(localStorage.getItem(BUDGET_METRIC_KEY)).toBe("planned");
    expect(loadBudgetMetric()).toBe("planned");
    saveBudgetMetric("actual");
    expect(loadBudgetMetric()).toBe("actual");
  });

  it("falls back to remaining for unknown stored values", () => {
    localStorage.setItem(BUDGET_METRIC_KEY, "spent");
    expect(loadBudgetMetric()).toBe("remaining");
  });

  it("labels Actual as Received for income and Spent otherwise", () => {
    expect(metricLabelForKind("actual", "income")).toBe("Received");
    expect(metricLabelForKind("actual", "expense")).toBe("Spent");
    expect(metricLabelForKind("actual", "savings")).toBe("Spent");
    expect(metricLabelForKind("remaining", "income")).toBe("Remaining");
  });

  it("computes the active metric value in integer cents", () => {
    const v = { planned_cents: 10000, actual_cents: 12345 };
    expect(metricValueCents("planned", v)).toBe(10000);
    expect(metricValueCents("actual", v)).toBe(12345);
    expect(metricValueCents("remaining", v)).toBe(-2345);
  });
});
