// @vitest-environment jsdom
import { act, useState } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { MoneyInput, formatCentsForInput, parsePastedCents } from "./MoneyInput";

(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

describe("MoneyInput helpers", () => {
  it("formats cents cleanly without floats", () => {
    expect(formatCentsForInput(0)).toBe("0.00");
    expect(formatCentsForInput(1)).toBe("0.01");
    expect(formatCentsForInput(1234)).toBe("12.34");
    expect(formatCentsForInput(-4505)).toBe("-45.05");
  });

  it("parses pasted currency strings into integer cents", () => {
    expect(parsePastedCents("$1,200.50")).toBe(120050);
    expect(parsePastedCents("45.50")).toBe(4550);
    expect(parsePastedCents("45")).toBe(4500);
    expect(parsePastedCents("12.3")).toBe(1230);
    expect(parsePastedCents("-12.34", true)).toBe(-1234);
    expect(parsePastedCents("-12.34", false)).toBeNull();
    expect(parsePastedCents("abc")).toBeNull();
  });
});

function ControlledMoney({
  initial = 0,
  clearOnFocus = false,
  onCommit,
  onCancel,
}: {
  initial?: number;
  clearOnFocus?: boolean;
  onCommit?: (c: number) => void;
  onCancel?: () => void;
}) {
  const [cents, setCents] = useState<number | null>(initial);
  return (
    <MoneyInput
      aria-label="amount"
      valueCents={cents}
      onChangeCents={setCents}
      clearOnFocus={clearOnFocus}
      onCommit={onCommit}
      onCancel={onCancel}
    />
  );
}

describe("MoneyInput component", () => {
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

  it("shifts digits right-to-left ATM style and handles backspace", () => {
    act(() => root.render(<ControlledMoney initial={0} />));
    const input = container.querySelector("input") as HTMLInputElement;
    expect(input.value).toBe("0.00");

    for (const key of ["1", "2", "3", "4"]) {
      act(() => {
        input.dispatchEvent(new KeyboardEvent("keydown", { key, bubbles: true, cancelable: true }));
      });
    }
    expect(input.value).toBe("12.34");

    act(() => {
      input.dispatchEvent(new KeyboardEvent("keydown", { key: "Backspace", bubbles: true, cancelable: true }));
    });
    expect(input.value).toBe("1.23");
    act(() => {
      input.dispatchEvent(new KeyboardEvent("keydown", { key: "Backspace", bubbles: true, cancelable: true }));
    });
    expect(input.value).toBe("0.12");
  });

  it("clearOnFocus clears display and reverts on blur without committing when nothing typed", () => {
    const onCommit = vi.fn();
    const onCancel = vi.fn();
    act(() =>
      root.render(
        <ControlledMoney initial={25000} clearOnFocus onCommit={onCommit} onCancel={onCancel} />
      )
    );
    const input = container.querySelector("input") as HTMLInputElement;
    expect(input.value).toBe("250.00");

    act(() => {
      input.focus();
    });
    expect(input.value).toBe("");

    act(() => {
      input.blur();
    });
    expect(input.value).toBe("250.00");
    expect(onCommit).not.toHaveBeenCalled();
    expect(onCancel).toHaveBeenCalledTimes(1);
  });

  it("clearOnFocus starts fresh from 0 when typing digits and commits on Enter", () => {
    const onCommit = vi.fn();
    act(() => root.render(<ControlledMoney initial={25000} clearOnFocus onCommit={onCommit} />));
    const input = container.querySelector("input") as HTMLInputElement;

    act(() => {
      input.focus();
    });
    expect(input.value).toBe("");

    for (const key of ["5", "0", "0", "0"]) {
      act(() => {
        input.dispatchEvent(new KeyboardEvent("keydown", { key, bubbles: true, cancelable: true }));
      });
    }
    expect(input.value).toBe("50.00");

    act(() => {
      input.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
    });
    expect(onCommit).toHaveBeenCalledWith(5000);
  });
});
