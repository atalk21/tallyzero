"""Request/response models for transactions, CSV import and reports."""

import uuid
from datetime import date, datetime
from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field

PositiveCents = Annotated[int, Field(strict=True, gt=0, le=10**15)]
NonNegCents = Annotated[int, Field(strict=True, ge=0, le=10**15)]
TxKind = Literal["income", "expense", "refund"]


class _Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)


class SplitIn(_Strict):
    line_item_id: uuid.UUID
    amount_cents: PositiveCents
    memo: str | None = Field(default=None, max_length=500)


class TransactionCreate(_Strict):
    budget_id: uuid.UUID
    kind: TxKind
    occurred_on: date
    merchant: str | None = Field(default=None, max_length=200)
    memo: str | None = Field(default=None, max_length=500)
    total_cents: PositiveCents
    is_transfer: bool = False
    is_pending: bool = False
    splits: list[SplitIn] = Field(default_factory=list, max_length=100)
    id: uuid.UUID | None = None


class TransactionUpdate(_Strict):
    version: int = Field(ge=1)
    budget_id: uuid.UUID | None = None
    kind: TxKind | None = None
    occurred_on: date | None = None
    merchant: str | None = Field(default=None, max_length=200)
    memo: str | None = Field(default=None, max_length=500)
    total_cents: PositiveCents | None = None
    is_transfer: bool | None = None
    is_pending: bool | None = None
    splits: list[SplitIn] | None = Field(default=None, min_length=1, max_length=100)


class SplitOut(BaseModel):
    id: uuid.UUID
    line_item_id: uuid.UUID
    line_item_name: str | None
    group_id: uuid.UUID | None
    group_name: str | None
    amount_cents: int
    memo: str | None


class TransactionOut(BaseModel):
    id: uuid.UUID
    budget_id: uuid.UUID
    kind: TxKind
    occurred_on: date
    merchant: str | None
    memo: str | None
    total_cents: int
    is_transfer: bool = False
    is_pending: bool = False
    import_hash: str | None
    version: int
    created_at: datetime
    updated_at: datetime
    splits: list[SplitOut]


class TransactionList(BaseModel):
    items: list[TransactionOut]
    total: int
    limit: int
    offset: int


# ------------------------------------------------------------------ CSV import
class CsvMapping(_Strict):
    date: str | None = None
    merchant: str | None = None
    amount: str | None = None
    debit: str | None = None
    credit: str | None = None
    memo: str | None = None
    kind: str | None = None


class CsvPreviewRequest(_Strict):
    csv_text: str = Field(min_length=1, max_length=5_000_000)
    budget_id: uuid.UUID | None = None
    auto_route_by_date: bool = False
    mapping: CsvMapping | None = None
    invert_sign: bool = False
    date_format: str | None = Field(default=None, max_length=40)


class CsvPreviewRow(BaseModel):
    row_number: int
    occurred_on: date | None
    merchant: str | None
    memo: str | None
    kind: TxKind | None
    total_cents: int | None
    import_hash: str | None
    is_duplicate: bool
    error: str | None


class CsvPreviewMonthSummary(BaseModel):
    year: int
    month: int
    row_count: int
    valid_count: int
    duplicate_count: int
    budget_exists: bool
    budget_id: uuid.UUID | None = None


class CsvPreviewResponse(BaseModel):
    detected_headers: list[str]
    suggested_mapping: CsvMapping
    rows: list[CsvPreviewRow]
    valid_count: int
    duplicate_count: int
    error_count: int
    months: list[CsvPreviewMonthSummary] = Field(default_factory=list)


class CsvCommitRow(_Strict):
    occurred_on: date
    merchant: str | None = Field(default=None, max_length=200)
    memo: str | None = Field(default=None, max_length=500)
    kind: TxKind
    total_cents: PositiveCents
    is_transfer: bool = False
    is_pending: bool = False
    line_item_id: uuid.UUID | None = None
    line_item_name: str | None = Field(default=None, max_length=120)
    import_hash: str | None = Field(default=None, max_length=128)


class CsvCommitRequest(_Strict):
    budget_id: uuid.UUID | None = None
    auto_route_by_date: bool = False
    default_line_item_id: uuid.UUID | None = None
    default_income_line_item_id: uuid.UUID | None = None
    default_expense_line_item_name: str | None = Field(default=None, max_length=120)
    default_income_line_item_name: str | None = Field(default=None, max_length=120)
    skip_duplicates: bool = True
    rows: list[CsvCommitRow] = Field(min_length=1, max_length=10_000)


class CsvCommitResponse(BaseModel):
    imported_count: int
    skipped_duplicate_count: int
    updated_pending_count: int = 0
    removed_pending_count: int = 0
    transactions: list[TransactionOut]
    transaction_ids: list[uuid.UUID] = Field(default_factory=list)
    budgets_created: list[str] = Field(default_factory=list)
    months_touched: list[str] = Field(default_factory=list)


# ------------------------------------------------------------------ reports
class ReportLine(BaseModel):
    line_item_id: uuid.UUID
    name: str
    planned_cents: int
    actual_cents: int
    remaining_cents: int
    share_bps: int


class ReportGroup(BaseModel):
    group_id: uuid.UUID
    name: str
    kind: Literal["expense", "savings"]
    planned_cents: int
    actual_cents: int
    share_bps: int
    line_items: list[ReportLine]


class SpendingReport(BaseModel):
    year: int
    month: int
    currency_code: str
    total_income_planned_cents: int
    total_income_actual_cents: int
    total_spent_planned_cents: int
    total_spent_actual_cents: int
    net_actual_cents: int
    groups: list[ReportGroup]


class TrendMonth(BaseModel):
    year: int
    month: int
    has_budget: bool
    planned_income_cents: int
    actual_income_cents: int
    planned_outflow_cents: int
    actual_spent_cents: int
    net_actual_cents: int


class TrendReport(BaseModel):
    months: list[TrendMonth]
