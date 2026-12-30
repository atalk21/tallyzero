import type {
  ApplyRecurringResult,
  BudgetDetail,
  BudgetSummary,
  CsvCommitResponse,
  CsvCommitRow,
  CsvMapping,
  CsvPreviewResponse,
  GroupKind,
  GroupOut,
  LineItemOut,
  LoginResponse,
  ProblemDetails,
  MerchantRuleMatchType,
  MerchantRuleOut,
  RecurringBillOut,
  RecurringCadence,
  SessionOut,
  SimplefinAccountsResponse,
  SimplefinConnectResponse,
  SimplefinPreviewResponse,
  SimplefinReclassifyResponse,
  SimplefinSettingsUpdate,
  SimplefinStatus,
  SimplefinSyncResponse,
  SpendingReport,
  SplitIn,
  SyncChangesOut,
  TokenResponse,
  TotpDevicesResponse,
  TotpEnableResponse,
  TotpRegenerateRecoveryResponse,
  TotpSetupResponse,
  TransactionList,
  TransactionOut,
  TrendReport,
  TxKind,
  UserOut,
} from "./types";

const API_BASE = "/api/v1";
const STORAGE_KEY = "tallyzero.auth.v1";

export interface StoredAuth {
  accessToken: string;
  refreshToken: string;
  sessionId: string;
  user: UserOut;
}

export class ApiError extends Error {
  status: number;
  title: string;
  detail: string;
  errors?: ProblemDetails["errors"];
  current?: unknown;

  constructor(problem: ProblemDetails) {
    const msg = problem.detail || problem.title || `Request failed (${problem.status})`;
    super(msg);
    this.name = "ApiError";
    this.status = problem.status;
    this.title = problem.title || "Error";
    this.detail = msg;
    this.errors = problem.errors;
    this.current = problem.current;
  }
}

export function loadStoredAuth(): StoredAuth | null {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as StoredAuth;
    if (parsed && parsed.accessToken && parsed.refreshToken && parsed.user) {
      return parsed;
    }
    return null;
  } catch {
    return null;
  }
}

export function saveStoredAuth(auth: StoredAuth | null): void {
  if (!auth) {
    localStorage.removeItem(STORAGE_KEY);
    return;
  }
  localStorage.setItem(STORAGE_KEY, JSON.stringify(auth));
}

export function defaultDeviceLabel(): string {
  const ua = navigator.userAgent || "";
  const browser = ua.includes("Firefox")
    ? "Firefox"
    : ua.includes("Edg/")
      ? "Edge"
      : ua.includes("Chrome")
        ? "Chrome"
        : ua.includes("Safari")
          ? "Safari"
          : "Browser";
  const os = ua.includes("Android")
    ? "Android"
    : ua.includes("iPhone") || ua.includes("iPad")
      ? "iOS"
      : ua.includes("Mac OS")
        ? "macOS"
        : ua.includes("Windows")
          ? "Windows"
          : ua.includes("Linux")
            ? "Linux"
            : "Web";
  return `${browser} on ${os}`;
}

type AuthChangeListener = (auth: StoredAuth | null) => void;
const listeners = new Set<AuthChangeListener>();
export function onAuthChange(fn: AuthChangeListener): () => void {
  listeners.add(fn);
  return () => listeners.delete(fn);
}
function notifyAuth(auth: StoredAuth | null) {
  for (const fn of listeners) fn(auth);
}

// Single-flight refresh promise so concurrent 401s never trigger refresh-token reuse detection.
let refreshInFlight: Promise<StoredAuth | null> | null = null;

async function performRefresh(): Promise<StoredAuth | null> {
  if (refreshInFlight) return refreshInFlight;
  const current = loadStoredAuth();
  if (!current?.refreshToken) return null;

  refreshInFlight = (async () => {
    try {
      const res = await fetch(`${API_BASE}/auth/refresh`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ refresh_token: current.refreshToken }),
      });
      if (!res.ok) {
        saveStoredAuth(null);
        notifyAuth(null);
        return null;
      }
      const data = (await res.json()) as TokenResponse;
      const next: StoredAuth = {
        accessToken: data.access_token,
        refreshToken: data.refresh_token,
        sessionId: data.session_id,
        user: data.user,
      };
      saveStoredAuth(next);
      notifyAuth(next);
      return next;
    } catch {
      return null;
    } finally {
      refreshInFlight = null;
    }
  })();

  return refreshInFlight;
}

async function parseError(res: Response): Promise<ApiError> {
  try {
    const data = (await res.json()) as ProblemDetails;
    return new ApiError({
      status: data.status ?? res.status,
      title: data.title ?? res.statusText,
      detail: data.detail ?? res.statusText,
      errors: data.errors,
      current: data.current,
    });
  } catch {
    return new ApiError({
      status: res.status,
      title: res.statusText || "Request failed",
      detail: res.statusText || `HTTP ${res.status}`,
    });
  }
}

export async function apiFetch<T>(
  path: string,
  options?: {
    method?: string;
    body?: unknown;
    params?: Record<string, string | number | boolean | null | undefined>;
    auth?: boolean;
  }
): Promise<T> {
  const { method = "GET", body, params, auth = true } = options ?? {};

  let url = `${API_BASE}${path}`;
  if (params) {
    const sp = new URLSearchParams();
    for (const [k, v] of Object.entries(params)) {
      if (v !== undefined && v !== null && v !== "") {
        sp.set(k, String(v));
      }
    }
    const qs = sp.toString();
    if (qs) url += `?${qs}`;
  }

  const doRequest = async (accessToken?: string): Promise<Response> => {
    const headers: Record<string, string> = {};
    if (body !== undefined) headers["Content-Type"] = "application/json";
    if (auth && accessToken) headers["Authorization"] = `Bearer ${accessToken}`;
    return fetch(url, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
  };

  const stored = auth ? loadStoredAuth() : null;
  let res = await doRequest(stored?.accessToken);

  if (res.status === 401 && auth && stored?.refreshToken) {
    const refreshed = await performRefresh();
    if (refreshed) {
      res = await doRequest(refreshed.accessToken);
    }
  }

  if (!res.ok) {
    throw await parseError(res);
  }
  if (res.status === 204) {
    return undefined as T;
  }
  return (await res.json()) as T;
}

export type ExportScope = "month" | "last_3_months" | "last_6_months" | "last_12_months" | "all";

export interface ExportFile {
  blob: Blob;
  text: string;
  filename: string;
}

function buildUrl(path: string, params?: Record<string, string | number | boolean | null | undefined>): string {
  let url = `${API_BASE}${path}`;
  if (params) {
    const sp = new URLSearchParams();
    for (const [k, v] of Object.entries(params)) {
      if (v !== undefined && v !== null && v !== "") sp.set(k, String(v));
    }
    const qs = sp.toString();
    if (qs) url += `?${qs}`;
  }
  return url;
}

/** Authenticated GET for downloadable exports (CSV / Markdown / JSON), with one token refresh on 401. */
export async function apiFetchFile(
  path: string,
  params?: Record<string, string | number | boolean | null | undefined>
): Promise<ExportFile> {
  const url = buildUrl(path, params);
  const doRequest = (accessToken?: string) =>
    fetch(url, { headers: accessToken ? { Authorization: `Bearer ${accessToken}` } : {} });

  const stored = loadStoredAuth();
  let res = await doRequest(stored?.accessToken);
  if (res.status === 401 && stored?.refreshToken) {
    const refreshed = await performRefresh();
    if (refreshed) res = await doRequest(refreshed.accessToken);
  }
  if (!res.ok) throw await parseError(res);

  const blob = await res.blob();
  const disposition = res.headers.get("Content-Disposition") ?? "";
  const match = /filename="?([^";]+)"?/.exec(disposition);
  return { blob, text: await blob.text(), filename: match?.[1] ?? "tallyzero-export" };
}

/** Trigger a browser download of a blob under the given filename. */
export function saveBlob(blob: Blob, filename: string): void {
  const href = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = href;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  window.setTimeout(() => URL.revokeObjectURL(href), 1000);
}

/** Copy text to the clipboard, falling back to a hidden textarea when the Clipboard API is unavailable. */
export async function copyText(value: string): Promise<void> {
  if (navigator.clipboard?.writeText && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(value);
      return;
    } catch {
      // fall through to the legacy path
    }
  }
  const ta = document.createElement("textarea");
  ta.value = value;
  ta.setAttribute("readonly", "");
  ta.style.position = "fixed";
  ta.style.opacity = "0";
  document.body.appendChild(ta);
  ta.select();
  const ok = document.execCommand("copy");
  ta.remove();
  if (!ok) throw new Error("Copy failed");
}

export const api = {
  // Auth
  register: (body: { email: string; password: string; display_name?: string; device_label?: string }) =>
    apiFetch<TokenResponse>("/auth/register", { method: "POST", body, auth: false }),
  login: (body: { email: string; password: string; device_label?: string }) =>
    apiFetch<LoginResponse>("/auth/login", { method: "POST", body, auth: false }),
  verifyMfa: (body: { mfa_token: string; code: string; device_label?: string }) =>
    apiFetch<TokenResponse>("/auth/2fa/verify", { method: "POST", body, auth: false }),
  logout: (refresh_token?: string) =>
    apiFetch<{ detail: string }>("/auth/logout", { method: "POST", body: { refresh_token } }),
  logoutAll: () => apiFetch<{ detail: string }>("/auth/logout-all", { method: "POST" }),
  me: () => apiFetch<UserOut>("/auth/me"),
  listSessions: () => apiFetch<SessionOut[]>("/auth/sessions"),
  revokeSession: (familyId: string) =>
    apiFetch<void>(`/auth/sessions/${familyId}`, { method: "DELETE" }),
  requestPasswordReset: (email: string) =>
    apiFetch<{ detail: string }>("/auth/password-reset/request", {
      method: "POST",
      body: { email },
      auth: false,
    }),
  confirmPasswordReset: (token: string, new_password: string) =>
    apiFetch<{ detail: string }>("/auth/password-reset/confirm", {
      method: "POST",
      body: { token, new_password },
      auth: false,
    }),

  // Multi-authenticator 2FA
  listTotpDevices: () => apiFetch<TotpDevicesResponse>("/auth/2fa/devices"),
  setupTotp: (label?: string) =>
    apiFetch<TotpSetupResponse>("/auth/2fa/setup", { method: "POST", body: label ? { label } : {} }),
  enableTotp: (code: string, device_id?: string) =>
    apiFetch<TotpEnableResponse>("/auth/2fa/enable", {
      method: "POST",
      body: device_id ? { code, device_id } : { code },
    }),
  removeTotpDevice: (deviceId: string, password: string) =>
    apiFetch<{ detail: string }>(`/auth/2fa/devices/${deviceId}/remove`, {
      method: "POST",
      body: { password },
    }),
  regenerateRecoveryCodes: (password: string, code: string) =>
    apiFetch<TotpRegenerateRecoveryResponse>("/auth/2fa/recovery-codes/regenerate", {
      method: "POST",
      body: { password, code },
    }),
  disableTotp: (password: string, code: string) =>
    apiFetch<{ detail: string }>("/auth/2fa/disable", {
      method: "POST",
      body: { password, code },
    }),

  // Budgets, Groups, Line Items
  listBudgets: () => apiFetch<BudgetSummary[]>("/budgets"),
  getBudget: (year: number, month: number) => apiFetch<BudgetDetail>(`/budgets/${year}/${month}`),
  createBudget: (body: {
    year: number;
    month: number;
    currency_code?: string;
    seed_default_groups?: boolean;
    apply_recurring_bills?: boolean;
    period_start_date?: string | null;
  }) => apiFetch<BudgetDetail>("/budgets", { method: "POST", body }),
  copyBudget: (
    year: number,
    month: number,
    srcYear: number,
    srcMonth: number,
    overwrite = false,
    periodStartDate?: string | null
  ) =>
    apiFetch<BudgetDetail>(`/budgets/${year}/${month}/copy-from/${srcYear}/${srcMonth}`, {
      method: "POST",
      params: overwrite ? { overwrite: true } : undefined,
      body: periodStartDate !== undefined ? { period_start_date: periodStartDate } : undefined,
    }),
  updateBudget: (
    budgetId: string,
    body: {
      version: number;
      currency_code?: string;
      starting_checking_balance_cents?: number;
      period_start_date?: string | null;
    }
  ) => apiFetch<BudgetDetail>(`/budgets/${budgetId}`, { method: "PATCH", body }),
  zeroBudgetPlanned: (budgetId: string) =>
    apiFetch<BudgetDetail>(`/budgets/${budgetId}/zero-planned`, { method: "POST" }),
  deleteBudget: (budgetId: string, version?: number) =>
    apiFetch<void>(`/budgets/${budgetId}`, { method: "DELETE", params: { version } }),
  createGroup: (budgetId: string, body: { name: string; kind: GroupKind; sort_order?: number }) =>
    apiFetch<GroupOut>(`/budgets/${budgetId}/groups`, { method: "POST", body }),
  updateGroup: (groupId: string, body: { version: number; name?: string; sort_order?: number }) =>
    apiFetch<GroupOut>(`/groups/${groupId}`, { method: "PATCH", body }),
  reorderGroups: (budgetId: string, groupIds: string[]) =>
    apiFetch<BudgetDetail>(`/budgets/${budgetId}/groups/reorder`, {
      method: "POST",
      body: { group_ids: groupIds },
    }),
  reorderLineItems: (groupId: string, lineItemIds: string[]) =>
    apiFetch<BudgetDetail>(`/groups/${groupId}/line-items/reorder`, {
      method: "POST",
      body: { line_item_ids: lineItemIds },
    }),
  deleteGroup: (groupId: string, version?: number) =>
    apiFetch<void>(`/groups/${groupId}`, { method: "DELETE", params: { version } }),
  createLineItem: (
    groupId: string,
    body: {
      name: string;
      planned_cents: number;
      is_sinking_fund?: boolean;
      sinking_target_cents?: number | null;
      sinking_carryover_cents?: number;
      due_day?: number | null;
      auto_remainder?: boolean;
    }
  ) => apiFetch<LineItemOut>(`/groups/${groupId}/line-items`, { method: "POST", body }),
  updateLineItem: (
    itemId: string,
    body: {
      version: number;
      name?: string;
      planned_cents?: number;
      is_sinking_fund?: boolean;
      sinking_target_cents?: number | null;
      sinking_carryover_cents?: number;
      due_day?: number | null;
      auto_remainder?: boolean;
      /** Move the line item to another compatible group in the same budget. */
      group_id?: string;
    }
  ) => apiFetch<LineItemOut>(`/line-items/${itemId}`, { method: "PATCH", body }),
  deleteLineItem: (itemId: string, version?: number) =>
    apiFetch<void>(`/line-items/${itemId}`, { method: "DELETE", params: { version } }),

  // Transactions & CSV
  listTransactions: (params?: {
    budget_id?: string;
    year?: number;
    month?: number;
    line_item_id?: string;
    kind?: TxKind;
    is_transfer?: boolean;
    is_pending?: boolean;
    q?: string;
    from_date?: string;
    to_date?: string;
    limit?: number;
    offset?: number;
  }) => apiFetch<TransactionList>("/transactions", { params }),
  createTransaction: (body: {
    budget_id: string;
    kind: TxKind;
    occurred_on: string;
    merchant?: string | null;
    memo?: string | null;
    total_cents: number;
    is_transfer?: boolean;
    splits: SplitIn[];
  }) => apiFetch<TransactionOut>("/transactions", { method: "POST", body }),
  updateTransaction: (
    txId: string,
    body: {
      version: number;
      budget_id?: string;
      kind?: TxKind;
      occurred_on?: string;
      merchant?: string | null;
      memo?: string | null;
      total_cents?: number;
      is_transfer?: boolean;
      splits?: SplitIn[];
    }
  ) => apiFetch<TransactionOut>(`/transactions/${txId}`, { method: "PATCH", body }),
  deleteTransaction: (txId: string, version?: number) =>
    apiFetch<void>(`/transactions/${txId}`, { method: "DELETE", params: { version } }),
  previewCsv: (body: {
    csv_text: string;
    budget_id?: string | null;
    auto_route_by_date?: boolean;
    mapping?: CsvMapping | null;
    invert_sign?: boolean;
    date_format?: string | null;
  }) => apiFetch<CsvPreviewResponse>("/transactions/import-csv/preview", { method: "POST", body }),
  commitCsv: (body: {
    budget_id?: string | null;
    auto_route_by_date?: boolean;
    default_line_item_id?: string | null;
    default_income_line_item_id?: string | null;
    default_expense_line_item_name?: string | null;
    default_income_line_item_name?: string | null;
    skip_duplicates?: boolean;
    rows: CsvCommitRow[];
  }) => apiFetch<CsvCommitResponse>("/transactions/import-csv/commit", { method: "POST", body }),

  // Recurring bills
  listRecurringBills: () => apiFetch<RecurringBillOut[]>("/recurring-bills"),
  createRecurringBill: (body: {
    name: string;
    category_group_name?: string | null;
    amount_cents: number;
    due_day: number;
    cadence?: RecurringCadence;
    due_month?: number | null;
    last_paid_amount_cents?: number | null;
    line_item_name?: string | null;
    is_active?: boolean;
  }) => apiFetch<RecurringBillOut>("/recurring-bills", { method: "POST", body }),
  updateRecurringBill: (
    billId: string,
    body: {
      version: number;
      name?: string;
      category_group_name?: string | null;
      amount_cents?: number;
      due_day?: number;
      cadence?: RecurringCadence;
      due_month?: number | null;
      last_paid_amount_cents?: number | null;
      line_item_name?: string | null;
      is_active?: boolean;
    }
  ) => apiFetch<RecurringBillOut>(`/recurring-bills/${billId}`, { method: "PATCH", body }),

  // Merchant auto-categorization rules
  listMerchantRules: () => apiFetch<MerchantRuleOut[]>("/merchant-rules"),
  upsertMerchantRule: (body: {
    merchant_pattern: string;
    match_type?: MerchantRuleMatchType;
    category_group_name: string;
    line_item_name: string;
    apply_to_existing_uncategorized?: boolean;
  }) => apiFetch<MerchantRuleOut>("/merchant-rules", { method: "POST", body }),
  deleteMerchantRule: (ruleId: string) =>
    apiFetch<void>(`/merchant-rules/${ruleId}`, { method: "DELETE" }),
  deleteRecurringBill: (billId: string, version?: number) =>
    apiFetch<void>(`/recurring-bills/${billId}`, { method: "DELETE", params: { version } }),
  applyRecurringBills: (budgetId: string) =>
    apiFetch<ApplyRecurringResult>(`/budgets/${budgetId}/apply-recurring`, { method: "POST" }),

  // Reports
  spendingReport: (year: number, month: number) =>
    apiFetch<SpendingReport>("/reports/spending", { params: { year, month } }),
  monthlyTrend: (months = 6, endYear?: number, endMonth?: number) =>
    apiFetch<TrendReport>("/reports/monthly-trend", {
      params: { months, end_year: endYear, end_month: endMonth },
    }),

  // Sync
  syncChanges: (sinceSeq: number, limit = 200) =>
    apiFetch<SyncChangesOut>("/sync/changes", { params: { since_seq: sinceSeq, limit } }),

  // SimpleFIN Bridge bank sync
  simplefinStatus: () => apiFetch<SimplefinStatus>("/simplefin/status"),
  simplefinConnect: (setup_token: string) =>
    apiFetch<SimplefinConnectResponse>("/simplefin/connect", { method: "POST", body: { setup_token } }),
  simplefinDisconnect: () => apiFetch<void>("/simplefin/connection", { method: "DELETE" }),
  simplefinAccounts: () => apiFetch<SimplefinAccountsResponse>("/simplefin/accounts"),
  simplefinSelectAccount: (account_id: string, account_name?: string | null) =>
    apiFetch<SimplefinStatus>("/simplefin/account", {
      method: "PUT",
      body: { account_id, account_name: account_name ?? null },
    }),
  simplefinSettings: (body: SimplefinSettingsUpdate) =>
    apiFetch<SimplefinStatus>("/simplefin/settings", { method: "PUT", body }),
  simplefinPreview: (body: {
    budget_id: string;
    account_id?: string | null;
    start_date?: string | null;
    end_date?: string | null;
    include_pending?: boolean;
  }) => apiFetch<SimplefinPreviewResponse>("/simplefin/preview", { method: "POST", body }),
  simplefinCommit: (body: {
    budget_id: string;
    default_line_item_id?: string | null;
    default_income_line_item_id?: string | null;
    skip_duplicates?: boolean;
    rows: CsvCommitRow[];
  }) => apiFetch<CsvCommitResponse>("/simplefin/commit", { method: "POST", body }),
  simplefinSync: (ifStale = false) =>
    apiFetch<SimplefinSyncResponse>("/simplefin/sync", {
      method: "POST",
      params: ifStale ? { if_stale: true } : undefined,
    }),
  simplefinReclassifyTransfers: (budgetId?: string) =>
    apiFetch<SimplefinReclassifyResponse>("/simplefin/reclassify-transfers", {
      method: "POST",
      params: budgetId ? { budget_id: budgetId } : undefined,
    }),

  // Exports
  exportTransactionsCsv: (scope: ExportScope, year?: number, month?: number) =>
    apiFetchFile("/exports/transactions.csv", { scope, year, month }),
  exportBudgetCsv: (scope: ExportScope, year?: number, month?: number) =>
    apiFetchFile("/exports/budget.csv", { scope, year, month }),
  exportAiContext: (
    scope: ExportScope,
    format: "markdown" | "json" = "markdown",
    year?: number,
    month?: number,
    redactNames?: string
  ) =>
    apiFetchFile("/exports/ai-context", {
      scope,
      format,
      year,
      month,
      redact_names: redactNames?.trim() ? redactNames.trim() : undefined,
    }),
};
