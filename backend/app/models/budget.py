"""Monthly budgets, category groups, line items and recurring bill templates."""

import uuid
from datetime import date, datetime

from sqlalchemy import (
    BigInteger,
    Boolean,
    CheckConstraint,
    Date,
    DateTime,
    ForeignKey,
    ForeignKeyConstraint,
    Index,
    Integer,
    SmallInteger,
    String,
    UniqueConstraint,
    text,
)
from sqlalchemy.dialects.postgresql import UUID
from sqlalchemy.orm import Mapped, mapped_column, relationship

from app.models.base import Base, SyncMixin, UUIDPrimaryKeyMixin

GROUP_KINDS = ("income", "expense", "savings")
RECURRING_CADENCES = ("monthly", "semi_annual", "annual")


class Budget(UUIDPrimaryKeyMixin, SyncMixin, Base):
    __tablename__ = "budgets"
    __table_args__ = (
        UniqueConstraint("id", "user_id", name="uq_budgets_id_user_id"),
        # One live budget per account per month; soft-deleted months may be recreated.
        Index(
            "uq_budgets_user_id_year_month_live",
            "user_id",
            "year",
            "month",
            unique=True,
            postgresql_where=text("deleted_at IS NULL"),
        ),
        Index("ix_budgets_user_id_updated_at", "user_id", "updated_at"),
        CheckConstraint("month BETWEEN 1 AND 12", name="month_range"),
        CheckConstraint("year BETWEEN 1970 AND 2200", name="year_range"),
        CheckConstraint("currency_code ~ '^[A-Z]{3}$'", name="currency_code_format"),
        CheckConstraint("version >= 1", name="version_positive"),
    )

    user_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("users.id", ondelete="CASCADE"), nullable=False, index=True
    )
    year: Mapped[int] = mapped_column(SmallInteger, nullable=False)
    month: Mapped[int] = mapped_column(SmallInteger, nullable=False)
    currency_code: Mapped[str] = mapped_column(String(3), nullable=False, server_default=text("'USD'"))
    starting_checking_balance_cents: Mapped[int] = mapped_column(
        BigInteger, nullable=False, server_default=text("0")
    )
    period_start_date: Mapped[date | None] = mapped_column(Date, nullable=True)

    groups: Mapped[list["CategoryGroup"]] = relationship(
        back_populates="budget",
        cascade="all, delete-orphan",
        passive_deletes=True,
        primaryjoin="Budget.id == CategoryGroup.budget_id",
        foreign_keys="CategoryGroup.budget_id",
    )


class CategoryGroup(UUIDPrimaryKeyMixin, SyncMixin, Base):
    __tablename__ = "category_groups"
    __table_args__ = (
        UniqueConstraint("id", "user_id", name="uq_category_groups_id_user_id"),
        UniqueConstraint("id", "budget_id", name="uq_category_groups_id_budget_id"),
        ForeignKeyConstraint(
            ["budget_id", "user_id"],
            ["budgets.id", "budgets.user_id"],
            ondelete="CASCADE",
            name="fk_category_groups_budget_id_user_id_budgets",
        ),
        Index("ix_category_groups_user_id_updated_at", "user_id", "updated_at"),
        Index("ix_category_groups_budget_id", "budget_id"),
        CheckConstraint("kind IN ('income', 'expense', 'savings')", name="kind_valid"),
        CheckConstraint("char_length(name) BETWEEN 1 AND 120", name="name_length"),
        CheckConstraint("version >= 1", name="version_positive"),
    )

    budget_id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), nullable=False)
    user_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("users.id", ondelete="CASCADE"), nullable=False, index=True
    )
    name: Mapped[str] = mapped_column(String(120), nullable=False)
    kind: Mapped[str] = mapped_column(String(16), nullable=False)
    sort_order: Mapped[int] = mapped_column(Integer, nullable=False, server_default=text("0"))

    budget: Mapped[Budget] = relationship(
        back_populates="groups", foreign_keys=[budget_id], primaryjoin="CategoryGroup.budget_id == Budget.id"
    )
    line_items: Mapped[list["LineItem"]] = relationship(
        back_populates="group",
        cascade="all, delete-orphan",
        passive_deletes=True,
        primaryjoin="CategoryGroup.id == LineItem.group_id",
        foreign_keys="LineItem.group_id",
    )


class RecurringBill(UUIDPrimaryKeyMixin, SyncMixin, Base):
    __tablename__ = "recurring_bills"
    __table_args__ = (
        UniqueConstraint("id", "user_id", name="uq_recurring_bills_id_user_id"),
        Index("ix_recurring_bills_user_id_updated_at", "user_id", "updated_at"),
        CheckConstraint("amount_cents >= 0", name="amount_cents_non_negative"),
        CheckConstraint("due_day BETWEEN 1 AND 31", name="due_day_range"),
        CheckConstraint("cadence IN ('monthly', 'semi_annual', 'annual')", name="cadence_valid"),
        CheckConstraint("due_month IS NULL OR due_month BETWEEN 1 AND 12", name="due_month_range"),
        CheckConstraint(
            "last_paid_amount_cents IS NULL OR last_paid_amount_cents >= 0",
            name="last_paid_amount_cents_non_negative",
        ),
        CheckConstraint("char_length(name) BETWEEN 1 AND 120", name="name_length"),
        CheckConstraint("version >= 1", name="version_positive"),
    )

    user_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("users.id", ondelete="CASCADE"), nullable=False, index=True
    )
    name: Mapped[str] = mapped_column(String(120), nullable=False)
    category_group_name: Mapped[str | None] = mapped_column(String(120), nullable=True)
    amount_cents: Mapped[int] = mapped_column(BigInteger, nullable=False)
    due_day: Mapped[int] = mapped_column(SmallInteger, nullable=False)
    cadence: Mapped[str] = mapped_column(String(16), nullable=False, server_default=text("'monthly'"))
    due_month: Mapped[int | None] = mapped_column(SmallInteger, nullable=True)
    last_paid_amount_cents: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    # Optional designated budget line item (inside category_group_name) this bill is added to.
    # NULL means the bill gets a line item named after itself (legacy behaviour).
    line_item_name: Mapped[str | None] = mapped_column(String(120), nullable=True)
    is_active: Mapped[bool] = mapped_column(Boolean, nullable=False, server_default=text("true"))


class LineItem(UUIDPrimaryKeyMixin, SyncMixin, Base):
    __tablename__ = "line_items"
    __table_args__ = (
        UniqueConstraint("id", "user_id", name="uq_line_items_id_user_id"),
        ForeignKeyConstraint(
            ["group_id", "user_id"],
            ["category_groups.id", "category_groups.user_id"],
            ondelete="CASCADE",
            name="fk_line_items_group_id_user_id_category_groups",
        ),
        ForeignKeyConstraint(
            ["group_id", "budget_id"],
            ["category_groups.id", "category_groups.budget_id"],
            ondelete="CASCADE",
            name="fk_line_items_group_id_budget_id_category_groups",
        ),
        ForeignKeyConstraint(
            ["budget_id", "user_id"],
            ["budgets.id", "budgets.user_id"],
            ondelete="CASCADE",
            name="fk_line_items_budget_id_user_id_budgets",
        ),
        ForeignKeyConstraint(
            ["recurring_bill_id", "user_id"],
            ["recurring_bills.id", "recurring_bills.user_id"],
            name="fk_line_items_recurring_bill_id_user_id_recurring_bills",
        ),
        Index("ix_line_items_user_id_updated_at", "user_id", "updated_at"),
        Index("ix_line_items_budget_id", "budget_id"),
        Index("ix_line_items_group_id", "group_id"),
        Index(
            "uq_line_items_budget_auto_remainder",
            "budget_id",
            unique=True,
            postgresql_where=text("auto_remainder IS TRUE AND deleted_at IS NULL AND archived_at IS NULL"),
        ),
        CheckConstraint("planned_cents >= 0", name="planned_cents_non_negative"),
        CheckConstraint(
            "sinking_target_cents IS NULL OR sinking_target_cents >= 0", name="sinking_target_cents_non_negative"
        ),
        CheckConstraint("due_day IS NULL OR due_day BETWEEN 1 AND 31", name="due_day_range"),
        CheckConstraint("char_length(name) BETWEEN 1 AND 120", name="name_length"),
        CheckConstraint("version >= 1", name="version_positive"),
    )

    group_id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), nullable=False)
    budget_id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), nullable=False)
    user_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("users.id", ondelete="CASCADE"), nullable=False, index=True
    )
    name: Mapped[str] = mapped_column(String(120), nullable=False)
    planned_cents: Mapped[int] = mapped_column(BigInteger, nullable=False, server_default=text("0"))
    is_sinking_fund: Mapped[bool] = mapped_column(Boolean, nullable=False, server_default=text("false"))
    sinking_target_cents: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    # May be negative if a sinking fund was overspent in an earlier month.
    sinking_carryover_cents: Mapped[int] = mapped_column(BigInteger, nullable=False, server_default=text("0"))
    due_day: Mapped[int | None] = mapped_column(SmallInteger, nullable=True)
    sort_order: Mapped[int] = mapped_column(Integer, nullable=False, server_default=text("0"))
    recurring_bill_id: Mapped[uuid.UUID | None] = mapped_column(UUID(as_uuid=True), nullable=True)
    auto_remainder: Mapped[bool] = mapped_column(Boolean, nullable=False, server_default=text("false"))
    archived_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)

    group: Mapped[CategoryGroup] = relationship(
        back_populates="line_items", foreign_keys=[group_id], primaryjoin="LineItem.group_id == CategoryGroup.id"
    )
