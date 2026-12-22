import React, { useEffect, useRef, useState } from "react";

const MAX_ABS_CENTS = 1_000_000_000_000; // $10B ceiling, well within Number.MAX_SAFE_INTEGER

/** Format integer cents as plain decimal string for text inputs (e.g. 1234 -> "12.34"). */
export function formatCentsForInput(cents: number): string {
  const neg = cents < 0;
  const abs = Math.abs(Math.trunc(cents));
  const whole = Math.floor(abs / 100);
  const frac = String(abs % 100).padStart(2, "0");
  return `${neg ? "-" : ""}${whole}.${frac}`;
}

/**
 * Parse a pasted dollar string like "$1,200.50", "45.50", "45", or "-12.3" into integer cents.
 * Returns null if the pasted text is not a valid currency amount.
 */
export function parsePastedCents(raw: string, allowNegative = false): number | null {
  const cleaned = raw.trim().replace(/[$,\s]/g, "");
  if (!cleaned) return null;
  const match = /^(-?)(\d+)(?:\.(\d{0,}))?$/.exec(cleaned);
  if (!match) return null;
  const neg = match[1] === "-";
  if (neg && !allowNegative) return null;
  const whole = parseInt(match[2], 10);
  const fracStr = (match[3] ?? "").slice(0, 2).padEnd(2, "0");
  const frac = parseInt(fracStr || "0", 10);
  const abs = whole * 100 + frac;
  if (!Number.isSafeInteger(abs) || abs > MAX_ABS_CENTS) return null;
  return neg ? -abs : abs;
}

export interface MoneyInputProps {
  valueCents: number | null;
  onChangeCents: (cents: number | null) => void;
  /** When true, focusing clears the display; blurring or pressing Escape without typing reverts. */
  clearOnFocus?: boolean;
  /** Called on Enter or blur when a value should be committed (for inline editors). */
  onCommit?: (cents: number) => void;
  /** Called on Escape, or on blur under clearOnFocus when no new digits were entered. */
  onCancel?: () => void;
  allowNegative?: boolean;
  allowEmpty?: boolean;
  autoFocus?: boolean;
  placeholder?: string;
  className?: string;
  id?: string;
  name?: string;
  "aria-label"?: string;
  disabled?: boolean;
  required?: boolean;
}

/**
 * ATM-style integer-cents currency input.
 * Typing digits shifts right-to-left with automatic 2-decimal placement:
 *   "1" -> 0.01, "12" -> 0.12, "1234" -> 12.34
 * Backspace drops the rightmost digit: 12.34 -> 1.23 -> 0.12 -> 0.01 -> 0.00.
 * Never uses floating-point arithmetic.
 */
export function MoneyInput({
  valueCents,
  onChangeCents,
  clearOnFocus = false,
  onCommit,
  onCancel,
  allowNegative = false,
  allowEmpty = false,
  autoFocus = false,
  placeholder = "0.00",
  className = "",
  id,
  name,
  "aria-label": ariaLabel,
  disabled = false,
  required = false,
}: MoneyInputProps) {
  const inputRef = useRef<HTMLInputElement>(null);
  const [focused, setFocused] = useState(false);
  const [cleared, setCleared] = useState(false);
  const [dirty, setDirty] = useState(false);
  const previousCentsRef = useRef<number | null>(valueCents);
  const cancelledRef = useRef(false);

  // If mounted with autoFocus + clearOnFocus (e.g. inline editor opened on click), focus & clear immediately.
  useEffect(() => {
    if (!autoFocus) return;
    const el = inputRef.current;
    if (!el) return;
    el.focus();
  }, [autoFocus]);

  const displayedValue = (() => {
    if (cleared) return "";
    if (valueCents === null) return "";
    return formatCentsForInput(valueCents);
  })();

  const applyDigits = (nextCents: number | null) => {
    setCleared(false);
    setDirty(true);
    onChangeCents(nextCents);
  };

  const handleFocus = () => {
    setFocused(true);
    cancelledRef.current = false;
    previousCentsRef.current = valueCents;
    if (clearOnFocus) {
      setCleared(true);
      setDirty(false);
    } else {
      setDirty(false);
    }
  };

  const handleBlur = () => {
    setFocused(false);
    if (cancelledRef.current) {
      cancelledRef.current = false;
      return;
    }
    if (clearOnFocus && !dirty) {
      setCleared(false);
      if (valueCents !== previousCentsRef.current) {
        onChangeCents(previousCentsRef.current);
      }
      onCancel?.();
      return;
    }
    setCleared(false);
    if (onCommit && valueCents !== null) {
      onCommit(valueCents);
    }
  };

  const handleKeyDown = (e: React.KeyboardEvent<HTMLInputElement>) => {
    if (e.metaKey || e.ctrlKey || e.altKey) return;

    if (e.key === "Escape") {
      e.preventDefault();
      cancelledRef.current = true;
      setCleared(false);
      setDirty(false);
      if (valueCents !== previousCentsRef.current) {
        onChangeCents(previousCentsRef.current);
      }
      onCancel?.();
      inputRef.current?.blur();
      return;
    }

    if (e.key === "Enter") {
      if (onCommit) {
        e.preventDefault();
        if (clearOnFocus && !dirty) {
          cancelledRef.current = true;
          setCleared(false);
          if (valueCents !== previousCentsRef.current) {
            onChangeCents(previousCentsRef.current);
          }
          onCancel?.();
        } else {
          cancelledRef.current = true;
          setCleared(false);
          onCommit(valueCents ?? 0);
        }
      }
      return;
    }

    if (e.key >= "0" && e.key <= "9") {
      e.preventDefault();
      const digit = e.key.charCodeAt(0) - 48;
      const base = cleared || valueCents === null ? 0 : valueCents;
      const sign = base < 0 ? -1 : 1;
      const nextAbs = Math.abs(base) * 10 + digit;
      if (nextAbs > MAX_ABS_CENTS) return;
      applyDigits(sign * nextAbs);
      return;
    }

    if (e.key === "Backspace") {
      e.preventDefault();
      if (cleared) return;
      if (valueCents === null) return;
      const sign = valueCents < 0 ? -1 : 1;
      const nextAbs = Math.floor(Math.abs(valueCents) / 10);
      if (nextAbs === 0 && allowEmpty && valueCents === 0) {
        applyDigits(null);
      } else {
        applyDigits(nextAbs === 0 ? 0 : sign * nextAbs);
      }
      return;
    }

    if (e.key === "Delete") {
      e.preventDefault();
      applyDigits(allowEmpty ? null : 0);
      return;
    }

    if (e.key === "-" && allowNegative) {
      e.preventDefault();
      const base = cleared || valueCents === null ? 0 : valueCents;
      applyDigits(-base);
      return;
    }

    // Ignore decimal point (handled automatically) and letters, but allow Tab/Arrows
    if (e.key.length === 1) {
      e.preventDefault();
    }
  };

  const handlePaste = (e: React.ClipboardEvent<HTMLInputElement>) => {
    e.preventDefault();
    const text = e.clipboardData.getData("text");
    const parsed = parsePastedCents(text, allowNegative);
    if (parsed !== null) {
      applyDigits(parsed);
    }
  };

  // Fallback for mobile virtual keyboards that send onChange instead of printable keyDown events
  const handleChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const raw = e.target.value;
    if (raw === "" && allowEmpty) {
      applyDigits(null);
      return;
    }
    const digitsOnly = raw.replace(/[^0-9]/g, "");
    if (!digitsOnly) {
      applyDigits(allowEmpty ? null : 0);
      return;
    }
    const isNeg = allowNegative && raw.includes("-");
    const nextAbs = parseInt(digitsOnly, 10);
    if (!Number.isSafeInteger(nextAbs) || nextAbs > MAX_ABS_CENTS) return;
    applyDigits(isNeg ? -nextAbs : nextAbs);
  };

  return (
    <input
      ref={inputRef}
      id={id}
      name={name}
      type="text"
      inputMode="numeric"
      autoComplete="off"
      aria-label={ariaLabel}
      disabled={disabled}
      required={required}
      placeholder={focused && cleared ? "0.00" : placeholder}
      value={displayedValue}
      onFocus={handleFocus}
      onBlur={handleBlur}
      onKeyDown={handleKeyDown}
      onPaste={handlePaste}
      onChange={handleChange}
      className={`figures ${className}`}
    />
  );
}
