import { describe, expect, it } from "vitest";
import { isUncategorizedTransaction, rebalanceLastSplit } from "./transactions";
import type { TransactionOut } from "./types";

function makeTx(partial: Partial<TransactionOut>): TransactionOut {
  return {
    id: "t1",
    budget_id: "b1",
    kind: "expense",
    occurred_on: "2026-12-01",
    merchant: "Test",
    memo: null,
    total_cents: 1000,
    is_transfer: false,
    is_pending: false,
    import_hash: null,
    version: 1,
    created_at: "",
    updated_at: "",
    splits: [],
    ...partial,
  };
}

describe("isUncategorizedTransaction", () => {
  it("flags transactions with no splits or Uncategorized line item, ignoring transfers", () => {
    expect(isUncategorizedTransaction(makeTx({ splits: [] }))).toBe(true);
    expect(
      isUncategorizedTransaction(
        makeTx({
          splits: [
            {
              id: "s1",
              line_item_id: "l1",
              line_item_name: "Uncategorized",
              group_id: "g1",
              group_name: "Uncategorized",
              amount_cents: 1000,
              memo: null,
            },
          ],
        })
      )
    ).toBe(true);
    expect(
      isUncategorizedTransaction(
        makeTx({
          is_transfer: true,
          splits: [],
        })
      )
    ).toBe(false);
    expect(
      isUncategorizedTransaction(
        makeTx({
          splits: [
            {
              id: "s1",
              line_item_id: "l2",
              line_item_name: "Groceries",
              group_id: "g2",
              group_name: "Living",
              amount_cents: 1000,
              memo: null,
            },
          ],
        })
      )
    ).toBe(false);
  });
});

describe("rebalanceLastSplit", () => {
  it("auto-fills the last split with remaining balance when not manually edited", () => {
    const res = rebalanceLastSplit([{ amountCents: 3500 }, { amountCents: 0 }], 10000, false);
    expect(res.map((r) => r.amountCents)).toEqual([3500, 6500]);

    const res3 = rebalanceLastSplit(
      [{ amountCents: 2000 }, { amountCents: 3000 }, { amountCents: 0 }],
      10000,
      false
    );
    expect(res3.map((r) => r.amountCents)).toEqual([2000, 3000, 5000]);
  });

  it("clamps last split remainder to 0 when earlier splits exceed total", () => {
    const res = rebalanceLastSplit([{ amountCents: 12000 }, { amountCents: 500 }], 10000, false);
    expect(res.map((r) => r.amountCents)).toEqual([12000, 0]);
  });

  it("does not overwrite last split when user manually edited it", () => {
    const res = rebalanceLastSplit([{ amountCents: 3500 }, { amountCents: 4000 }], 10000, true);
    expect(res.map((r) => r.amountCents)).toEqual([3500, 4000]);
  });
});
