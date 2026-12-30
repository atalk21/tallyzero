import { defaultPeriodStartDate, formatPeriodStartPill } from "../lib/budgetPeriod";
import { useEffect, useMemo, useState, type FormEvent } from "react";
import { useNavigate, useParams, useSearchParams } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ArrowDown,
  ArrowUp,
  Calendar,
  Check,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ListOrdered,
  Copy,
  Edit3,
  FolderPlus,
  Pencil,
  Plus,
  Sparkles,
  ReceiptText,
  Trash2,
} from "lucide-react";
import { api, ApiError } from "../lib/api";
import {
  formatCents,
  formatMonthLabel,
  getZeroBasedStatus,
  shiftMonth,
} from "../lib/money";
import type { BudgetDetail, GroupKind, GroupOut, LineItemOut } from "../lib/types";
import {
  compatibleGroups,
  isGroupCollapsed,
  loadCollapsedGroupNames,
  moveInList,
  saveCollapsedGroupNames,
  withGroupCollapsed,
} from "../lib/budgetOrganize";
import {
  BUDGET_METRICS,
  loadBudgetMetric,
  metricLabelForKind,
  metricToggleLabel,
  metricValueCents,
  saveBudgetMetric,
  type BudgetMetric,
} from "../lib/budgetMetric";
import { getActiveMonth, saveActiveMonth } from "../lib/activeMonth";
import {
  describeAutoSync,
  isBankBalanceStale,
  isCurrentCalendarMonth,
  summarizePending,
} from "../lib/bankStatus";
import { useToast } from "../context/ToastContext";
import { Modal } from "../components/Modal";
import { BudgetActionsMenu } from "../components/BudgetActionsMenu";
import type { BudgetSummary } from "../lib/types";
import { TransactionModal } from "../components/TransactionModal";
import { MoneyInput } from "../components/MoneyInput";

export function BudgetPage() {
  const queryClient = useQueryClient();
  const bankStatus = useQuery({
    queryKey: ["simplefin", "status"],
    queryFn: () => api.simplefinStatus(),
    staleTime: 60_000,
    refetchOnWindowFocus: true,
  });
  const { pushToast } = useToast();
  const navigate = useNavigate();
  const routeParams = useParams();
  const [searchParams] = useSearchParams();
  // When the URL carries a month (/budget/:year/:month), it is the source of truth so
  // "Back to Budget" from a budget item returns to the exact month being viewed.
  const routeYm = useMemo(() => {
    const rawY = routeParams.year ?? searchParams.get("year");
    const rawM = routeParams.month ?? searchParams.get("month");
    const y = Number(rawY);
    const m = Number(rawM);
    if (!rawY || !rawM) return null;
    if (!Number.isInteger(y) || y < 1970 || y > 2200) return null;
    if (!Number.isInteger(m) || m < 1 || m > 12) return null;
    return { year: y, month: m };
  }, [routeParams.year, routeParams.month, searchParams]);
  // Without a month in the URL, reopen the month last viewed on Budget / Transactions.
  const [initialYm] = useState(() => routeYm ?? getActiveMonth());
  const [stateYear, setYear] = useState(initialYm.year);
  const [stateMonth, setMonth] = useState(initialYm.month);
  const year = routeYm?.year ?? stateYear;
  const month = routeYm?.month ?? stateMonth;
  useEffect(() => {
    if (routeYm) {
      setYear(routeYm.year);
      setMonth(routeYm.month);
    }
  }, [routeYm]);
  // Remember the month being viewed so the Transactions ledger opens on the same month.
  useEffect(() => {
    saveActiveMonth(year, month);
  }, [year, month]);
  const goToMonth = (y: number, m: number) => {
    setYear(y);
    setMonth(m);
    navigate(`/budget/${y}/${m}`);
  };

  // Organization: collapsible groups (persisted by group name) and Organize mode
  const [collapsedNames, setCollapsedNames] = useState<Set<string>>(() => loadCollapsedGroupNames());
  const [organizing, setOrganizing] = useState(false);
  // Which single figure each line item shows (Planned / Actual / Remaining), remembered across reloads.
  const [metric, setMetric] = useState<BudgetMetric>(() => loadBudgetMetric());
  const [organizeBusy, setOrganizeBusy] = useState(false);
  const [itemGroupId, setItemGroupId] = useState<string>("");

  const updateCollapsed = (next: Set<string>) => {
    setCollapsedNames(next);
    saveCollapsedGroupNames(next);
  };

  // Inline planned-amount editor state (integer cents, clear-on-focus)
  const [editingPlanId, setEditingPlanId] = useState<string | null>(null);
  const [editingPlanCents, setEditingPlanCents] = useState<number>(0);

  // Inline starting checking balance editor
  const [editingStartBal, setEditingStartBal] = useState(false);
  const [startBalCents, setStartBalCents] = useState<number>(0);
  const [savingStartBal, setSavingStartBal] = useState(false);

  // Period start date modal state
  const [periodModalOpen, setPeriodModalOpen] = useState(false);
  const [periodStartInput, setPeriodStartInput] = useState("");
  const [savingPeriodStart, setSavingPeriodStart] = useState(false);
  const [copyPeriodStartInput, setCopyPeriodStartInput] = useState("");

  const openPeriodStartModal = () => {
    if (!budget) return;
    setPeriodStartInput(budget.period_start_date ?? "");
    setPeriodModalOpen(true);
  };

  const savePeriodStartDate = async (nextDate: string | null) => {
    if (!budget) return;
    setSavingPeriodStart(true);
    try {
      await api.updateBudget(budget.id, {
        version: budget.version,
        period_start_date: nextDate,
      });
      setPeriodModalOpen(false);
      pushToast(
        "success",
        nextDate ? `Budget period starts ${nextDate}` : "Budget start date reset to the 1st"
      );
      await invalidateAll();
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        pushToast("warning", "Budget changed on another device", "Refreshed the latest copy.");
        await invalidateAll();
      } else {
        pushToast(
          "error",
          "Could not update start date",
          err instanceof Error ? err.message : undefined
        );
      }
    } finally {
      setSavingPeriodStart(false);
    }
  };

  const saveStartingBalance = async (newCents: number) => {
    if (!budget) return;
    setSavingStartBal(true);
    try {
      await api.updateBudget(budget.id, {
        version: budget.version,
        starting_checking_balance_cents: newCents,
      });
      setEditingStartBal(false);
      pushToast("success", "Starting checking balance updated");
      await invalidateAll();
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        pushToast("warning", "Budget changed on another device", "Refreshed the latest copy.");
        await invalidateAll();
      } else {
        pushToast("error", "Could not update starting balance", err instanceof Error ? err.message : undefined);
      }
    } finally {
      setSavingStartBal(false);
    }
  };

  // Modals
  const [groupModal, setGroupModal] = useState<{ open: boolean; editing?: GroupOut }>({
    open: false,
  });
  const [groupName, setGroupName] = useState("");
  const [groupKind, setGroupKind] = useState<GroupKind>("expense");

  const [itemModal, setItemModal] = useState<{
    open: boolean;
    group?: GroupOut;
    editing?: LineItemOut;
  }>({ open: false });
  const [itemName, setItemName] = useState("");
  const [itemPlannedCents, setItemPlannedCents] = useState<number>(0);
  const [itemDueDay, setItemDueDay] = useState("");
  const [itemIsSinking, setItemIsSinking] = useState(false);
  const [itemAutoRemainder, setItemAutoRemainder] = useState(false);
  const [itemTargetCents, setItemTargetCents] = useState<number | null>(null);
  const [itemCarryoverCents, setItemCarryoverCents] = useState<number>(0);

  const [txModalOpen, setTxModalOpen] = useState(false);
  const [txPrefill, setTxPrefill] = useState<{ lineItemId: string; kind: "income" | "expense" } | null>(
    null
  );

  // Clicking a budget item opens its tracked-transactions screen.
  const openLineTransactions = (li: LineItemOut) => {
    navigate(`/budget/${year}/${month}/items/${li.id}`);
  };
  // Month-level budget actions (zero planned / overwrite / reset)
  const [actionModal, setActionModal] = useState<null | "zero" | "overwrite" | "copy-into-empty" | "reset">(
    null
  );
  const [actionBusy, setActionBusy] = useState(false);
  const [sourceMonthId, setSourceMonthId] = useState<string>("");

  const [creatingMonth, setCreatingMonth] = useState(false);
  const [seedDefaults, setSeedDefaults] = useState(true);
  const [applyRecurring, setApplyRecurring] = useState(true);

  const budgetsQuery = useQuery({
    queryKey: ["budgets"],
    queryFn: () => api.listBudgets(),
  });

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
  });

  const prev = shiftMonth(year, month, -1);
  const hasPrevBudget = useMemo(
    () => Boolean(budgetsQuery.data?.some((b) => b.year === prev.year && b.month === prev.month)),
    [budgetsQuery.data, prev.year, prev.month]
  );

  const invalidateAll = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: ["budget", year, month] }),
      queryClient.invalidateQueries({ queryKey: ["budgets"] }),
      queryClient.invalidateQueries({ queryKey: ["transactions"] }),
      queryClient.invalidateQueries({ queryKey: ["reports"] }),
    ]);
  };

  const handleApiError = (err: unknown, fallback: string) => {
    if (err instanceof ApiError && err.status === 409) {
      pushToast(
        "warning",
        "Updated on another device",
        "Refreshed the latest budget state — please apply your edit again."
      );
      void invalidateAll();
      return;
    }
    pushToast("error", fallback, err instanceof Error ? err.message : undefined);
  };

  const handleCreateBudget = async () => {
    setCreatingMonth(true);
    try {
      await api.createBudget({
        year,
        month,
        seed_default_groups: seedDefaults,
        apply_recurring_bills: applyRecurring,
      });
      pushToast("success", `Created ${formatMonthLabel(year, month)} budget`);
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not create budget");
    } finally {
      setCreatingMonth(false);
    }
  };

  const handleCopyPrevious = async () => {
    setCreatingMonth(true);
    try {
      await api.copyBudget(year, month, prev.year, prev.month);
      pushToast(
        "success",
        `Copied ${formatMonthLabel(prev.year, prev.month)} into ${formatMonthLabel(year, month)}`
      );
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not copy previous month");
    } finally {
      setCreatingMonth(false);
    }
  };

  const commitInlinePlan = async (item: LineItemOut, centsOverride?: number) => {
    setEditingPlanId(null);
    const parsed = centsOverride ?? editingPlanCents;
    if (parsed < 0) {
      pushToast("error", "Invalid amount", "Enter a non-negative dollar amount.");
      return;
    }
    if (parsed === item.planned_cents) return;
    try {
      await api.updateLineItem(item.id, { version: item.version, planned_cents: parsed });
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not update planned amount");
    }
  };

  const toggleItemAutoRemainder = async (item: LineItemOut) => {
    try {
      await api.updateLineItem(item.id, {
        version: item.version,
        auto_remainder: !item.auto_remainder,
      });
      await invalidateAll();
      pushToast(
        "success",
        !item.auto_remainder
          ? `"${item.name}" now auto-fills remaining margin`
          : `Auto-fill margin disabled for "${item.name}"`
      );
    } catch (err) {
      handleApiError(err, "Could not update auto-remainder");
    }
  };

  const openAddGroup = () => {
    setGroupName("");
    setGroupKind("expense");
    setGroupModal({ open: true });
  };

  const openEditGroup = (g: GroupOut) => {
    setGroupName(g.name);
    setGroupKind(g.kind);
    setGroupModal({ open: true, editing: g });
  };

  const submitGroup = async (e: FormEvent) => {
    e.preventDefault();
    if (!budgetQuery.data || !groupName.trim()) return;
    try {
      if (groupModal.editing) {
        await api.updateGroup(groupModal.editing.id, {
          version: groupModal.editing.version,
          name: groupName.trim(),
        });
        pushToast("success", "Renamed category group");
      } else {
        await api.createGroup(budgetQuery.data.id, {
          name: groupName.trim(),
          kind: groupKind,
        });
        pushToast("success", "Added category group");
      }
      setGroupModal({ open: false });
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not save category group");
    }
  };

  const handleDeleteGroup = async (g: GroupOut) => {
    if (!window.confirm(`Delete category group "${g.name}" and its line items?`)) return;
    try {
      await api.deleteGroup(g.id, g.version);
      pushToast("info", `Deleted "${g.name}"`);
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not delete group");
    }
  };

  const openAddItem = (g: GroupOut) => {
    setItemName("");
    setItemPlannedCents(0);
    setItemDueDay("");
    setItemIsSinking(g.kind === "savings");
    setItemAutoRemainder(false);
    setItemTargetCents(null);
    setItemCarryoverCents(0);
    setItemGroupId(g.id);
    setItemModal({ open: true, group: g });
  };

  const openEditItem = (g: GroupOut, li: LineItemOut) => {
    setItemName(li.name);
    setItemPlannedCents(li.planned_cents);
    setItemDueDay(li.due_day ? String(li.due_day) : "");
    setItemIsSinking(li.is_sinking_fund);
    setItemAutoRemainder(Boolean(li.auto_remainder));
    setItemTargetCents(li.sinking_target_cents);
    setItemCarryoverCents(li.sinking_carryover_cents);
    setItemGroupId(g.id);
    setItemModal({ open: true, group: g, editing: li });
  };

  const submitItem = async (e: FormEvent) => {
    e.preventDefault();
    const planned = itemPlannedCents;
    const target = itemIsSinking ? itemTargetCents : null;
    const carryover = itemIsSinking ? itemCarryoverCents : 0;
    const due = itemDueDay.trim() ? Number(itemDueDay) : null;
    if (due !== null && (!Number.isInteger(due) || due < 1 || due > 31)) {
      pushToast("error", "Due day must be between 1 and 31");
      return;
    }

    try {
      if (itemModal.editing) {
        await api.updateLineItem(itemModal.editing.id, {
          version: itemModal.editing.version,
          name: itemName.trim(),
          planned_cents: planned,
          due_day: due,
          is_sinking_fund: itemIsSinking,
          sinking_target_cents: target,
          sinking_carryover_cents: carryover,
          auto_remainder: itemModal.group?.kind === "income" ? false : itemAutoRemainder,
        });
        if (itemGroupId && itemModal.group && itemGroupId !== itemModal.group.id) {
          // The PATCH bumped the version; re-read it before moving the item.
          const fresh = await api.getBudget(year, month);
          const current = fresh.groups.flatMap((g) => g.line_items).find((x) => x.id === itemModal.editing!.id);
          await api.updateLineItem(itemModal.editing.id, {
            version: current?.version ?? itemModal.editing.version + 1,
            group_id: itemGroupId,
          });
        }
        pushToast("success", "Updated line item");
      } else if (itemModal.group) {
        await api.createLineItem(itemModal.group.id, {
          name: itemName.trim(),
          planned_cents: planned,
          due_day: due,
          is_sinking_fund: itemIsSinking,
          sinking_target_cents: target,
          sinking_carryover_cents: carryover,
          auto_remainder: itemModal.group.kind === "income" ? false : itemAutoRemainder,
        });
        pushToast("success", "Added line item");
      }
      setItemModal({ open: false });
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not save line item");
    }
  };

  const handleDeleteItem = async (li: LineItemOut) => {
    if (!window.confirm(`Delete line item "${li.name}"?`)) return;
    try {
      await api.deleteLineItem(li.id, li.version);
      pushToast("info", `Deleted "${li.name}"`);
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not delete line item");
    }
  };

  const applyBudgetDetail = (detail: BudgetDetail) => {
    queryClient.setQueryData(["budget", year, month], detail);
  };

  const runOrganize = async (fn: () => Promise<BudgetDetail>, fallback: string) => {
    setOrganizeBusy(true);
    try {
      applyBudgetDetail(await fn());
      void queryClient.invalidateQueries({ queryKey: ["budgets"] });
    } catch (err) {
      handleApiError(err, fallback);
      void invalidateAll();
    } finally {
      setOrganizeBusy(false);
    }
  };

  const moveGroup = (index: number, delta: -1 | 1) => {
    const b = budgetQuery.data;
    if (!b) return;
    const ids = moveInList(
      b.groups.map((g) => g.id),
      index,
      delta
    );
    if (!ids) return;
    void runOrganize(() => api.reorderGroups(b.id, ids), "Could not reorder category groups");
  };

  const moveLineItem = (group: GroupOut, index: number, delta: -1 | 1) => {
    const ids = moveInList(
      group.line_items.map((li) => li.id),
      index,
      delta
    );
    if (!ids) return;
    void runOrganize(() => api.reorderLineItems(group.id, ids), "Could not reorder line items");
  };

  const moveItemToGroup = async (li: LineItemOut, targetGroupId: string) => {
    if (!targetGroupId || targetGroupId === li.group_id) return;
    const targetName = budgetQuery.data?.groups.find((g) => g.id === targetGroupId)?.name ?? "group";
    setOrganizeBusy(true);
    try {
      await api.updateLineItem(li.id, { version: li.version, group_id: targetGroupId });
      pushToast("success", `Moved "${li.name}" to ${targetName}`);
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not move line item");
    } finally {
      setOrganizeBusy(false);
    }
  };

  const budget = budgetQuery.data;
  const pendingTxQuery = useQuery({
    queryKey: ["transactions", "pending", budget?.id],
    queryFn: () => api.listTransactions({ budget_id: budget!.id, is_pending: true, limit: 200 }),
    enabled: Boolean(budget?.id && bankStatus.data?.connected),
  });
  const pendingSummary = summarizePending(pendingTxQuery.data?.items ?? []);
  const zb = budget ? getZeroBasedStatus(budget.left_to_budget_cents, budget.currency_code) : null;

  const otherMonths: BudgetSummary[] = (budgetsQuery.data ?? [])
    .filter((b) => !(b.year === year && b.month === month))
    .sort((a, b) => b.year - a.year || b.month - a.month);
  const selectedSource = otherMonths.find((b) => b.id === sourceMonthId) ?? otherMonths[0];
  const txnCount = budget?.transaction_count ?? 0;
  const txnSentence =
    txnCount === 0
      ? "This month has no tracked transactions."
      : `This month currently has ${txnCount} tracked transaction${txnCount === 1 ? "" : "s"} that will also be deleted.`;
  const monthLabel = formatMonthLabel(year, month);

  const openSourcePicker = (mode: "overwrite" | "copy-into-empty") => {
    setCopyPeriodStartInput("");
    setSourceMonthId("");
    setActionModal(mode);
  };

  const handleZeroPlanned = async () => {
    if (!budget) return;
    setActionBusy(true);
    try {
      await api.zeroBudgetPlanned(budget.id);
      pushToast("success", `Zeroed planned amounts for ${monthLabel}`);
      setActionModal(null);
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not zero out planned amounts");
    } finally {
      setActionBusy(false);
    }
  };

  const handleResetMonth = async () => {
    if (!budget) return;
    setActionBusy(true);
    try {
      await api.deleteBudget(budget.id, budget.version);
      pushToast("info", `Reset ${monthLabel}`, "The month is empty again.");
      setActionModal(null);
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not reset this month");
    } finally {
      setActionBusy(false);
    }
  };

  const handleCopyFromSource = async () => {
    if (!selectedSource) return;
    const overwrite = actionModal === "overwrite";
    setActionBusy(true);
    try {
      await api.copyBudget(
        year,
        month,
        selectedSource.year,
        selectedSource.month,
        overwrite,
        copyPeriodStartInput.trim() ? copyPeriodStartInput.trim() : undefined
      );
      pushToast(
        "success",
        `${overwrite ? "Replaced" : "Filled"} ${monthLabel} with a copy of ${formatMonthLabel(
          selectedSource.year,
          selectedSource.month
        )}`
      );
      setActionModal(null);
      await invalidateAll();
    } catch (err) {
      handleApiError(err, "Could not copy from the selected month");
    } finally {
      setActionBusy(false);
    }
  };

  return (
    <div className="space-y-4">
      {/* Month Navigator Header */}
      <div className="flex flex-wrap items-center justify-between gap-4">
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() => {
              const p = shiftMonth(year, month, -1);
              goToMonth(p.year, p.month);
            }}
            className="rounded-lg border border-[#E7E5E4] bg-white p-2 text-[#1E293B] hover:bg-[#FAF9F6]"
            aria-label="Previous month"
          >
            <ChevronLeft className="h-4 w-4" />
          </button>
          <div className="flex min-w-[200px] flex-col items-center">
            <h1 className="text-center font-serif text-2xl font-semibold tracking-tight text-[#1E293B]">
              {formatMonthLabel(year, month)}
            </h1>
            {budget && formatPeriodStartPill(year, month, budget.period_start_date) && (
              <button
                type="button"
                onClick={openPeriodStartModal}
                className="mt-0.5 rounded-full bg-[#F0FDFA] px-2.5 py-0.5 text-xs font-medium text-[#0F766E] ring-1 ring-inset ring-[#99F6E4] hover:bg-[#CCFBF1]"
                title="Custom budget period start date — click to edit"
              >
                {formatPeriodStartPill(year, month, budget.period_start_date)}
              </button>
            )}
          </div>
          <button
            type="button"
            onClick={() => {
              const n = shiftMonth(year, month, 1);
              goToMonth(n.year, n.month);
            }}
            className="rounded-lg border border-[#E7E5E4] bg-white p-2 text-[#1E293B] hover:bg-[#FAF9F6]"
            aria-label="Next month"
          >
            <ChevronRight className="h-4 w-4" />
          </button>
        </div>

        {budget && (
          <div className="flex flex-wrap items-center gap-2">
            <BudgetActionsMenu
              onPeriodStartDate={openPeriodStartModal}
              onZeroPlanned={() => setActionModal("zero")}
              onOverwriteFromMonth={() => openSourcePicker("overwrite")}
              onResetMonth={() => setActionModal("reset")}
              onCollapseAllGroups={() =>
                updateCollapsed(
                  budget.groups.reduce((acc, g) => withGroupCollapsed(acc, g.name, true), collapsedNames)
                )
              }
              onExpandAllGroups={() => updateCollapsed(new Set())}
            />
            <button
              type="button"
              onClick={() => setOrganizing((v) => !v)}
              aria-pressed={organizing}
              className={`inline-flex items-center gap-1.5 rounded-lg border px-3.5 py-2 text-sm font-medium ${
                organizing
                  ? "border-[#0F766E] bg-[#0F766E] text-white hover:bg-[#115E59]"
                  : "border-[#E7E5E4] bg-white text-[#1E293B] hover:bg-[#FAF9F6]"
              }`}
            >
              {organizing ? <Check className="h-4 w-4" /> : <ListOrdered className="h-4 w-4" />}
              {organizing ? "Done" : "Organize"}
            </button>
            <button
              type="button"
              onClick={openAddGroup}
              className="inline-flex items-center gap-1.5 rounded-lg border border-[#E7E5E4] bg-white px-3.5 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
            >
              <FolderPlus className="h-4 w-4" />
              Add Group
            </button>
            <button
              type="button"
              onClick={() => {
                setTxPrefill(null);
                setTxModalOpen(true);
              }}
              className="inline-flex items-center gap-1.5 rounded-lg bg-[#1E293B] px-3.5 py-2 text-sm font-medium text-white hover:bg-[#334155]"
            >
              <ReceiptText className="h-4 w-4" />
              Add Transaction
            </button>
          </div>
        )}
      </div>

      {/* Loading */}
      {budgetQuery.isLoading && (
        <div className="rounded-2xl border border-[#E7E5E4] bg-white p-12 text-center text-sm text-[#64748B]">
          Loading {formatMonthLabel(year, month)}…
        </div>
      )}

      {/* Empty Month CTA */}
      {!budgetQuery.isLoading && !budget && (
        <div className="mx-auto max-w-xl rounded-2xl border border-[#E7E5E4] bg-white p-8 text-center shadow-sm">
          <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-xl bg-[#FAF9F6] text-[#1E293B]">
            <Calendar className="h-6 w-6" />
          </div>
          <h2 className="mt-4 font-serif text-2xl font-semibold text-[#1E293B]">
            No budget for {formatMonthLabel(year, month)} yet
          </h2>
          <p className="mt-1.5 text-sm text-[#64748B]">
            Start from last month&apos;s plan (carrying forward sinking fund balances automatically)
            or open a fresh ledger.
          </p>

          <div className="mt-6 flex flex-col items-center gap-3">
            {hasPrevBudget && (
              <button
                type="button"
                disabled={creatingMonth}
                onClick={handleCopyPrevious}
                className="inline-flex w-full max-w-xs items-center justify-center gap-2 rounded-lg bg-[#0F766E] px-4 py-2.5 text-sm font-medium text-white hover:bg-[#115E59] disabled:opacity-50"
              >
                <Copy className="h-4 w-4" />
                Copy {formatMonthLabel(prev.year, prev.month)}
              </button>
            )}
            {otherMonths.length > 0 && !(hasPrevBudget && otherMonths.length === 1) && (
              <button
                type="button"
                disabled={creatingMonth}
                onClick={() => openSourcePicker("copy-into-empty")}
                className="inline-flex w-full max-w-xs items-center justify-center gap-2 rounded-lg border border-[#E7E5E4] bg-white px-4 py-2.5 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-50"
              >
                <Copy className="h-4 w-4" />
                Copy from another month…
              </button>
            )}

            <div className="mt-2 w-full max-w-xs rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] p-4 text-left">
              <label className="flex items-center gap-2 text-xs text-[#1E293B]">
                <input
                  type="checkbox"
                  checked={seedDefaults}
                  onChange={(e) => setSeedDefaults(e.target.checked)}
                />
                Include starter category groups
              </label>
              <label className="mt-2 flex items-center gap-2 text-xs text-[#1E293B]">
                <input
                  type="checkbox"
                  checked={applyRecurring}
                  onChange={(e) => setApplyRecurring(e.target.checked)}
                />
                Also add monthly sinking-fund set-asides for 6-month &amp; annual bills not due this month
              </label>
              <p className="mt-1 text-xs text-[#64748B]">
                Recurring bills due this month are always added automatically.
              </p>
              <button
                type="button"
                disabled={creatingMonth}
                onClick={handleCreateBudget}
                className="mt-3 inline-flex w-full items-center justify-center gap-2 rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-50"
              >
                <Plus className="h-4 w-4" />
                Create {formatMonthLabel(year, month)}
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Active Budget Workspace */}
      {budget && zb && (
        <>
          {/* Compact summary (normal flow; scrolls away with the page) */}
          <div className="overflow-hidden rounded-2xl border border-[#E7E5E4] bg-white shadow-sm">
            <div className="grid grid-cols-2 divide-x divide-[#E7E5E4]">
              {/* Checking Balance */}
              <div
                className="min-w-0 px-3.5 py-3 sm:px-5 sm:py-4"
                title="Checking Balance = Starting Balance + Received − Paid + Net Transfers"
              >
                <div className="flex items-center justify-between gap-1">
                  <p className="text-[11px] font-semibold uppercase tracking-wider text-[#64748B]">
                    <span className="sm:hidden">Checking</span>
                    <span className="hidden sm:inline">Checking Balance</span>
                  </p>
                  {!editingStartBal && (
                    <button
                      type="button"
                      onClick={() => {
                        setStartBalCents(budget.starting_checking_balance_cents);
                        setEditingStartBal(true);
                      }}
                      className="figures inline-flex shrink-0 items-center gap-1 rounded px-1 py-0.5 text-[11px] font-medium text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#1E293B]"
                      title="Set starting checking balance for this month"
                    >
                      <Pencil className="h-3 w-3" />
                      Start{" "}
                      <span className="hidden sm:inline">
                        {formatCents(budget.starting_checking_balance_cents, budget.currency_code)}
                      </span>
                    </button>
                  )}
                </div>
                <p
                  className={`figures mt-1 text-2xl font-semibold leading-tight tracking-tight sm:text-3xl ${
                    budget.checking_balance_cents >= 0 ? "text-[#1E293B]" : "text-[#B91C1C]"
                  }`}
                >
                  {formatCents(budget.checking_balance_cents, budget.currency_code)}
                </p>
                {editingStartBal && (
                  <form
                    onSubmit={(e) => {
                      e.preventDefault();
                      void saveStartingBalance(startBalCents);
                    }}
                    className="mt-2 flex flex-wrap items-center gap-1.5"
                  >
                    <MoneyInput
                      allowNegative
                      autoFocus
                      valueCents={startBalCents}
                      onChangeCents={(c) => setStartBalCents(c ?? 0)}
                      placeholder="0.00"
                      aria-label="Starting checking balance"
                      className="w-24 rounded border border-[#CBD5E1] bg-white px-2 py-1 text-xs text-[#1E293B] focus:border-[#1E293B] focus:outline-none"
                    />
                    <button
                      type="submit"
                      disabled={savingStartBal}
                      className="rounded bg-[#1E293B] px-2 py-1 text-xs font-medium text-white hover:bg-[#334155] disabled:opacity-50"
                    >
                      Save
                    </button>
                    <button
                      type="button"
                      disabled={savingStartBal}
                      onClick={() => setEditingStartBal(false)}
                      className="rounded border border-[#E7E5E4] bg-white px-2 py-1 text-xs font-medium text-[#64748B] hover:text-[#1E293B]"
                    >
                      Cancel
                    </button>
                  </form>
                )}
                {bankStatus.data?.connected &&
                  (bankStatus.data.last_available_balance_cents !== null ||
                    bankStatus.data.last_balance_cents !== null) &&
                  (() => {
                    const bank = bankStatus.data!;
                    const hasAvailable = bank.last_available_balance_cents !== null;
                    const target = hasAvailable ? bank.last_available_balance_cents! : bank.last_balance_cents!;
                    const diff = bank.pending_difference_cents;
                    const viewingCurrent = isCurrentCalendarMonth({ year: budget.year, month: budget.month });
                    const stale = isBankBalanceStale(bank.last_synced_at);
                    return (
                      <div className="mt-1.5 space-y-1">
                        <p
                          className="figures text-[11px] leading-snug text-[#64748B] sm:text-xs"
                          title={
                            "Reported by SimpleFIN" +
                            (bank.selected_account_name ? " for " + bank.selected_account_name : "") +
                            (hasAvailable
                              ? ". Available includes pending transactions, which TallyZero imports and updates when they post."
                              : "")
                          }
                        >
                          {hasAvailable ? (
                            <>
                              Bank Avail {formatCents(target, budget.currency_code)}
                              {bank.last_balance_cents !== null && (
                                <>
                                  <span className="hidden sm:inline">
                                    {" · "}Actual {formatCents(bank.last_balance_cents, budget.currency_code)}
                                  </span>
                                  {diff !== null && diff !== 0 && (
                                    <> · {formatCents(Math.abs(diff), budget.currency_code)} pending</>
                                  )}
                                </>
                              )}
                            </>
                          ) : (
                            <>Bank Actual {formatCents(target, budget.currency_code)}</>
                          )}
                        </p>
                        {pendingSummary.count > 0 && (
                          <p
                            className="figures text-[11px] leading-snug text-[#64748B]"
                            title="Pending bank transactions recorded in this budget month. They are included in Checking Balance so it follows Bank Available."
                          >
                            {pendingSummary.count} pending in TallyZero:{" "}
                            {formatCents(pendingSummary.holds_cents, budget.currency_code)} on hold
                          </p>
                        )}
                        {bank.connected && (
                          <p
                            className={
                              "text-[11px] leading-snug " +
                              (bank.last_sync_error || !bank.auto_sync_enabled ? "text-[#B45309]" : "text-[#64748B]")
                            }
                            title={describeAutoSync(bank)}
                          >
                            {bank.auto_sync_enabled ? "Auto-sync on" : "Auto-sync off"}
                            {" \u00b7 Last bank sync "}
                            {bank.last_synced_at ? new Date(bank.last_synced_at).toLocaleString() : "never"}
                            {bank.last_sync_error ? " \u00b7 " + bank.last_sync_error : ""}
                          </p>
                        )}
                        {!viewingCurrent ? (
                          <p className="text-[11px] leading-snug text-[#64748B]">
                            Bank balance is current, so matching is only offered on the current month.
                          </p>
                        ) : budget.checking_balance_cents !== target ? (
                          <button
                            type="button"
                            disabled={savingStartBal}
                            onClick={() => {
                              if (
                                stale &&
                                !window.confirm(
                                  "The bank balance was last synced more than a day ago and may be out of date. Match it anyway?"
                                )
                              ) {
                                return;
                              }
                              const newStarting =
                                target -
                                (budget.actual_income_cents -
                                  budget.actual_spent_cents +
                                  budget.net_transfers_cents);
                              void saveStartingBalance(newStarting);
                            }}
                            className="inline-flex items-center rounded-md border border-[#0F766E]/30 bg-[#F0FDFA] px-2 py-0.5 text-[11px] font-medium text-[#0F766E] hover:border-[#0F766E] disabled:opacity-50"
                          >
                            {hasAvailable ? "Match Bank Available" : "Match Bank Actual"}
                          </button>
                        ) : (
                          <p className="inline-flex items-center gap-1 text-[11px] font-medium text-[#0F766E]">
                            <Check className="h-3 w-3" />
                            Matches {hasAvailable ? "Bank Available" : "Bank Actual"}
                          </p>
                        )}
                        {viewingCurrent && (
                          <p className="text-[11px] leading-snug text-[#64748B]">
                            Only match once every recent bank transaction has synced. If the bank is ahead of
                            SimpleFIN, a charge missing here gets subtracted twice after it arrives.
                          </p>
                        )}
                      </div>
                    );
                  })()}
              </div>

              {/* Left to Budget */}
              <div className="min-w-0 px-3.5 py-3 sm:px-5 sm:py-4">
                <p className="truncate text-[11px] font-semibold uppercase tracking-wider text-[#64748B]">
                  Left to Budget
                </p>
                <p
                  className={`figures mt-1 text-2xl font-semibold leading-tight tracking-tight sm:text-3xl ${zb.accentTextClasses}`}
                >
                  {zb.headline}
                </p>
                <p className={`mt-1.5 inline-flex items-center gap-1.5 text-[11px] font-medium ${zb.accentTextClasses}`}>
                  <span
                    aria-hidden="true"
                    className={`h-1.5 w-1.5 rounded-full ${
                      zb.status === "balanced"
                        ? "bg-[#0F766E]"
                        : zb.status === "unassigned"
                          ? "bg-[#C2410C]"
                          : "bg-[#B91C1C]"
                    }`}
                  />
                  {zb.status === "balanced" ? "Balanced" : zb.status === "unassigned" ? "To assign" : "Over-planned"}
                </p>
              </div>
            </div>

            {/* Compact 3-stat strip */}
            <div className="grid grid-cols-3 divide-x divide-[#E7E5E4] border-t border-[#E7E5E4] bg-[#FAF9F6]/50">
              <div className="min-w-0 px-3.5 py-2 sm:px-5">
                <p className="text-[10px] font-semibold uppercase tracking-wider text-[#64748B]">Income</p>
                <p className="figures text-sm font-medium text-[#1E293B]">
                  {formatCents(budget.actual_income_cents, budget.currency_code)}
                </p>
                <p className="figures whitespace-nowrap text-[10px] leading-snug text-[#64748B] sm:text-[11px]">
                  of {formatCents(budget.planned_income_cents, budget.currency_code)} planned
                </p>
              </div>
              <div
                className="min-w-0 px-3.5 py-2 sm:px-5"
                title={`Expenses ${formatCents(budget.planned_expense_cents, budget.currency_code)} · Savings ${formatCents(
                  budget.planned_savings_cents,
                  budget.currency_code
                )}`}
              >
                <p className="text-[10px] font-semibold uppercase tracking-wider text-[#64748B]">Planned</p>
                <p className="figures text-sm font-medium text-[#1E293B]">
                  {formatCents(budget.planned_outflow_cents, budget.currency_code)}
                </p>
                <p className="figures text-[11px] leading-snug text-[#64748B]">outflows</p>
              </div>
              <div className="min-w-0 px-3.5 py-2 sm:px-5">
                <p className="text-[10px] font-semibold uppercase tracking-wider text-[#64748B]">Spent</p>
                <p className="figures text-sm font-medium text-[#1E293B]">
                  {formatCents(budget.actual_spent_cents, budget.currency_code)}
                </p>
                <p className="figures text-[11px] leading-snug text-[#64748B]">
                  {formatCents(
                    budget.planned_outflow_cents - budget.actual_spent_cents,
                    budget.currency_code
                  )}{" "}
                  left
                </p>
              </div>
            </div>
          </div>

          {organizing && (
            <div
              role="status"
              className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-[#99F6E4] bg-[#F0FDFA] px-4 py-3 text-sm text-[#0F766E]"
            >
              <p className="min-w-0 flex-1">
                Organizing budget — reorder groups and items, or move items between groups. Changes save
                automatically.
              </p>
              <button
                type="button"
                onClick={() => setOrganizing(false)}
                className="inline-flex items-center gap-1.5 rounded-lg bg-[#0F766E] px-3.5 py-2 text-sm font-medium text-white hover:bg-[#115E59]"
              >
                <Check className="h-4 w-4" />
                Done
              </button>
            </div>
          )}

          {/* Metric toggle: one figure per line item */}
          <div className="flex items-center justify-between gap-3 px-0.5">
            <p className="text-[11px] font-semibold uppercase tracking-wider text-[#64748B]" id="budget-metric-label">
              Showing
            </p>
            <div
              role="radiogroup"
              aria-labelledby="budget-metric-label"
              className="inline-flex rounded-full border border-[#E7E5E4] bg-[#FAF9F6] p-0.5"
            >
              {BUDGET_METRICS.map((m) => {
                const active = metric === m;
                return (
                  <button
                    key={m}
                    type="button"
                    role="radio"
                    aria-checked={active}
                    onClick={() => {
                      setMetric(m);
                      saveBudgetMetric(m);
                      setEditingPlanId(null);
                    }}
                    className={`rounded-full px-3 py-1 text-xs font-medium transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-[#0F766E] sm:px-4 ${
                      active
                        ? "bg-white text-[#1E293B] shadow-sm ring-1 ring-[#E7E5E4]"
                        : "text-[#64748B] hover:text-[#1E293B]"
                    }`}
                  >
                    {metricToggleLabel(m)}
                  </button>
                );
              })}
            </div>
          </div>

          {/* Category Groups */}
          <div className="space-y-3">
            {budget.groups.map((group, groupIndex) => {
              const collapsed = isGroupCollapsed(collapsedNames, group.name);
              const isIncome = group.kind === "income";
              const groupMetric = metricValueCents(metric, group);
              const groupOver = metric === "remaining" && !isIncome && groupMetric < 0;
              const groupMetricLabel = metricLabelForKind(metric, group.kind);
              const itemCount = group.line_items.length;

              return (
                <section
                  key={group.id}
                  className="overflow-hidden rounded-xl border border-[#E7E5E4] bg-white shadow-sm"
                >
                  <div
                    className={`flex items-center justify-between gap-2 px-2 py-1.5 sm:px-3 ${
                      collapsed ? "" : "border-b border-[#E7E5E4]"
                    }`}
                  >
                    <div className="flex min-w-0 flex-1 items-center gap-1">
                      {organizing && (
                        <div className="flex shrink-0 items-center gap-0.5">
                          <button
                            type="button"
                            disabled={organizeBusy || groupIndex === 0}
                            onClick={() => moveGroup(groupIndex, -1)}
                            aria-label={`Move ${group.name} up`}
                            title="Move group up"
                            className="rounded-md border border-[#E7E5E4] bg-white p-1.5 text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-30"
                          >
                            <ArrowUp className="h-3.5 w-3.5" />
                          </button>
                          <button
                            type="button"
                            disabled={organizeBusy || groupIndex === budget.groups.length - 1}
                            onClick={() => moveGroup(groupIndex, 1)}
                            aria-label={`Move ${group.name} down`}
                            title="Move group down"
                            className="rounded-md border border-[#E7E5E4] bg-white p-1.5 text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-30"
                          >
                            <ArrowDown className="h-3.5 w-3.5" />
                          </button>
                        </div>
                      )}
                      <button
                        type="button"
                        onClick={() =>
                          updateCollapsed(withGroupCollapsed(collapsedNames, group.name, !collapsed))
                        }
                        aria-expanded={!collapsed}
                        aria-label={`${collapsed ? "Expand" : "Collapse"} ${group.name}`}
                        title={collapsed ? "Expand group" : "Collapse group"}
                        className="flex min-w-0 items-center gap-1.5 rounded-md py-1 pl-1 pr-1.5 text-left hover:bg-[#FAF9F6]"
                      >
                        {collapsed ? (
                          <ChevronRight className="h-4 w-4 shrink-0 text-[#64748B]" />
                        ) : (
                          <ChevronDown className="h-4 w-4 shrink-0 text-[#64748B]" />
                        )}
                        <h2 className="truncate font-serif text-base font-semibold text-[#1E293B]">{group.name}</h2>
                        {collapsed ? (
                          <span className="figures shrink-0 text-[11px] text-[#64748B]">
                            {itemCount} item{itemCount === 1 ? "" : "s"}
                          </span>
                        ) : (
                          !organizing &&
                          group.kind !== "expense" && (
                            <span
                              className={`shrink-0 rounded-full px-1.5 py-px text-[10px] font-medium capitalize ${
                                isIncome ? "bg-[#F0FDFA] text-[#0F766E]" : "bg-[#EFF6FF] text-[#1D4ED8]"
                              }`}
                            >
                              {group.kind}
                            </span>
                          )
                        )}
                      </button>
                    </div>

                    <div className="flex shrink-0 items-center gap-1">
                      <span
                        className={`figures px-1 text-sm font-semibold ${
                          groupOver ? "text-[#B91C1C]" : "text-[#1E293B]"
                        }`}
                        title={`${group.name}: ${groupMetricLabel}`}
                        aria-label={`${group.name} ${groupMetricLabel} ${formatCents(groupMetric, budget.currency_code)}`}
                      >
                        {formatCents(groupMetric, budget.currency_code)}
                      </span>
                      {organizing && (
                        <div className="flex items-center">
                          <button
                            type="button"
                            onClick={() => openEditGroup(group)}
                            aria-label={`Rename ${group.name}`}
                            className="rounded p-1.5 text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#1E293B]"
                            title="Rename group"
                          >
                            <Edit3 className="h-3.5 w-3.5" />
                          </button>
                          <button
                            type="button"
                            onClick={() => handleDeleteGroup(group)}
                            aria-label={`Delete ${group.name}`}
                            className="rounded p-1.5 text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#B91C1C]"
                            title="Delete group"
                          >
                            <Trash2 className="h-3.5 w-3.5" />
                          </button>
                        </div>
                      )}
                    </div>
                  </div>

                  {/* Line Items */}
                  {!collapsed && (
                    <>
                      <div className="divide-y divide-[#E7E5E4]">
                        {itemCount === 0 ? (
                          <div className="px-4 py-4 text-center text-sm text-[#64748B]">No line items yet.</div>
                        ) : (
                          group.line_items.map((li, liIndex) => {
                            const pct =
                              li.planned_cents > 0
                                ? Math.min(100, Math.round((li.actual_cents / li.planned_cents) * 100))
                                : li.actual_cents > 0
                                  ? 100
                                  : 0;
                            const over = !isIncome && li.actual_cents > li.planned_cents;
                            const value = metricValueCents(metric, li);
                            const valueLabel = metricLabelForKind(metric, group.kind);
                            const targets = compatibleGroups(budget.groups, group);

                            return (
                              <div
                                key={li.id}
                                onClick={organizing ? undefined : () => openLineTransactions(li)}
                                title={organizing ? undefined : `View transactions for ${li.name}`}
                                className={`px-3.5 py-2.5 transition-colors sm:px-4 ${
                                  organizing ? "" : "cursor-pointer hover:bg-[#F0FDFA]/60"
                                }`}
                              >
                                {organizing && (
                                  <div className="mb-2 flex flex-wrap items-center gap-1.5">
                                    <button
                                      type="button"
                                      disabled={organizeBusy || liIndex === 0}
                                      onClick={() => moveLineItem(group, liIndex, -1)}
                                      aria-label={`Move ${li.name} up`}
                                      title="Move up"
                                      className="rounded-md border border-[#E7E5E4] bg-white p-2 text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-30"
                                    >
                                      <ArrowUp className="h-4 w-4" />
                                    </button>
                                    <button
                                      type="button"
                                      disabled={organizeBusy || liIndex === group.line_items.length - 1}
                                      onClick={() => moveLineItem(group, liIndex, 1)}
                                      aria-label={`Move ${li.name} down`}
                                      title="Move down"
                                      className="rounded-md border border-[#E7E5E4] bg-white p-2 text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-30"
                                    >
                                      <ArrowDown className="h-4 w-4" />
                                    </button>
                                    {targets.length > 1 && (
                                      <label className="flex min-w-0 flex-1 items-center gap-1.5 text-xs text-[#64748B] sm:flex-none">
                                        <span className="shrink-0">Move to…</span>
                                        <select
                                          value={group.id}
                                          disabled={organizeBusy}
                                          onChange={(e) => void moveItemToGroup(li, e.target.value)}
                                          aria-label={`Move ${li.name} to another category group`}
                                          className="min-w-0 flex-1 rounded-md border border-[#E7E5E4] bg-white px-2 py-1.5 text-sm text-[#1E293B] sm:w-44 sm:flex-none"
                                        >
                                          {targets.map((g) => (
                                            <option key={g.id} value={g.id}>
                                              {g.name}
                                            </option>
                                          ))}
                                        </select>
                                      </label>
                                    )}
                                    <div className="ml-auto flex items-center">
                                      <button
                                        type="button"
                                        onClick={() => openEditItem(group, li)}
                                        aria-label={`Edit ${li.name}`}
                                        className="rounded p-2 text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#1E293B]"
                                        title="Edit line item"
                                      >
                                        <Edit3 className="h-4 w-4" />
                                      </button>
                                      <button
                                        type="button"
                                        onClick={() => void handleDeleteItem(li)}
                                        aria-label={`Delete ${li.name}`}
                                        className="rounded p-2 text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#B91C1C]"
                                        title="Delete line item"
                                      >
                                        <Trash2 className="h-4 w-4" />
                                      </button>
                                    </div>
                                  </div>
                                )}

                                <div className="flex items-center gap-3">
                                  <div className="min-w-0 flex-1">
                                    <div className="flex min-w-0 items-center gap-1.5">
                                      <button
                                        type="button"
                                        onClick={(e) => {
                                          e.stopPropagation();
                                          if (!organizing) openLineTransactions(li);
                                        }}
                                        tabIndex={organizing ? -1 : undefined}
                                        title={`View transactions for ${li.name}`}
                                        aria-label={`View transactions for ${li.name}`}
                                        className={`min-w-0 truncate rounded text-left text-sm font-medium text-[#1E293B] focus:outline-none focus-visible:ring-2 focus-visible:ring-[#0F766E] ${
                                          organizing ? "cursor-default" : "cursor-pointer hover:text-[#0F766E]"
                                        }`}
                                      >
                                        {li.name}
                                      </button>
                                      {li.archived_at && (
                                        <span
                                          className="shrink-0 rounded bg-[#F1F5F9] px-1.5 py-px text-[10px] font-medium text-[#64748B]"
                                          title="Retired line item preserved for past transaction history; will not copy to future months"
                                        >
                                          Retired
                                        </span>
                                      )}
                                      {!isIncome && !li.archived_at && li.auto_remainder && (
                                        <button
                                          type="button"
                                          onClick={(e) => {
                                            e.stopPropagation();
                                            void toggleItemAutoRemainder(li);
                                          }}
                                          className="inline-flex shrink-0 items-center gap-0.5 rounded bg-[#F0FDFA] px-1.5 py-px text-[10px] font-semibold text-[#0F766E] hover:bg-[#CCFBF1]"
                                          title="Auto-fills all remaining monthly margin (click to turn off)"
                                        >
                                          <Sparkles className="h-2.5 w-2.5" />
                                          Margin
                                        </button>
                                      )}
                                      {li.is_sinking_fund && (
                                        <span
                                          className="shrink-0 rounded bg-[#F0FDFA] px-1 py-px text-[10px] font-medium text-[#0F766E]"
                                          title={
                                            li.sinking_available_cents !== null
                                              ? `Sinking fund · Available ${formatCents(
                                                  li.sinking_available_cents,
                                                  budget.currency_code
                                                )}${
                                                  li.sinking_target_cents !== null
                                                    ? ` of ${formatCents(li.sinking_target_cents, budget.currency_code)} goal`
                                                    : ""
                                                }`
                                              : "Sinking fund"
                                          }
                                        >
                                          Sinking
                                        </span>
                                      )}
                                      {li.due_day && (
                                        <span className="figures shrink-0 text-[10px] text-[#64748B]">
                                          Due {li.due_day}
                                        </span>
                                      )}
                                    </div>

                                    {/* Slim progress bar */}
                                    <div
                                      className="mt-1.5 h-[3px] w-full max-w-xs overflow-hidden rounded-full bg-[#E7E5E4]"
                                      aria-hidden="true"
                                    >
                                      <div
                                        className={`h-full rounded-full transition-all ${
                                          over
                                            ? "bg-[#B91C1C]"
                                            : isIncome
                                              ? "bg-[#0F766E]"
                                              : "bg-[#1E293B] ledger-ink-fill"
                                        }`}
                                        style={{ width: `${pct}%` }}
                                      />
                                    </div>
                                  </div>

                                  {/* Active metric amount */}
                                  <div
                                    onClick={(e) => e.stopPropagation()}
                                    className="flex shrink-0 cursor-default items-center justify-end"
                                  >
                                    {metric === "planned" && editingPlanId === li.id ? (
                                      <MoneyInput
                                        autoFocus
                                        clearOnFocus
                                        aria-label={`Planned amount for ${li.name}`}
                                        valueCents={editingPlanCents}
                                        onChangeCents={(c) => setEditingPlanCents(c ?? 0)}
                                        onCommit={(c) => void commitInlinePlan(li, c)}
                                        onCancel={() => setEditingPlanId(null)}
                                        className="w-24 rounded-md border border-[#1E293B] bg-white px-2 py-0.5 text-right text-sm focus:outline-none"
                                      />
                                    ) : metric === "planned" && !li.archived_at ? (
                                      <button
                                        type="button"
                                        onClick={() => {
                                          setEditingPlanId(li.id);
                                          setEditingPlanCents(li.planned_cents);
                                        }}
                                        className="figures inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-sm font-medium text-[#1E293B] underline decoration-[#E7E5E4] decoration-dotted underline-offset-4 hover:bg-[#FAF9F6]"
                                        title="Tap to edit planned amount"
                                        aria-label={`Planned ${formatCents(li.planned_cents, budget.currency_code)} for ${li.name}. Tap to edit.`}
                                      >
                                        {formatCents(li.planned_cents, budget.currency_code)}
                                      </button>
                                    ) : (
                                      <span
                                        className={`figures px-1.5 py-0.5 text-sm font-medium ${
                                          metric === "remaining"
                                            ? over
                                              ? "text-[#B91C1C]"
                                              : li.remaining_cents === 0
                                                ? "text-[#0F766E]"
                                                : "text-[#1E293B]"
                                            : "text-[#64748B]"
                                        }`}
                                        title={valueLabel}
                                        aria-label={`${valueLabel} ${formatCents(value, budget.currency_code)}`}
                                      >
                                        {formatCents(value, budget.currency_code)}
                                      </span>
                                    )}
                                  </div>
                                </div>
                              </div>
                            );
                          })
                        )}
                      </div>

                      <div className="border-t border-[#E7E5E4] px-3.5 py-2 sm:px-4">
                        <button
                          type="button"
                          onClick={() => openAddItem(group)}
                          className="inline-flex items-center gap-1 text-xs font-medium text-[#64748B] hover:text-[#0F766E]"
                        >
                          <Plus className="h-3.5 w-3.5" /> Add item
                        </button>
                      </div>
                    </>
                  )}
                </section>
              );
            })}
          </div>
        </>
      )}

      {/* Group Modal */}
      <Modal
        open={groupModal.open}
        onClose={() => setGroupModal({ open: false })}
        title={groupModal.editing ? "Rename Category Group" : "Add Category Group"}
      >
        <form onSubmit={submitGroup} className="space-y-4">
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Group Name</label>
            <input
              type="text"
              required
              value={groupName}
              onChange={(e) => setGroupName(e.target.value)}
              placeholder="e.g. Housing, Living, Sinking Funds"
              className="mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
            />
          </div>
          {!groupModal.editing && (
            <div>
              <label className="block text-xs font-medium text-[#64748B]">Kind</label>
              <select
                value={groupKind}
                onChange={(e) => setGroupKind(e.target.value as GroupKind)}
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm"
              >
                <option value="expense">Expense</option>
                <option value="savings">Savings / Sinking Funds</option>
                <option value="income">Income</option>
              </select>
            </div>
          )}
          <div className="flex justify-end gap-2 pt-2">
            <button
              type="button"
              onClick={() => setGroupModal({ open: false })}
              className="rounded-lg border border-[#E7E5E4] px-4 py-2 text-sm"
            >
              Cancel
            </button>
            <button
              type="submit"
              className="rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white"
            >
              Save
            </button>
          </div>
        </form>
      </Modal>

      {/* Line Item Modal */}
      <Modal
        open={itemModal.open}
        onClose={() => setItemModal({ open: false })}
        title={itemModal.editing ? "Edit Line Item" : `Add Line Item to ${itemModal.group?.name ?? ""}`}
      >
        <form onSubmit={submitItem} className="space-y-4">
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Name</label>
            <input
              type="text"
              required
              value={itemName}
              onChange={(e) => setItemName(e.target.value)}
              placeholder="e.g. Groceries, Electricity, Car Maintenance"
              className="mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
            />
          </div>
          {itemModal.editing && itemModal.group && budget && (
            <div>
              <label htmlFor="edit-item-group" className="block text-xs font-medium text-[#64748B]">
                Category Group
              </label>
              <select
                id="edit-item-group"
                value={itemGroupId}
                onChange={(e) => setItemGroupId(e.target.value)}
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
              >
                {compatibleGroups(budget.groups, itemModal.group).map((g) => (
                  <option key={g.id} value={g.id}>
                    {g.name}
                  </option>
                ))}
              </select>
              <p className="mt-1 text-[11px] text-[#64748B]">
                Moving keeps this item&apos;s planned amount and all of its tracked transactions.
              </p>
            </div>
          )}

          <div className="grid grid-cols-2 gap-3">
            <div>
              <label className="block text-xs font-medium text-[#64748B]">Planned Amount</label>
              <div className="relative mt-1">
                <span className="pointer-events-none absolute left-3 top-2 text-sm text-[#64748B]">$</span>
                <MoneyInput
                  required
                  disabled={itemAutoRemainder}
                  valueCents={itemPlannedCents}
                  onChangeCents={(c) => setItemPlannedCents(c ?? 0)}
                  className="w-full rounded-lg border border-[#E7E5E4] bg-white py-2 pl-7 pr-3 text-sm disabled:opacity-50"
                />
              </div>
            </div>
            <div>
              <label className="block text-xs font-medium text-[#64748B]">
                Due Day (1–31, optional)
              </label>
              <input
                type="number"
                min={1}
                max={31}
                value={itemDueDay}
                onChange={(e) => setItemDueDay(e.target.value)}
                placeholder="15"
                className="figures mt-1 w-full rounded-lg border border-[#E7E5E4] px-3 py-2 text-sm"
              />
            </div>
          </div>

          {itemModal.group?.kind !== "income" && (
            <label className="flex items-start gap-2 rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] px-3 py-2.5 text-xs text-[#1E293B]">
              <input
                type="checkbox"
                checked={itemAutoRemainder}
                onChange={(e) => setItemAutoRemainder(e.target.checked)}
                className="mt-0.5"
              />
              <span>
                <span className="font-semibold">Auto-fill remaining margin</span>{" "}
                <span className="text-[#64748B]">
                  (automatically adjusts planned amount so Left to Budget reaches $0.00 whenever income or expenses change)
                </span>
              </span>
            </label>
          )}

          <label className="flex items-center gap-2 text-sm text-[#1E293B]">
            <input
              type="checkbox"
              checked={itemIsSinking}
              onChange={(e) => setItemIsSinking(e.target.checked)}
            />
            Track as a Sinking Fund (carries balance month to month)
          </label>

          {itemIsSinking && (
            <div className="grid grid-cols-2 gap-3 rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] p-3">
              <div>
                <label className="block text-xs font-medium text-[#64748B]">
                  Starting Carryover
                </label>
                <MoneyInput
                  allowNegative
                  valueCents={itemCarryoverCents}
                  onChangeCents={(c) => setItemCarryoverCents(c ?? 0)}
                  className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5 text-sm"
                />
              </div>
              <div>
                <label className="block text-xs font-medium text-[#64748B]">
                  Target Goal (optional)
                </label>
                <MoneyInput
                  allowEmpty
                  valueCents={itemTargetCents}
                  onChangeCents={setItemTargetCents}
                  placeholder="1000.00"
                  className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5 text-sm"
                />
              </div>
            </div>
          )}

          <div className="flex justify-end gap-2 pt-2">
            <button
              type="button"
              onClick={() => setItemModal({ open: false })}
              className="rounded-lg border border-[#E7E5E4] px-4 py-2 text-sm"
            >
              Cancel
            </button>
            <button
              type="submit"
              className="rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white"
            >
              Save
            </button>
          </div>
        </form>
      </Modal>

      {/* Quick Add Transaction Modal */}
      {budget && (
        <TransactionModal
          open={txModalOpen}
          onClose={() => {
            setTxModalOpen(false);
            setTxPrefill(null);
          }}
          budget={budget}
          initialLineItemId={txPrefill?.lineItemId}
          initialKind={txPrefill?.kind}
          onSubmit={async (payload) => {
            await api.createTransaction({ budget_id: budget.id, ...payload });
            pushToast("success", "Transaction recorded");
            await invalidateAll();
          }}
        />
      )}
      {/* Zero out planned amounts */}
      <Modal
        open={actionModal === "zero"}
        onClose={() => !actionBusy && setActionModal(null)}
        title={`Zero out planned amounts for ${monthLabel}?`}
        subtitle="Every line item's planned amount will be set to $0.00."
      >
        <p className="text-sm text-[#1E293B]">
          Your category groups, line items, sinking fund carryovers and all tracked transactions stay
          exactly as they are. Only the planned amounts change, so you can re-assign this month from
          scratch.
        </p>
        <div className="mt-6 flex justify-end gap-2">
          <button
            type="button"
            disabled={actionBusy}
            onClick={() => setActionModal(null)}
            className="rounded-lg border border-[#E7E5E4] bg-white px-4 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-50"
          >
            Cancel
          </button>
          <button
            type="button"
            disabled={actionBusy}
            onClick={handleZeroPlanned}
            className="rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-50"
          >
            {actionBusy ? "Zeroing…" : "Zero out planned amounts"}
          </button>
        </div>
      </Modal>

      {/* Overwrite from / copy into from another month */}
      <Modal
        open={actionModal === "overwrite" || actionModal === "copy-into-empty"}
        onClose={() => !actionBusy && setActionModal(null)}
        title={
          actionModal === "overwrite"
            ? `Overwrite ${monthLabel} from another month`
            : `Copy another month into ${monthLabel}`
        }
        subtitle="Groups, line items, planned amounts and sinking fund balances are copied. Transactions are never copied."
      >
        {otherMonths.length === 0 ? (
          <p className="text-sm text-[#64748B]">You don&apos;t have any other budget months to copy from.</p>
        ) : (
          <>
            <label htmlFor="budget-source-month" className="block text-sm font-medium text-[#1E293B]">
              Copy from
            </label>
            <select
              id="budget-source-month"
              value={selectedSource?.id ?? ""}
              onChange={(e) => setSourceMonthId(e.target.value)}
              className="mt-1.5 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
            >
              {otherMonths.map((b) => (
                <option key={b.id} value={b.id}>
                  {formatMonthLabel(b.year, b.month)}
                </option>
              ))}
            </select>
            <ul className="mt-3 max-h-48 divide-y divide-[#E7E5E4] overflow-y-auto rounded-lg border border-[#E7E5E4]">
              {otherMonths.map((b) => {
                const active = selectedSource?.id === b.id;
                return (
                  <li key={b.id}>
                    <button
                      type="button"
                      aria-pressed={active}
                      onClick={() => setSourceMonthId(b.id)}
                      className={`flex w-full items-center justify-between px-3 py-2 text-left text-sm ${
                        active ? "bg-[#FAF9F6] font-semibold text-[#0F766E]" : "text-[#1E293B] hover:bg-[#FAF9F6]"
                      }`}
                    >
                      <span>{formatMonthLabel(b.year, b.month)}</span>
                      <span className="text-xs text-[#64748B]">
                        {b.transaction_count} transaction{b.transaction_count === 1 ? "" : "s"}
                      </span>
                    </button>
                  </li>
                );
              })}
            </ul>
            <div className="mt-4">
              <label htmlFor="copy-period-start" className="block text-sm font-medium text-[#1E293B]">
                Period start date <span className="font-normal text-[#64748B]">(optional — defaults to {defaultPeriodStartDate(year, month)})</span>
              </label>
              <input
                id="copy-period-start"
                type="date"
                value={copyPeriodStartInput}
                onChange={(e) => setCopyPeriodStartInput(e.target.value)}
                className="mt-1.5 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
              />
              <p className="mt-1 text-xs text-[#64748B]">
                New SimpleFIN imports on or after this date route into {monthLabel} automatically.
              </p>
            </div>
            {actionModal === "overwrite" && (
              <div
                role="alert"
                className="mt-4 rounded-lg border border-[#FECACA] bg-[#FEF2F2] p-3 text-sm text-[#B91C1C]"
              >
                <strong>This replaces {monthLabel}.</strong> Its current category groups, line items and
                planned amounts will be deleted and replaced by a copy of{" "}
                {selectedSource ? formatMonthLabel(selectedSource.year, selectedSource.month) : "the selected month"}.{" "}
                {txnSentence}
              </div>
            )}
          </>
        )}
        <div className="mt-6 flex justify-end gap-2">
          <button
            type="button"
            disabled={actionBusy}
            onClick={() => setActionModal(null)}
            className="rounded-lg border border-[#E7E5E4] bg-white px-4 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-50"
          >
            Cancel
          </button>
          <button
            type="button"
            disabled={actionBusy || !selectedSource}
            onClick={handleCopyFromSource}
            className={`rounded-lg px-4 py-2 text-sm font-medium text-white disabled:opacity-50 ${
              actionModal === "overwrite" ? "bg-[#B91C1C] hover:bg-[#991B1B]" : "bg-[#0F766E] hover:bg-[#115E59]"
            }`}
          >
            {actionBusy
              ? "Copying…"
              : actionModal === "overwrite"
                ? "Overwrite this month"
                : "Copy into this month"}
          </button>
        </div>
      </Modal>

      {/* Reset / delete this month */}
      <Modal
        open={actionModal === "reset"}
        onClose={() => !actionBusy && setActionModal(null)}
        title={`Reset / delete ${monthLabel}?`}
        subtitle="This cannot be undone from the app."
      >
        <div role="alert" className="rounded-lg border border-[#FECACA] bg-[#FEF2F2] p-3 text-sm text-[#B91C1C]">
          This deletes the {monthLabel} budget, including its category groups and line items. {txnSentence}
        </div>
        <p className="mt-3 text-sm text-[#1E293B]">
          {monthLabel} will return to the empty setup screen, so you can start fresh or copy another
          month. Your recurring bill templates and other months are not affected.
        </p>
        <div className="mt-6 flex justify-end gap-2">
          <button
            type="button"
            disabled={actionBusy}
            onClick={() => setActionModal(null)}
            className="rounded-lg border border-[#E7E5E4] bg-white px-4 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-50"
          >
            Cancel
          </button>
          <button
            type="button"
            disabled={actionBusy}
            onClick={handleResetMonth}
            className="rounded-lg bg-[#B91C1C] px-4 py-2 text-sm font-medium text-white hover:bg-[#991B1B] disabled:opacity-50"
          >
            {actionBusy ? "Deleting…" : "Delete this month"}
          </button>
        </div>
      </Modal>


      {/* Budget Period Start Date Modal */}
      <Modal
        open={periodModalOpen}
        onClose={() => !savingPeriodStart && setPeriodModalOpen(false)}
        title={`${monthLabel} start date`}
        subtitle="Optional. Leave blank to start on the 1st of the month. New bank imports on or after this date route into this month."
      >
        <div className="space-y-4">
          <div>
            <label htmlFor="budget-period-start-date" className="block text-sm font-medium text-[#1E293B]">
              Start date
            </label>
            <input
              id="budget-period-start-date"
              type="date"
              value={periodStartInput}
              onChange={(e) => setPeriodStartInput(e.target.value)}
              className="mt-1.5 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
            />
            <p className="mt-1.5 text-xs text-[#64748B]">
              Default: {defaultPeriodStartDate(year, month)}. Existing transactions are never moved automatically when you change this.
            </p>
          </div>
          <div className="flex flex-wrap items-center justify-between gap-2 pt-2">
            {budget?.period_start_date ? (
              <button
                type="button"
                disabled={savingPeriodStart}
                onClick={() => savePeriodStartDate(null)}
                className="rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm font-medium text-[#64748B] hover:bg-[#FAF9F6] hover:text-[#1E293B] disabled:opacity-50"
              >
                Reset to 1st of month
              </button>
            ) : (
              <span />
            )}
            <div className="flex items-center gap-2">
              <button
                type="button"
                disabled={savingPeriodStart}
                onClick={() => setPeriodModalOpen(false)}
                className="rounded-lg border border-[#E7E5E4] bg-white px-4 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-50"
              >
                Cancel
              </button>
              <button
                type="button"
                disabled={savingPeriodStart}
                onClick={() => savePeriodStartDate(periodStartInput.trim() || null)}
                className="rounded-lg bg-[#0F766E] px-4 py-2 text-sm font-medium text-white hover:bg-[#115E59] disabled:opacity-50"
              >
                {savingPeriodStart ? "Saving…" : "Save"}
              </button>
            </div>
          </div>
        </div>
      </Modal>

    </div>
  );
}
