import { useEffect, useRef, useState } from "react";
import { Check, ClipboardCopy, Download, FileJson, FileSpreadsheet, FileText, Sparkles } from "lucide-react";
import { useToast } from "../context/ToastContext";
import { api, ApiError, copyText, saveBlob, type ExportFile, type ExportScope } from "../lib/api";

const RANGES: { value: ExportScope; label: string }[] = [
  { value: "month", label: "This Month" },
  { value: "last_3_months", label: "Last 3 Months" },
  { value: "last_6_months", label: "Last 6 Months" },
  { value: "last_12_months", label: "Last 12 Months" },
  { value: "all", label: "All Budgets" },
];

const REDACT_NAMES_KEY = "tallyzero_ai_redact_names";

function loadRedactNames(): string {
  try {
    return window.localStorage.getItem(REDACT_NAMES_KEY) ?? "";
  } catch {
    return "";
  }
}

type Action = "ai_md" | "copy" | "ai_json" | "tx_csv" | "budget_csv";

/**
 * Export & AI Context card. "This Month" uses the month currently shown on the Reports page;
 * the multi-month ranges end at that month as well.
 */
export function ExportCard({ year, month }: { year: number; month: number }) {
  const [scope, setScope] = useState<ExportScope>("last_3_months");
  const [redactNames, setRedactNames] = useState<string>(loadRedactNames);
  const [busy, setBusy] = useState<Action | null>(null);
  const [copied, setCopied] = useState(false);
  const copiedTimer = useRef<number | null>(null);
  const { pushToast } = useToast();

  useEffect(() => () => {
    if (copiedTimer.current !== null) window.clearTimeout(copiedTimer.current);
  }, []);

  function updateRedactNames(value: string) {
    setRedactNames(value);
    try {
      window.localStorage.setItem(REDACT_NAMES_KEY, value);
    } catch {
      // Ignore storage quota / privacy mode errors
    }
  }

  const anchor = scope === "all" ? {} : { year, month };

  async function fetchFor(action: Action): Promise<ExportFile> {
    switch (action) {
      case "tx_csv":
        return api.exportTransactionsCsv(scope, anchor.year, anchor.month);
      case "budget_csv":
        return api.exportBudgetCsv(scope, anchor.year, anchor.month);
      case "ai_json":
        return api.exportAiContext(scope, "json", anchor.year, anchor.month, redactNames);
      default:
        return api.exportAiContext(scope, "markdown", anchor.year, anchor.month, redactNames);
    }
  }

  async function run(action: Action) {
    if (busy) return;
    setBusy(action);
    try {
      const file = await fetchFor(action);
      if (action === "copy") {
        await copyText(file.text);
        setCopied(true);
        if (copiedTimer.current !== null) window.clearTimeout(copiedTimer.current);
        copiedTimer.current = window.setTimeout(() => setCopied(false), 2500);
        pushToast("success", "Copied!", "Budget context for AI is on your clipboard.");
      } else {
        saveBlob(file.blob, file.filename);
        pushToast("success", "Export ready", file.filename);
      }
    } catch (err) {
      const msg =
        err instanceof ApiError
          ? err.detail
          : action === "copy"
            ? "Could not copy to the clipboard. Try downloading the file instead."
            : "Could not create the export.";
      pushToast("error", action === "copy" ? "Copy failed" : "Export failed", msg);
    } finally {
      setBusy(null);
    }
  }

  const secondary =
    "inline-flex items-center justify-center gap-2 rounded-lg border border-[#E7E5E4] bg-white px-3.5 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6] disabled:cursor-not-allowed disabled:opacity-60";

  return (
    <section
      className="rounded-2xl border border-[#E7E5E4] bg-white p-6 shadow-sm"
      aria-labelledby="export-card-title"
    >
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <h2 id="export-card-title" className="flex items-center gap-2 font-serif text-lg font-semibold text-[#1E293B]">
            <Sparkles className="h-4 w-4 text-[#0F766E]" aria-hidden="true" />
            Export &amp; AI Context
          </h2>
          <p className="mt-0.5 text-xs text-[#64748B]">
            Download your budget data as spreadsheets, or as a context file you can give an AI assistant.
          </p>
        </div>
      </div>

      <fieldset className="mt-4">
        <legend className="text-xs font-semibold uppercase tracking-wide text-[#64748B]">Range</legend>
        <div
          className="mt-2 flex flex-wrap gap-1 rounded-lg border border-[#E7E5E4] bg-[#FAF9F6] p-1 text-xs font-medium"
          role="radiogroup"
          aria-label="Export range"
        >
          {RANGES.map((r) => (
            <button
              key={r.value}
              type="button"
              role="radio"
              aria-checked={scope === r.value}
              onClick={() => setScope(r.value)}
              className={
                "rounded-md px-3 py-1.5 " +
                (scope === r.value ? "bg-[#1E293B] text-white" : "text-[#64748B] hover:text-[#1E293B]")
              }
            >
              {r.label}
            </button>
          ))}
        </div>
      </fieldset>

      <div className="mt-4">
        <label htmlFor="ai-redact-names" className="block text-xs font-semibold uppercase tracking-wide text-[#64748B]">
          Extra names to redact (optional)
        </label>
        <input
          id="ai-redact-names"
          type="text"
          maxLength={500}
          value={redactNames}
          onChange={(e) => updateRedactNames(e.target.value)}
          placeholder="Spouse name, family names — comma-separated"
          className="mt-1.5 w-full rounded-lg border border-[#E7E5E4] bg-[#FAF9F6]/60 px-3 py-2 text-xs text-[#1E293B] placeholder:text-[#94A3B8] focus:border-[#1E293B] focus:bg-white focus:outline-none"
        />
        <p className="mt-1 text-[11px] text-[#64748B]">
          Applied to AI exports only (never modifies your ledger or CSV backups). Your account name is already
          scrubbed automatically.
        </p>
      </div>

      <div className="mt-4 grid grid-cols-1 gap-2 sm:grid-cols-2 lg:grid-cols-3">
        <button
          type="button"
          onClick={() => run("ai_md")}
          disabled={busy !== null}
          className="inline-flex items-center justify-center gap-2 rounded-lg bg-[#1E293B] px-3.5 py-2 text-sm font-medium text-white hover:bg-[#334155] disabled:cursor-not-allowed disabled:opacity-60"
        >
          <FileText className="h-4 w-4" aria-hidden="true" />
          {busy === "ai_md" ? "Preparing…" : "Download AI Context (.md)"}
        </button>
        <button type="button" onClick={() => run("copy")} disabled={busy !== null} className={secondary} aria-live="polite">
          {copied ? (
            <Check className="h-4 w-4 text-[#0F766E]" aria-hidden="true" />
          ) : (
            <ClipboardCopy className="h-4 w-4" aria-hidden="true" />
          )}
          {copied ? "Copied!" : busy === "copy" ? "Copying…" : "Copy for AI"}
        </button>
        <button type="button" onClick={() => run("ai_json")} disabled={busy !== null} className={secondary}>
          <FileJson className="h-4 w-4" aria-hidden="true" />
          {busy === "ai_json" ? "Preparing…" : "Download AI JSON (.json)"}
        </button>
        <button type="button" onClick={() => run("tx_csv")} disabled={busy !== null} className={secondary}>
          <FileSpreadsheet className="h-4 w-4" aria-hidden="true" />
          {busy === "tx_csv" ? "Preparing…" : "Download Transactions CSV"}
        </button>
        <button type="button" onClick={() => run("budget_csv")} disabled={busy !== null} className={secondary}>
          <Download className="h-4 w-4" aria-hidden="true" />
          {busy === "budget_csv" ? "Preparing…" : "Download Budget CSV"}
        </button>
      </div>

      <p className="mt-4 text-xs leading-relaxed text-[#64748B]">
        The AI context file explains how TallyZero&apos;s zero-based math works and includes monthly summaries
        (Left to Budget and Checking Balance), category and line-item planned vs. actual amounts, recurring
        bills, sinking funds, spending highlights and the full transaction ledger with split details. It never
        contains passwords, two-factor secrets, recovery codes or bank-sync tokens, and automatically scrubs
        ACH trace numbers, account/card numbers and personal names. The CSV files open in any spreadsheet app;
        the transactions CSV has one row per split.
      </p>
    </section>
  );
}
