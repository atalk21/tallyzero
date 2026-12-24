/**
 * Helpers for comparing the budget's Checking Balance with the bank balance reported
 * through SimpleFIN, and for describing automatic-sync status in plain words.
 */

export interface YearMonth {
  year: number;
  month: number;
}

/** A stored bank balance older than this is treated as stale for matching purposes. */
export const BANK_BALANCE_STALE_HOURS = 24;

export function isSameMonth(a: YearMonth, b: YearMonth): boolean {
  return a.year === b.year && a.month === b.month;
}

/** True when the viewed budget month is the calendar month containing now (local time). */
export function isCurrentCalendarMonth(viewed: YearMonth, now: Date = new Date()): boolean {
  return isSameMonth(viewed, { year: now.getFullYear(), month: now.getMonth() + 1 });
}

/** True when the bank balance was recorded more than staleHours ago (or never). */
export function isBankBalanceStale(
  lastSyncedAt: string | null | undefined,
  now: Date = new Date(),
  staleHours: number = BANK_BALANCE_STALE_HOURS
): boolean {
  if (!lastSyncedAt) return true;
  const t = new Date(lastSyncedAt).getTime();
  if (Number.isNaN(t)) return true;
  return now.getTime() - t > staleHours * 3_600_000;
}

export interface PendingLike {
  kind: "income" | "expense" | "refund" | string;
  total_cents: number;
  is_transfer?: boolean;
  is_pending?: boolean;
}

export interface PendingSummary {
  count: number;
  /** Net effect of pending rows on Checking Balance, in cents (negative = holds reduce it). */
  net_cents: number;
  /** Sum of pending expense holds, in cents (positive). */
  holds_cents: number;
}

/** Summarize pending transactions the way Checking Balance counts them. */
export function summarizePending(items: PendingLike[]): PendingSummary {
  let count = 0;
  let net = 0;
  let holds = 0;
  for (const tx of items) {
    if (!tx.is_pending) continue;
    count += 1;
    if (tx.kind === "expense") {
      net -= tx.total_cents;
      holds += tx.total_cents;
    } else if (tx.kind === "income" || tx.kind === "refund") {
      net += tx.total_cents;
    }
  }
  return { count, net_cents: net, holds_cents: holds };
}

export interface AutoSyncStatusLike {
  connected: boolean;
  selected_account_id: string | null;
  auto_sync_enabled: boolean;
  sync_interval_hours: number;
}

/** One-line description of automatic sync for the SimpleFIN panel. */
export function describeAutoSync(st: AutoSyncStatusLike): string {
  if (!st.connected) return "SimpleFIN is not connected.";
  if (!st.selected_account_id) return "Choose a checking account to start automatic sync.";
  if (!st.auto_sync_enabled) {
    return "Automatic sync is off. Bank transactions only update when you press Sync Now.";
  }
  const hours = st.sync_interval_hours;
  const unit = hours === 1 ? "hour" : "hours";
  return "Automatic sync is on: the server syncs about every " + hours + " " + unit + ", and apps check when opened.";
}
