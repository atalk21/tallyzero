/** Budget page metric toggle: show one of Planned / Actual / Remaining per line item. */
import type { GroupKind } from "./types";

export type BudgetMetric = "planned" | "actual" | "remaining";

export const BUDGET_METRICS: readonly BudgetMetric[] = ["planned", "actual", "remaining"];
export const DEFAULT_BUDGET_METRIC: BudgetMetric = "remaining";
export const BUDGET_METRIC_KEY = "tallyzero_budget_metric";

export function isBudgetMetric(value: unknown): value is BudgetMetric {
  return typeof value === "string" && (BUDGET_METRICS as readonly string[]).includes(value);
}

/** Reads the remembered metric; defaults to "remaining" so day-to-day checking shows what's left. */
export function loadBudgetMetric(): BudgetMetric {
  try {
    const raw = globalThis.localStorage?.getItem(BUDGET_METRIC_KEY);
    return isBudgetMetric(raw) ? raw : DEFAULT_BUDGET_METRIC;
  } catch {
    return DEFAULT_BUDGET_METRIC;
  }
}

export function saveBudgetMetric(metric: BudgetMetric): void {
  try {
    globalThis.localStorage?.setItem(BUDGET_METRIC_KEY, metric);
  } catch {
    // Storage may be unavailable (private mode); the choice still applies for this session.
  }
}

/** Label for the toggle segment itself (generic "Actual" covers Received and Spent). */
export function metricToggleLabel(metric: BudgetMetric): string {
  return metric === "planned" ? "Planned" : metric === "actual" ? "Actual" : "Remaining";
}

/** Label for a metric in the context of a group: income groups say "Received", others "Spent". */
export function metricLabelForKind(metric: BudgetMetric, kind: GroupKind): string {
  if (metric === "actual") return kind === "income" ? "Received" : "Spent";
  return metricToggleLabel(metric);
}

/** Picks the value of the active metric from a line item or group aggregate. */
export function metricValueCents(
  metric: BudgetMetric,
  values: { planned_cents: number; actual_cents: number }
): number {
  if (metric === "planned") return values.planned_cents;
  if (metric === "actual") return values.actual_cents;
  return values.planned_cents - values.actual_cents;
}
