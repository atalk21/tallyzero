import type { BudgetDetail, GroupKind, TxKind } from "./types";

const SHORT_MONTHS = [
  "Jan", "Feb", "Mar", "Apr", "May", "Jun",
  "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
];

/** Default ISO start date for a budget month: YYYY-MM-01. */
export function defaultPeriodStartDate(year: number, month: number): string {
  return `${String(year).padStart(4, "0")}-${String(month).padStart(2, "0")}-01`;
}

/**
 * Returns a short pill label like "Starts Dec 30" when a custom period_start_date
 * differs from YYYY-MM-01, or null for standard calendar-month budgets.
 */
export function formatPeriodStartPill(
  year: number,
  month: number,
  periodStartDate?: string | null
): string | null {
  if (!periodStartDate) return null;
  if (periodStartDate === defaultPeriodStartDate(year, month)) return null;
  const parts = periodStartDate.split("-").map(Number);
  if (parts.length !== 3 || parts.some((n) => Number.isNaN(n))) return null;
  const [, m, d] = parts;
  const mon = SHORT_MONTHS[m - 1];
  if (!mon) return null;
  return `Starts ${mon} ${d}`;
}

/**
 * Find the best matching active line item ID in targetBudget for a split moved from another month.
 * Prefers exact (group name, line item name), then line item name, then Uncategorized / Unassigned Income,
 * then the first eligible active line item.
 */
export function matchLineItemForTargetBudget(
  sourceLineName: string | null | undefined,
  sourceGroupName: string | null | undefined,
  targetBudget: BudgetDetail,
  kind: TxKind
): string {
  const allowedKinds: GroupKind[] = kind === "income" ? ["income"] : ["expense", "savings"];
  const candidates = targetBudget.groups
    .filter((g) => allowedKinds.includes(g.kind))
    .flatMap((g) =>
      g.line_items
        .filter((li) => !li.archived_at)
        .map((li) => ({
          id: li.id,
          name: li.name.trim().toLowerCase(),
          groupName: g.name.trim().toLowerCase(),
        }))
    );

  if (candidates.length === 0) return "";

  const wantedLine = (sourceLineName ?? "").trim().toLowerCase();
  const wantedGroup = (sourceGroupName ?? "").trim().toLowerCase();

  if (wantedGroup && wantedLine) {
    const exact = candidates.find((c) => c.groupName === wantedGroup && c.name === wantedLine);
    if (exact) return exact.id;
  }
  if (wantedLine) {
    const byName = candidates.find((c) => c.name === wantedLine);
    if (byName) return byName.id;
  }

  const fallbacks = kind === "income" ? ["unassigned income", "other income"] : ["uncategorized"];
  for (const fb of fallbacks) {
    const hit = candidates.find((c) => c.name === fb);
    if (hit) return hit.id;
  }

  return candidates[0].id;
}
