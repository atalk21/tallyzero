import type { GroupOut, LineItemOut, MerchantRuleOut, TransactionOut, TxKind } from "./types";

const UNCATEGORIZED_NAMES = new Set(["uncategorized", "unassigned income"]);

/**
 * A transaction is considered uncategorized when it is not a transfer and either has no splits
 * or all of its splits are still assigned to the placeholder Uncategorized / Unassigned Income line.
 */
export function isUncategorizedTransaction(tx: TransactionOut): boolean {
  if (tx.is_transfer) return false;
  if (tx.splits.length === 0) return true;
  return tx.splits.every((s) =>
    UNCATEGORIZED_NAMES.has((s.line_item_name ?? "").trim().toLowerCase())
  );
}

/**
 * Match a merchant string against user rules (exact match first, then longest contains match)
 * and return the matching active line item in the budget month, if any.
 */
export function matchMerchantRuleLineItem(
  merchant: string,
  rules: MerchantRuleOut[],
  groups: GroupOut[],
  kind: TxKind
): LineItemOut | null {
  const m = merchant.trim().toLowerCase();
  if (!m || rules.length === 0) return null;

  let matched: MerchantRuleOut | null =
    rules.find((r) => r.match_type === "exact" && r.merchant_pattern.trim().toLowerCase() === m) ?? null;

  if (!matched) {
    const contains = rules
      .filter((r) => r.match_type === "contains" && m.includes(r.merchant_pattern.trim().toLowerCase()))
      .sort((a, b) => b.merchant_pattern.trim().length - a.merchant_pattern.trim().length);
    matched = contains[0] ?? null;
  }
  if (!matched) return null;

  const allowedKinds = kind === "income" ? new Set(["income"]) : new Set(["expense", "savings"]);
  const eligible: Array<{ group: GroupOut; item: LineItemOut }> = [];
  for (const g of groups) {
    if (!allowedKinds.has(g.kind)) continue;
    for (const li of g.line_items) {
      if (li.archived_at) continue;
      eligible.push({ group: g, item: li });
    }
  }

  const wantGroup = matched.category_group_name.trim().toLowerCase();
  const wantLine = matched.line_item_name.trim().toLowerCase();

  const exact = eligible.find(
    (e) => e.group.name.trim().toLowerCase() === wantGroup && e.item.name.trim().toLowerCase() === wantLine
  );
  if (exact) return exact.item;

  const byLine = eligible.filter((e) => e.item.name.trim().toLowerCase() === wantLine);
  if (byLine.length === 1) return byLine[0].item;

  return null;
}

export interface SplitDraftAmount {
  amountCents: number;
}

/**
 * Auto-fill the last split row's amount with max(0, totalCents - sum(earlierSplits))
 * whenever splits has >= 2 rows and the last split has not been manually overridden.
 */
export function rebalanceLastSplit<T extends SplitDraftAmount>(
  splits: T[],
  totalCents: number,
  lastSplitManuallyEdited: boolean
): T[] {
  if (splits.length < 2 || lastSplitManuallyEdited) return splits;
  const earlierSum = splits.slice(0, -1).reduce((sum, s) => sum + s.amountCents, 0);
  const remainder = Math.max(0, totalCents - earlierSum);
  const lastIdx = splits.length - 1;
  if (splits[lastIdx].amountCents === remainder) return splits;
  return splits.map((s, idx) => (idx === lastIdx ? { ...s, amountCents: remainder } : s));
}
