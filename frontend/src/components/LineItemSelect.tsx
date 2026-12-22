import React, { useEffect, useMemo, useRef, useState } from "react";
import { Check, ChevronDown, Search, X } from "lucide-react";
import type { GroupKind, GroupOut, LineItemOut } from "../lib/types";

export interface LineItemSelectProps {
  groups: GroupOut[];
  value: string;
  onChange: (lineItemId: string) => void;
  allowedKinds?: GroupKind[];
  includeAllOption?: boolean;
  allLabel?: string;
  /** Keep a specific archived line item visible when editing an existing transaction on it. */
  includeArchivedId?: string;
  placeholder?: string;
  disabled?: boolean;
  className?: string;
  "aria-label"?: string;
}

interface FlatOption {
  id: string;
  name: string;
  groupName: string;
  archived: boolean;
}

export function LineItemSelect({
  groups,
  value,
  onChange,
  allowedKinds,
  includeAllOption = false,
  allLabel = "All Line Items",
  includeArchivedId,
  placeholder = "Select line item…",
  disabled = false,
  className = "",
  "aria-label": ariaLabel = "Line item",
}: LineItemSelectProps) {
  const [open, setOpen] = useState(false);
  const [search, setSearch] = useState("");
  const [highlightIdx, setHighlightIdx] = useState(0);
  const containerRef = useRef<HTMLDivElement>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);

  const filteredGroups = useMemo(() => {
    const q = search.trim().toLowerCase();
    const out: Array<{ group: GroupOut; items: LineItemOut[] }> = [];
    for (const g of groups) {
      if (allowedKinds && !allowedKinds.includes(g.kind)) continue;
      const gMatches = !q || g.name.toLowerCase().includes(q);
      const items = g.line_items.filter((li) => {
        if (li.archived_at && li.id !== includeArchivedId) return false;
        if (!q) return true;
        return gMatches || li.name.toLowerCase().includes(q);
      });
      if (items.length > 0) {
        out.push({ group: g, items });
      }
    }
    return out;
  }, [groups, allowedKinds, includeArchivedId, search]);

  const flatOptions = useMemo<FlatOption[]>(() => {
    const list: FlatOption[] = [];
    if (includeAllOption && !search.trim()) {
      list.push({ id: "", name: allLabel, groupName: "", archived: false });
    }
    for (const { group, items } of filteredGroups) {
      for (const li of items) {
        list.push({
          id: li.id,
          name: li.name,
          groupName: group.name,
          archived: Boolean(li.archived_at),
        });
      }
    }
    return list;
  }, [filteredGroups, includeAllOption, allLabel, search]);

  const selectedLabel = useMemo(() => {
    if (!value) return includeAllOption ? allLabel : placeholder;
    for (const g of groups) {
      const li = g.line_items.find((x) => x.id === value);
      if (li) return `${g.name} · ${li.name}`;
    }
    return placeholder;
  }, [groups, value, includeAllOption, allLabel, placeholder]);

  useEffect(() => {
    if (!open) return;
    setHighlightIdx(0);
    const raf = requestAnimationFrame(() => searchInputRef.current?.focus());
    return () => cancelAnimationFrame(raf);
  }, [open]);

  useEffect(() => {
    setHighlightIdx(0);
  }, [search]);

  useEffect(() => {
    if (!open) return;
    const onDocMouseDown = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false);
        setSearch("");
      }
    };
    document.addEventListener("mousedown", onDocMouseDown);
    return () => document.removeEventListener("mousedown", onDocMouseDown);
  }, [open]);

  const selectOption = (id: string) => {
    onChange(id);
    setOpen(false);
    setSearch("");
  };

  const handleKeyDown = (e: React.KeyboardEvent) => {
    if (e.key === "Escape") {
      e.preventDefault();
      setOpen(false);
      setSearch("");
      return;
    }
    if (e.key === "ArrowDown") {
      e.preventDefault();
      setHighlightIdx((i) => (flatOptions.length > 0 ? (i + 1) % flatOptions.length : 0));
      return;
    }
    if (e.key === "ArrowUp") {
      e.preventDefault();
      setHighlightIdx((i) =>
        flatOptions.length > 0 ? (i - 1 + flatOptions.length) % flatOptions.length : 0
      );
      return;
    }
    if (e.key === "Enter") {
      e.preventDefault();
      const opt = flatOptions[highlightIdx];
      if (opt) selectOption(opt.id);
    }
  };

  let runningIndex = includeAllOption && !search.trim() ? 1 : 0;

  return (
    <div ref={containerRef} className={`relative ${className}`}>
      <button
        type="button"
        disabled={disabled}
        aria-label={ariaLabel}
        aria-haspopup="listbox"
        aria-expanded={open}
        onClick={() => !disabled && setOpen((o) => !o)}
        className="flex w-full items-center justify-between gap-2 rounded-lg border border-[#E7E5E4] bg-white px-3 py-2 text-left text-sm text-[#1E293B] hover:border-[#CBD5E1] focus:border-[#1E293B] focus:outline-none disabled:opacity-50"
      >
        <span className={`truncate ${!value && !includeAllOption ? "text-[#64748B]" : ""}`}>
          {selectedLabel}
        </span>
        <ChevronDown className="h-4 w-4 shrink-0 text-[#64748B]" />
      </button>

      {open && (
        <div
          role="listbox"
          aria-label={ariaLabel}
          onKeyDown={handleKeyDown}
          className="absolute left-0 right-0 z-50 mt-1 overflow-hidden rounded-xl border border-[#E7E5E4] bg-white shadow-lg"
        >
          <div className="flex items-center gap-1.5 border-b border-[#E7E5E4] bg-[#FAF9F6] px-2.5 py-2">
            <Search className="h-3.5 w-3.5 shrink-0 text-[#64748B]" />
            <input
              ref={searchInputRef}
              type="text"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              placeholder="Filter line items…"
              aria-label="Filter line items"
              className="w-full bg-transparent text-xs text-[#1E293B] placeholder:text-[#64748B] focus:outline-none"
            />
            {search && (
              <button
                type="button"
                onClick={() => setSearch("")}
                aria-label="Clear filter"
                className="rounded p-0.5 text-[#64748B] hover:text-[#1E293B]"
              >
                <X className="h-3 w-3" />
              </button>
            )}
          </div>

          <div className="max-h-60 overflow-y-auto py-1">
            {includeAllOption && !search.trim() && (
              <button
                type="button"
                role="option"
                aria-selected={value === ""}
                onClick={() => selectOption("")}
                onMouseEnter={() => setHighlightIdx(0)}
                className={`flex w-full items-center justify-between px-3 py-1.5 text-left text-xs ${
                  highlightIdx === 0 ? "bg-[#FAF9F6] font-medium text-[#1E293B]" : "text-[#1E293B]"
                }`}
              >
                <span>{allLabel}</span>
                {value === "" && <Check className="h-3.5 w-3.5 text-[#0F766E]" />}
              </button>
            )}

            {filteredGroups.length === 0 ? (
              <div className="px-3 py-4 text-center text-xs text-[#64748B]">
                No matching line items
              </div>
            ) : (
              filteredGroups.map(({ group, items }) => (
                <div key={group.id}>
                  <div className="px-3 pb-1 pt-2 text-[10px] font-semibold uppercase tracking-wider text-[#64748B]">
                    {group.name}
                  </div>
                  {items.map((li) => {
                    const idx = runningIndex++;
                    const isSelected = value === li.id;
                    const isHighlighted = highlightIdx === idx;
                    return (
                      <button
                        key={li.id}
                        type="button"
                        role="option"
                        aria-selected={isSelected}
                        onClick={() => selectOption(li.id)}
                        onMouseEnter={() => setHighlightIdx(idx)}
                        className={`flex w-full items-center justify-between px-3 py-1.5 text-left text-xs ${
                          isHighlighted ? "bg-[#FAF9F6] font-medium text-[#1E293B]" : "text-[#1E293B]"
                        }`}
                      >
                        <span className="truncate">
                          {li.name}
                          {li.archived_at ? " (Retired)" : ""}
                        </span>
                        {isSelected && <Check className="h-3.5 w-3.5 shrink-0 text-[#0F766E]" />}
                      </button>
                    );
                  })}
                </div>
              ))
            )}
          </div>
        </div>
      )}
    </div>
  );
}
