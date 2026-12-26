import { useEffect, useMemo, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowLeft, Check, Edit3, Pencil, PiggyBank, Plus, ReceiptText, Sparkles, Split, Trash2, Undo2, X } from "lucide-react";
import { api, ApiError } from "../lib/api";
import { formatCents, formatMonthLabel } from "../lib/money";
import { plannedAlreadyMatchesActual, plannedCentsForActual } from "../lib/matchActual";
import type { GroupOut, LineItemOut, TransactionOut } from "../lib/types";
import { saveActiveMonth } from "../lib/activeMonth";
import { useToast } from "../context/ToastContext";
import { TransactionModal } from "../components/TransactionModal";
import { MoneyInput } from "../components/MoneyInput";
import { PendingBadge } from "../components/PendingBadge";

const PAGE_SIZE = 50;

function parseMonthParams(y?: string, m?: string): { year: number; month: number } | null {
  const year = Number(y);
  const month = Number(m);
  if (!Number.isInteger(year) || year < 1970 || year > 2200) return null;
  if (!Number.isInteger(month) || month < 1 || month > 12) return null;
  return { year, month };
}

/** Format a YYYY-MM-DD date string without timezone conversion. */
function formatDay(iso: string): string {
  const [y, m, d] = iso.split("-").map(Number);
  if (!y || !m || !d) return iso;
  const label = formatMonthLabel(y, m).split(" ")[0]?.slice(0, 3) ?? String(m);
  return `${label} ${d}, ${y}`;
}

export function BudgetItemTransactionsPage() {
  const params = useParams();
  const ym = parseMonthParams(params.year, params.month);
  const lineItemId = params.lineItemId ?? "";
  const queryClient = useQueryClient();
  const { pushToast } = useToast();

  const [offset, setOffset] = useState(0);
  const [modalOpen, setModalOpen] = useState(false);
  const [editingTx, setEditingTx] = useState<TransactionOut | null>(null);

  // Inline editing of this item's planned amount (clear-on-focus + ATM decimal entry + revert).
  const [editingPlan, setEditingPlan] = useState(false);
  const [planCents, setPlanCents] = useState<number>(0);
  const [planError, setPlanError] = useState<string | null>(null);
  const [savingPlan, setSavingPlan] = useState(false);
  const [togglingAuto, setTogglingAuto] = useState(false);

  const year = ym?.year ?? 0;
  const month = ym?.month ?? 0;
  const budgetPath = ym ? `/budget/${year}/${month}` : "/";

  // Viewing an item of a month makes that month the active budgeting month.
  useEffect(() => {
    if (ym) saveActiveMonth(year, month);
  }, [ym, year, month]);

  const budgetQuery = useQuery({
    queryKey: ["budget", year, month],
    queryFn: async () => {
      try {
        return await api.getBudget(year, month);
      } catch (err) {
        if (err instanceof ApiError && err.status === 404) return null;
        throw err;
      }
    },
    enabled: Boolean(ym),
  });
  const budget = budgetQuery.data ?? null;

  const found = useMemo<{ group: GroupOut; item: LineItemOut } | null>(() => {
    if (!budget) return null;
    for (const group of budget.groups) {
      const item = group.line_items.find((li) => li.id === lineItemId);
      if (item) return { group, item };
    }
    return null;
  }, [budget, lineItemId]);

  const txQuery = useQuery({
    queryKey: ["transactions", "item", lineItemId, budget?.id, offset],
    queryFn: () =>
      api.listTransactions({
        budget_id: budget!.id,
        line_item_id: lineItemId,
        limit: PAGE_SIZE,
        offset,
      }),
    enabled: Boolean(budget && found),
  });

  const invalidateAll = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: ["transactions"] }),
      queryClient.invalidateQueries({ queryKey: ["budget", year, month] }),
      queryClient.invalidateQueries({ queryKey: ["budgets"] }),
      queryClient.invalidateQueries({ queryKey: ["reports"] }),
    ]);
  };

  const openAdd = () => {
    setEditingTx(null);
    setModalOpen(true);
  };

  const handleDelete = async (tx: TransactionOut) => {
    if (!window.confirm(`Delete transaction "${tx.merchant || "Untitled"}"?`)) return;
    try {
      await api.deleteTransaction(tx.id, tx.version);
      pushToast("info", "Transaction deleted");
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        pushToast("warning", "Updated on another device", "Refreshed the latest copy.");
      } else {
        pushToast("error", "Could not delete transaction", err instanceof Error ? err.message : undefined);
      }
    }
    await invalidateAll();
  };

  const startEditPlan = (li: LineItemOut) => {
    if (li.archived_at) return;
    setPlanCents(li.planned_cents);
    setPlanError(null);
    setEditingPlan(true);
  };

  const cancelEditPlan = () => {
    setEditingPlan(false);
    setPlanError(null);
  };

  const savePlan = async (li: LineItemOut, centsOverride?: number, autoRemainder?: boolean) => {
    if (savingPlan) return;
    const parsed = centsOverride ?? planCents;
    if (parsed < 0) {
      setPlanError("Enter a non-negative dollar amount (up to 2 decimals).");
      return;
    }
    if (parsed === li.planned_cents) {
      cancelEditPlan();
      return;
    }
    setSavingPlan(true);
    try {
      await api.updateLineItem(li.id, {
        version: li.version,
        planned_cents: parsed,
        ...(autoRemainder === undefined ? {} : { auto_remainder: autoRemainder }),
      });
      setEditingPlan(false);
      setPlanError(null);
      pushToast("success", "Updated planned amount");
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["budget", year, month] }),
        queryClient.invalidateQueries({ queryKey: ["budgets"] }),
        queryClient.invalidateQueries({ queryKey: ["reports"] }),
      ]);
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        setPlanError("Updated on another device. Refreshed the latest amount — please apply your edit again.");
        await queryClient.invalidateQueries({ queryKey: ["budget", year, month] });
      } else {
        setPlanError(err instanceof Error ? err.message : "Could not update planned amount");
      }
    } finally {
      setSavingPlan(false);
    }
  };

  const toggleAutoRemainder = async (li: LineItemOut) => {
    if (togglingAuto || li.archived_at) return;
    setTogglingAuto(true);
    try {
      await api.updateLineItem(li.id, {
        version: li.version,
        auto_remainder: !li.auto_remainder,
      });
      await invalidateAll();
      pushToast(
        "success",
        !li.auto_remainder ? "Auto-fill remaining margin enabled" : "Auto-fill remaining margin disabled"
      );
    } catch (err) {
      pushToast("error", "Could not update auto-remainder", err instanceof Error ? err.message : undefined);
    } finally {
      setTogglingAuto(false);
    }
  };

  const backLink = (
    <Link
      to={budgetPath}
      className="inline-flex items-center gap-1.5 rounded-lg text-sm font-medium text-[#64748B] hover:text-[#0F766E]"
    >
      <ArrowLeft className="h-4 w-4" />
      Back to Budget
      {ym ? ` · ${formatMonthLabel(year, month)}` : ""}
    </Link>
  );

  if (!ym) {
    return (
      <div className="space-y-4">
        {backLink}
        <div className="rounded-2xl border border-[#E7E5E4] bg-white p-8 text-center text-sm text-[#64748B]">
          That budget month link isn&apos;t valid.
        </div>
      </div>
    );
  }

  if (budgetQuery.isLoading) {
    return (
      <div className="space-y-4">
        {backLink}
        <div className="rounded-2xl border border-[#E7E5E4] bg-white p-12 text-center text-sm text-[#64748B]">
          Loading {formatMonthLabel(year, month)}…
        </div>
      </div>
    );
  }

  if (budgetQuery.isError) {
    return (
      <div className="space-y-4">
        {backLink}
        <div className="rounded-2xl border border-[#FECACA] bg-[#FEF2F2] p-8 text-center text-sm text-[#B91C1C]">
          Could not load this budget. {budgetQuery.error instanceof Error ? budgetQuery.error.message : ""}
        </div>
      </div>
    );
  }

  if (!budget || !found) {
    return (
      <div className="space-y-4">
        {backLink}
        <div className="rounded-2xl border border-[#E7E5E4] bg-white p-8 text-center">
          <h1 className="font-serif text-xl font-semibold text-[#1E293B]">Budget item not found</h1>
          <p className="mt-1.5 text-sm text-[#64748B]">
            It may have been deleted, or it belongs to a different month.
          </p>
        </div>
      </div>
    );
  }

  const { group, item } = found;
  const isIncome = group.kind === "income";
  const addKind: "income" | "expense" = isIncome ? "income" : "expense";
  const currency = budget.currency_code;
  const over = !isIncome && item.actual_cents > item.planned_cents;
  const items = txQuery.data?.items ?? [];
  const total = txQuery.data?.total ?? 0;

  const addButton = (extra = "") => (
    <button
      type="button"
      onClick={openAdd}
      className={`inline-flex items-center gap-1.5 rounded-lg bg-[#1E293B] px-3.5 py-2 text-sm font-medium text-white hover:bg-[#334155] ${extra}`}
    >
      <Plus className="h-4 w-4" />
      Add Transaction
    </button>
  );

  return (
    <div className="space-y-6">
      <div>{backLink}</div>

      {/* Header */}
      <div className="flex flex-wrap items-start justify-between gap-4">
        <div>
          <p className="text-xs font-medium uppercase tracking-wide text-[#64748B]">
            {group.name} · {formatMonthLabel(year, month)}
          </p>
          <div className="mt-1 flex flex-wrap items-center gap-2">
            <h1 className="font-serif text-2xl font-semibold tracking-tight text-[#1E293B]">{item.name}</h1>
            {item.is_sinking_fund && (
              <span className="inline-flex items-center gap-1 rounded-md bg-[#F0FDFA] px-1.5 py-0.5 text-[11px] font-medium text-[#0F766E]">
                <PiggyBank className="h-3 w-3" />
                Sinking Fund
              </span>
            )}
          </div>
          <p className="mt-1 text-sm text-[#64748B]">Every transaction tracked against this budget item.</p>
        </div>
        {addButton()}
      </div>

      {/* Summary strip */}
      <div
        className={`grid divide-x divide-[#E7E5E4] rounded-2xl border border-[#E7E5E4] bg-white shadow-sm ${
          editingPlan
            ? "grid-cols-[minmax(0,1.9fr)_minmax(0,1fr)_minmax(0,1fr)]"
            : "grid-cols-[minmax(0,1.2fr)_minmax(0,1fr)_minmax(0,1fr)] sm:grid-cols-3"
        }`}
      >
        <div className={`min-w-0 py-3 sm:px-5 sm:py-4 ${editingPlan ? "px-2.5" : "px-3"}`}>
          <p className="text-[11px] font-medium uppercase tracking-wide text-[#64748B] sm:text-xs">Planned</p>
          {editingPlan ? (
            <div className="mt-1">
              <div className="relative">
                <span
                  aria-hidden="true"
                  className="pointer-events-none absolute left-2 top-1/2 -translate-y-1/2 text-sm text-[#64748B]"
                >
                  $
                </span>
                <MoneyInput
                  autoFocus
                  clearOnFocus
                  valueCents={planCents}
                  onChangeCents={(c) => setPlanCents(c ?? 0)}
                  onCommit={(c) => void savePlan(item, c)}
                  onCancel={cancelEditPlan}
                  aria-label="Planned amount"
                  disabled={savingPlan}
                  className="w-32 rounded-lg border border-[#0F766E] bg-white py-1 pl-6 pr-2 text-sm font-semibold text-[#1E293B] focus:outline-none sm:text-base"
                />
              </div>
              <div className="mt-1.5 flex flex-wrap gap-1.5">
                <button
                  type="button"
                  onClick={() => void savePlan(item)}
                  disabled={savingPlan}
                  className="inline-flex items-center gap-1 rounded-md bg-[#1E293B] px-2 py-1 text-xs font-medium text-white hover:bg-[#334155] disabled:opacity-60"
                >
                  <Check className="h-3 w-3" />
                  {savingPlan ? "Saving…" : "Save"}
                </button>
                <button
                  type="button"
                  onClick={cancelEditPlan}
                  disabled={savingPlan}
                  className="inline-flex items-center gap-1 rounded-md border border-[#E7E5E4] bg-white px-2 py-1 text-xs font-medium text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#1E293B] disabled:opacity-60"
                >
                  <X className="h-3 w-3" />
                  Cancel
                </button>
              </div>
              {planError && (
                <p role="alert" className="mt-1.5 text-[11px] leading-snug text-[#B91C1C]">
                  {planError}
                </p>
              )}
            </div>
          ) : (
            <button
              type="button"
              onClick={() => startEditPlan(item)}
              aria-label="Edit planned amount"
              title="Edit planned amount"
              className="figures group -ml-1 mt-0.5 inline-flex max-w-[calc(100%+0.5rem)] items-center gap-1 rounded-lg border border-dashed border-[#CBD5E1] px-1 py-0.5 text-sm font-semibold text-[#1E293B] hover:border-[#0F766E] hover:bg-[#FAF9F6] focus:outline-none focus-visible:ring-2 focus-visible:ring-[#0F766E]/40 sm:text-lg"
            >
              <span className="whitespace-nowrap sm:text-lg">{formatCents(item.planned_cents, currency)}</span>
              {!item.archived_at && (
                <Pencil className="h-3.5 w-3.5 shrink-0 text-[#64748B] group-hover:text-[#0F766E]" />
              )}
            </button>
          )}
          {!item.archived_at && (
            <button
              type="button"
              disabled={
                savingPlan ||
                plannedAlreadyMatchesActual(item.planned_cents, item.actual_cents)
              }
              onClick={() => {
                const target = plannedCentsForActual(item.actual_cents);
                void savePlan(item, target, item.auto_remainder ? false : undefined);
              }}
              className="mt-1.5 inline-flex items-center gap-1 rounded-md border border-[#0F766E] bg-white px-2 py-1 text-xs font-medium text-[#0F766E] hover:bg-[#F0FDFA] disabled:cursor-default disabled:border-[#E7E5E4] disabled:text-[#64748B]"
              title={
                plannedAlreadyMatchesActual(item.planned_cents, item.actual_cents)
                  ? "Planned already matches actual"
                  : "Set the planned amount to this item's actual amount"
              }
            >
              {plannedAlreadyMatchesActual(item.planned_cents, item.actual_cents)
                ? "Planned matches actual"
                : `Set planned to actual (${formatCents(plannedCentsForActual(item.actual_cents), currency)})`}
            </button>
          )}
          {!isIncome && !item.archived_at && (
            <button
              type="button"
              disabled={togglingAuto}
              onClick={() => void toggleAutoRemainder(item)}
              className={`mt-1.5 inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[11px] font-medium transition ${
                item.auto_remainder
                  ? "border-[#0F766E] bg-[#F0FDFA] text-[#0F766E]"
                  : "border-[#E7E5E4] bg-[#FAF9F6] text-[#64748B] hover:border-[#0F766E] hover:text-[#0F766E]"
              }`}
              title="Automatically set this item's planned amount to all remaining monthly margin"
            >
              <Sparkles className="h-3 w-3" />
              {item.auto_remainder ? "Auto-fill margin: ON" : "Auto-fill remaining margin"}
            </button>
          )}
        </div>
        <div className="px-4 py-3 sm:px-5 sm:py-4">
          <p className="text-[11px] font-medium uppercase tracking-wide text-[#64748B] sm:text-xs">
            {isIncome ? "Received" : "Spent"}
          </p>
          <p className="figures mt-0.5 text-base font-semibold text-[#1E293B] sm:text-lg">
            {formatCents(item.actual_cents, currency)}
          </p>
        </div>
        <div className="px-4 py-3 sm:px-5 sm:py-4">
          <p className="text-[11px] font-medium uppercase tracking-wide text-[#64748B] sm:text-xs">Remaining</p>
          <p
            className={`figures mt-0.5 text-base font-semibold sm:text-lg ${
              over ? "text-[#B91C1C]" : item.remaining_cents === 0 ? "text-[#0F766E]" : "text-[#1E293B]"
            }`}
          >
            {formatCents(item.remaining_cents, currency)}
          </p>
        </div>
      </div>

      {item.is_sinking_fund && item.sinking_available_cents !== null && (
        <p className="figures -mt-3 text-xs text-[#64748B]">
          Sinking fund available (including carryover):{" "}
          <span className="font-semibold text-[#0F766E]">{formatCents(item.sinking_available_cents, currency)}</span>
        </p>
      )}

      {/* Tracked transactions */}
      <div className="overflow-hidden rounded-2xl border border-[#E7E5E4] bg-white shadow-sm">
        <div className="flex items-center justify-between border-b border-[#E7E5E4] px-5 py-3">
          <h2 className="font-serif text-lg font-semibold text-[#1E293B]">Tracked Transactions</h2>
          {!txQuery.isLoading && (
            <span className="figures text-xs text-[#64748B]">
              {total} {total === 1 ? "entry" : "entries"}
            </span>
          )}
        </div>

        {txQuery.isLoading ? (
          <div className="px-5 py-12 text-center text-sm text-[#64748B]">Loading transactions…</div>
        ) : txQuery.isError ? (
          <div className="px-5 py-12 text-center text-sm text-[#B91C1C]">Could not load transactions.</div>
        ) : items.length === 0 ? (
          <div className="px-5 py-12 text-center">
            <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-xl bg-[#FAF9F6] text-[#1E293B]">
              <ReceiptText className="h-6 w-6" />
            </div>
            <h3 className="mt-4 font-serif text-lg font-semibold text-[#1E293B]">No transactions tracked yet</h3>
            <p className="mt-1 text-sm text-[#64748B]">
              Nothing has been recorded against {item.name} for {formatMonthLabel(year, month)}.
            </p>
            <div className="mt-5 flex justify-center">{addButton()}</div>
          </div>
        ) : (
          <ul className="divide-y divide-[#E7E5E4]">
            {items.map((tx) => {
              const mine = tx.splits.filter((s) => s.line_item_id === lineItemId);
              const portion = mine.reduce((sum, s) => sum + s.amount_cents, 0);
              const isSplit = tx.splits.length > 1;
              const splitMemos = mine.map((s) => s.memo).filter(Boolean).join(" · ");
              const memo = [tx.memo, splitMemos].filter(Boolean).join(" · ");
              const income = tx.kind === "income";
              const refund = tx.kind === "refund";
              const inflow = income || refund;
              return (
                <li
                  key={tx.id}
                  onClick={() => {
                    setEditingTx(tx);
                    setModalOpen(true);
                  }}
                  className="flex cursor-pointer flex-wrap items-start gap-x-4 gap-y-2 px-5 py-3.5 hover:bg-[#FAF9F6]/60 sm:flex-nowrap"
                >
                  <div className="figures w-24 shrink-0 pt-0.5 text-sm text-[#64748B]">{formatDay(tx.occurred_on)}</div>
                  <div className="min-w-0 flex-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-medium text-[#1E293B]">
                        {tx.merchant || <span className="italic text-[#64748B]">Untitled</span>}
                      </span>
                      {tx.is_pending && <PendingBadge />}
                      {refund && (
                        <span
                          className="inline-flex items-center gap-1 rounded-full border border-teal-300 bg-teal-50 px-2 py-0.5 text-[11px] font-semibold text-teal-800"
                          title="Refund: offsets spending in this budget item"
                        >
                          <Undo2 className="h-3 w-3" />
                          Refund
                        </span>
                      )}
                      {tx.is_transfer && (
                        <span
                          className="inline-flex items-center rounded-full bg-[#EFF6FF] px-2 py-0.5 text-[11px] font-medium text-[#1D4ED8]"
                          title="Liquidity / savings transfer: adjusts Checking Balance without counting as budget income or spending"
                        >
                          Transfer
                        </span>
                      )}
                      {isSplit && (
                        <span
                          className="inline-flex items-center gap-1 rounded-full bg-[#FFF7ED] px-2 py-0.5 text-[11px] font-medium text-[#C2410C]"
                          title={`Split across ${tx.splits.length} budget items`}
                        >
                          <Split className="h-3 w-3" />
                          Split
                        </span>
                      )}
                    </div>
                    {memo && <p className="mt-0.5 truncate text-xs text-[#64748B]">{memo}</p>}
                    {isSplit && (
                      <p className="figures mt-0.5 text-xs text-[#64748B]">
                        Transaction total {inflow ? "+" : "-"}
                        {formatCents(tx.total_cents, currency)}
                      </p>
                    )}
                  </div>
                  <div className="ml-auto text-right">
                    <p
                      className={`figures whitespace-nowrap text-sm font-semibold ${
                        income ? "text-[#0F766E]" : refund ? "text-teal-700" : "text-[#1E293B]"
                      }`}
                    >
                      {inflow ? "+" : "-"}
                      {formatCents(isSplit ? portion : tx.total_cents, currency)}
                    </p>
                    {isSplit && <p className="text-[11px] text-[#64748B]">this item&apos;s share</p>}
                  </div>
                  <div className="flex shrink-0 gap-1">
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        setEditingTx(tx);
                        setModalOpen(true);
                      }}
                      className="rounded p-1.5 text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#1E293B]"
                      title="Edit transaction"
                      aria-label={`Edit transaction ${tx.merchant || "Untitled"}`}
                    >
                      <Edit3 className="h-3.5 w-3.5" />
                    </button>
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        void handleDelete(tx);
                      }}
                      className="rounded p-1.5 text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#B91C1C]"
                      title="Delete transaction"
                      aria-label={`Delete transaction ${tx.merchant || "Untitled"}`}
                    >
                      <Trash2 className="h-3.5 w-3.5" />
                    </button>
                  </div>
                </li>
              );
            })}
          </ul>
        )}

        {total > PAGE_SIZE && (
          <div className="flex items-center justify-between border-t border-[#E7E5E4] bg-[#FAF9F6]/50 px-5 py-3 text-xs text-[#64748B]">
            <span className="figures">
              Showing {offset + 1}–{Math.min(offset + items.length, total)} of {total}
            </span>
            <div className="flex gap-2">
              <button
                type="button"
                disabled={offset === 0}
                onClick={() => setOffset((o) => Math.max(0, o - PAGE_SIZE))}
                className="rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5 font-medium text-[#1E293B] disabled:opacity-40"
              >
                Previous
              </button>
              <button
                type="button"
                disabled={offset + PAGE_SIZE >= total}
                onClick={() => setOffset((o) => o + PAGE_SIZE)}
                className="rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5 font-medium text-[#1E293B] disabled:opacity-40"
              >
                Next
              </button>
            </div>
          </div>
        )}
      </div>

      <TransactionModal
        open={modalOpen}
        onClose={() => {
          setModalOpen(false);
          setEditingTx(null);
        }}
        budget={budget}
        editing={editingTx}
        initialLineItemId={item.id}
        initialKind={addKind}
        onDelete={handleDelete}
        onSubmit={async (payload) => {
          if (editingTx) {
            try {
              await api.updateTransaction(editingTx.id, { version: editingTx.version, ...payload });
              pushToast("success", "Transaction updated");
            } catch (err) {
              if (err instanceof ApiError && err.status === 409) {
                pushToast("warning", "Updated on another device", "Refreshed the latest copy.");
                await invalidateAll();
                return;
              }
              throw err;
            }
          } else {
            await api.createTransaction({ budget_id: budget.id, ...payload });
            pushToast("success", "Transaction added");
          }
          await invalidateAll();
        }}
      />
    </div>
  );
}

export default BudgetItemTransactionsPage;
