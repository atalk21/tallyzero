"""Request/response models for SimpleFIN Bridge import and auto-sync."""

import uuid
from datetime import date, datetime

from pydantic import BaseModel, ConfigDict, Field

from app.schemas.transaction import CsvCommitRow


class _Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)


class SimplefinStatus(BaseModel):
    connected: bool
    selected_account_id: str | None = None
    selected_account_name: str | None = None
    last_synced_at: datetime | None = None
    last_balance_cents: int | None = None
    last_available_balance_cents: int | None = None
    pending_difference_cents: int | None = None
    last_balance_date: datetime | None = None
    auto_sync_enabled: bool = True
    sync_interval_hours: int = 6
    default_expense_line_name: str | None = None
    default_income_line_name: str | None = None
    last_sync_error: str | None = None
    last_imported_count: int = 0


class SimplefinConnectRequest(_Strict):
    setup_token: str = Field(min_length=1, max_length=4096)


class SimplefinAccountOut(BaseModel):
    id: str
    name: str
    org_name: str | None = None
    currency: str
    balance_cents: int | None
    available_balance_cents: int | None
    balance_date: datetime | None


class SimplefinAccountsResponse(BaseModel):
    accounts: list[SimplefinAccountOut]
    errors: list[str]


class SimplefinConnectResponse(SimplefinAccountsResponse):
    status: SimplefinStatus


class SimplefinAccountSelect(_Strict):
    account_id: str = Field(min_length=1, max_length=255)
    account_name: str | None = Field(default=None, max_length=255)


class SimplefinSettingsUpdate(_Strict):
    auto_sync_enabled: bool | None = None
    sync_interval_hours: int | None = Field(default=None, strict=True, ge=1, le=24)
    default_expense_line_name: str | None = Field(default=None, max_length=120)
    default_income_line_name: str | None = Field(default=None, max_length=120)


class SimplefinPreviewRequest(_Strict):
    budget_id: uuid.UUID
    account_id: str | None = Field(default=None, max_length=255)
    start_date: date | None = None
    end_date: date | None = None
    include_pending: bool = False


class SimplefinPreviewRow(BaseModel):
    simplefin_id: str | None
    occurred_on: date | None
    merchant: str | None
    memo: str | None
    kind: str | None
    total_cents: int | None
    amount_cents: int | None
    pending: bool
    is_pending: bool = False
    status: str | None = None
    is_transfer: bool = False
    import_hash: str | None
    is_duplicate: bool
    error: str | None


class SimplefinPreviewResponse(BaseModel):
    account_id: str
    account_name: str | None
    balance_cents: int | None
    available_balance_cents: int | None = None
    pending_difference_cents: int | None = None
    balance_date: datetime | None
    errors: list[str]
    rows: list[SimplefinPreviewRow]
    valid_count: int
    duplicate_count: int
    error_count: int


class SimplefinCommitRequest(_Strict):
    budget_id: uuid.UUID
    default_line_item_id: uuid.UUID | None = None
    default_income_line_item_id: uuid.UUID | None = None
    skip_duplicates: bool = True
    rows: list[CsvCommitRow] = Field(min_length=1, max_length=10_000)


class SimplefinSyncResponse(BaseModel):
    synced: bool
    skipped_reason: str | None = None
    connected: bool = True
    auto_sync_enabled: bool | None = None
    last_sync_error: str | None = None
    last_balance_date: datetime | None = None
    imported_count: int = 0
    skipped_duplicate_count: int = 0
    skipped_no_budget_count: int = 0
    updated_pending_count: int = 0
    removed_pending_count: int = 0
    balance_cents: int | None = None
    available_balance_cents: int | None = None
    pending_difference_cents: int | None = None
    last_synced_at: datetime | None = None
    errors: list[str] = []


class SimplefinReclassifyResponse(BaseModel):
    updated_count: int
    already_tagged_count: int
    scanned_count: int
