/**
 * Spending by category report: Planned vs. Actual view model.
 * All money stays in integer cents.
 */
import type { ReportGroup } from "./types";

export type SpendingReportMode = "actual" | "planned";

export interface SpendingViewLine {
  line_item_id: string;
  name: string;
  planned_cents: number;
  actual_cents: number;
  remaining_cents: number;
  /** Amount shown for the active mode. */
  amount_cents: number;
  /** Share of the month total for the active mode, in basis points. */
  share_bps: number;
}

export interface SpendingViewGroup {
  group_id: string;
  name: string;
  kind: "expense" | "savings";
  planned_cents: number;
  actual_cents: number;
  amount_cents: number;
  share_bps: number;
  line_items: SpendingViewLine[];
}

export interface SpendingView {
  mode: SpendingReportMode;
  total_cents: number;
  groups: SpendingViewGroup[];
}

/**
 * Largest-remainder allocation of 10000 basis points (mirrors the backend rule):
 * negative amounts get a 0 share and the positive amounts share 100% among themselves.
 */
export function allocateBps(values: number[], total: number): number[] {
  if (!values.length) return [];
  if (values.some((v) => v < 0)) {
    const positives = values.map((v) => Math.max(v, 0));
    return allocateBps(positives, positives.reduce((a, b) => a + b, 0));
  }
  if (total <= 0) return values.map(() => 0);
  const base = values.map((v) => Math.floor((v * 10000) / total));
  const remainders = values.map((v) => (v * 10000) % total);
  let leftover = 10000 - base.reduce((a, b) => a + b, 0);
  const order = values.map((_, i) => i).sort((a, b) => remainders[b] - remainders[a] || a - b);
  for (const i of order) {
    if (leftover <= 0) break;
    base[i] += 1;
    leftover -= 1;
  }
  return base;
}

function byAmountDesc<T extends { amount_cents: number; name: string }>(a: T, b: T): number {
  return b.amount_cents - a.amount_cents || a.name.toLowerCase().localeCompare(b.name.toLowerCase());
}

/**
 * Actual mode keeps the server's order, rows, and share_bps exactly as returned.
 * Planned mode drops groups (and line items) whose planned amount is 0 — including an
 * Uncategorized group with nothing planned — sorts descending by planned amount, and
 * recomputes shares against the total planned outflow.
 */
export function buildSpendingView(groups: ReportGroup[], mode: SpendingReportMode): SpendingView {
  if (mode === "actual") {
    return {
      mode,
      total_cents: groups.reduce((sum, g) => sum + g.actual_cents, 0),
      groups: groups.map((g) => ({
        group_id: g.group_id,
        name: g.name,
        kind: g.kind,
        planned_cents: g.planned_cents,
        actual_cents: g.actual_cents,
        amount_cents: g.actual_cents,
        share_bps: g.share_bps,
        line_items: g.line_items.map((li) => ({ ...li, amount_cents: li.actual_cents })),
      })),
    };
  }

  const kept = groups
    .filter((g) => g.planned_cents !== 0)
    .map((g) => ({
      group_id: g.group_id,
      name: g.name,
      kind: g.kind,
      planned_cents: g.planned_cents,
      actual_cents: g.actual_cents,
      amount_cents: g.planned_cents,
      share_bps: 0,
      line_items: g.line_items
        .filter((li) => li.planned_cents !== 0)
        .map((li) => ({ ...li, amount_cents: li.planned_cents, share_bps: 0 }))
        .sort(byAmountDesc),
    }))
    .sort(byAmountDesc);

  const total = kept.reduce((sum, g) => sum + g.planned_cents, 0);
  const groupShares = allocateBps(kept.map((g) => g.planned_cents), total);
  const flatLines = kept.flatMap((g) => g.line_items);
  const lineShares = allocateBps(flatLines.map((li) => li.planned_cents), total);
  let cursor = 0;
  kept.forEach((g, gi) => {
    g.share_bps = groupShares[gi];
    g.line_items.forEach((li) => {
      li.share_bps = lineShares[cursor++];
    });
  });

  return { mode, total_cents: total, groups: kept };
}
