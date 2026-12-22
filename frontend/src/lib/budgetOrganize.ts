/** Helpers for Budget page organization: collapsible groups and reordering. */
import type { GroupOut } from "./types";

export const COLLAPSED_GROUPS_KEY = "tallyzero_collapsed_groups";

/** Collapsed groups are remembered by name so the choice carries across months and reloads. */
export function groupKey(name: string): string {
  return name.trim().toLowerCase();
}

export function loadCollapsedGroupNames(): Set<string> {
  try {
    const raw = globalThis.localStorage?.getItem(COLLAPSED_GROUPS_KEY);
    if (!raw) return new Set();
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed)) return new Set();
    return new Set(parsed.filter((x): x is string => typeof x === "string").map(groupKey));
  } catch {
    return new Set();
  }
}

export function saveCollapsedGroupNames(names: Set<string>): void {
  try {
    globalThis.localStorage?.setItem(COLLAPSED_GROUPS_KEY, JSON.stringify([...names].sort()));
  } catch {
    // Storage may be unavailable (private mode); collapsing still works for this session.
  }
}

export function isGroupCollapsed(names: Set<string>, groupName: string): boolean {
  return names.has(groupKey(groupName));
}

export function withGroupCollapsed(names: Set<string>, groupName: string, collapsed: boolean): Set<string> {
  const next = new Set(names);
  if (collapsed) next.add(groupKey(groupName));
  else next.delete(groupKey(groupName));
  return next;
}

/** Returns a copy of ids with the item at index moved by delta, or null if the move is out of range. */
export function moveInList(ids: string[], index: number, delta: -1 | 1): string[] | null {
  const target = index + delta;
  if (index < 0 || index >= ids.length || target < 0 || target >= ids.length) return null;
  const next = [...ids];
  [next[index], next[target]] = [next[target], next[index]];
  return next;
}

/** Income groups only exchange items with income groups; expense and savings groups with each other. */
export function compatibleGroups(groups: GroupOut[], from: Pick<GroupOut, "kind">): GroupOut[] {
  return groups.filter((g) => (g.kind === "income") === (from.kind === "income"));
}
