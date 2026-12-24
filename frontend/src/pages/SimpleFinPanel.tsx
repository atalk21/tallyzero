import { useEffect, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  CheckCircle2,
  Landmark,
  RefreshCw,
  Save,
  Unplug,
} from "lucide-react";
import { api } from "../lib/api";
import { formatCents, formatMonthLabel } from "../lib/money";
import type {
  SimplefinAccount,
  SimplefinConnectResponse,
  SimplefinPreviewResponse,
  SimplefinStatus,
} from "../lib/types";
import { useToast } from "../context/ToastContext";
import { describeAutoSync } from "../lib/bankStatus";

const FREQUENCIES = [
  { hours: 4, label: "Every 4 hours" },
  { hours: 6, label: "Every 6 hours (Recommended)" },
  { hours: 12, label: "Every 12 hours" },
  { hours: 24, label: "Daily" },
];

function when(iso: string | null | undefined): string {
  if (!iso) return "Never";
  return new Date(iso).toLocaleString();
}

function errMsg(err: unknown): string | undefined {
  return err instanceof Error ? err.message : undefined;
}

export function SimpleFinPanel() {
  const queryClient = useQueryClient();
  const { pushToast } = useToast();

  const statusQuery = useQuery({ queryKey: ["simplefin", "status"], queryFn: () => api.simplefinStatus() });
  const status = statusQuery.data;

  const [setupToken, setSetupToken] = useState("");
  const [accounts, setAccounts] = useState<SimplefinAccount[] | null>(null);
  const [providerErrors, setProviderErrors] = useState<string[]>([]);
  const [busy, setBusy] = useState<string | null>(null);

  const budgetsQuery = useQuery({ queryKey: ["budgets"], queryFn: () => api.listBudgets() });
  const sortedBudgets = useMemo(
    () =>
      [...(budgetsQuery.data ?? [])].sort((a, b) =>
        b.year !== a.year ? b.year - a.year : b.month - a.month
      ),
    [budgetsQuery.data]
  );
  const [budgetId, setBudgetId] = useState("");
  const chosen = sortedBudgets.find((b) => b.id === budgetId) ?? sortedBudgets[0];
  const budgetDetail = useQuery({
    queryKey: ["budget", chosen?.year, chosen?.month],
    queryFn: () => api.getBudget(chosen!.year, chosen!.month),
    enabled: Boolean(chosen),
  });
  const expenseLines = useMemo(
    () =>
      (budgetDetail.data?.groups ?? [])
        .filter((g) => g.kind === "expense" || g.kind === "savings")
        .flatMap((g) => g.line_items.map((li) => ({ ...li, groupName: g.name }))),
    [budgetDetail.data]
  );
  const incomeLines = useMemo(
    () =>
      (budgetDetail.data?.groups ?? [])
        .filter((g) => g.kind === "income")
        .flatMap((g) => g.line_items.map((li) => ({ ...li, groupName: g.name }))),
    [budgetDetail.data]
  );

  const [startDate, setStartDate] = useState("");
  const [endDate, setEndDate] = useState("");
  const [preview, setPreview] = useState<SimplefinPreviewResponse | null>(null);
  const [selected, setSelected] = useState<Record<number, boolean>>({});
  const [rowLines, setRowLines] = useState<Record<number, string>>({});
  const [rowTransfers, setRowTransfers] = useState<Record<number, boolean>>({});
  const [defaultExpenseId, setDefaultExpenseId] = useState("");
  const [defaultIncomeId, setDefaultIncomeId] = useState("");

  // Auto-sync settings form
  const [autoEnabled, setAutoEnabled] = useState(false);
  const [interval, setIntervalHours] = useState(6);
  const [expenseName, setExpenseName] = useState("");
  const [incomeName, setIncomeName] = useState("");
  useEffect(() => {
    if (!status) return;
    setAutoEnabled(status.auto_sync_enabled);
    setIntervalHours(status.sync_interval_hours);
    setExpenseName(status.default_expense_line_name ?? "");
    setIncomeName(status.default_income_line_name ?? "");
  }, [status]);

  const setStatus = (st: SimplefinStatus) => queryClient.setQueryData(["simplefin", "status"], st);
  const invalidateMoney = () =>
    Promise.all([
      queryClient.invalidateQueries({ queryKey: ["transactions"] }),
      queryClient.invalidateQueries({ queryKey: ["budget"] }),
      queryClient.invalidateQueries({ queryKey: ["budgets"] }),
      queryClient.invalidateQueries({ queryKey: ["reports"] }),
      queryClient.invalidateQueries({ queryKey: ["simplefin"] }),
    ]);

  const applyAccounts = (res: { accounts: SimplefinAccount[]; errors: string[] }) => {
    setAccounts(res.accounts);
    setProviderErrors(res.errors);
  };

  const connect = async () => {
    if (!setupToken.trim()) {
      pushToast("error", "Paste your SimpleFIN Setup Token first.");
      return;
    }
    setBusy("connect");
    try {
      const res: SimplefinConnectResponse = await api.simplefinConnect(setupToken.trim());
      setSetupToken("");
      setStatus(res.status);
      applyAccounts(res);
      pushToast("success", "SimpleFIN connected");
    } catch (err) {
      pushToast("error", "Could not connect to SimpleFIN", errMsg(err));
    } finally {
      setBusy(null);
    }
  };

  const disconnect = async () => {
    if (!window.confirm("Disconnect SimpleFIN? Stored bank credentials will be deleted.")) return;
    setBusy("disconnect");
    try {
      await api.simplefinDisconnect();
      setAccounts(null);
      setPreview(null);
      await queryClient.invalidateQueries({ queryKey: ["simplefin"] });
      pushToast("success", "SimpleFIN disconnected");
    } catch (err) {
      pushToast("error", "Disconnect failed", errMsg(err));
    } finally {
      setBusy(null);
    }
  };

  const refreshAccounts = async () => {
    setBusy("accounts");
    try {
      applyAccounts(await api.simplefinAccounts());
    } catch (err) {
      pushToast("error", "Could not load accounts", errMsg(err));
    } finally {
      setBusy(null);
    }
  };

  const selectAccount = async (id: string) => {
    const acct = accounts?.find((a) => a.id === id);
    setBusy("select");
    try {
      setStatus(await api.simplefinSelectAccount(id, acct?.name ?? null));
      setPreview(null);
    } catch (err) {
      pushToast("error", "Could not select account", errMsg(err));
    } finally {
      setBusy(null);
    }
  };

  const fetchPreview = async () => {
    if (!chosen) {
      pushToast("error", "Create a budget month first.");
      return;
    }
    setBusy("preview");
    try {
      const res = await api.simplefinPreview({
        budget_id: chosen.id,
        start_date: startDate || null,
        end_date: endDate || null,
      });
      setPreview(res);
      setProviderErrors(res.errors);
      const sel: Record<number, boolean> = {};
      const xfers: Record<number, boolean> = {};
      res.rows.forEach((r, i) => {
        sel[i] = !r.error && !r.is_duplicate;
        xfers[i] = Boolean(r.is_transfer);
      });
      setSelected(sel);
      setRowTransfers(xfers);
      setRowLines({});
      setDefaultExpenseId((v) => v || expenseLines[0]?.id || "");
      setDefaultIncomeId((v) => v || incomeLines[0]?.id || "");
      await queryClient.invalidateQueries({ queryKey: ["simplefin"] });
    } catch (err) {
      pushToast("error", "Fetching transactions failed", errMsg(err));
    } finally {
      setBusy(null);
    }
  };

  const importSelected = async () => {
    if (!preview || !chosen) return;
    const rows = preview.rows
      .map((r, i) => ({ r, i }))
      .filter(({ r, i }) => selected[i] && !r.error && r.occurred_on && r.kind && r.total_cents);
    if (rows.length === 0) {
      pushToast("warning", "No transactions selected");
      return;
    }
    setBusy("commit");
    try {
      const res = await api.simplefinCommit({
        budget_id: chosen.id,
        default_line_item_id: defaultExpenseId || expenseLines[0]?.id || null,
        default_income_line_item_id: defaultIncomeId || incomeLines[0]?.id || null,
        skip_duplicates: true,
        rows: rows.map(({ r, i }) => ({
          occurred_on: r.occurred_on!,
          is_pending: Boolean(r.is_pending ?? r.pending),
          merchant: r.merchant,
          memo: r.memo,
          kind: r.kind!,
          total_cents: r.total_cents!,
          is_transfer: Boolean(rowTransfers[i]),
          import_hash: r.import_hash,
          line_item_id: rowLines[i] || null,
        })),
      });
      pushToast(
        "success",
        `Imported ${res.imported_count} transaction(s)`,
        [
          res.skipped_duplicate_count ? `Skipped ${res.skipped_duplicate_count} duplicate(s).` : "",
          res.updated_pending_count ? `Updated ${res.updated_pending_count} pending transaction(s).` : "",
        ]
          .filter(Boolean)
          .join(" ") || undefined
      );
      const done = new Set(rows.map(({ i }) => i));
      setPreview({
        ...preview,
        rows: preview.rows.map((r, i) => (done.has(i) ? { ...r, is_duplicate: true } : r)),
      });
      setSelected({});
      await invalidateMoney();
    } catch (err) {
      pushToast("error", "Import failed", errMsg(err));
    } finally {
      setBusy(null);
    }
  };

  const saveSettings = async () => {
    setBusy("settings");
    try {
      setStatus(
        await api.simplefinSettings({
          auto_sync_enabled: autoEnabled,
          sync_interval_hours: interval,
          default_expense_line_name: expenseName.trim() || null,
          default_income_line_name: incomeName.trim() || null,
        })
      );
      pushToast("success", "Auto-sync settings saved");
    } catch (err) {
      pushToast("error", "Could not save settings", errMsg(err));
    } finally {
      setBusy(null);
    }
  };

  const syncNow = async () => {
    setBusy("sync");
    try {
      const res = await api.simplefinSync(false);
      if (!res.synced) {
        pushToast("warning", "Sync did not run", res.skipped_reason ?? undefined);
      } else {
        pushToast(
          res.imported_count ? "success" : "info",
          `Synced ${res.imported_count} new bank transaction(s) from SimpleFIN`,
          [
            res.skipped_duplicate_count ? `${res.skipped_duplicate_count} already imported.` : "",
            res.updated_pending_count ? `${res.updated_pending_count} pending transaction(s) updated.` : "",
            res.removed_pending_count ? `${res.removed_pending_count} dropped pending hold(s) removed.` : "",
            res.skipped_no_budget_count ? `${res.skipped_no_budget_count} skipped (no budget for that month).` : "",
            ...res.errors,
          ]
            .filter(Boolean)
            .join(" ") || undefined
        );
      }
      await invalidateMoney();
    } catch (err) {
      pushToast("error", "Sync failed", errMsg(err));
    } finally {
      setBusy(null);
    }
  };

  const reclassifyTransfers = async () => {
    setBusy("reclassify");
    try {
      const res = await api.simplefinReclassifyTransfers();
      if (res.updated_count > 0) {
        pushToast(
          "success",
          `Tagged ${res.updated_count} Share/Savings transfer(s)`,
          res.already_tagged_count
            ? `${res.already_tagged_count} already tagged. Loan payments were left untouched.`
            : "Loan payments were left untouched."
        );
        await invalidateMoney();
      } else {
        pushToast(
          "info",
          "No untagged Share/Savings transfers found",
          res.already_tagged_count
            ? `${res.already_tagged_count} transfer(s) already tagged.`
            : undefined
        );
      }
    } catch (err) {
      pushToast("error", "Could not reclassify transfers", errMsg(err));
    } finally {
      setBusy(null);
    }
  };

  if (statusQuery.isLoading) return <p className="text-sm text-[#64748B]">Loading SimpleFIN status…</p>;

  const card = "space-y-4 rounded-2xl border border-[#E7E5E4] bg-white p-6 shadow-sm";
  const input = "mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm";
  const btnPrimary =
    "inline-flex items-center gap-2 rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-50";
  const btnSecondary =
    "inline-flex items-center gap-2 rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6] disabled:opacity-50";

  const warning =
    providerErrors.length > 0 ? (
      <div className="flex gap-2 rounded-lg border border-[#FDE68A] bg-[#FFFBEB] px-3 py-2 text-sm text-[#92400E]">
        <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
        <div>{providerErrors.map((e, i) => <p key={i}>{e}</p>)}</div>
      </div>
    ) : null;

  if (!status?.connected) {
    return (
      <div className={card}>
        <div className="flex items-center gap-2">
          <Landmark className="h-5 w-5 text-[#1E293B]" />
          <h2 className="font-serif text-lg font-semibold">Connect SimpleFIN Bridge</h2>
        </div>
        <ol className="list-decimal space-y-1 pl-5 text-sm text-[#64748B]">
          <li>Sign in to your SimpleFIN Bridge account and create a new Setup Token.</li>
          <li>Copy the Setup Token and paste it below. It can only be used once.</li>
          <li>Choose your checking account, then fetch or schedule imports.</li>
        </ol>
        <div>
          <label className="block text-xs font-medium text-[#64748B]">Setup Token</label>
          <textarea
            value={setupToken}
            onChange={(e) => setSetupToken(e.target.value)}
            rows={3}
            autoComplete="off"
            spellCheck={false}
            placeholder="Paste Setup Token"
            className={`${input} font-mono`}
          />
        </div>
        <button type="button" onClick={connect} disabled={busy === "connect"} className={btnPrimary}>
          <Landmark className="h-4 w-4" />
          {busy === "connect" ? "Connecting…" : "Connect"}
        </button>
        <p className="text-xs text-[#64748B]">
          The access credentials are encrypted before they are stored and are never shown again.
        </p>
      </div>
    );
  }

  const accountOptions = accounts ?? [];
  const selectedId = status.selected_account_id ?? "";

  return (
    <div className="space-y-6">
      {warning}

      {/* Connection status */}
      <div className={card}>
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="flex items-center gap-2">
            <CheckCircle2 className="h-5 w-5 text-[#0F766E]" />
            <h2 className="font-serif text-lg font-semibold">SimpleFIN connected</h2>
          </div>
          <div className="flex flex-wrap gap-2">
            <button
              type="button"
              onClick={reclassifyTransfers}
              disabled={busy === "reclassify"}
              className={btnSecondary}
              title="Scan existing transactions and tag Share/Savings transfers without touching Loan payments"
            >
              {busy === "reclassify" ? "Tagging…" : "Auto-tag Share Transfers"}
            </button>
            <button type="button" onClick={refreshAccounts} disabled={busy === "accounts"} className={btnSecondary}>
              <RefreshCw className="h-4 w-4" />
              Refresh Accounts
            </button>
            <button type="button" onClick={disconnect} disabled={busy === "disconnect"} className={btnSecondary}>
              <Unplug className="h-4 w-4" />
              Disconnect
            </button>
          </div>
        </div>
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Checking Account</label>
            {accountOptions.length > 0 ? (
              <select value={selectedId} onChange={(e) => selectAccount(e.target.value)} className={input}>
                <option value="">Choose an account…</option>
                {accountOptions.map((a) => (
                  <option key={a.id} value={a.id}>
                    {a.org_name ? `${a.org_name} · ` : ""}
                    {a.name}
                  </option>
                ))}
              </select>
            ) : (
              <p className="mt-2 text-sm">
                {status.selected_account_name ?? (selectedId ? selectedId : "None selected")}
                <span className="ml-1 text-xs text-[#64748B]">(Refresh Accounts to change)</span>
              </p>
            )}
          </div>
          <div>
            <p className="text-xs font-medium text-[#64748B]">Bank Balance (Actual)</p>
            <p className="figures mt-1 text-xl font-semibold">
              {status.last_balance_cents !== null ? formatCents(status.last_balance_cents) : "—"}
            </p>
            {status.last_available_balance_cents !== null && (
              <p className="figures text-xs text-[#0F766E]">
                Available: {formatCents(status.last_available_balance_cents)}
                {status.pending_difference_cents !== null && status.pending_difference_cents !== 0 && (
                  <span className="text-[#64748B]">
                    {" "}
                    ({formatCents(Math.abs(status.pending_difference_cents))} pending)
                  </span>
                )}
              </p>
            )}
            <p className="text-xs text-[#64748B]">as of {when(status.last_balance_date)}</p>
          </div>
          <div>
            <p className="text-xs font-medium text-[#64748B]">Last Synced</p>
            <p className="mt-1 text-sm">{when(status.last_synced_at)}</p>
          </div>
        </div>
      </div>

      {/* Auto-sync settings */}
      <div className={card}>
        <div className="flex flex-wrap items-center justify-between gap-3">
          <h2 className="font-serif text-lg font-semibold">Auto-Sync Settings</h2>
          <button type="button" onClick={syncNow} disabled={busy === "sync" || !selectedId} className={btnSecondary}>
            <RefreshCw className={`h-4 w-4 ${busy === "sync" ? "animate-spin" : ""}`} />
            Sync Now
          </button>
        </div>
        <p
          className={
            "rounded-lg px-3 py-2 text-sm " +
            (status.auto_sync_enabled && status.selected_account_id
              ? "bg-[#F0FDFA] text-[#0F766E]"
              : "bg-[#FFFBEB] text-[#B45309]")
          }
        >
          {describeAutoSync(status)}
        </p>
        <label className="flex items-center gap-2 text-sm">
          <input type="checkbox" checked={autoEnabled} onChange={(e) => setAutoEnabled(e.target.checked)} />
          Automatic sync (in the background and when the app is opened)
        </label>
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Frequency</label>
            <select
              value={interval}
              onChange={(e) => setIntervalHours(Number(e.target.value))}
              disabled={!autoEnabled}
              className={input}
            >
              {!FREQUENCIES.some((f) => f.hours === interval) && (
                <option value={interval}>Every {interval} hours</option>
              )}
              {FREQUENCIES.map((f) => (
                <option key={f.hours} value={f.hours}>
                  {f.label}
                </option>
              ))}
            </select>
          </div>
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Default Expense Line (name)</label>
            <input
              value={expenseName}
              onChange={(e) => setExpenseName(e.target.value)}
              maxLength={120}
              placeholder="Uncategorized"
              className={input}
            />
          </div>
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Default Income Line (name)</label>
            <input
              value={incomeName}
              onChange={(e) => setIncomeName(e.target.value)}
              maxLength={120}
              placeholder="First income line"
              className={input}
            />
          </div>
        </div>
        <p className="text-xs text-[#64748B]">
          Opening the app also checks for new transactions, at most once per hour. New expenses land in{" "}
          {expenseName.trim() || "Uncategorized"}, which is created automatically if the month does not have it.
          Months without a budget are skipped.
        </p>
        <div className="flex flex-wrap items-center gap-4 text-sm">
          <span>
            Last bank sync: <strong>{when(status.last_synced_at)}</strong>
          </span>
          <span>
            Last import: <strong>{status.last_imported_count}</strong> transaction(s)
          </span>
          {status.last_sync_error && (
            <span className="inline-flex items-center gap-1 text-[#B91C1C]">
              <AlertTriangle className="h-4 w-4" /> {status.last_sync_error}
            </span>
          )}
        </div>
        <button type="button" onClick={saveSettings} disabled={busy === "settings"} className={btnPrimary}>
          <Save className="h-4 w-4" />
          Save Auto-Sync Settings
        </button>
      </div>

      {/* Manual preview */}
      <div className={card}>
        <h2 className="font-serif text-lg font-semibold">Review and Import</h2>
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-4">
          <div>
            <label className="block text-xs font-medium text-[#64748B]">Budget Month</label>
            <select
              value={chosen?.id ?? ""}
              onChange={(e) => {
                setBudgetId(e.target.value);
                setPreview(null);
              }}
              className={input}
            >
              {sortedBudgets.map((b) => (
                <option key={b.id} value={b.id}>
                  {formatMonthLabel(b.year, b.month)}
                </option>
              ))}
            </select>
          </div>
          <div>
            <label className="block text-xs font-medium text-[#64748B]">From (optional)</label>
            <input type="date" value={startDate} onChange={(e) => setStartDate(e.target.value)} className={input} />
          </div>
          <div>
            <label className="block text-xs font-medium text-[#64748B]">To (optional)</label>
            <input type="date" value={endDate} onChange={(e) => setEndDate(e.target.value)} className={input} />
          </div>
          <div className="flex items-end">
            <p className="pb-2 text-xs text-[#64748B]">
              Pending transactions are included so your Checking Balance can match Bank Available.
            </p>
          </div>
        </div>
        <button
          type="button"
          onClick={fetchPreview}
          disabled={busy === "preview" || !selectedId || !chosen}
          className={btnPrimary}
        >
          <RefreshCw className="h-4 w-4" />
          {busy === "preview" ? "Fetching…" : "Fetch Transactions"}
        </button>
        {!selectedId && <p className="text-xs text-[#B45309]">Choose a checking account first.</p>}

        {preview && (
          <div className="space-y-4">
            <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
              <div>
                <label className="block text-xs font-medium text-[#64748B]">Default Expense Line</label>
                <select value={defaultExpenseId} onChange={(e) => setDefaultExpenseId(e.target.value)} className={input}>
                  {expenseLines.map((li) => (
                    <option key={li.id} value={li.id}>
                      {li.groupName} · {li.name}
                    </option>
                  ))}
                </select>
              </div>
              <div>
                <label className="block text-xs font-medium text-[#64748B]">Default Income Line</label>
                <select value={defaultIncomeId} onChange={(e) => setDefaultIncomeId(e.target.value)} className={input}>
                  {incomeLines.map((li) => (
                    <option key={li.id} value={li.id}>
                      {li.groupName} · {li.name}
                    </option>
                  ))}
                </select>
              </div>
            </div>
            <p className="text-xs text-[#64748B]">
              {preview.valid_count} new · {preview.duplicate_count} already imported · {preview.error_count} with errors
            </p>
            <div className="overflow-x-auto">
              <table className="w-full text-sm">
                <thead className="text-left text-xs uppercase tracking-wider text-[#64748B]">
                  <tr>
                    <th className="py-2 pr-2"></th>
                    <th className="py-2 pr-2">Date</th>
                    <th className="py-2 pr-2">Payee</th>
                    <th className="py-2 pr-2">Memo</th>
                    <th className="py-2 pr-2 text-right">Amount</th>
                    <th className="py-2 pr-2">Type</th>
                    <th className="py-2 pr-2">Transfer</th>
                    <th className="py-2 pr-2">Status</th>
                    <th className="py-2">Line Item</th>
                  </tr>
                </thead>
                <tbody>
                  {preview.rows.map((r, i) => {
                    const lines = r.kind === "income" ? incomeLines : expenseLines;
                    const badge = r.error
                      ? ["Error", "bg-[#FEE2E2] text-[#B91C1C]"]
                      : r.is_duplicate
                        ? ["Duplicate", "bg-[#E7E5E4] text-[#64748B]"]
                        : r.status === "update"
                          ? ["Updates pending", "bg-[#EFF6FF] text-[#1D4ED8]"]
                          : r.pending || r.is_pending
                            ? ["Pending", "bg-[#FEF3C7] text-[#92400E]"]
                            : ["New", "bg-[#CCFBF1] text-[#0F766E]"];
                    return (
                      <tr key={i} className="border-t border-[#E7E5E4]">
                        <td className="py-2 pr-2">
                          <input
                            type="checkbox"
                            aria-label={`Select ${r.merchant ?? "transaction"}`}
                            checked={Boolean(selected[i])}
                            disabled={Boolean(r.error)}
                            onChange={(e) => setSelected({ ...selected, [i]: e.target.checked })}
                          />
                        </td>
                        <td className="py-2 pr-2 whitespace-nowrap">{r.occurred_on ?? "—"}</td>
                        <td className="py-2 pr-2">{r.merchant ?? "—"}</td>
                        <td className="py-2 pr-2 text-[#64748B]">{r.memo ?? ""}</td>
                        <td className="figures py-2 pr-2 text-right">
                          {r.total_cents !== null ? formatCents(r.amount_cents ?? r.total_cents) : "—"}
                        </td>
                        <td className="py-2 pr-2 capitalize">{r.kind ?? "—"}</td>
                        <td className="py-2 pr-2">
                          <label
                            className="inline-flex cursor-pointer items-center gap-1.5 text-xs"
                            title="Liquidity / savings transfer: adjusts Checking Balance without counting as budget income or spending"
                          >
                            <input
                              type="checkbox"
                              disabled={Boolean(r.error)}
                              checked={Boolean(rowTransfers[i])}
                              onChange={(e) =>
                                setRowTransfers({ ...rowTransfers, [i]: e.target.checked })
                              }
                            />
                            {rowTransfers[i] && (
                              <span className="rounded-full bg-[#EFF6FF] px-2 py-0.5 text-[11px] font-medium text-[#1D4ED8]">
                                Transfer
                              </span>
                            )}
                          </label>
                        </td>
                        <td className="py-2 pr-2">
                          <span className={`rounded-full px-2 py-0.5 text-xs font-medium ${badge[1]}`} title={r.error ?? undefined}>
                            {badge[0]}
                          </span>
                        </td>
                        <td className="py-2">
                          <select
                            value={rowLines[i] ?? ""}
                            disabled={Boolean(r.error)}
                            onChange={(e) => setRowLines({ ...rowLines, [i]: e.target.value })}
                            className="rounded-lg border border-[#E7E5E4] bg-white px-2 py-1 text-xs"
                          >
                            <option value="">Default</option>
                            {lines.map((li) => (
                              <option key={li.id} value={li.id}>
                                {li.groupName} · {li.name}
                              </option>
                            ))}
                          </select>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <button type="button" onClick={importSelected} disabled={busy === "commit"} className={btnPrimary}>
              {busy === "commit" ? "Importing…" : "Import Selected Transactions"}
            </button>
          </div>
        )}
      </div>
    </div>
  );
}
