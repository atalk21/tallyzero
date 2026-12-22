/**
 * Shared "active budgeting month": the month the user last viewed on the Budget page.
 * The Budget page, budget item screens, and the Transactions ledger all read/write it
 * so they stay in sync as the user moves between pages.
 */

export interface ActiveMonth {
  year: number;
  month: number;
}

export const ACTIVE_MONTH_KEY = "tallyzero_active_month";

const MIN_YEAR = 1970;
const MAX_YEAR = 2200;

/** Today's month in the browser's local time zone. */
export function currentLocalMonth(now: Date = new Date()): ActiveMonth {
  return { year: now.getFullYear(), month: now.getMonth() + 1 };
}

/** True when value is a plain { year, month } with integer values inside allowed bounds. */
export function isValidActiveMonth(value: unknown): value is ActiveMonth {
  if (typeof value !== "object" || value === null) return false;
  const { year, month } = value as { year?: unknown; month?: unknown };
  return (
    typeof year === "number" &&
    Number.isInteger(year) &&
    year >= MIN_YEAR &&
    year <= MAX_YEAR &&
    typeof month === "number" &&
    Number.isInteger(month) &&
    month >= 1 &&
    month <= 12
  );
}

/** Reads the stored active month; falls back to today's local month when missing/invalid. */
export function getActiveMonth(): ActiveMonth {
  try {
    const raw = globalThis.localStorage?.getItem(ACTIVE_MONTH_KEY);
    if (!raw) return currentLocalMonth();
    const parsed: unknown = JSON.parse(raw);
    return isValidActiveMonth(parsed)
      ? { year: parsed.year, month: parsed.month }
      : currentLocalMonth();
  } catch {
    return currentLocalMonth();
  }
}

/** Stores the active month (ignores invalid values and unavailable storage). */
export function saveActiveMonth(year: number, month: number): void {
  const value = { year, month };
  if (!isValidActiveMonth(value)) return;
  try {
    globalThis.localStorage?.setItem(ACTIVE_MONTH_KEY, JSON.stringify(value));
  } catch {
    // Storage may be unavailable (private mode); pages still work for this session.
  }
}
