import { useMemo, useState, type FormEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Sparkles, Trash2 } from "lucide-react";
import { Modal } from "./Modal";
import { LineItemSelect } from "./LineItemSelect";
import { api } from "../lib/api";
import { useToast } from "../context/ToastContext";
import type { BudgetDetail, MerchantRuleMatchType } from "../lib/types";

interface MerchantRulesModalProps {
  open: boolean;
  onClose: () => void;
  budget: BudgetDetail | null;
}

export function MerchantRulesModal({ open, onClose, budget }: MerchantRulesModalProps) {
  const queryClient = useQueryClient();
  const { pushToast } = useToast();

  const [pattern, setPattern] = useState("");
  const [matchType, setMatchType] = useState<MerchantRuleMatchType>("contains");
  const [selectedLineId, setSelectedLineId] = useState("");
  const [applyExisting, setApplyExisting] = useState(true);
  const [saving, setSaving] = useState(false);

  const rulesQuery = useQuery({
    queryKey: ["merchant-rules"],
    queryFn: () => api.listMerchantRules(),
    enabled: open,
  });

  const lineMetaById = useMemo(() => {
    const map = new Map<string, { groupName: string; lineName: string }>();
    for (const g of budget?.groups ?? []) {
      for (const li of g.line_items) {
        if (!li.archived_at) {
          map.set(li.id, { groupName: g.name, lineName: li.name });
        }
      }
    }
    return map;
  }, [budget]);

  const handleAdd = async (e: FormEvent) => {
    e.preventDefault();
    const trimmed = pattern.trim();
    const meta = lineMetaById.get(selectedLineId);
    if (!trimmed || !meta) return;
    setSaving(true);
    try {
      const res = await api.upsertMerchantRule({
        merchant_pattern: trimmed,
        match_type: matchType,
        category_group_name: meta.groupName,
        line_item_name: meta.lineName,
        apply_to_existing_uncategorized: applyExisting,
      });
      setPattern("");
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["merchant-rules"] }),
        queryClient.invalidateQueries({ queryKey: ["transactions"] }),
        queryClient.invalidateQueries({ queryKey: ["budget"] }),
      ]);
      const applied = res.applied_count ?? 0;
      pushToast(
        "success",
        "Merchant rule saved",
        applied > 0
          ? `Also categorized ${applied} existing uncategorized transaction${applied === 1 ? "" : "s"}.`
          : undefined
      );
    } catch (err) {
      pushToast("error", "Could not save rule", err instanceof Error ? err.message : undefined);
    } finally {
      setSaving(false);
    }
  };

  const handleDelete = async (ruleId: string) => {
    try {
      await api.deleteMerchantRule(ruleId);
      await queryClient.invalidateQueries({ queryKey: ["merchant-rules"] });
      pushToast("info", "Merchant rule removed");
    } catch (err) {
      pushToast("error", "Could not delete rule", err instanceof Error ? err.message : undefined);
    }
  };

  const rules = rulesQuery.data ?? [];

  return (
    <Modal open={open} onClose={onClose} title="Auto-Categorize Merchant Rules" maxWidth="max-w-2xl">
      <div className="space-y-5">
        <p className="text-xs text-[#64748B]">
          Automatically assign future bank sync, CSV import, and new transactions from a merchant to
          the matching line item in that month&apos;s budget.
        </p>

        {/* Add / Update Rule Form */}
        <form
          onSubmit={handleAdd}
          className="space-y-3 rounded-xl border border-[#E7E5E4] bg-[#FAF9F6] p-4"
        >
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-12">
            <div className="sm:col-span-5">
              <label className="mb-1 block text-xs font-medium uppercase tracking-wider text-[#64748B]">
                Merchant Pattern
              </label>
              <input
                type="text"
                required
                maxLength={200}
                placeholder="e.g. Trader Joe's, Netflix"
                value={pattern}
                onChange={(e) => setPattern(e.target.value)}
                className="w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B] focus:border-[#1E293B] focus:outline-none"
              />
            </div>

            <div className="sm:col-span-3">
              <label className="mb-1 block text-xs font-medium uppercase tracking-wider text-[#64748B]">
                Match Type
              </label>
              <select
                value={matchType}
                onChange={(e) => setMatchType(e.target.value as MerchantRuleMatchType)}
                className="w-full rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-sm text-[#1E293B]"
              >
                <option value="contains">Contains</option>
                <option value="exact">Exact match</option>
              </select>
            </div>

            <div className="sm:col-span-4">
              <label className="mb-1 block text-xs font-medium uppercase tracking-wider text-[#64748B]">
                Line Item
              </label>
              <LineItemSelect
                groups={budget?.groups ?? []}
                value={selectedLineId}
                onChange={setSelectedLineId}
                disabled={!budget}
                placeholder="Pick line item…"
                aria-label="Rule target line item"
              />
            </div>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-3">
            <label className="flex items-center gap-2 text-xs text-[#1E293B]">
              <input
                type="checkbox"
                checked={applyExisting}
                onChange={(e) => setApplyExisting(e.target.checked)}
                className="h-4 w-4 rounded border-[#CBD5E1] text-[#0F766E]"
              />
              Apply immediately to existing uncategorized transactions
            </label>

            <button
              type="submit"
              disabled={saving || !pattern.trim() || !selectedLineId}
              className="inline-flex items-center gap-1.5 rounded-lg bg-[#1E293B] px-3.5 py-2 text-xs font-medium text-white hover:bg-[#334155] disabled:opacity-50"
            >
              <Plus className="h-3.5 w-3.5" />
              {saving ? "Saving…" : "Save Rule"}
            </button>
          </div>
        </form>

        {/* Existing Rules List */}
        <div>
          <h3 className="mb-2 text-xs font-semibold uppercase tracking-wider text-[#64748B]">
            Active Rules ({rules.length})
          </h3>
          {rulesQuery.isLoading ? (
            <p className="py-6 text-center text-sm text-[#64748B]">Loading rules…</p>
          ) : rules.length === 0 ? (
            <div className="rounded-xl border border-dashed border-[#CBD5E1] px-4 py-8 text-center text-sm text-[#64748B]">
              <Sparkles className="mx-auto mb-2 h-5 w-5 text-[#64748B]" />
              No merchant rules yet. Add one above or check &quot;Always categorize future…&quot; when
              editing any transaction.
            </div>
          ) : (
            <ul className="divide-y divide-[#E7E5E4] overflow-hidden rounded-xl border border-[#E7E5E4] bg-white">
              {rules.map((r) => (
                <li key={r.id} className="flex items-center justify-between gap-3 px-4 py-2.5 text-sm">
                  <div className="min-w-0">
                    <div className="flex items-center gap-2">
                      <span className="truncate font-medium text-[#1E293B]">{r.merchant_pattern}</span>
                      <span className="rounded-full bg-[#FAF9F6] px-2 py-0.5 text-[10px] font-medium uppercase tracking-wide text-[#64748B]">
                        {r.match_type}
                      </span>
                    </div>
                    <p className="text-xs text-[#64748B]">
                      → {r.category_group_name} · <span className="font-medium text-[#1E293B]">{r.line_item_name}</span>
                    </p>
                  </div>
                  <button
                    type="button"
                    onClick={() => handleDelete(r.id)}
                    aria-label={`Delete rule ${r.merchant_pattern}`}
                    className="rounded p-1.5 text-[#64748B] hover:bg-[#FEF2F2] hover:text-[#B91C1C]"
                  >
                    <Trash2 className="h-4 w-4" />
                  </button>
                </li>
              ))}
            </ul>
          )}
        </div>
      </div>
    </Modal>
  );
}
