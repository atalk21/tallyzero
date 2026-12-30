import { useEffect, useRef, useState } from "react";
import { Calendar, ChevronDown, ChevronsDownUp, ChevronsUpDown, Copy, Eraser, MoreHorizontal, Trash2 } from "lucide-react";

interface BudgetActionsMenuProps {
  onPeriodStartDate?: () => void;
  onZeroPlanned: () => void;
  onOverwriteFromMonth: () => void;
  onResetMonth: () => void;
  onCollapseAllGroups?: () => void;
  onExpandAllGroups?: () => void;
}

/** Dropdown of month-level budget actions on the Budget page. */
export function BudgetActionsMenu({
  onPeriodStartDate,
  onZeroPlanned,
  onOverwriteFromMonth,
  onResetMonth,
  onCollapseAllGroups,
  onExpandAllGroups,
}: BudgetActionsMenuProps) {
  const [open, setOpen] = useState(false);
  const rootRef = useRef<HTMLDivElement>(null);
  const buttonRef = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    if (!open) return;
    const onPointer = (e: MouseEvent | TouchEvent) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) setOpen(false);
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setOpen(false);
        buttonRef.current?.focus();
      }
    };
    document.addEventListener("mousedown", onPointer);
    document.addEventListener("touchstart", onPointer);
    document.addEventListener("keydown", onKey);
    return () => {
      document.removeEventListener("mousedown", onPointer);
      document.removeEventListener("touchstart", onPointer);
      document.removeEventListener("keydown", onKey);
    };
  }, [open]);

  const choose = (fn: () => void) => {
    setOpen(false);
    fn();
  };

  const itemClass =
    "flex w-full items-center gap-2.5 px-3.5 py-2.5 text-left text-sm text-[#1E293B] hover:bg-[#FAF9F6] focus:bg-[#FAF9F6] focus:outline-none";

  return (
    <div ref={rootRef} className="relative">
      <button
        ref={buttonRef}
        type="button"
        aria-haspopup="menu"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
        className="inline-flex items-center gap-1.5 rounded-lg border border-[#E7E5E4] bg-white px-3.5 py-2 text-sm font-medium text-[#1E293B] hover:bg-[#FAF9F6]"
      >
        <MoreHorizontal className="h-4 w-4" />
        Budget Actions
        <ChevronDown className="h-3.5 w-3.5" />
      </button>
      {open && (
        <div
          role="menu"
          aria-label="Budget actions"
          className="absolute left-0 sm:left-auto sm:right-0 z-30 mt-2 w-64 max-w-[calc(100vw-2rem)] overflow-hidden rounded-xl border border-[#E7E5E4] bg-white py-1 shadow-lg"
        >
          {onPeriodStartDate && (
            <button type="button" role="menuitem" className={itemClass} onClick={() => choose(onPeriodStartDate)}>
              <Calendar className="h-4 w-4 text-[#64748B]" />
              Budget start date…
            </button>
          )}
          <button type="button" role="menuitem" className={itemClass} onClick={() => choose(onZeroPlanned)}>
            <Eraser className="h-4 w-4 text-[#64748B]" />
            Zero out planned amounts
          </button>
          <button type="button" role="menuitem" className={itemClass} onClick={() => choose(onOverwriteFromMonth)}>
            <Copy className="h-4 w-4 text-[#64748B]" />
            Overwrite from another month…
          </button>
          {onCollapseAllGroups && onExpandAllGroups && (
            <>
              <div className="my-1 border-t border-[#E7E5E4]" />
              <button type="button" role="menuitem" className={itemClass} onClick={() => choose(onCollapseAllGroups)}>
                <ChevronsDownUp className="h-4 w-4 text-[#64748B]" />
                Collapse all groups
              </button>
              <button type="button" role="menuitem" className={itemClass} onClick={() => choose(onExpandAllGroups)}>
                <ChevronsUpDown className="h-4 w-4 text-[#64748B]" />
                Expand all groups
              </button>
            </>
          )}
          <div className="my-1 border-t border-[#E7E5E4]" />
          <button
            type="button"
            role="menuitem"
            className={`${itemClass} !text-[#B91C1C]`}
            onClick={() => choose(onResetMonth)}
          >
            <Trash2 className="h-4 w-4" />
            Reset / delete this month…
          </button>
        </div>
      )}
    </div>
  );
}
