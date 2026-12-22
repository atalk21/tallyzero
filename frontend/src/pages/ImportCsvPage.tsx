import { useMemo, useState, type ChangeEvent } from "react";
import { Link } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { AlertCircle, CalendarRange, CheckCircle2, CopyCheck, FileUp, Upload } from "lucide-react";
import { api } from "../lib/api";
import { formatCents, formatMonthLabel } from "../lib/money";
import type { CsvCommitResponse, CsvMapping, CsvPreviewResponse } from "../lib/types";
import { useToast } from "../context/ToastContext";

const PREVIEW_TABLE_LIMIT = 200;

function formatYm(year: number, month: number): string {
  return `${String(year).padStart(4, "0")}-${String(month).padStart(2, "0")}`;
}

export function ImportCsvPage() {
  const queryClient = useQueryClient();
  const { pushToast } = useToast();

  const [autoRouteByDate, setAutoRouteByDate] = useState(true);
  const [budgetId, setBudgetId] = useState("");
  const [csvText, setCsvText] = useState("");
  const [fileName, setFileName] = useState<string | null>(null);
  const [invertSign, setInvertSign] = useState(false);
  const [mapping, setMapping] = useState<CsvMapping>({});
  const [preview, setPreview] = useState<CsvPreviewResponse | null>(null);
  const [defaultExpenseId, setDefaultExpenseId] = useState("");
  const [defaultIncomeId, setDefaultIncomeId] = useState("");
  const [defaultExpenseName, setDefaultExpenseName] = useState("Uncategorized");
  const [defaultIncomeName, setDefaultIncomeName] = useState("Other Income");
  const [rowLineOverrides, setRowLineOverrides] = useState<Record<number, string>>({});
  const [skipDuplicates, setSkipDuplicates] = useState(true);
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<CsvCommitResponse | null>(null);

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

  const chosenSummary = useMemo(
    () => sortedBudgets.find((b) => b.id === budgetId) ?? sortedBudgets[0],
    [sortedBudgets, budgetId]
  );

  const budgetDetailQuery = useQuery({
    queryKey: ["budget", chosenSummary?.year, chosenSummary?.month],
    queryFn: () => api.getBudget(chosenSummary!.year, chosenSummary!.month),
    enabled: !autoRouteByDate && Boolean(chosenSummary),
  });

  const expenseLines = useMemo(
    () =>
      (budgetDetailQuery.data?.groups ?? [])
        .filter((g) => g.kind === "expense" || g.kind === "savings")
        .flatMap((g) => g.line_items.map((li) => ({ ...li, groupName: g.name }))),
    [budgetDetailQuery.data]
  );

  const incomeLines = useMemo(
    () =>
      (budgetDetailQuery.data?.groups ?? [])
        .filter((g) => g.kind === "income")
        .flatMap((g) => g.line_items.map((li) => ({ ...li, groupName: g.name }))),
    [budgetDetailQuery.data]
  );

  const handleFile = async (e: ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    const text = await file.text();
    setCsvText(text);
    setFileName(file.name);
    setPreview(null);
    setResult(null);
  };

  const runPreview = async (customMapping?: CsvMapping) => {
    if (!csvText.trim()) {
      pushToast("error", "Provide CSV data first.");
      return;
    }
    if (!autoRouteByDate && !chosenSummary) {
      pushToast("error", "Choose a target budget month first.");
      return;
    }
    setBusy(true);
    setResult(null);
    try {
      const res = await api.previewCsv({
        csv_text: csvText,
        budget_id: autoRouteByDate ? null : chosenSummary!.id,
        auto_route_by_date: autoRouteByDate,
        mapping: customMapping ?? null,
        invert_sign: invertSign,
      });
      setPreview(res);
      setMapping(res.suggested_mapping);
      setRowLineOverrides({});
      if (!autoRouteByDate) {
        if (!defaultExpenseId && expenseLines[0]) setDefaultExpenseId(expenseLines[0].id);
        if (!defaultIncomeId && incomeLines[0]) setDefaultIncomeId(incomeLines[0].id);
      }
    } catch (err) {
      pushToast("error", "CSV preview failed", err instanceof Error ? err.message : undefined);
    } finally {
      setBusy(false);
    }
  };

  const runCommit = async () => {
    if (!preview) return;
    if (!autoRouteByDate && !chosenSummary) return;
    const validRows = preview.rows.filter(
      (r) => !r.error && r.occurred_on && r.kind && r.total_cents !== null
    );
    if (validRows.length === 0) {
      pushToast("warning", "No valid rows to import");
      return;
    }
    setBusy(true);
    try {
      const res = autoRouteByDate
        ? await api.commitCsv({
            auto_route_by_date: true,
            default_expense_line_item_name: defaultExpenseName.trim() || "Uncategorized",
            default_income_line_item_name: defaultIncomeName.trim() || "Other Income",
            skip_duplicates: skipDuplicates,
            rows: validRows.map((r) => ({
              occurred_on: r.occurred_on!,
              merchant: r.merchant,
              memo: r.memo,
              kind: r.kind!,
              total_cents: r.total_cents!,
              import_hash: r.import_hash,
            })),
          })
        : await api.commitCsv({
            budget_id: chosenSummary!.id,
            auto_route_by_date: false,
            default_line_item_id: defaultExpenseId || expenseLines[0]?.id || null,
            default_income_line_item_id: defaultIncomeId || incomeLines[0]?.id || null,
            skip_duplicates: skipDuplicates,
            rows: validRows.map((r) => ({
              occurred_on: r.occurred_on!,
              merchant: r.merchant,
              memo: r.memo,
              kind: r.kind!,
              total_cents: r.total_cents!,
              import_hash: r.import_hash,
              line_item_id: rowLineOverrides[r.row_number] || null,
            })),
          });
      setResult(res);
      const createdMonths = res.budgets_created?.length ?? 0;
      const detailParts: string[] = [];
      if (createdMonths > 0) {
        detailParts.push(`Created ${createdMonths} new monthly budget(s).`);
      }
      if (res.skipped_duplicate_count > 0) {
        detailParts.push(`Skipped ${res.skipped_duplicate_count} duplicate(s).`);
      }
      pushToast(
        "success",
        `Imported ${res.imported_count} transaction(s)`,
        detailParts.length > 0 ? detailParts.join(" ") : undefined
      );
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["transactions"] }),
        queryClient.invalidateQueries({ queryKey: ["budget"] }),
        queryClient.invalidateQueries({ queryKey: ["budgets"] }),
        queryClient.invalidateQueries({ queryKey: ["reports"] }),
      ]);
    } catch (err) {
      pushToast("error", "Import failed", err instanceof Error ? err.message : undefined);
    } finally {
      setBusy(false);
    }
  };

  const detectedMonths = preview?.months ?? [];
  const newMonthsCount = detectedMonths.filter((m) => !m.budget_exists && m.valid_count > 0).length;
  const monthRangeLabel =
    detectedMonths.length > 0
      ? detectedMonths.length === 1
        ? formatYm(detectedMonths[0].year, detectedMonths[0].month)
        : `${formatYm(detectedMonths[0].year, detectedMonths[0].month)} to ${formatYm(
            detectedMonths[detectedMonths.length - 1].year,
            detectedMonths[detectedMonths.length - 1].month
          )}`
      : "";
  const visibleRows = preview ? preview.rows.slice(0, PREVIEW_TABLE_LIMIT) : [];

  return (
    <div className="space-y-6">
      <div>
        <h1 className="font-serif text-2xl font-semibold tracking-tight text-[#1E293B]">
          Import Transactions (CSV)
        </h1>
        <p className="text-sm text-[#64748B]">
          Upload or paste a bank CSV export — even spanning multiple months or a full year. Amounts are
          parsed with exact decimal cent precision and automatically deduplicated on re-import.
        </p>
      </div>

      {/* Step 1: Mode & Upload / Paste */}
      <div className="space-y-4 rounded-2xl border border-[#E7E5E4] bg-white p-6 shadow-sm">
        {/* Mode Switch */}
        <div className="flex flex-wrap items-center justify-between gap-3 border-b border-[#E7E5E4] pb-4">
          <div
            role="radiogroup"
            aria-label="Import routing mode"
            className="inline-flex flex-wrap gap-1 rounded-lg border border-[#E7E5E4] bg-[#FAF9F6] p-1 text-xs font-medium"
          >
            <button
              type="button"
              role="radio"
              aria-checked={autoRouteByDate}
              onClick={() => {
                setAutoRouteByDate(true);
                setPreview(null);
                setResult(null);
              }}
              className={
                "inline-flex items-center gap-1.5 rounded-md px-3 py-1.5 " +
                (autoRouteByDate ? "bg-[#1E293B] text-white" : "text-[#64748B] hover:text-[#1E293B]")
              }
            >
              <CalendarRange className="h-3.5 w-3.5" aria-hidden="true" />
              Auto-route by transaction date (all months)
            </button>
            <button
              type="button"
              role="radio"
              aria-checked={!autoRouteByDate}
              onClick={() => {
                setAutoRouteByDate(false);
                setPreview(null);
                setResult(null);
              }}
              className={
                "rounded-md px-3 py-1.5 " +
                (!autoRouteByDate ? "bg-[#1E293B] text-white" : "text-[#64748B] hover:text-[#1E293B]")
              }
            >
              Single month
            </button>
          </div>
          <p className="text-xs text-[#64748B]">
            {autoRouteByDate
              ? "Each row goes to its own month's budget; missing months are created automatically."
              : "All rows are placed into the one budget month you select below."}
          </p>
        </div>

        <div className={`grid grid-cols-1 gap-4 ${autoRouteByDate ? "sm:grid-cols-2" : "sm:grid-cols-3"}`}>
          {!autoRouteByDate && (
            <div>
              <label className="block text-xs font-medium text-[#64748B]">Target Budget Month</label>
              <select
                value={chosenSummary?.id ?? ""}
                onChange={(e) => {
                  setBudgetId(e.target.value);
                  setPreview(null);
                  setDefaultExpenseId("");
                  setDefaultIncomeId("");
                }}
                className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm"
              >
                {sortedBudgets.map((b) => (
                  <option key={b.id} value={b.id}>
                    {formatMonthLabel(b.year, b.month)}
                  </option>
                ))}
              </select>
            </div>
          )}

          <div>
            <label className="block text-xs font-medium text-[#64748B]">Upload .csv File</label>
            <label className="mt-1 flex cursor-pointer items-center justify-center gap-2 rounded-lg border border-dashed border-[#CBD5E1] bg-[#FAF9F6] px-3 py-2 text-sm text-[#1E293B] hover:border-[#1E293B]">
              <FileUp className="h-4 w-4 text-[#64748B]" />
              <span className="truncate">{fileName ?? "Choose CSV file"}</span>
              <input type="file" accept=".csv,text/csv" onChange={handleFile} className="hidden" />
            </label>
          </div>

          <div className="flex items-end">
            <label className="flex items-center gap-2 pb-2 text-sm text-[#1E293B]">
              <input
                type="checkbox"
                checked={invertSign}
                onChange={(e) => setInvertSign(e.target.checked)}
              />
              Invert +/- signs (e.g. credit card CSVs)
            </label>
          </div>
        </div>

        <div>
          <label className="block text-xs font-medium text-[#64748B]">
            Or Paste CSV Content Directly
          </label>
          <textarea
            rows={5}
            value={csvText}
            onChange={(e) => {
              setCsvText(e.target.value);
              setFileName(null);
            }}
            placeholder={"Date,Merchant,Amount,Memo\n2026-11-15,Corner Market,-48.25,Produce\n2026-12-10,Corner Market,-52.10,Groceries"}
            className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-[#FAF9F6]/50 p-3 font-mono text-xs focus:border-[#1E293B] focus:outline-none"
          />
        </div>

        <button
          type="button"
          disabled={busy || !csvText.trim() || (!autoRouteByDate && !chosenSummary)}
          onClick={() => void runPreview()}
          className="inline-flex items-center gap-2 rounded-lg bg-[#1E293B] px-4 py-2 text-sm font-medium text-white hover:bg-[#334155] disabled:opacity-40"
        >
          <Upload className="h-4 w-4" />
          {busy ? "Analyzing…" : "Preview Import"}
        </button>
      </div>

      {/* Commit Result Banner */}
      {result && (
        <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-[#99F6E4] bg-[#F0FDFA] p-5 text-[#0F766E]">
          <div className="flex items-center gap-3">
            <CheckCircle2 className="h-5 w-5 shrink-0" />
            <div>
              <p className="font-semibold">
                Imported {result.imported_count} transaction(s)
                {result.months_touched && result.months_touched.length > 1
                  ? ` across ${result.months_touched.length} months`
                  : ""}
                {result.skipped_duplicate_count > 0
                  ? ` · Skipped ${result.skipped_duplicate_count} duplicate(s)`
                  : ""}
              </p>
              <p className="text-xs opacity-90">
                {result.budgets_created && result.budgets_created.length > 0
                  ? `Auto-created ${result.budgets_created.length} monthly budget(s): ${result.budgets_created.join(", ")}. `
                  : ""}
                Your budget actuals and reports are now updated.
              </p>
            </div>
          </div>
          <Link
            to="/transactions"
            className="rounded-lg bg-[#0F766E] px-3.5 py-2 text-xs font-medium text-white hover:bg-[#115E59]"
          >
            View in Ledger
          </Link>
        </div>
      )}

      {/* Step 2: Column Mapping & Preview Table */}
      {preview && (
        <div className="space-y-4 rounded-2xl border border-[#E7E5E4] bg-white p-6 shadow-sm">
          <div className="flex flex-wrap items-center justify-between gap-3 border-b border-[#E7E5E4] pb-4">
            <div>
              <h2 className="font-serif text-lg font-semibold text-[#1E293B]">
                Column Mapping &amp; Preview
              </h2>
              <div className="mt-1 flex flex-wrap gap-2 text-xs">
                <span className="rounded-full bg-[#F0FDFA] px-2.5 py-0.5 font-medium text-[#0F766E]">
                  {preview.valid_count} valid
                </span>
                <span className="rounded-full bg-[#FFF7ED] px-2.5 py-0.5 font-medium text-[#C2410C]">
                  {preview.duplicate_count} duplicates
                </span>
                <span className="rounded-full bg-[#FEF2F2] px-2.5 py-0.5 font-medium text-[#B91C1C]">
                  {preview.error_count} errors
                </span>
              </div>
            </div>

            <button
              type="button"
              disabled={busy}
              onClick={() => void runPreview(mapping)}
              className="rounded-lg border border-[#E7E5E4] bg-white px-3 py-1.5 text-xs font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
            >
              Re-run with Mapping
            </button>
          </div>

          {/* Detected Months Summary Strip (Multi-month mode) */}
          {autoRouteByDate && detectedMonths.length > 0 && (
            <div className="rounded-xl border border-[#CBD5E1] bg-[#F8FAFC] p-4">
              <div className="flex flex-wrap items-center gap-2 text-xs font-semibold text-[#1E293B]">
                <CalendarRange className="h-4 w-4 text-[#0F766E]" aria-hidden="true" />
                <span>
                  {detectedMonths.length} {detectedMonths.length === 1 ? "month" : "months"} detected (
                  {monthRangeLabel})
                  {newMonthsCount > 0
                    ? ` · ${newMonthsCount} new monthly ${newMonthsCount === 1 ? "budget" : "budgets"} will be created automatically`
                    : " · All monthly budgets already exist"}
                </span>
              </div>
              <div className="mt-2.5 flex flex-wrap gap-1.5">
                {detectedMonths.map((m) => (
                  <span
                    key={formatYm(m.year, m.month)}
                    className={
                      "inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11px] font-medium " +
                      (m.budget_exists
                        ? "bg-white text-[#334155] ring-1 ring-inset ring-[#E2E8F0]"
                        : "bg-[#F0FDFA] text-[#0F766E] ring-1 ring-inset ring-[#99F6E4]")
                    }
                  >
                    <span>{formatYm(m.year, m.month)}</span>
                    <span className="opacity-75">({m.valid_count} new)</span>
                    {!m.budget_exists && m.valid_count > 0 && (
                      <span className="font-semibold">· New budget</span>
                    )}
                  </span>
                ))}
              </div>
            </div>
          )}

          {/* Editable Column Mapping */}
          <div className="grid grid-cols-2 gap-3 sm:grid-cols-5">
            {(["date", "merchant", "amount", "memo", "kind"] as const).map((field) => (
              <div key={field}>
                <label className="block text-[11px] font-medium uppercase tracking-wide text-[#64748B]">
                  {field}
                </label>
                <select
                  value={mapping[field] ?? ""}
                  onChange={(e) =>
                    setMapping((m) => ({ ...m, [field]: e.target.value || null }))
                  }
                  className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-2.5 py-1.5 text-xs"
                >
                  <option value="">(none)</option>
                  {preview.detected_headers.map((h) => (
                    <option key={h} value={h}>
                      {h}
                    </option>
                  ))}
                </select>
              </div>
            ))}
          </div>

          {/* Default Line Items */}
          {autoRouteByDate ? (
            <div className="space-y-2 rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] p-4">
              <div className="grid grid-cols-1 gap-4 sm:grid-cols-3">
                <div>
                  <label className="block text-xs font-medium text-[#64748B]">
                    Fallback Expense / Refund Category Name
                  </label>
                  <input
                    type="text"
                    value={defaultExpenseName}
                    onChange={(e) => setDefaultExpenseName(e.target.value)}
                    placeholder="Uncategorized"
                    className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-2.5 py-1.5 text-xs"
                  />
                </div>
                <div>
                  <label className="block text-xs font-medium text-[#64748B]">
                    Fallback Income Category Name
                  </label>
                  <input
                    type="text"
                    value={defaultIncomeName}
                    onChange={(e) => setDefaultIncomeName(e.target.value)}
                    placeholder="Other Income"
                    className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-2.5 py-1.5 text-xs"
                  />
                </div>
                <div className="flex items-end">
                  <label className="flex items-center gap-2 pb-1.5 text-xs font-medium text-[#1E293B]">
                    <input
                      type="checkbox"
                      checked={skipDuplicates}
                      onChange={(e) => setSkipDuplicates(e.target.checked)}
                    />
                    Skip detected duplicates automatically
                  </label>
                </div>
              </div>
              <p className="text-[11px] text-[#64748B]">
                Your saved <strong>Merchant Rules</strong> apply automatically first for every month. Any
                unmatched row falls back to the category name above (or creates{" "}
                <code>Uncategorized</code> / <code>Other Income</code> automatically if missing).
              </p>
            </div>
          ) : (
            <div className="grid grid-cols-1 gap-4 rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] p-4 sm:grid-cols-3">
              <div>
                <label className="block text-xs font-medium text-[#64748B]">
                  Default Expense Line Item
                </label>
                <select
                  value={defaultExpenseId || expenseLines[0]?.id || ""}
                  onChange={(e) => setDefaultExpenseId(e.target.value)}
                  className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-2.5 py-1.5 text-xs"
                >
                  {expenseLines.map((li) => (
                    <option key={li.id} value={li.id}>
                      {li.groupName} — {li.name}
                    </option>
                  ))}
                </select>
              </div>

              <div>
                <label className="block text-xs font-medium text-[#64748B]">
                  Default Income Line Item
                </label>
                <select
                  value={defaultIncomeId || incomeLines[0]?.id || ""}
                  onChange={(e) => setDefaultIncomeId(e.target.value)}
                  className="mt-1 w-full rounded-lg border border-[#E7E5E4] bg-white px-2.5 py-1.5 text-xs"
                >
                  {incomeLines.map((li) => (
                    <option key={li.id} value={li.id}>
                      {li.groupName} — {li.name}
                    </option>
                  ))}
                </select>
              </div>

              <div className="flex items-end">
                <label className="flex items-center gap-2 pb-1.5 text-xs font-medium text-[#1E293B]">
                  <input
                    type="checkbox"
                    checked={skipDuplicates}
                    onChange={(e) => setSkipDuplicates(e.target.checked)}
                  />
                  Skip detected duplicates automatically
                </label>
              </div>
            </div>
          )}

          {/* Preview Rows Table */}
          <div className="overflow-x-auto rounded-xl border border-[#E7E5E4]">
            <table className="w-full border-collapse text-left text-xs">
              <thead>
                <tr className="border-b border-[#E7E5E4] bg-[#FAF9F6] font-semibold uppercase tracking-wide text-[#64748B]">
                  <th className="px-3 py-2.5">#</th>
                  <th className="px-3 py-2.5">Status</th>
                  <th className="px-3 py-2.5">Date</th>
                  <th className="px-3 py-2.5">Merchant</th>
                  <th className="px-3 py-2.5">Type</th>
                  <th className="px-3 py-2.5 text-right">Amount</th>
                  {!autoRouteByDate && <th className="px-3 py-2.5">Line Item</th>}
                </tr>
              </thead>
              <tbody className="divide-y divide-[#E7E5E4]">
                {visibleRows.map((r) => {
                  const choices = r.kind === "income" ? incomeLines : expenseLines;
                  return (
                    <tr key={r.row_number} className="hover:bg-[#FAF9F6]/50">
                      <td className="figures px-3 py-2 text-[#64748B]">{r.row_number}</td>
                      <td className="px-3 py-2">
                        {r.error ? (
                          <span className="inline-flex items-center gap-1 rounded-full bg-[#FEF2F2] px-2 py-0.5 font-medium text-[#B91C1C]">
                            <AlertCircle className="h-3 w-3" /> {r.error}
                          </span>
                        ) : r.is_duplicate ? (
                          <span className="inline-flex items-center gap-1 rounded-full bg-[#FFF7ED] px-2 py-0.5 font-medium text-[#C2410C]">
                            <CopyCheck className="h-3 w-3" /> Duplicate
                          </span>
                        ) : (
                          <span className="inline-flex items-center gap-1 rounded-full bg-[#F0FDFA] px-2 py-0.5 font-medium text-[#0F766E]">
                            <CheckCircle2 className="h-3 w-3" /> Valid
                          </span>
                        )}
                      </td>
                      <td className="figures px-3 py-2 text-[#1E293B]">{r.occurred_on ?? "—"}</td>
                      <td className="max-w-[220px] truncate px-3 py-2 font-medium text-[#1E293B]">
                        {r.merchant ?? "—"}
                      </td>
                      <td className="px-3 py-2 capitalize">{r.kind ?? "—"}</td>
                      <td className="figures px-3 py-2 text-right font-semibold">
                        {r.total_cents !== null ? formatCents(r.total_cents) : "—"}
                      </td>
                      {!autoRouteByDate && (
                        <td className="px-3 py-2">
                          {!r.error && (
                            <select
                              value={rowLineOverrides[r.row_number] ?? ""}
                              onChange={(e) =>
                                setRowLineOverrides((prev) => ({
                                  ...prev,
                                  [r.row_number]: e.target.value,
                                }))
                              }
                              className="rounded border border-[#E7E5E4] bg-white px-2 py-1 text-xs"
                            >
                              <option value="">(Use default)</option>
                              {choices.map((li) => (
                                <option key={li.id} value={li.id}>
                                  {li.groupName} — {li.name}
                                </option>
                              ))}
                            </select>
                          )}
                        </td>
                      )}
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          {preview.rows.length > PREVIEW_TABLE_LIMIT && (
            <p className="text-xs text-[#64748B]">
              Showing first {PREVIEW_TABLE_LIMIT} of {preview.rows.length.toLocaleString()} rows for fast
              preview — all {preview.valid_count.toLocaleString()} valid rows will be imported when you
              commit.
            </p>
          )}

          <div className="flex justify-end">
            <button
              type="button"
              disabled={busy || preview.valid_count === 0}
              onClick={() => void runCommit()}
              className="rounded-lg bg-[#0F766E] px-5 py-2.5 text-sm font-medium text-white hover:bg-[#115E59] disabled:opacity-40"
            >
              {busy
                ? "Importing…"
                : autoRouteByDate
                  ? `Import All ${preview.valid_count.toLocaleString()} Valid Row(s)`
                  : `Commit ${preview.valid_count.toLocaleString()} Row(s)`}
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
