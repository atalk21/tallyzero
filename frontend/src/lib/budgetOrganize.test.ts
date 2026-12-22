// @vitest-environment jsdom
import { describe, expect, it } from "vitest";
import {
  compatibleGroups,
  isGroupCollapsed,
  loadCollapsedGroupNames,
  moveInList,
  saveCollapsedGroupNames,
  withGroupCollapsed,
} from "./budgetOrganize";
import type { GroupOut } from "./types";

const g = (id: string, kind: GroupOut["kind"]): GroupOut =>
  ({ id, name: id, kind, line_items: [] }) as unknown as GroupOut;

describe("budget organization helpers", () => {
  it("moves items up and down and refuses out-of-range moves", () => {
    expect(moveInList(["a", "b", "c"], 1, -1)).toEqual(["b", "a", "c"]);
    expect(moveInList(["a", "b", "c"], 1, 1)).toEqual(["a", "c", "b"]);
    expect(moveInList(["a", "b", "c"], 0, -1)).toBeNull();
    expect(moveInList(["a", "b", "c"], 2, 1)).toBeNull();
  });

  it("only offers compatible target groups", () => {
    const groups = [g("income", "income"), g("housing", "expense"), g("funds", "savings")];
    expect(compatibleGroups(groups, { kind: "income" }).map((x) => x.id)).toEqual(["income"]);
    expect(compatibleGroups(groups, { kind: "expense" }).map((x) => x.id)).toEqual(["housing", "funds"]);
    expect(compatibleGroups(groups, { kind: "savings" }).map((x) => x.id)).toEqual(["housing", "funds"]);
  });

  it("remembers collapsed groups by name, ignoring case", () => {
    let names = withGroupCollapsed(new Set<string>(), "Transfers", true);
    expect(isGroupCollapsed(names, "transfers ")).toBe(true);
    saveCollapsedGroupNames(names);
    names = loadCollapsedGroupNames();
    expect(isGroupCollapsed(names, "Transfers")).toBe(true);
    names = withGroupCollapsed(names, "TRANSFERS", false);
    expect(isGroupCollapsed(names, "Transfers")).toBe(false);
  });
});
