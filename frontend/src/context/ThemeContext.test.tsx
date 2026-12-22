// @vitest-environment jsdom
import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ThemeProvider, useTheme } from "./ThemeContext";
import { THEME_STORAGE_KEY } from "../lib/theme";

(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

type Listener = (e: { matches: boolean }) => void;

/** Minimal controllable matchMedia stub. */
function installMatchMedia(initialDark: boolean, legacy = false) {
  const listeners = new Set<Listener>();
  const mql = {
    matches: initialDark,
    media: "(prefers-color-scheme: dark)",
    ...(legacy
      ? {
          addListener: (cb: Listener) => listeners.add(cb),
          removeListener: (cb: Listener) => listeners.delete(cb),
        }
      : {
          addEventListener: (_: string, cb: Listener) => listeners.add(cb),
          removeEventListener: (_: string, cb: Listener) => listeners.delete(cb),
        }),
  };
  window.matchMedia = vi.fn(() => mql) as unknown as typeof window.matchMedia;
  return {
    setDark(dark: boolean) {
      mql.matches = dark;
      listeners.forEach((cb) => cb({ matches: dark }));
    },
    listenerCount: () => listeners.size,
  };
}

let container: HTMLDivElement;
let root: Root;
let latest: ReturnType<typeof useTheme> | null = null;

function Probe() {
  latest = useTheme();
  return null;
}

function mount() {
  container = document.createElement("div");
  document.body.appendChild(container);
  root = createRoot(container);
  act(() => {
    root.render(
      <ThemeProvider>
        <Probe />
      </ThemeProvider>
    );
  });
}

const isDark = () => document.documentElement.classList.contains("dark");

beforeEach(() => {
  localStorage.clear();
  document.documentElement.classList.remove("dark");
  latest = null;
});

afterEach(() => {
  act(() => root?.unmount());
  container?.remove();
});

describe("ThemeProvider", () => {
  it("defaults to 'system' and resolves to dark when the device prefers dark", () => {
    installMatchMedia(true);
    mount();
    expect(latest!.theme).toBe("system");
    expect(latest!.resolvedTheme).toBe("dark");
    expect(isDark()).toBe(true);
  });

  it("defaults to 'system' and resolves to light when the device prefers light", () => {
    installMatchMedia(false);
    mount();
    expect(latest!.theme).toBe("system");
    expect(latest!.resolvedTheme).toBe("light");
    expect(isDark()).toBe(false);
  });

  it("follows live system preference changes while in 'system' mode", () => {
    const mm = installMatchMedia(false);
    mount();
    act(() => mm.setDark(true));
    expect(latest!.resolvedTheme).toBe("dark");
    expect(isDark()).toBe(true);
    act(() => mm.setDark(false));
    expect(latest!.resolvedTheme).toBe("light");
    expect(isDark()).toBe(false);
  });

  it("supports legacy MediaQueryList listeners (older Safari)", () => {
    const mm = installMatchMedia(false, true);
    mount();
    act(() => mm.setDark(true));
    expect(latest!.resolvedTheme).toBe("dark");
    expect(isDark()).toBe(true);
  });

  it("explicit 'dark' overrides a light system preference and is persisted", () => {
    const mm = installMatchMedia(false);
    mount();
    act(() => latest!.setTheme("dark"));
    expect(latest!.theme).toBe("dark");
    expect(latest!.resolvedTheme).toBe("dark");
    expect(isDark()).toBe(true);
    expect(localStorage.getItem(THEME_STORAGE_KEY)).toBe("dark");
    // System changes are ignored while an explicit choice is set.
    act(() => mm.setDark(false));
    expect(isDark()).toBe(true);
  });

  it("explicit 'light' overrides a dark system preference and is persisted", () => {
    const mm = installMatchMedia(true);
    mount();
    act(() => latest!.setTheme("light"));
    expect(latest!.resolvedTheme).toBe("light");
    expect(isDark()).toBe(false);
    expect(localStorage.getItem(THEME_STORAGE_KEY)).toBe("light");
    act(() => mm.setDark(true));
    expect(latest!.resolvedTheme).toBe("light");
    expect(isDark()).toBe(false);
  });

  it("restores a saved 'dark' preference on mount", () => {
    installMatchMedia(false);
    localStorage.setItem(THEME_STORAGE_KEY, "dark");
    mount();
    expect(latest!.theme).toBe("dark");
    expect(latest!.resolvedTheme).toBe("dark");
    expect(isDark()).toBe(true);
  });

  it("restores a saved 'light' preference on mount even when the device prefers dark", () => {
    installMatchMedia(true);
    localStorage.setItem(THEME_STORAGE_KEY, "light");
    mount();
    expect(latest!.theme).toBe("light");
    expect(isDark()).toBe(false);
  });

  it("ignores invalid stored values and falls back to 'system'", () => {
    installMatchMedia(true);
    localStorage.setItem(THEME_STORAGE_KEY, "neon");
    mount();
    expect(latest!.theme).toBe("system");
    expect(isDark()).toBe(true);
  });

  it("returns to following the device when switched back to 'system'", () => {
    installMatchMedia(true);
    localStorage.setItem(THEME_STORAGE_KEY, "light");
    mount();
    expect(isDark()).toBe(false);
    act(() => latest!.setTheme("system"));
    expect(latest!.resolvedTheme).toBe("dark");
    expect(isDark()).toBe(true);
    expect(localStorage.getItem(THEME_STORAGE_KEY)).toBe("system");
  });

  it("still works when localStorage throws", () => {
    installMatchMedia(false);
    const spy = vi.spyOn(Storage.prototype, "getItem").mockImplementation(() => {
      throw new Error("blocked");
    });
    const spy2 = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("blocked");
    });
    try {
      mount();
      expect(latest!.theme).toBe("system");
      act(() => latest!.setTheme("dark"));
      expect(isDark()).toBe(true);
    } finally {
      spy.mockRestore();
      spy2.mockRestore();
    }
  });
});
