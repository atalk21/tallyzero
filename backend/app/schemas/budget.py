"""Request/response models for budgets, groups, line items, recurring bills and sync."""

import uuid
from datetime import date, datetime
from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator

# Integer cents only: strict=True rejects floats (e.g. 12.5) and numeric strings.
Cents = Annotated[int, Field(strict=True, ge=0, le=10**15)]
SignedCents = Annotated[int, Field(strict=True, ge=-(10**15), le=10**15)]
Name = Annotated[str, Field(min_length=1, max_length=120)]
GroupKind = Literal["income", "expense", "savings"]
RecurringCadence = Literal["monthly", "semi_annual", "annual"]
BudgetStatus = Literal["unassigned", "balanced", "over_allocated"]


class _Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)


# ------------------------------------------------------------------ budgets
class BudgetCreate(_Strict):
    year: int = Field(ge=1970, le=2200)
    month: int = Field(ge=1, le=12)
    currency_code: str = Field(default="USD", min_length=3, max_length=3)
    id: uuid.UUID | None = None
    seed_default_groups: bool = False
    apply_recurring_bills: bool = False
    starting_checking_balance_cents: SignedCents = 0
    period_start_date: date | None = None

    @field_validator("currency_code")
    @classmethod
    def _currency(cls, v: str) -> str:
        v = v.upper()
        if not (len(v) == 3 and v.isalpha() and v.isascii()):
            raise ValueError("currency_code must be a 3-letter code")
        return v


class BudgetUpdate(_Strict):
    version: int = Field(ge=1)
    currency_code: str | None = Field(default=None, min_length=3, max_length=3)
    starting_checking_balance_cents: SignedCents | None = None
    period_start_date: date | None = None

    @field_validator("currency_code")
    @classmethod
    def _currency(cls, v: str | None) -> str | None:
        if v is None:
            return None
        return BudgetCreate._currency(v)


class BudgetCopyRequest(_Strict):
    period_start_date: date | None = None


class BudgetSummary(BaseModel):
    id: uuid.UUID
    year: int
    month: int
    currency_code: str
    period_start_date: date | None = None
    version: int
    updated_at: datetime
    planned_income_cents: int
    planned_expense_cents: int
    planned_savings_cents: int
    planned_outflow_cents: int
    left_to_budget_cents: int
    status: BudgetStatus
    starting_checking_balance_cents: int = 0
    actual_income_cents: int
    actual_spent_cents: int
    transfer_in_cents: int = 0
    transfer_out_cents: int = 0
    net_transfers_cents: int = 0
    checking_balance_cents: int = Field(
        description="starting_checking_balance_cents + actual_income_cents - actual_spent_cents + transfer_in_cents - transfer_out_cents."
    )
    transaction_count: int = Field(
        default=0,
        description="Number of live tracked transactions in this budget month (used for reset/overwrite warnings).",
    )


class LineItemOut(BaseModel):
    id: uuid.UUID
    group_id: uuid.UUID
    budget_id: uuid.UUID
    name: str
    planned_cents: int
    actual_cents: int = Field(description="Sum of splits from non-deleted transactions on this line item.")
    spent_cents: int = Field(description="Alias of actual_cents (for income lines this is the amount received).")
    remaining_cents: int = Field(description="planned_cents - actual_cents.")
    is_sinking_fund: bool
    sinking_target_cents: int | None
    sinking_carryover_cents: int
    sinking_available_cents: int | None = Field(
        description="carryover + planned - actual for sinking funds; null otherwise."
    )
    due_day: int | None
    recurring_bill_id: uuid.UUID | None
    auto_remainder: bool = False
    archived_at: datetime | None = None
    sort_order: int
    version: int
    created_at: datetime
    updated_at: datetime


class GroupOut(BaseModel):
    id: uuid.UUID
    budget_id: uuid.UUID
    name: str
    kind: GroupKind
    sort_order: int
    version: int
    created_at: datetime
    updated_at: datetime
    planned_cents: int
    actual_cents: int
    line_items: list[LineItemOut]


class BudgetDetail(BudgetSummary):
    created_at: datetime
    groups: list[GroupOut]


# ------------------------------------------------------------------ groups
class GroupCreate(_Strict):
    name: Name
    kind: GroupKind
    sort_order: int | None = None
    id: uuid.UUID | None = None


class GroupUpdate(_Strict):
    version: int = Field(ge=1)
    name: Name | None = None
    sort_order: int | None = None


class GroupReorder(_Strict):
    group_ids: list[uuid.UUID] = Field(max_length=1000)


class LineItemReorder(_Strict):
    line_item_ids: list[uuid.UUID] = Field(max_length=5000)


# ------------------------------------------------------------------ line items
class LineItemCreate(_Strict):
    name: Name
    planned_cents: Cents = 0
    is_sinking_fund: bool = False
    sinking_target_cents: Cents | None = None
    sinking_carryover_cents: SignedCents = 0
    due_day: int | None = Field(default=None, ge=1, le=31)
    recurring_bill_id: uuid.UUID | None = None
    auto_remainder: bool = False
    sort_order: int | None = None
    id: uuid.UUID | None = None


class LineItemUpdate(_Strict):
    version: int = Field(ge=1)
    name: Name | None = None
    planned_cents: Cents | None = None
    is_sinking_fund: bool | None = None
    sinking_target_cents: Cents | None = None
    sinking_carryover_cents: SignedCents | None = None
    due_day: int | None = Field(default=None, ge=1, le=31)
    recurring_bill_id: uuid.UUID | None = None
    auto_remainder: bool | None = None
    sort_order: int | None = None
    group_id: uuid.UUID | None = None


# ------------------------------------------------------------------ recurring bills
class RecurringBillCreate(_Strict):
    name: Name
    category_group_name: str | None = Field(default=None, max_length=120)
    amount_cents: Cents
    due_day: int = Field(ge=1, le=31)
    cadence: RecurringCadence = "monthly"
    due_month: int | None = Field(default=None, ge=1, le=12)
    last_paid_amount_cents: Cents | None = None
    line_item_name: str | None = Field(default=None, max_length=120)
    is_active: bool = True
    id: uuid.UUID | None = None

    @field_validator("line_item_name")
    @classmethod
    def _blank_line_item_create(cls, v: str | None) -> str | None:
        return (v or "").strip() or None


class RecurringBillUpdate(_Strict):
    version: int = Field(ge=1)
    name: Name | None = None
    category_group_name: str | None = Field(default=None, max_length=120)
    amount_cents: Cents | None = None
    due_day: int | None = Field(default=None, ge=1, le=31)
    cadence: RecurringCadence | None = None
    due_month: int | None = Field(default=None, ge=1, le=12)
    last_paid_amount_cents: Cents | None = None
    line_item_name: str | None = Field(default=None, max_length=120)
    is_active: bool | None = None

    @field_validator("line_item_name")
    @classmethod
    def _blank_line_item_update(cls, v: str | None) -> str | None:
        return (v or "").strip() or None


class RecurringBillOut(BaseModel):
    id: uuid.UUID
    name: str
    category_group_name: str | None
    amount_cents: int
    due_day: int
    cadence: RecurringCadence
    due_month: int | None
    last_paid_amount_cents: int | None
    monthly_set_aside_cents: int
    next_due_date: date
    line_item_name: str | None = None
    is_active: bool
    version: int
    created_at: datetime
    updated_at: datetime


class ApplyRecurringResult(BaseModel):
    added_count: int
    skipped_count: int
    budget: BudgetDetail


# ------------------------------------------------------------------ sync
class SyncChangeOut(BaseModel):
    seq: int
    entity_type: str
    entity_id: uuid.UUID
    operation: Literal["upsert", "delete"]
    changed_at: datetime
    record: dict | None


class SyncChangesOut(BaseModel):
    changes: list[SyncChangeOut]
    next_seq: int
    has_more: bool
