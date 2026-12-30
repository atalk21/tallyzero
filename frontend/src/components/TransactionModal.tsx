import { useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Sparkles, Split, Trash2 } from "lucide-react";
import { Modal } from "./Modal";
import { MoneyInput } from "./MoneyInput";
import { LineItemSelect } from "./LineItemSelect";
import { api } from "../lib/api";
import { formatCents, formatMonthLabel } from "../lib/money";
import { matchLineItemForTargetBudget } from "../lib/budgetPeriod";
import { matchMerchantRuleLineItem, rebalanceLastSplit } from "../lib/transactions";
import type { BudgetDetail, GroupKind, SplitIn, TransactionOut, TxKind } from "../lib/types";

interface SplitDraft {
  key: number;
  line_item_id: string;
  amountCents: number;
  memo: string;
}

interface TransactionModalProps {
  open: boolean;
  onClose: () => void;
  budget: BudgetDetail;
  editing?: TransactionOut | null;
  defaultDate?: string;
  /** Prefill for "Add Transaction" mode (ignored when editing). */
  initialLineItemId?: string;
  initialKind?: TxKind;
  onDelete?: (tx: TransactionOut) => Promise<void>;
  onSubmit: (payload: {
    budget_id?: string;
    kind: TxKind;
    occurred_on: string;
    merchant: string | null;
    memo: string | null;
    total_cents: number;
    is_transfer: boolean;
    splits: SplitIn[];
  }) => Promise<void>;
}

let keySeq = 1;

export function TransactionModal({
  open,
  onClose,
  budget,
  editing,
  defaultDate,
  initialLineItemId,
  initialKind,
  onDelete,
  onSubmit,
}: TransactionModalProps) {
  const queryClient = useQueryClient();
  const [targetBudgetId, setTargetBudgetId] = useState<string>(budget.id);
  const [kind, setKind] = useState<TxKind>("expense");
  const [occurredOn, setOccurredOn] = useState("");
  const [merchant, setMerchant] = useState("");
  const [memo, setMemo] = useState("");
  const [totalCents, setTotalCents] = useState<number>(0);
  const [isTransfer, setIsTransfer] = useState(false);

  const changeKind = (next: TxKind) => {
    setKind(next);
    // A refund offsets spending; it is never a liquidity transfer.
    if (next === "refund") setIsTransfer(false);
  };
  const [isSplit, setIsSplit] = useState(false);
  const [singleLineId, setSingleLineId] = useState("");
  const [splits, setSplits] = useState<SplitDraft[]>([]);
  const [lastSplitManual, setLastSplitManual] = useState(false);
  const [saveMerchantRule, setSaveMerchantRule] = useState(false);
  const [ruleAutoMatched, setRuleAutoMatched] = useState(false);
  const [userPickedLine, setUserPickedLine] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [deleting, setDeleting] = useState(false);
  // True while a prefilled line item still needs to be applied once the kind has settled.
  const prefillPending = useRef(false);

  const rulesQuery = useQuery({
    queryKey: ["merchant-rules"],
    queryFn: () => api.listMerchantRules(),
    enabled: open,
  });

  const budgetsListQuery = useQuery({
    queryKey: ["budgets"],
    queryFn: () => api.listBudgets(),
    enabled: open && Boolean(editing),
  });

  const availableBudgets = budgetsListQuery.data ?? [];
  const movingBudget = Boolean(editing) && targetBudgetId !== budget.id;
  const targetSummary = useMemo(
    () => availableBudgets.find((b) => b.id === targetBudgetId) ?? null,
    [availableBudgets, targetBudgetId]
  );

  const targetBudgetQuery = useQuery({
    queryKey: ["budget", targetSummary?.year, targetSummary?.month],
    queryFn: () => api.getBudget(targetSummary!.year, targetSummary!.month),
    enabled: open && movingBudget && Boolean(targetSummary),
  });

  const activeBudget = movingBudget && targetBudgetQuery.data ? targetBudgetQuery.data : budget;

  const allowedKinds = useMemo<GroupKind[]>(
    () => (kind === "income" ? ["income"] : ["expense", "savings"]),
    [kind]
  );

  const eligibleGroups = useMemo(
    () => activeBudget.groups.filter((g) => allowedKinds.includes(g.kind)),
    [activeBudget.groups, allowedKinds]
  );

  const existingArchivedIds = useMemo(
    () => (movingBudget ? new Set<string>() : new Set(editing?.splits.map((s) => s.line_item_id) ?? [])),
    [editing, movingBudget]
  );

  const eligibleLines = useMemo(
    () =>
      eligibleGroups.flatMap((g) =>
        g.line_items
          .filter((li) => !li.archived_at || existingArchivedIds.has(li.id))
          .map((li) => ({ ...li, groupName: g.name }))
      ),
    [eligibleGroups, existingArchivedIds]
  );

  const selectedLineMeta = useMemo(
    () => eligibleLines.find((l) => l.id === singleLineId) ?? null,
    [eligibleLines, singleLineId]
  );

  useEffect(() => {
    if (!open) return;
    setError(null);
    setSaveMerchantRule(false);
    setRuleAutoMatched(false);
    setUserPickedLine(Boolean(editing || initialLineItemId));
    setLastSplitManual(false);
    setTargetBudgetId(editing?.budget_id ?? budget.id);
    if (editing) {
      setKind(editing.kind);
      setOccurredOn(editing.occurred_on);
      setMerchant(editing.merchant ?? "");
      setMemo(editing.memo ?? "");
      setTotalCents(editing.total_cents);
      setIsTransfer(Boolean(editing.is_transfer));
      if (editing.splits.length > 1) {
        setIsSplit(true);
        setSplits(
          editing.splits.map((s) => ({
            key: keySeq++,
            line_item_id: s.line_item_id,
            amountCents: s.amount_cents,
            memo: s.memo ?? "",
          }))
        );
        setSingleLineId(editing.splits[0]?.line_item_id ?? "");
      } else {
        setIsSplit(false);
        setSingleLineId(editing.splits[0]?.line_item_id ?? "");
        setSplits([]);
      }
    } else {
      const today = new Date();
      const fallbackDate =
        defaultDate ??
        `${budget.year}-${String(budget.month).padStart(2, "0")}-${String(
          Math.min(today.getDate(), 28)
        ).padStart(2, "0")}`;
      setKind(initialKind ?? "expense");
      prefillPending.current = Boolean(initialLineItemId);
      setOccurredOn(fallbackDate);
      setMerchant("");
      setMemo("");
      setTotalCents(0);
      setIsTransfer(false);
      setIsSplit(false);
      setSingleLineId("");
      setSplits([]);
    }
  }, [open, editing, budget.year, budget.month, defaultDate, initialKind, initialLineItemId]);

  // Ensure selected line item matches kind when toggling kind
  useEffect(() => {
    if (!open) return;
    const validIds = new Set(eligibleLines.map((l) => l.id));
    if (prefillPending.current && initialLineItemId && !editing) {
      if (initialKind && kind !== initialKind) return;
      prefillPending.current = false;
      if (validIds.has(initialLineItemId)) {
        setSingleLineId(initialLineItemId);
        return;
      }
    }
    if (singleLineId && !validIds.has(singleLineId)) {
      setSingleLineId(eligibleLines[0]?.id ?? "");
    } else if (!singleLineId && eligibleLines[0]) {
      setSingleLineId(eligibleLines[0].id);
    }
  }, [open, kind, eligibleLines, singleLineId, initialLineItemId, initialKind, editing]);

  // When the type changes, clear split rows whose line item is no longer eligible.
  useEffect(() => {
    if (!open || !isSplit) return;
    const validIds = new Set(eligibleLines.map((l) => l.id));
    setSplits((prev) => {
      if (!prev.some((s) => s.line_item_id && !validIds.has(s.line_item_id))) return prev;
      return prev.map((s) =>
        s.line_item_id && !validIds.has(s.line_item_id) ? { ...s, line_item_id: "" } : s
      );
    });
  }, [open, isSplit, eligibleLines]);

  // Auto-select matching line item from merchant rules when typing merchant on a new transaction
  useEffect(() => {
    if (!open || editing || isSplit || isTransfer || userPickedLine) return;
    const rules = rulesQuery.data ?? [];
    if (!merchant.trim() || rules.length === 0) {
      setRuleAutoMatched(false);
      return;
    }
    const matched = matchMerchantRuleLineItem(merchant, rules, budget.groups, kind);
    if (matched) {
      setSingleLineId(matched.id);
      setRuleAutoMatched(true);
    } else {
      setRuleAutoMatched(false);
    }
  }, [open, editing, isSplit, isTransfer, userPickedLine, merchant, rulesQuery.data, budget.groups, kind]);

  const splitSumCents = splits.reduce((acc, s) => acc + s.amountCents, 0);
  const remainingCents = totalCents - splitSumCents;

  const handleTotalChange = (next: number | null) => {
    const val = Math.max(0, next ?? 0);
    setTotalCents(val);
    if (isSplit && splits.length >= 2) {
      setLastSplitManual(false);
      setSplits((prev) => rebalanceLastSplit(prev, val, false));
    }
  };

  const handleSplitAmountChange = (idx: number, next: number | null) => {
    const val = Math.max(0, next ?? 0);
    const isLast = idx === splits.length - 1;
    if (isLast) {
      setLastSplitManual(true);
      setSplits((prev) => prev.map((row, i) => (i === idx ? { ...row, amountCents: val } : row)));
    } else {
      setLastSplitManual(false);
      setSplits((prev) => {
        const updated = prev.map((row, i) => (i === idx ? { ...row, amountCents: val } : row));
        return rebalanceLastSplit(updated, totalCents, false);
      });
    }
  };

  const enableSplitMode = () => {
    const firstId = singleLineId || eligibleLines[0]?.id || "";
    const secondId = eligibleLines.find((l) => l.id !== firstId)?.id || firstId;
    setIsSplit(true);
    setLastSplitManual(false);
    setSplits([
      { key: keySeq++, line_item_id: firstId, amountCents: 0, memo: "" },
      { key: keySeq++, line_item_id: secondId, amountCents: totalCents, memo: "" },
    ]);
  };

  const addSplitRow = () => {
    setLastSplitManual(false);
    setSplits((prev) => {
      const next: SplitDraft[] = [
        ...prev,
        {
          key: keySeq++,
          line_item_id: eligibleLines[0]?.id ?? "",
          amountCents: 0,
          memo: "",
        },
      ];
      return rebalanceLastSplit(next, totalCents, false);
    });
  };

  const removeSplitRow = (idx: number) => {
    setLastSplitManual(false);
    setSplits((prev) => {
      const filtered = prev.filter((_, i) => i !== idx);
      return rebalanceLastSplit(filtered, totalCents, false);
    });
  };

  // Remap selected line item(s) when moving a transaction to another budget month.
  const prevActiveBudgetId = useRef<string>(budget.id);
  useEffect(() => {
    if (!open || !editing) {
      prevActiveBudgetId.current = budget.id;
      return;
    }
    if (activeBudget.id === prevActiveBudgetId.current) return;
    prevActiveBudgetId.current = activeBudget.id;

    // Look up names from editing splits (or original budget) to pre-select matching lines in activeBudget.
    const findSourceMeta = (lineItemId: string) => {
      const fromEdit = editing.splits.find((s) => s.line_item_id === lineItemId);
      if (fromEdit) return { name: fromEdit.line_item_name, groupName: fromEdit.group_name };
      for (const g of budget.groups) {
        const li = g.line_items.find((x) => x.id === lineItemId);
        if (li) return { name: li.name, groupName: g.name };
      }
      return { name: null, groupName: null };
    };

    if (isSplit) {
      setSplits((prev) =>
        prev.map((s) => {
          const meta = findSourceMeta(s.line_item_id);
          return {
            ...s,
            line_item_id: matchLineItemForTargetBudget(meta.name, meta.groupName, activeBudget, kind),
          };
        })
      );
    } else {
      const meta = findSourceMeta(singleLineId);
      setSingleLineId(matchLineItemForTargetBudget(meta.name, meta.groupName, activeBudget, kind));
    }
  }, [open, editing, activeBudget, budget, isSplit, kind, singleLineId]);

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setError(null);

    if (totalCents <= 0) {
      setError("Enter a positive dollar amount (e.g. 45.25).");
      return;
    }
    if (!occurredOn) {
      setError("Choose a date.");
      return;
    }

    let finalSplits: SplitIn[];
    if (!isSplit) {
      if (!singleLineId) {
        setError(`Create at least one ${kind} line item in this budget before logging transactions.`);
        return;
      }
      finalSplits = [{ line_item_id: singleLineId, amount_cents: totalCents, memo: null }];
    } else {
      if (splits.length === 0) {
        setError("Add at least one split line.");
        return;
      }
      finalSplits = [];
      let sum = 0;
      for (const s of splits) {
        if (!s.line_item_id) {
          setError("Every split row must select a line item.");
          return;
        }
        if (s.amountCents <= 0) {
          setError("Every split amount must be greater than $0.00.");
          return;
        }
        sum += s.amountCents;
        finalSplits.push({
          line_item_id: s.line_item_id,
          amount_cents: s.amountCents,
          memo: s.memo.trim() || null,
        });
      }
      if (sum !== totalCents) {
        setError(
          `Split amounts sum to ${formatCents(sum, budget.currency_code)} but total is ${formatCents(
            totalCents,
            budget.currency_code
          )}.`
        );
        return;
      }
    }

    if (movingBudget && targetBudgetQuery.isLoading) {
      setError("Loading target month's budget items…");
      return;
    }

    setSaving(true);
    try {
      await onSubmit({
        ...(movingBudget ? { budget_id: targetBudgetId } : {}),
        kind,
        occurred_on: occurredOn,
        merchant: merchant.trim() || null,
        memo: memo.trim() || null,
        total_cents: totalCents,
        is_transfer: isTransfer,
        splits: finalSplits,
      });

      if (saveMerchantRule && !isSplit && !isTransfer && merchant.trim() && selectedLineMeta) {
        try {
          await api.upsertMerchantRule({
            merchant_pattern: merchant.trim(),
            match_type: "contains",
            category_group_name: selectedLineMeta.groupName,
            line_item_name: selectedLineMeta.name,
          });
          await queryClient.invalidateQueries({ queryKey: ["merchant-rules"] });
        } catch {
          // Non-fatal: the transaction itself was saved
        }
      }

      if (movingBudget) {
        await Promise.all([
          queryClient.invalidateQueries({ queryKey: ["budget"] }),
          queryClient.invalidateQueries({ queryKey: ["budgets"] }),
          queryClient.invalidateQueries({ queryKey: ["transactions"] }),
          queryClient.invalidateQueries({ queryKey: ["reports"] }),
        ]);
      }
      onClose();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not save transaction");
    } finally {
      setSaving(false);
    }
  };

  const handleDeleteClick = async () => {
    if (!editing || !onDelete) return;
    setDeleting(true);
    setError(null);
    try {
      await onDelete(editing);
      onClose();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not delete transaction");
    } finally {
      setDeleting(false);
    }
  };

  return (
    <Modal
      open={open}
      onClose={onClose}
      title={editing ? "Edit Transaction" : "Add Transaction"}
      maxWidth={isSplit ? "max-w-2xl" : "max-w-lg"}
    >
      <form onSubmit={handleSubmit} className="space-y-4">
        {error && (
          <div className="rounded-lg border border-[#FECACA] bg-[#FEF2F2] px-3 py-2 text-sm text-[#B91C1C]">
            {error}
          </div>
        )}

        {/* Budget Month (move transaction) */}
        {editing && availableBudgets.length > 1 && (
          <div>
            <label htmlFor="tx-budget-month" className="mb-1 block text-xs font-medium uppercase tracking-wider text-[#64748B]">
              Budget Month
            </label>
            <select
              id="tx-budget-month"
              value={targetBudgetId}
              onChange={(e) => setTargetBudgetId(e.target.value)}
              className="w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
            >
              {availableBudgets.map((b) => (
                <option key={b.id} value={b.id}>
                  {formatMonthLabel(b.year, b.month)}
                  {b.id === budget.id ? " (current)" : ""}
                </option>
              ))}
            </select>
            {movingBudget && (
              <p className="mt-1 text-xs text-[#0F766E]">
                Keeps the real transaction date ({occurredOn}) and bank sync link while moving it into{" "}
                {targetSummary ? formatMonthLabel(targetSummary.year, targetSummary.month) : "the selected month"}.
              </p>
            )}
          </div>
        )}

        {/* Kind & Date */}
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <div>
            <label className="mb-1 block text-xs font-medium uppercase tracking-wider text-[#64748B]">
              Type
            </label>
            <div className="grid grid-cols-3 rounded-lg border border-[#E7E5E4] bg-[#FAF9F6] p-1" role="group" aria-label="Transaction type">
              {(["expense", "income", "refund"] as const).map((k) => (
                <button
                  key={k}
                  type="button"
                  onClick={() => changeKind(k)}
                  className={`rounded-md px-3 py-1.5 text-sm font-medium capitalize transition ${
                    kind === k ? "bg-[#1E293B] text-white shadow-xs" : "text-[#64748B] hover:text-[#1E293B]"
                  }`}
                >
                  {k}
                </button>
              ))}
            </div>
          </div>

          <div>
            <label
              htmlFor="tx-date"
              className="mb-1 block text-xs font-medium uppercase tracking-wider text-[#64748B]"
            >
              Date
            </label>
            <input
              id="tx-date"
              type="date"
              required
              value={occurredOn}
              onChange={(e) => setOccurredOn(e.target.value)}
              className="w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B] focus:border-[#1E293B] focus:outline-none"
            />
          </div>
        </div>

        {kind === "refund" && (
          <p className="-mt-1 text-xs text-[#0F766E]">
            Reduces spent in the selected expense or savings category and adds back to Checking Balance.
          </p>
        )}

        {/* Amount & Merchant */}
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <div>
            <label
              htmlFor="tx-amount"
              className="mb-1 block text-xs font-medium uppercase tracking-wider text-[#64748B]"
            >
              Total Amount
            </label>
            <div className="relative">
              <span className="pointer-events-none absolute left-3 top-2 text-sm text-[#64748B]">$</span>
              <MoneyInput
                id="tx-amount"
                required
                valueCents={totalCents}
                onChangeCents={handleTotalChange}
                placeholder="0.00"
                className="w-full rounded-lg border border-[#E7E5E4] bg-white py-2 pl-7 pr-3 text-sm font-medium text-[#1E293B] focus:border-[#1E293B] focus:outline-none"
              />
            </div>
          </div>

          <div>
            <label
              htmlFor="tx-merchant"
              className="mb-1 block text-xs font-medium uppercase tracking-wider text-[#64748B]"
            >
              Merchant / Payee
            </label>
            <input
              id="tx-merchant"
              type="text"
              maxLength={200}
              placeholder="e.g. Trader Joe's, Direct Deposit"
              value={merchant}
              onChange={(e) => setMerchant(e.target.value)}
              className="w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B] focus:border-[#1E293B] focus:outline-none"
            />
          </div>
        </div>

        {/* Memo */}
        <div>
          <label
            htmlFor="tx-memo"
            className="mb-1 block text-xs font-medium uppercase tracking-wider text-[#64748B]"
          >
            Memo (optional)
          </label>
          <input
            id="tx-memo"
            type="text"
            maxLength={500}
            placeholder="Notes about this entry"
            value={memo}
            onChange={(e) => setMemo(e.target.value)}
            className="w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B] focus:border-[#1E293B] focus:outline-none"
          />
        </div>

        {/* Transfer toggle (not offered for refunds) */}
        {kind !== "refund" && (
        <label className="flex items-start gap-2.5 rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] px-3 py-2.5 text-xs text-[#1E293B]">
          <input
            type="checkbox"
            checked={isTransfer}
            onChange={(e) => setIsTransfer(e.target.checked)}
            className="mt-0.5 h-4 w-4 rounded border-[#CBD5E1] text-[#1E293B]"
          />
          <span>
            <span className="font-semibold">Liquidity transfer</span>{" "}
            <span className="text-[#64748B]">
              (e.g. moving money between checking &amp; savings — updates checking balance without counting as budget spending)
            </span>
          </span>
        </label>
        )}

        {/* Category assignment: single vs split */}
        {!isSplit ? (
          <div className="space-y-2.5">
            <div>
              <div className="mb-1 flex items-center justify-between">
                <label className="text-xs font-medium uppercase tracking-wider text-[#64748B]">
                  Line Item
                </label>
                {eligibleLines.length > 0 && (
                  <button
                    type="button"
                    onClick={enableSplitMode}
                    className="inline-flex items-center gap-1 text-xs font-medium text-[#0F766E] hover:underline"
                  >
                    <Split className="h-3.5 w-3.5" />
                    Split across multiple items
                  </button>
                )}
              </div>
              <LineItemSelect
                groups={budget.groups}
                allowedKinds={allowedKinds}
                value={singleLineId}
                includeArchivedId={editing?.splits[0]?.line_item_id}
                onChange={(id) => {
                  setSingleLineId(id);
                  setUserPickedLine(true);
                  setRuleAutoMatched(false);
                }}
                placeholder="Select line item…"
                aria-label="Transaction line item"
              />
              {ruleAutoMatched && selectedLineMeta && (
                <p className="mt-1 inline-flex items-center gap-1 text-xs font-medium text-[#0F766E]">
                  <Sparkles className="h-3.5 w-3.5" />
                  Auto-matched to {selectedLineMeta.name} by merchant rule
                </p>
              )}
            </div>

            {merchant.trim() && selectedLineMeta && !isTransfer && (
              <label className="flex items-center gap-2 rounded-lg border border-[#E7E5E4] bg-[#FAF9F6] px-3 py-2 text-xs text-[#1E293B]">
                <input
                  type="checkbox"
                  checked={saveMerchantRule}
                  onChange={(e) => setSaveMerchantRule(e.target.checked)}
                  className="h-4 w-4 rounded border-[#CBD5E1] text-[#0F766E]"
                />
                <span>
                  Always categorize future{" "}
                  <strong className="font-semibold">"{merchant.trim()}"</strong> transactions under{" "}
                  <strong className="font-semibold">{selectedLineMeta.name}</strong>
                </span>
              </label>
            )}
          </div>
        ) : (
          <div className="rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] p-3">
            <div className="mb-2 flex items-center justify-between">
              <div>
                <p className="text-xs font-semibold uppercase tracking-wider text-[#1E293B]">
                  Split Allocation
                </p>
                <p className="figures text-xs text-[#64748B]">
                  Remaining to assign:{" "}
                  <span
                    className={
                      remainingCents === 0
                        ? "font-semibold text-[#0F766E]"
                        : "font-semibold text-[#B91C1C]"
                    }
                  >
                    {formatCents(remainingCents, budget.currency_code)}
                  </span>
                  {!lastSplitManual && splits.length >= 2 && (
                    <span className="ml-2 text-[11px] text-[#0F766E]">
                      · Last split auto-fills remainder
                    </span>
                  )}
                </p>
              </div>
              <button
                type="button"
                onClick={() => {
                  setIsSplit(false);
                  setSingleLineId(splits[0]?.line_item_id ?? eligibleLines[0]?.id ?? "");
                }}
                className="text-xs text-[#64748B] hover:text-[#1E293B] hover:underline"
              >
                Use single line item
              </button>
            </div>

            <div className="space-y-2">
              {splits.map((row, idx) => (
                <div key={row.key} className="grid grid-cols-12 items-center gap-2">
                  <div className="col-span-5">
                    <LineItemSelect
                      groups={budget.groups}
                      allowedKinds={allowedKinds}
                      value={row.line_item_id}
                      includeArchivedId={editing?.splits[idx]?.line_item_id}
                      onChange={(id) =>
                        setSplits((prev) =>
                          prev.map((s, i) => (i === idx ? { ...s, line_item_id: id } : s))
                        )
                      }
                      aria-label={`Split ${idx + 1} line item`}
                    />
                  </div>
                  <div className="relative col-span-3">
                    <span className="pointer-events-none absolute left-2 top-2 text-xs text-[#64748B]">
                      $
                    </span>
                    <MoneyInput
                      valueCents={row.amountCents}
                      onChangeCents={(c) => handleSplitAmountChange(idx, c)}
                      aria-label={`Split ${idx + 1} amount`}
                      className="w-full rounded-lg border border-[#E7E5E4] bg-white py-1.5 pl-5 pr-2 text-xs font-medium text-[#1E293B]"
                    />
                  </div>
                  <input
                    type="text"
                    placeholder="Memo"
                    value={row.memo}
                    onChange={(e) =>
                      setSplits((prev) =>
                        prev.map((s, i) => (i === idx ? { ...s, memo: e.target.value } : s))
                      )
                    }
                    className="col-span-3 rounded-lg border border-[#E7E5E4] bg-white px-2 py-1.5 text-xs text-[#1E293B]"
                  />
                  <button
                    type="button"
                    disabled={splits.length <= 1}
                    onClick={() => removeSplitRow(idx)}
                    className="col-span-1 flex justify-center rounded p-1 text-[#64748B] hover:text-[#B91C1C] disabled:opacity-30"
                    aria-label="Remove split"
                  >
                    <Trash2 className="h-3.5 w-3.5" />
                  </button>
                </div>
              ))}
            </div>

            <button
              type="button"
              onClick={addSplitRow}
              className="mt-2.5 inline-flex items-center gap-1 text-xs font-medium text-[#1E293B] hover:underline"
            >
              <Plus className="h-3.5 w-3.5" /> Add split line
            </button>
          </div>
        )}

        <div className="flex items-center justify-between gap-2 border-t border-[#E7E5E4] pt-4">
          <div>
            {editing && onDelete && (
              <button
                type="button"
                disabled={deleting || saving}
                onClick={handleDeleteClick}
                className="inline-flex items-center gap-1.5 rounded-lg border border-[#FECACA] bg-white px-3 py-2 text-sm font-medium text-[#B91C1C] hover:bg-[#FEF2F2] disabled:opacity-50"
              >
                <Trash2 className="h-4 w-4" />
                {deleting ? "Deleting…" : "Delete"}
              </button>
            )}
          </div>
          <div className="flex gap-2">
            <button
              type="button"
              onClick={onClose}
              className="rounded-lg border border-[#E7E5E4] bg-white px-4 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
            >
              Cancel
            </button>
            <button
              type="submit"
              disabled={saving || deleting}
              className="rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-50"
            >
              {saving ? "Saving…" : editing ? "Save Changes" : "Add Transaction"}
            </button>
          </div>
        </div>
      </form>
    </Modal>
  );
}
