export type GroupKind = "income" | "expense" | "savings";
export type BudgetStatus = "unassigned" | "balanced" | "over_allocated";
export type TxKind = "income" | "expense" | "refund";
export type RecurringCadence = "monthly" | "semi_annual" | "annual";
export type MerchantRuleMatchType = "contains" | "exact";

export interface ProblemDetails {
  type?: string;
  title?: string;
  status: number;
  detail?: string;
  instance?: string;
  errors?: Array<{ loc?: (string | number)[]; msg?: string; type?: string }>;
  current?: unknown;
}

export interface UserOut {
  id: string;
  email: string;
  display_name: string | null;
  totp_enabled: boolean;
  created_at: string;
}

export interface TokenResponse {
  access_token: string;
  refresh_token: string;
  token_type: string;
  expires_in: number;
  session_id: string;
  user: UserOut;
}

export interface MfaRequiredResponse {
  mfa_required: true;
  mfa_token: string;
  expires_in: number;
}

export type LoginResponse = TokenResponse | MfaRequiredResponse;

export interface SessionOut {
  family_id: string;
  device_label: string | null;
  user_agent: string | null;
  created_at: string;
  last_used_at: string;
  expires_at: string;
  current: boolean;
}

export interface TotpDeviceOut {
  id: string;
  label: string;
  created_at: string;
  last_used_at: string | null;
}

export interface TotpDevicesResponse {
  totp_enabled: boolean;
  recovery_codes_remaining: number;
  devices: TotpDeviceOut[];
}

export interface TotpSetupResponse {
  device_id: string;
  label: string;
  secret: string;
  otpauth_uri: string;
}

export interface TotpEnableResponse {
  totp_enabled: boolean;
  device_id: string;
  label: string;
  recovery_codes: string[];
  recovery_codes_remaining: number;
}

export interface TotpRegenerateRecoveryResponse {
  recovery_codes: string[];
  recovery_codes_remaining: number;
}

export interface BudgetSummary {
  id: string;
  year: number;
  month: number;
  currency_code: string;
  period_start_date?: string | null;
  version: number;
  updated_at: string;
  planned_income_cents: number;
  planned_expense_cents: number;
  planned_savings_cents: number;
  planned_outflow_cents: number;
  left_to_budget_cents: number;
  status: BudgetStatus;
  starting_checking_balance_cents: number;
  actual_income_cents: number;
  actual_spent_cents: number;
  transfer_in_cents: number;
  transfer_out_cents: number;
  net_transfers_cents: number;
  checking_balance_cents: number;
  /** Live tracked transactions in this month (reset/overwrite warnings). */
  transaction_count: number;
}

export interface LineItemOut {
  id: string;
  group_id: string;
  budget_id: string;
  name: string;
  planned_cents: number;
  actual_cents: number;
  spent_cents: number;
  remaining_cents: number;
  is_sinking_fund: boolean;
  sinking_target_cents: number | null;
  sinking_carryover_cents: number;
  sinking_available_cents: number | null;
  due_day: number | null;
  recurring_bill_id: string | null;
  auto_remainder: boolean;
  archived_at: string | null;
  sort_order: number;
  version: number;
  created_at: string;
  updated_at: string;
}

export interface GroupOut {
  id: string;
  budget_id: string;
  name: string;
  kind: GroupKind;
  sort_order: number;
  version: number;
  created_at: string;
  updated_at: string;
  planned_cents: number;
  actual_cents: number;
  line_items: LineItemOut[];
}

export interface BudgetDetail extends BudgetSummary {
  created_at: string;
  groups: GroupOut[];
}

export interface SplitIn {
  line_item_id: string;
  amount_cents: number;
  memo?: string | null;
}

export interface SplitOut {
  id: string;
  line_item_id: string;
  line_item_name: string | null;
  group_id: string | null;
  group_name: string | null;
  amount_cents: number;
  memo: string | null;
}

export interface TransactionOut {
  id: string;
  budget_id: string;
  kind: TxKind;
  occurred_on: string;
  merchant: string | null;
  memo: string | null;
  total_cents: number;
  is_transfer: boolean;
  is_pending: boolean;
  import_hash: string | null;
  version: number;
  created_at: string;
  updated_at: string;
  splits: SplitOut[];
}

export interface TransactionList {
  items: TransactionOut[];
  total: number;
  limit: number;
  offset: number;
}

export interface CsvMapping {
  date?: string | null;
  merchant?: string | null;
  amount?: string | null;
  debit?: string | null;
  credit?: string | null;
  memo?: string | null;
  kind?: string | null;
}

export interface CsvPreviewRow {
  row_number: number;
  occurred_on: string | null;
  merchant: string | null;
  memo: string | null;
  kind: TxKind | null;
  total_cents: number | null;
  import_hash: string | null;
  is_duplicate: boolean;
  error: string | null;
}

export interface CsvPreviewMonthSummary {
  year: number;
  month: number;
  row_count: number;
  valid_count: number;
  duplicate_count: number;
  budget_exists: boolean;
  budget_id: string | null;
}

export interface CsvPreviewResponse {
  detected_headers: string[];
  suggested_mapping: CsvMapping;
  rows: CsvPreviewRow[];
  valid_count: number;
  duplicate_count: number;
  error_count: number;
  months?: CsvPreviewMonthSummary[];
}

export interface CsvCommitRow {
  occurred_on: string;
  merchant?: string | null;
  memo?: string | null;
  kind: TxKind;
  total_cents: number;
  is_transfer?: boolean;
  is_pending?: boolean;
  line_item_id?: string | null;
  line_item_name?: string | null;
  import_hash?: string | null;
}

export interface CsvCommitResponse {
  imported_count: number;
  skipped_duplicate_count: number;
  updated_pending_count?: number;
  transactions: TransactionOut[];
  transaction_ids?: string[];
  budgets_created?: string[];
  months_touched?: string[];
}

export interface RecurringBillOut {
  id: string;
  name: string;
  category_group_name: string | null;
  amount_cents: number;
  due_day: number;
  cadence: RecurringCadence;
  due_month: number | null;
  last_paid_amount_cents: number | null;
  monthly_set_aside_cents: number;
  next_due_date: string;
  line_item_name?: string | null;
  is_active: boolean;
  version: number;
  created_at: string;
  updated_at: string;
}

export interface MerchantRuleOut {
  id: string;
  merchant_pattern: string;
  match_type: MerchantRuleMatchType;
  category_group_name: string;
  line_item_name: string;
  created_at: string;
  updated_at: string;
  applied_count?: number;
}

export interface ApplyRecurringResult {
  added_count: number;
  skipped_count: number;
  budget: BudgetDetail;
}

export interface ReportLine {
  line_item_id: string;
  name: string;
  planned_cents: number;
  actual_cents: number;
  remaining_cents: number;
  share_bps: number;
}

export interface ReportGroup {
  group_id: string;
  name: string;
  kind: "expense" | "savings";
  planned_cents: number;
  actual_cents: number;
  share_bps: number;
  line_items: ReportLine[];
}

export interface SpendingReport {
  year: number;
  month: number;
  currency_code: string;
  total_income_planned_cents: number;
  total_income_actual_cents: number;
  total_spent_planned_cents: number;
  total_spent_actual_cents: number;
  net_actual_cents: number;
  groups: ReportGroup[];
}

export interface TrendMonth {
  year: number;
  month: number;
  has_budget: boolean;
  planned_income_cents: number;
  actual_income_cents: number;
  planned_outflow_cents: number;
  actual_spent_cents: number;
  net_actual_cents: number;
}

export interface TrendReport {
  months: TrendMonth[];
}

export interface SyncChangeOut {
  seq: number;
  entity_type: string;
  entity_id: string;
  operation: "upsert" | "delete";
  changed_at: string;
  record: Record<string, unknown> | null;
}

export interface SyncChangesOut {
  changes: SyncChangeOut[];
  next_seq: number;
  has_more: boolean;
}

// SimpleFIN Bridge bank sync
export interface SimplefinStatus {
  connected: boolean;
  selected_account_id: string | null;
  selected_account_name: string | null;
  last_synced_at: string | null;
  last_balance_cents: number | null;
  last_available_balance_cents: number | null;
  pending_difference_cents: number | null;
  last_balance_date: string | null;
  auto_sync_enabled: boolean;
  sync_interval_hours: number;
  default_expense_line_name: string | null;
  default_income_line_name: string | null;
  last_sync_error: string | null;
  last_imported_count: number;
}

export interface SimplefinAccount {
  id: string;
  name: string;
  org_name: string | null;
  currency: string;
  balance_cents: number | null;
  available_balance_cents: number | null;
  balance_date: string | null;
}

export interface SimplefinAccountsResponse {
  accounts: SimplefinAccount[];
  errors: string[];
}

export interface SimplefinConnectResponse extends SimplefinAccountsResponse {
  status: SimplefinStatus;
}

export interface SimplefinSettingsUpdate {
  auto_sync_enabled?: boolean;
  sync_interval_hours?: number;
  default_expense_line_name?: string | null;
  default_income_line_name?: string | null;
}

export interface SimplefinPreviewRow {
  simplefin_id: string | null;
  occurred_on: string | null;
  merchant: string | null;
  memo: string | null;
  kind: TxKind | null;
  total_cents: number | null;
  amount_cents: number | null;
  pending: boolean;
  is_pending?: boolean;
  status?: "new" | "pending" | "duplicate" | "update" | "error" | null;
  is_transfer: boolean;
  import_hash: string | null;
  is_duplicate: boolean;
  error: string | null;
}

export interface SimplefinPreviewResponse {
  account_id: string;
  account_name: string | null;
  balance_cents: number | null;
  available_balance_cents: number | null;
  pending_difference_cents: number | null;
  balance_date: string | null;
  errors: string[];
  rows: SimplefinPreviewRow[];
  valid_count: number;
  duplicate_count: number;
  error_count: number;
}

export interface SimplefinSyncResponse {
  synced: boolean;
  skipped_reason: string | null;
  imported_count: number;
  skipped_duplicate_count: number;
  skipped_no_budget_count: number;
  updated_pending_count?: number;
  removed_pending_count?: number;
  balance_cents: number | null;
  available_balance_cents: number | null;
  pending_difference_cents: number | null;
  last_synced_at: string | null;
  errors: string[];
}

export interface SimplefinReclassifyResponse {
  updated_count: number;
  already_tagged_count: number;
  scanned_count: number;
}
