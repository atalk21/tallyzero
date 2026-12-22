// @vitest-environment jsdom
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { LineItemSelect } from "./LineItemSelect";
import type { GroupOut } from "../lib/types";

(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const GROUPS: GroupOut[] = [
  {
    id: "g1",
    budget_id: "b1",
    name: "Housing",
    kind: "expense",
    sort_order: 0,
    version: 1,
    created_at: "",
    updated_at: "",
    planned_cents: 150000,
    actual_cents: 0,
    line_items: [
      {
        id: "li-rent",
        group_id: "g1",
        budget_id: "b1",
        name: "Mortgage",
        planned_cents: 150000,
        actual_cents: 0,
        spent_cents: 0,
        remaining_cents: 150000,
        is_sinking_fund: false,
        sinking_target_cents: null,
        sinking_carryover_cents: 0,
        sinking_available_cents: null,
        due_day: 1,
        recurring_bill_id: null,
        auto_remainder: false,
        archived_at: null,
        sort_order: 0,
        version: 1,
        created_at: "",
        updated_at: "",
      },
      {
        id: "li-retired",
        group_id: "g1",
        budget_id: "b1",
        name: "Old HOA",
        planned_cents: 0,
        actual_cents: 5000,
        spent_cents: 5000,
        remaining_cents: -5000,
        is_sinking_fund: false,
        sinking_target_cents: null,
        sinking_carryover_cents: 0,
        sinking_available_cents: null,
        due_day: null,
        recurring_bill_id: null,
        auto_remainder: false,
        archived_at: "2026-12-10T00:00:00Z",
        sort_order: 1,
        version: 2,
        created_at: "",
        updated_at: "",
      },
    ],
  },
  {
    id: "g2",
    budget_id: "b1",
    name: "Living",
    kind: "expense",
    sort_order: 1,
    version: 1,
    created_at: "",
    updated_at: "",
    planned_cents: 50000,
    actual_cents: 0,
    line_items: [
      {
        id: "li-groc",
        group_id: "g2",
        budget_id: "b1",
        name: "Groceries",
        planned_cents: 50000,
        actual_cents: 0,
        spent_cents: 0,
        remaining_cents: 50000,
        is_sinking_fund: false,
        sinking_target_cents: null,
        sinking_carryover_cents: 0,
        sinking_available_cents: null,
        due_day: null,
        recurring_bill_id: null,
        auto_remainder: false,
        archived_at: null,
        sort_order: 0,
        version: 1,
        created_at: "",
        updated_at: "",
      },
    ],
  },
];

describe("LineItemSelect", () => {
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    container = document.createElement("div");
    document.body.appendChild(container);
    root = createRoot(container);
  });

  afterEach(() => {
    act(() => root.unmount());
    container.remove();
  });

  it("filters options by line item name, excludes archived items, and selects via Enter", () => {
    const onChange = vi.fn();
    act(() => root.render(<LineItemSelect groups={GROUPS} value="" onChange={onChange} />));

    const trigger = container.querySelector('button[aria-haspopup="listbox"]') as HTMLButtonElement;
    act(() => trigger.click());

    expect(container.textContent).not.toContain("Old HOA");
    expect(container.textContent).toContain("Mortgage");
    expect(container.textContent).toContain("Groceries");

    const search = container.querySelector('input[aria-label="Filter line items"]') as HTMLInputElement;
    const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value")?.set;
    act(() => {
      setter?.call(search, "groc");
      search.dispatchEvent(new Event("input", { bubbles: true }));
    });

    expect(container.textContent).not.toContain("Mortgage");
    expect(container.textContent).toContain("Groceries");

    act(() => {
      search.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
    });
    expect(onChange).toHaveBeenCalledWith("li-groc");
  });
});
