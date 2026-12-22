import { useEffect, useMemo, useState } from "react";
import { Link } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertCircle,
  Edit3,
  FileSpreadsheet,
  Plus,
  ChevronLeft,
  ChevronRight,
  Search,
  Sparkles,
  Undo2,
  Split,
  Trash2,
} from "lucide-react";
import { api, ApiError } from "../lib/api";
import { formatCents, formatMonthLabel, shiftMonth } from "../lib/money";
import { getActiveMonth, saveActiveMonth, type ActiveMonth } from "../lib/activeMonth";
import type { TransactionOut, TxKind } from "../lib/types";
import { useToast } from "../context/ToastContext";
import { TransactionModal } from "../components/TransactionModal";
import { LineItemSelect } from "../components/LineItemSelect";
import { MerchantRulesModal } from "../components/MerchantRulesModal";
import { isUncategorizedTransaction } from "../lib/transactions";
import { PendingBadge } from "../components/PendingBadge";

const PAGE_SIZE = 25;

type LedgerScope = "month" | "all";

export function TransactionsPage() {
  const queryClient = useQueryClient();
  const { pushToast } = useToast();

  const [q, setQ] = useState("");
  // Default to the currently selected budgeting month; "All Months" is opt-in.
  const [scope, setScope] = useState<LedgerScope>("month");
  const [ym, setYm] = useState<ActiveMonth>(() => getActiveMonth());
  const [editingTx, setEditingTx] = useState<TransactionOut | null>(null);
  const [kindFilter, setKindFilter] = useState<"" | TxKind>("");
  const [lineItemId, setLineItemId] = useState("");
  const [offset, setOffset] = useState(0);
  const [modalOpen, setModalOpen] = useState(false);
  const [rulesOpen, setRulesOpen] = useState(false);
  const [onlyUncategorized, setOnlyUncategorized] = useState(false);
  const [expandedSplitId, setExpandedSplitId] = useState<string | null>(null);

  const budgetsQuery = useQuery({
    queryKey: ["budgets"],
    queryFn: () => api.listBudgets(),
  });

  const sortedBudgets = useMemo(
    () =>
      [...(budgetsQuery.data ?? [])].sort((a, b) =>
        b.year !== a.year ? b.year - a.year : b.month - a.month
      ),
    [budgetsQuery.data]
  );

  // The budget for the selected month (transactions belong to a budgeting month via budget_id,
  // which matters when a budget month starts before the calendar month).
  const monthSummary = useMemo(
    () => (budgetsQuery.data ?? []).find((b) => b.year === ym.year && b.month === ym.month),
    [budgetsQuery.data, ym.year, ym.month]
  );
  const budgetsLoaded = budgetsQuery.isSuccess;
  const monthHasNoBudget = scope === "month" && budgetsLoaded && !monthSummary;
  const monthLabel = formatMonthLabel(ym.year, ym.month);

  // Target budget for Add Transaction and the line-item filter: the selected month's budget
  // when it exists; in All Months, fall back to the most recent budget.
  const targetSummary = monthSummary ?? (scope === "all" ? sortedBudgets[0] : undefined);

  const targetBudgetQuery = useQuery({
    queryKey: ["budget", targetSummary?.year, targetSummary?.month],
    queryFn: () => api.getBudget(targetSummary!.year, targetSummary!.month),
    enabled: Boolean(targetSummary),
  });

  // When editing, use the transaction's own budget so its line items are always offered.
  const editingSummary = useMemo(
    () => (editingTx ? (budgetsQuery.data ?? []).find((b) => b.id === editingTx.budget_id) : undefined),
    [budgetsQuery.data, editingTx]
  );
  const editingBudgetQuery = useQuery({
    queryKey: ["budget", editingSummary?.year, editingSummary?.month],
    queryFn: () => api.getBudget(editingSummary!.year, editingSummary!.month),
    enabled: Boolean(editingSummary),
  });
  const modalBudget = editingTx
    ? editingSummary
      ? editingBudgetQuery.data
      : undefined
    : targetBudgetQuery.data;

  const canQueryTx = scope === "all" ? true : budgetsLoaded && Boolean(monthSummary);

  const txQuery = useQuery({
    queryKey: [
      "transactions",
      { q, scope, budgetId: monthSummary?.id ?? null, year: ym.year, month: ym.month, kindFilter, lineItemId, offset },
    ],
    queryFn: () =>
      api.listTransactions({
        q: q.trim() || undefined,
        budget_id: scope === "month" ? monthSummary!.id : undefined,
        kind: kindFilter || undefined,
        line_item_id: lineItemId || undefined,
        limit: PAGE_SIZE,
        offset,
      }),
    enabled: canQueryTx,
  });

  const changeScope = (next: LedgerScope) => {
    if (next === scope) return;
    setScope(next);
    setLineItemId("");
    setOffset(0);
  };

  const goToMonth = (next: ActiveMonth) => {
    setYm(next);
    saveActiveMonth(next.year, next.month);
    setLineItemId("");
    setOffset(0);
  };

  // Drop a stale line-item filter when the selected month's budget changes.
  useEffect(() => {
    setLineItemId("");
  }, [monthSummary?.id]);

  const invalidateAll = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: ["transactions"] }),
      queryClient.invalidateQueries({ queryKey: ["budget"] }),
      queryClient.invalidateQueries({ queryKey: ["budgets"] }),
      queryClient.invalidateQueries({ queryKey: ["reports"] }),
    ]);
  };

  const handleDelete = async (tx: TransactionOut) => {
    if (!window.confirm(`Delete transaction "${tx.merchant || "Untitled"}"?`)) return;
    try {
      await api.deleteTransaction(tx.id, tx.version);
      pushToast("info", "Transaction deleted");
      await invalidateAll();
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        pushToast("warning", "Updated on another device", "Refreshed the ledger.");
        await invalidateAll();
      } else {
        pushToast("error", "Could not delete transaction", err instanceof Error ? err.message : undefined);
      }
    }
  };

  const rulesQuery = useQuery({
    queryKey: ["merchant-rules"],
    queryFn: () => api.listMerchantRules(),
  });
  const ruleCount = rulesQuery.data?.length ?? 0;

  const rawItems = txQuery.data?.items ?? [];
  const uncategorizedCount = rawItems.filter(isUncategorizedTransaction).length;
  const items = onlyUncategorized ? rawItems.filter(isUncategorizedTransaction) : rawItems;
  const total = onlyUncategorized ? items.length : (txQuery.data?.total ?? 0);

  return (
    <div className="space-y-6">
      <div className="flex flex-wrap items-center justify-between gap-4">
        <div>
          <h1 className="font-serif text-2xl font-semibold tracking-tight text-[#1E293B]">
            Transactions Ledger
          </h1>
          <p className="text-sm text-[#64748B]">
            {scope === "month"
              ? `Search, split, and audit transactions in your ${monthLabel} budget.`
              : "Search, split, and audit every dollar across all your monthly budgets."}
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={() => setRulesOpen(true)}
            className="inline-flex items-center gap-1.5 rounded-lg border border-[#E7E5E4] bg-white px-3.5 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
          >
            <Sparkles className="h-4 w-4 text-[#0F766E]" />
            Auto-Categorize Rules
            {ruleCount > 0 && (
              <span className="figures rounded-full bg-[#F0FDFA] px-1.5 py-0.5 text-[11px] font-semibold text-[#0F766E]">
                {ruleCount}
              </span>
            )}
          </button>
          <Link
            to="/import"
            className="inline-flex items-center gap-1.5 rounded-lg border border-[#E7E5E4] bg-white px-3.5 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
          >
            <FileSpreadsheet className="h-4 w-4" />
            Import CSV
          </Link>
          <button
            type="button"
            disabled={!targetBudgetQuery.data}
            onClick={() => {
              setEditingTx(null);
              setModalOpen(true);
            }}
            className="inline-flex items-center gap-1.5 rounded-lg bg-[#1E293B] px-3.5 py-2 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-40"
          >
            <Plus className="h-4 w-4" />
            Add Transaction
          </button>
        </div>
      </div>

      {/* Month scope: selected budgeting month (default) or all months */}
      <div className="flex flex-wrap items-center gap-3">
        <div
          role="radiogroup"
          aria-label="Transaction month scope"
          className="inline-flex rounded-full border border-[#E7E5E4] bg-[#FAF9F6] p-0.5"
        >
          {(
            [
              ["month", "Selected Month"],
              ["all", "All Months"],
            ] as const
          ).map(([value, label]) => {
            const active = scope === value;
            return (
              <button
                key={value}
                type="button"
                role="radio"
                aria-checked={active}
                onClick={() => changeScope(value)}
                className={`rounded-full px-3 py-1 text-xs font-medium transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-[#0F766E] sm:px-4 ${
                  active
                    ? "bg-white text-[#1E293B] shadow-sm ring-1 ring-[#E7E5E4]"
                    : "text-[#64748B] hover:text-[#1E293B]"
                }`}
              >
                {label}
              </button>
            );
          })}
        </div>

        {scope === "month" && (
          <div className="inline-flex items-center rounded-lg border border-[#E7E5E4] bg-white">
            <button
              type="button"
              aria-label="Previous month"
              onClick={() => goToMonth(shiftMonth(ym.year, ym.month, -1))}
              className="rounded-l-lg p-1.5 text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#1E293B]"
            >
              <ChevronLeft className="h-4 w-4" />
            </button>
            <span
              className="min-w-[8.5rem] px-1 text-center text-sm font-semibold text-[#1E293B]"
              aria-live="polite"
            >
              {monthLabel}
            </span>
            <button
              type="button"
              aria-label="Next month"
              onClick={() => goToMonth(shiftMonth(ym.year, ym.month, 1))}
              className="rounded-r-lg p-1.5 text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#1E293B]"
            >
              <ChevronRight className="h-4 w-4" />
            </button>
          </div>
        )}
      </div>

      {/* Quick Uncategorized filter pill */}
      {uncategorizedCount > 0 && (
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={() => setOnlyUncategorized((v) => !v)}
            className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs font-semibold transition ${
              onlyUncategorized
                ? "border-amber-600 bg-amber-600 text-white"
                : "border-amber-300 bg-amber-50 text-amber-900 hover:bg-amber-100"
            }`}
          >
            <AlertCircle className="h-3.5 w-3.5" />
            Uncategorized ({uncategorizedCount})
          </button>
          {onlyUncategorized && (
            <button
              type="button"
              onClick={() => setOnlyUncategorized(false)}
              className="text-xs text-[#64748B] hover:text-[#1E293B] hover:underline"
            >
              Show all
            </button>
          )}
        </div>
      )}

      {/* Filter Bar */}
      <div className="grid grid-cols-1 gap-3 rounded-2xl border border-[#E7E5E4] bg-white p-4 shadow-sm sm:grid-cols-3">
        <div className="relative">
          <Search className="pointer-events-none absolute left-3 top-2.5 h-4 w-4 text-[#64748B]" />
          <input
            type="search"
            value={q}
            onChange={(e) => {
              setQ(e.target.value);
              setOffset(0);
            }}
            placeholder="Search merchant or memo…"
            className="w-full rounded-lg border border-[#E7E5E4] bg-white py-2 pl-9 pr-3 text-sm focus:border-[#1E293B] focus:outline-none"
          />
        </div>

        <select
          value={kindFilter}
          onChange={(e) => {
            setKindFilter(e.target.value as "" | TxKind);
            setOffset(0);
          }}
          className="rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm"
        >
          <option value="">All Types</option>
          <option value="expense">Expense only</option>
          <option value="income">Income only</option>
          <option value="refund">Refunds only</option>
        </select>

        <LineItemSelect
          groups={targetBudgetQuery.data?.groups ?? []}
          value={lineItemId}
          includeAllOption
          allLabel="All Line Items"
          disabled={!targetBudgetQuery.data}
          aria-label="Filter by line item"
          onChange={(id) => {
            setLineItemId(id);
            setOffset(0);
          }}
        />
      </div>

      {/* Ledger Table */}
      <div className="overflow-hidden rounded-2xl border border-[#E7E5E4] bg-white shadow-sm">
        <div className="overflow-x-auto">
          <table className="w-full border-collapse text-left text-sm">
            <thead>
              <tr className="border-b border-[#E7E5E4] bg-[#FAF9F6] text-xs font-semibold uppercase tracking-wider text-[#64748B]">
                <th className="px-5 py-3">Date</th>
                <th className="px-5 py-3">Merchant</th>
                <th className="px-5 py-3">Category / Splits</th>
                <th className="px-5 py-3">Memo</th>
                <th className="px-5 py-3 text-right">Amount</th>
                <th className="px-5 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-[#E7E5E4]">
              {monthHasNoBudget ? (
                <tr>
                  <td colSpan={6} className="px-5 py-10 text-center text-[#64748B]">
                    <p className="font-medium text-[#1E293B]">No budget for {monthLabel} yet</p>
                    <p className="mt-1 text-xs">
                      Create it on the{" "}
                      <Link to={`/budget/${ym.year}/${ym.month}`} className="underline hover:text-[#1E293B]">
                        Budget
                      </Link>{" "}
                      page, or view transactions from every month.
                    </p>
                    <button
                      type="button"
                      onClick={() => changeScope("all")}
                      className="mt-3 rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5 text-xs font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
                    >
                      Show All Months
                    </button>
                  </td>
                </tr>
              ) : txQuery.isLoading || (scope === "month" && !budgetsLoaded && !budgetsQuery.isError) ? (
                <tr>
                  <td colSpan={6} className="px-5 py-10 text-center text-[#64748B]">
                    Loading transactions…
                  </td>
                </tr>
              ) : items.length === 0 ? (
                <tr>
                  <td colSpan={6} className="px-5 py-10 text-center text-[#64748B]">
                    {scope === "month"
                      ? `No transactions in ${monthLabel} match your filters.`
                      : "No transactions match your filters."}
                  </td>
                </tr>
              ) : (
                items.map((tx) => {
                  const isMulti = tx.splits.length > 1;
                  const expanded = expandedSplitId === tx.id;
                  const uncategorized = isUncategorizedTransaction(tx);
                  return (
                    <tr
                      key={tx.id}
                      onClick={() => {
                        setEditingTx(tx);
                        setModalOpen(true);
                      }}
                      className={`cursor-pointer align-top transition-colors ${
                        uncategorized ? "uncategorized-row" : "hover:bg-[#FAF9F6]/60"
                      }`}
                    >
                      <td className="figures whitespace-nowrap px-5 py-3.5 text-[#64748B]">
                        {tx.occurred_on}
                      </td>
                      <td className="px-5 py-3.5 font-medium text-[#1E293B]">
                        <div className="flex flex-wrap items-center gap-2">
                          <span>{tx.merchant || <span className="italic text-[#64748B]">Untitled</span>}</span>
                          {tx.is_pending && <PendingBadge />}
                          {tx.is_transfer && (
                            <span
                              className="inline-flex items-center rounded-full bg-[#EFF6FF] px-2 py-0.5 text-[11px] font-medium text-[#1D4ED8]"
                              title="Liquidity / savings transfer: adjusts Checking Balance without counting as budget income or spending"
                            >
                              Transfer
                            </span>
                          )}
                          {tx.kind === "refund" && (
                            <span
                              className="inline-flex items-center gap-1 rounded-full border border-teal-300 bg-teal-50 px-2 py-0.5 text-[11px] font-semibold text-teal-800"
                              title="Refund: reduces spent in its expense or savings category and adds back to Checking Balance"
                            >
                              <Undo2 className="h-3 w-3" />
                              Refund
                            </span>
                          )}
                        </div>
                      </td>
                      <td className="px-5 py-3.5">
                        {isMulti ? (
                          <div>
                            <button
                              type="button"
                              onClick={(e) => {
                                e.stopPropagation();
                                setExpandedSplitId(expanded ? null : tx.id);
                              }}
                              className="inline-flex items-center gap-1 rounded-full bg-[#FFF7ED] px-2.5 py-0.5 text-xs font-medium text-[#C2410C] hover:underline"
                            >
                              <Split className="h-3 w-3" />
                              Split ({tx.splits.length})
                            </button>
                            {expanded && (
                              <ul className="mt-2 space-y-1 text-xs text-[#64748B]">
                                {tx.splits.map((s) => (
                                  <li key={s.id} className="flex justify-between gap-4">
                                    <span>
                                      {s.line_item_name || "Item"}
                                      {s.memo ? ` — ${s.memo}` : ""}
                                    </span>
                                    <span className="figures font-medium text-[#1E293B]">
                                      {formatCents(s.amount_cents)}
                                    </span>
                                  </li>
                                ))}
                              </ul>
                            )}
                          </div>
                        ) : uncategorized ? (
                          <span className="inline-flex items-center gap-1 rounded-full border border-amber-400 bg-amber-100 px-2.5 py-0.5 text-xs font-semibold text-amber-900">
                            <AlertCircle className="h-3 w-3" />
                            Uncategorized
                          </span>
                        ) : (
                          <span className="inline-flex rounded-full border border-[#E7E5E4] bg-[#FAF9F6] px-2.5 py-0.5 text-xs font-medium text-[#1E293B]">
                            {tx.splits[0]?.line_item_name || "Unassigned"}
                          </span>
                        )}
                      </td>
                      <td className="max-w-[220px] truncate px-5 py-3.5 text-xs text-[#64748B]">
                        {tx.memo || "—"}
                      </td>
                      <td
                        className={`figures whitespace-nowrap px-5 py-3.5 text-right font-semibold ${
                          tx.kind === "income"
                            ? "text-[#0F766E]"
                            : tx.kind === "refund"
                              ? "text-teal-700"
                              : "text-[#1E293B]"
                        }`}
                      >
                        {tx.kind === "income" || tx.kind === "refund" ? "+" : "-"}
                        {formatCents(tx.total_cents)}
                      </td>
                      <td className="whitespace-nowrap px-5 py-3.5 text-right">
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            setEditingTx(tx);
                            setModalOpen(true);
                          }}
                          className="rounded p-1.5 text-[#64748B] hover:bg-white hover:text-[#1E293B]"
                          title="Edit"
                        >
                          <Edit3 className="h-3.5 w-3.5" />
                        </button>
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            void handleDelete(tx);
                          }}
                          className="rounded p-1.5 text-[#64748B] hover:bg-white hover:text-[#B91C1C]"
                          title="Delete"
                        >
                          <Trash2 className="h-3.5 w-3.5" />
                        </button>
                      </td>
                    </tr>
                  );
                })
              )}
            </tbody>
          </table>
        </div>

        {/* Pagination */}
        {total > 0 && (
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

      {/* Add / Edit Transaction Modal */}
      {modalBudget && (
        <TransactionModal
          open={modalOpen}
          onClose={() => {
            setModalOpen(false);
            setEditingTx(null);
          }}
          budget={modalBudget}
          editing={editingTx}
          onDelete={handleDelete}
          onSubmit={async (payload) => {
            if (editingTx) {
              try {
                await api.updateTransaction(editingTx.id, {
                  version: editingTx.version,
                  ...payload,
                });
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
              await api.createTransaction({
                budget_id: modalBudget!.id,
                ...payload,
              });
              pushToast("success", "Transaction added");
            }
            await invalidateAll();
          }}
        />
      )}

      <MerchantRulesModal
        open={rulesOpen}
        onClose={() => setRulesOpen(false)}
        budget={targetBudgetQuery.data ?? null}
      />
    </div>
  );
}
