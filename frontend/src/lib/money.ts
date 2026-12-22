/**
 * Strict integer-cent money helpers.
 * All arithmetic stays in integer cents; floating-point arithmetic is never used.
 */

export const MONTH_NAMES = [
  "January",
  "February",
  "March",
  "April",
  "May",
  "June",
  "July",
  "August",
  "September",
  "October",
  "November",
  "December",
] as const;

const CURRENCY_SYMBOLS: Record<string, string> = {
  USD: "$",
  CAD: "CA$",
  AUD: "A$",
  EUR: "€",
  GBP: "£",
};

function currencySymbol(code: string): string {
  const upper = code.toUpperCase();
  return CURRENCY_SYMBOLS[upper] ?? `${upper} `;
}

function addThousands(intStr: string): string {
  let out = "";
  let count = 0;
  for (let i = intStr.length - 1; i >= 0; i--) {
    if (count > 0 && count % 3 === 0) out = "," + out;
    out = intStr[i] + out;
    count++;
  }
  return out;
}

/** Format integer cents as a display string (e.g. 123456 -> "$1,234.56", -4210 -> "-$42.10"). */
export function formatCents(
  cents: number,
  currencyCode = "USD",
  opts?: { showPlus?: boolean }
): string {
  const safe = Math.trunc(cents);
  const neg = safe < 0;
  const abs = Math.abs(safe);
  const whole = Math.trunc(abs / 100);
  const frac = String(abs % 100).padStart(2, "0");
  const sym = currencySymbol(currencyCode);
  const sign = neg ? "-" : opts?.showPlus && safe > 0 ? "+" : "";
  return `${sign}${sym}${addThousands(String(whole))}.${frac}`;
}

/** Format integer cents for an editable input field (e.g. 12345 -> "123.45"). */
export function centsToInput(cents: number): string {
  const safe = Math.trunc(cents);
  const neg = safe < 0;
  const abs = Math.abs(safe);
  const whole = Math.trunc(abs / 100);
  const frac = String(abs % 100).padStart(2, "0");
  return `${neg ? "-" : ""}${whole}.${frac}`;
}

/**
 * Parse a user-entered dollar string strictly into integer cents without floats.
 * Accepts "$1,234.56", "50", "19.9", "0.29", "(42.10)" (when allowNegative is true).
 * Rejects > 2 decimal places, non-numeric text, empty strings, or negative values unless allowed.
 */
export function parseDollarsToCents(
  raw: string,
  opts?: { allowNegative?: boolean }
): number | null {
  if (typeof raw !== "string") return null;
  let s = raw.trim();
  if (!s) return null;

  let negative = false;
  if (s.startsWith("(") && s.endsWith(")")) {
    negative = true;
    s = s.slice(1, -1).trim();
  }
  if (s.startsWith("-")) {
    negative = !negative;
    s = s.slice(1).trim();
  } else if (s.startsWith("+")) {
    s = s.slice(1).trim();
  }

  // Strip leading currency symbol and thousands commas/spaces.
  s = s.replace(/^[$€£]/, "").replace(/[,\s]/g, "");
  if (!s) return null;

  if (negative && !opts?.allowNegative) {
    return null;
  }

  const parts = s.split(".");
  if (parts.length > 2) return null;

  const wholePart = parts[0] === "" ? "0" : parts[0];
  const fracPart = parts.length === 2 ? parts[1] : "";

  if (!/^\d+$/.test(wholePart)) return null;
  if (fracPart !== "" && !/^\d{1,2}$/.test(fracPart)) return null;

  const whole = Number(wholePart);
  const frac = fracPart === "" ? 0 : Number(fracPart.padEnd(2, "0"));
  if (!Number.isSafeInteger(whole)) return null;

  const total = whole * 100 + frac;
  if (!Number.isSafeInteger(total)) return null;
  return negative ? (total === 0 ? 0 : -total) : total;
}

export type ZeroBasedStatusKind = "balanced" | "unassigned" | "over_allocated";

export interface ZeroBasedPresentation {
  status: ZeroBasedStatusKind;
  headline: string;
  subtext: string;
  pillClasses: string;
  accentTextClasses: string;
}

export function getZeroBasedStatus(
  leftToBudgetCents: number,
  currencyCode = "USD"
): ZeroBasedPresentation {
  if (leftToBudgetCents === 0) {
    return {
      status: "balanced",
      headline: formatCents(0, currencyCode),
      subtext: "Every dollar assigned",
      pillClasses: "bg-[#F0FDFA] text-[#0F766E] border-[#99F6E4]",
      accentTextClasses: "text-[#0F766E]",
    };
  }
  if (leftToBudgetCents > 0) {
    return {
      status: "unassigned",
      headline: formatCents(leftToBudgetCents, currencyCode),
      subtext: "Left to assign",
      pillClasses: "bg-[#FFF7ED] text-[#C2410C] border-[#FED7AA]",
      accentTextClasses: "text-[#C2410C]",
    };
  }
  return {
    status: "over_allocated",
    headline: formatCents(Math.abs(leftToBudgetCents), currencyCode),
    subtext: "Over budget",
    pillClasses: "bg-[#FEF2F2] text-[#B91C1C] border-[#FECACA]",
    accentTextClasses: "text-[#B91C1C]",
  };
}

/** Format basis points (0..10000) as a percentage string with 1 decimal place using integer math. */
export function formatBpsPercent(bps: number): string {
  const safe = Math.max(0, Math.trunc(bps));
  const tenths = Math.round(safe / 10);
  const whole = Math.trunc(tenths / 10);
  const frac = tenths % 10;
  return `${whole}.${frac}%`;
}

export function formatMonthLabel(year: number, month: number): string {
  const name = MONTH_NAMES[month - 1] ?? String(month);
  return `${name} ${year}`;
}

export function shiftMonth(
  year: number,
  month: number,
  delta: number
): { year: number; month: number } {
  const total = year * 12 + (month - 1) + delta;
  const nextYear = Math.floor(total / 12);
  const nextMonth = ((total % 12) + 12) % 12 + 1;
  return { year: nextYear, month: nextMonth };
}
