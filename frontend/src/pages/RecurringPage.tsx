import { useMemo, useState, type FormEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { CalendarCheck, Edit3, Plus, Trash2 } from "lucide-react";
import { api, ApiError } from "../lib/api";
import { formatCents, formatMonthLabel } from "../lib/money";
import type { RecurringBillOut, RecurringCadence } from "../lib/types";
import { useToast } from "../context/ToastContext";
import { Modal } from "../components/Modal";
import {
  budgetItemOptions,
  designatedBudgetItem,
  matchBudgetItem,
} from "../lib/recurringDesignation";
import { MoneyInput } from "../components/MoneyInput";

const MONTHS = [
  "January", "February", "March", "April", "May", "June",
  "July", "August", "September", "October", "November", "December",
];

function cadenceLabel(cadence: RecurringCadence): string {
  if (cadence === "semi_annual") return "Every 6 Months";
  if (cadence === "annual") return "Annual";
  return "Monthly";
}

function scheduleSummary(bill: RecurringBillOut): string {
  if (bill.cadence === "monthly") return `Day ${bill.due_day}`;
  const m = bill.due_month ?? 1;
  const mShort = MONTHS[m - 1]?.slice(0, 3) ?? `M${m}`;
  if (bill.cadence === "semi_annual") {
    const m2 = ((m - 1 + 6) % 12) + 1;
    const m2Short = MONTHS[m2 - 1]?.slice(0, 3) ?? `M${m2}`;
    return `${mShort} & ${m2Short} ${bill.due_day}`;
  }
  return `${mShort} ${bill.due_day}`;
}

export function RecurringPage() {
  const queryClient = useQueryClient();
  const { pushToast } = useToast();

  const [targetBudgetId, setTargetBudgetId] = useState("");
  const [applying, setApplying] = useState(false);

  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<RecurringBillOut | null>(null);
  const [name, setName] = useState("");
  const [groupName, setGroupName] = useState("Bills");
  const [amountCents, setAmountCents] = useState<number>(0);
  const [lastPaidCents, setLastPaidCents] = useState<number | null>(null);
  const [cadence, setCadence] = useState<RecurringCadence>("monthly");
  const [dueMonth, setDueMonth] = useState<number>(new Date().getMonth() + 1);
  const [dueDay, setDueDay] = useState("1");
  const [isActive, setIsActive] = useState(true);
  const [budgetItemText, setBudgetItemText] = useState("");
  const [lineItemName, setLineItemName] = useState("");

  const billsQuery = useQuery({
    queryKey: ["recurring"],
    queryFn: () => api.listRecurringBills(),
  });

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

  const chosenBudget = useMemo(
    () => sortedBudgets.find((b) => b.id === targetBudgetId) ?? sortedBudgets[0],
    [sortedBudgets, targetBudgetId]
  );

  const latestBudget = sortedBudgets[0];
  const latestDetailQuery = useQuery({
    queryKey: ["budget", latestBudget?.year, latestBudget?.month, "recurring-designation"],
    queryFn: () => api.getBudget(latestBudget!.year, latestBudget!.month),
    enabled: Boolean(latestBudget),
  });
  const itemOptions = useMemo(
    () => budgetItemOptions(latestDetailQuery.data?.groups),
    [latestDetailQuery.data]
  );

  const onBudgetItemChange = (text: string) => {
    setBudgetItemText(text);
    const match = matchBudgetItem(itemOptions, text);
    if (match) {
      setGroupName(match.groupName);
      setLineItemName(match.lineItemName);
    } else {
      setLineItemName(text.trim());
    }
  };

  const invalidate = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: ["recurring"] }),
      queryClient.invalidateQueries({ queryKey: ["budget"] }),
      queryClient.invalidateQueries({ queryKey: ["budgets"] }),
    ]);
  };

  const openAdd = () => {
    setEditing(null);
    setName("");
    setGroupName("Bills");
    setAmountCents(0);
    setLastPaidCents(null);
    setCadence("monthly");
    setDueMonth(new Date().getMonth() + 1);
    setDueDay("1");
    setIsActive(true);
    setBudgetItemText("");
    setLineItemName("");
    setModalOpen(true);
  };

  const openEdit = (bill: RecurringBillOut) => {
    setEditing(bill);
    setName(bill.name);
    setGroupName(bill.category_group_name ?? "");
    setAmountCents(bill.amount_cents);
    setLastPaidCents(bill.last_paid_amount_cents);
    setCadence(bill.cadence ?? "monthly");
    setDueMonth(bill.due_month ?? new Date().getMonth() + 1);
    setDueDay(String(bill.due_day));
    setIsActive(bill.is_active);
    setLineItemName(bill.line_item_name ?? "");
    setBudgetItemText(
      bill.line_item_name
        ? (bill.category_group_name?.trim() || "Bills") + " / " + bill.line_item_name
        : ""
    );
    setModalOpen(true);
  };

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    const day = Number(dueDay);
    if (!Number.isInteger(day) || day < 1 || day > 31) {
      pushToast("error", "Due day must be 1–31");
      return;
    }
    const payload = {
      name: name.trim(),
      category_group_name: groupName.trim() || null,
      amount_cents: amountCents,
      due_day: day,
      cadence,
      due_month: cadence === "monthly" ? null : dueMonth,
      last_paid_amount_cents: lastPaidCents,
      line_item_name: lineItemName.trim() || null,
      is_active: isActive,
    };
    try {
      if (editing) {
        await api.updateRecurringBill(editing.id, { version: editing.version, ...payload });
        pushToast("success", "Recurring bill updated");
      } else {
        await api.createRecurringBill(payload);
        pushToast("success", "Recurring bill created");
      }
      setModalOpen(false);
      await invalidate();
    } catch (err) {
      if (err instanceof ApiError && err.status === 409) {
        pushToast("warning", "Updated on another device", "Refreshed templates.");
        await invalidate();
      } else {
        pushToast("error", "Could not save recurring bill", err instanceof Error ? err.message : undefined);
      }
    }
  };

  const toggleActive = async (bill: RecurringBillOut) => {
    try {
      await api.updateRecurringBill(bill.id, { version: bill.version, is_active: !bill.is_active });
      await invalidate();
    } catch (err) {
      pushToast("error", "Could not update status", err instanceof Error ? err.message : undefined);
    }
  };

  const handleDelete = async (bill: RecurringBillOut) => {
    if (!window.confirm(`Delete recurring bill "${bill.name}"?`)) return;
    try {
      await api.deleteRecurringBill(bill.id, bill.version);
      pushToast("info", `Deleted "${bill.name}"`);
      await invalidate();
    } catch (err) {
      pushToast("error", "Could not delete bill", err instanceof Error ? err.message : undefined);
    }
  };

  const handleApply = async () => {
    if (!chosenBudget) return;
    setApplying(true);
    try {
      const res = await api.applyRecurringBills(chosenBudget.id);
      pushToast(
        "success",
        `Applied to ${formatMonthLabel(chosenBudget.year, chosenBudget.month)}`,
        `Added ${res.added_count} bill(s), skipped ${res.skipped_count} already present.`
      );
      await invalidate();
    } catch (err) {
      pushToast("error", "Could not apply recurring bills", err instanceof Error ? err.message : undefined);
    } finally {
      setApplying(false);
    }
  };

  const bills = billsQuery.data ?? [];
  const monthlySetAsideTotal = bills
    .filter((b) => b.is_active)
    .reduce((sum, b) => sum + b.monthly_set_aside_cents, 0);

  return (
    <div className="space-y-6">
      <div className="flex flex-wrap items-center justify-between gap-4">
        <div>
          <h1 className="font-serif text-2xl font-semibold tracking-tight text-[#1E293B]">
            Recurring Bills
          </h1>
          <p className="text-sm text-[#64748B]">
            Monthly, 6-month, and annual bill templates totaling{" "}
            <strong className="figures text-[#1E293B]">{formatCents(monthlySetAsideTotal)}</strong>{" "}
            active monthly set-aside.
          </p>
        </div>

        <button
          type="button"
          onClick={openAdd}
          className="inline-flex items-center gap-1.5 rounded-lg bg-[#1E293B] px-3.5 py-2 text-sm font-medium text-white hover:bg-[#334155]"
        >
          <Plus className="h-4 w-4" />
          New Recurring Bill
        </button>
      </div>

      {chosenBudget && (
        <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[#E7E5E4] bg-white p-4 shadow-sm">
          <div className="flex items-center gap-3">
            <CalendarCheck className="h-5 w-5 text-[#0F766E]" />
            <div>
              <p className="text-sm font-semibold text-[#1E293B]">Apply active bills to a month</p>
              <p className="text-xs text-[#64748B]">
                New and copied months already include every active bill due that month. Use this to backfill an existing month, or to add monthly sinking-fund set-asides for 6-month &amp; annual bills (idempotent, never duplicates).
              </p>
            </div>
          </div>
          <div className="flex items-center gap-2">
            <select
              value={chosenBudget.id}
              onChange={(e) => setTargetBudgetId(e.target.value)}
              className="rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
            >
              {sortedBudgets.map((b) => (
                <option key={b.id} value={b.id}>
                  {formatMonthLabel(b.year, b.month)}
                </option>
              ))}
            </select>
            <button
              type="button"
              disabled={applying}
              onClick={() => void handleApply()}
              className="rounded-lg bg-[#0F766E] px-4 py-2 text-sm font-medium text-white hover:bg-[#115E59] disabled:opacity-50"
            >
              {applying ? "Applying…" : "Apply to Month"}
            </button>
          </div>
        </div>
      )}

      <div className="overflow-hidden rounded-2xl border border-[#E7E5E4] bg-white shadow-sm">
        <div className="overflow-x-auto">
          <table className="w-full border-collapse text-left text-sm">
            <thead>
              <tr className="border-b border-[#E7E5E4] bg-[#FAF9F6] text-xs font-semibold uppercase tracking-wider text-[#64748B]">
                <th className="px-5 py-3">Bill</th>
                <th className="px-5 py-3">Cadence &amp; Next Due</th>
                <th className="px-5 py-3 text-right">Bill Amount</th>
                <th className="px-5 py-3 text-right">Monthly Set-Aside</th>
                <th className="px-5 py-3 text-center">Status</th>
                <th className="px-5 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-[#E7E5E4]">
              {billsQuery.isLoading ? (
                <tr>
                  <td colSpan={6} className="px-5 py-10 text-center text-[#64748B]">
                    Loading recurring bills…
                  </td>
                </tr>
              ) : bills.length === 0 ? (
                <tr>
                  <td colSpan={6} className="px-5 py-10 text-center text-[#64748B]">
                    No recurring bills yet. Add monthly, 6-month (e.g. auto insurance), or annual (e.g. Prime, registrations) expenses.
                  </td>
                </tr>
              ) : (
                bills.map((bill) => (
                  <tr key={bill.id} className={`hover:bg-[#FAF9F6]/60 ${!bill.is_active ? "opacity-55" : ""}`}>
                    <td className="px-5 py-3.5">
                      <p className="font-medium text-[#1E293B]">{bill.name}</p>
                      <p className="text-xs text-[#64748B]">{bill.category_group_name || "Bills"}</p>
                      {(() => {
                        const d = designatedBudgetItem(bill);
                        return (
                          <p className="mt-0.5 text-xs text-[#0F766E]" title={d.designated
                            ? "When a month this bill is due is started or copied, its amount is added on top of this item's planned amount."
                            : "Gets its own budget line item named after the bill."}>
                            Budget item: {d.label}
                            {d.designated ? " (added on top when due)" : ""}
                          </p>
                        );
                      })()}
                    </td>
                    <td className="px-5 py-3.5">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <span className="rounded-full bg-[#FAF9F6] px-2 py-0.5 text-[11px] font-medium text-[#1E293B]">
                          {cadenceLabel(bill.cadence)}
                        </span>
                        <span className="figures text-xs text-[#64748B]">{scheduleSummary(bill)}</span>
                      </div>
                      <p className="figures mt-0.5 text-[11px] text-[#64748B]">
                        Next due: {bill.next_due_date}
                      </p>
                    </td>
                    <td className="figures px-5 py-3.5 text-right">
                      <p className="font-semibold text-[#1E293B]">{formatCents(bill.amount_cents)}</p>
                      {bill.last_paid_amount_cents !== null && (
                        <p className="text-[11px] text-[#64748B]">
                          Last paid: {formatCents(bill.last_paid_amount_cents)}
                        </p>
                      )}
                    </td>
                    <td className="figures px-5 py-3.5 text-right font-semibold text-[#0F766E]">
                      {formatCents(bill.monthly_set_aside_cents)}/mo
                    </td>
                    <td className="px-5 py-3.5 text-center">
                      <button
                        type="button"
                        onClick={() => void toggleActive(bill)}
                        className={`rounded-full px-2.5 py-0.5 text-xs font-medium ${
                          bill.is_active
                            ? "bg-[#F0FDFA] text-[#0F766E]"
                            : "bg-[#FAF9F6] text-[#64748B]"
                        }`}
                      >
                        {bill.is_active ? "Active" : "Paused"}
                      </button>
                    </td>
                    <td className="whitespace-nowrap px-5 py-3.5 text-right">
                      <button
                        type="button"
                        onClick={() => openEdit(bill)}
                        className="rounded p-1.5 text-[#64748B] hover:text-[#1E293B]"
                        title="Edit"
                      >
                        <Edit3 className="h-3.5 w-3.5" />
                      </button>
                      <button
                        type="button"
                        onClick={() => void handleDelete(bill)}
                        className="rounded p-1.5 text-[#64748B] hover:text-[#B91C1C]"
                        title="Delete"
                      >
                        <Trash2 className="h-3.5 w-3.5" />
                      </button>
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      </div>

      <Modal
        open={modalOpen}
        onClose={() => setModalOpen(false)}
        title={editing ? "Edit Recurring Bill" : "New Recurring Bill"}
      >
        <form onSubmit={handleSubmit} className="space-y-4">
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Bill Name</label>
            <input
              type="text"
              required
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="e.g. Auto Insurance, Amazon Prime, Internet"
              className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
            />
          </div>

          <div>
            <label htmlFor="recurring-budget-item" className="block text-xs font-medium text-[#64748B]">
              Budget Item
            </label>
            <input
              id="recurring-budget-item"
              type="text"
              list="recurring-budget-item-options"
              value={budgetItemText}
              onChange={(e) => onBudgetItemChange(e.target.value)}
              placeholder="Leave blank to use the bill's own name"
              className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
            />
            <datalist id="recurring-budget-item-options">
              {itemOptions.map((o) => (
                <option key={o.label} value={o.label} />
              ))}
            </datalist>
            <p className="mt-1 text-xs text-[#64748B]">
              Pick an existing Group / Line Item, or type a line-item name. When a month this bill is
              due is started or copied, its amount is added on top of that item's planned amount.
              Leave blank to give the bill its own line item.
            </p>
          </div>

          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div>
              <label className="block text-xs font-medium text-[#64748B]">Category Group Name</label>
              <input
                type="text"
                value={groupName}
                onChange={(e) => setGroupName(e.target.value)}
                placeholder="e.g. Bills, Housing"
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
              />
            </div>

            <div>
              <label className="block text-xs font-medium text-[#64748B]">Frequency</label>
              <select
                value={cadence}
                onChange={(e) => setCadence(e.target.value as RecurringCadence)}
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
              >
                <option value="monthly">Monthly</option>
                <option value="semi_annual">Every 6 Months</option>
                <option value="annual">Annual (Yearly)</option>
              </select>
            </div>
          </div>

          <div className="grid grid-cols-2 gap-3">
            <div>
              <label className="block text-xs font-medium text-[#64748B]">Expected Bill Amount</label>
              <div className="relative mt-1">
                <span className="pointer-events-none absolute left-3 top-2 text-sm text-[#64748B]">$</span>
                <MoneyInput
                  required
                  valueCents={amountCents}
                  onChangeCents={(c) => setAmountCents(c ?? 0)}
                  className="w-full rounded-lg border border-[#E7E5E4] bg-white py-2 pl-7 pr-3 text-sm text-[#1E293B]"
                />
              </div>
            </div>

            <div>
              <label className="block text-xs font-medium text-[#64748B]">Last Paid Amount (optional)</label>
              <div className="relative mt-1">
                <span className="pointer-events-none absolute left-3 top-2 text-sm text-[#64748B]">$</span>
                <MoneyInput
                  allowEmpty
                  valueCents={lastPaidCents}
                  onChangeCents={setLastPaidCents}
                  placeholder="Optional"
                  className="w-full rounded-lg border border-[#E7E5E4] bg-white py-2 pl-7 pr-3 text-sm text-[#1E293B]"
                />
              </div>
            </div>
          </div>

          <div className="grid grid-cols-2 gap-3">
            {cadence !== "monthly" && (
              <div>
                <label className="block text-xs font-medium text-[#64748B]">
                  {cadence === "semi_annual" ? "Primary Due Month" : "Due Month"}
                </label>
                <select
                  value={dueMonth}
                  onChange={(e) => setDueMonth(Number(e.target.value))}
                  className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
                >
                  {MONTHS.map((m, idx) => (
                    <option key={m} value={idx + 1}>
                      {m}
                    </option>
                  ))}
                </select>
              </div>
            )}

            <div className={cadence === "monthly" ? "col-span-2" : ""}>
              <label className="block text-xs font-medium text-[#64748B]">Due Day (1–31)</label>
              <input
                type="number"
                required
                min={1}
                max={31}
                value={dueDay}
                onChange={(e) => setDueDay(e.target.value)}
                className="figures mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
              />
            </div>
          </div>

          <label className="flex items-center gap-2 text-sm text-[#1E293B]">
            <input
              type="checkbox"
              checked={isActive}
              onChange={(e) => setIsActive(e.target.checked)}
            />
            Active (included when applying to new months)
          </label>

          <div className="flex justify-end gap-2 pt-2">
            <button
              type="button"
              onClick={() => setModalOpen(false)}
              className="rounded-lg border border-[#E7E5E4] px-4 py-2 text-sm text-[#1E293B]"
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
    </div>
  );
}
