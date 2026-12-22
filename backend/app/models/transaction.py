"""Transactions and their splits across budget line items."""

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
    String,
    UniqueConstraint,
    func,
    text,
)
from sqlalchemy.dialects.postgresql import UUID
from sqlalchemy.orm import Mapped, mapped_column, relationship

from app.models.base import Base, SyncMixin, UUIDPrimaryKeyMixin

TRANSACTION_KINDS = ("income", "expense", "refund")


class Transaction(UUIDPrimaryKeyMixin, SyncMixin, Base):
    __tablename__ = "transactions"
    __table_args__ = (
        UniqueConstraint("id", "user_id", name="uq_transactions_id_user_id"),
        ForeignKeyConstraint(
            ["budget_id", "user_id"],
            ["budgets.id", "budgets.user_id"],
            ondelete="CASCADE",
            name="fk_transactions_budget_id_user_id_budgets",
        ),
        Index("ix_transactions_user_id_updated_at", "user_id", "updated_at"),
        Index("ix_transactions_user_id_occurred_on", "user_id", "occurred_on"),
        Index("ix_transactions_budget_id", "budget_id"),
        # CSV import deduplication: the same imported row can't be stored twice per account.
        Index(
            "uq_transactions_user_id_import_hash",
            "user_id",
            "import_hash",
            unique=True,
            postgresql_where=text("import_hash IS NOT NULL AND deleted_at IS NULL"),
        ),
        Index(
            "ix_transactions_user_id_pending_simplefin",
            "user_id",
            "simplefin_account_id",
            postgresql_where=text("is_pending AND deleted_at IS NULL"),
        ),
        CheckConstraint("kind IN ('income', 'expense', 'refund')", name="kind_valid"),
        CheckConstraint("total_cents > 0", name="total_cents_positive"),
        CheckConstraint("version >= 1", name="version_positive"),
    )

    user_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("users.id", ondelete="CASCADE"), nullable=False, index=True
    )
    budget_id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), nullable=False)
    kind: Mapped[str] = mapped_column(String(16), nullable=False)
    occurred_on: Mapped[date] = mapped_column(Date, nullable=False)
    merchant: Mapped[str | None] = mapped_column(String(200), nullable=True)
    memo: Mapped[str | None] = mapped_column(String(500), nullable=True)
    total_cents: Mapped[int] = mapped_column(BigInteger, nullable=False)
    is_transfer: Mapped[bool] = mapped_column(Boolean, nullable=False, server_default=text("false"))
    is_pending: Mapped[bool] = mapped_column(Boolean, nullable=False, server_default=text("false"))
    simplefin_account_id: Mapped[str | None] = mapped_column(String(255), nullable=True)
    import_hash: Mapped[str | None] = mapped_column(String(128), nullable=True)

    splits: Mapped[list["TransactionSplit"]] = relationship(
        back_populates="transaction",
        cascade="all, delete-orphan",
        passive_deletes=True,
        primaryjoin="Transaction.id == TransactionSplit.transaction_id",
        foreign_keys="TransactionSplit.transaction_id",
    )


class TransactionSplit(UUIDPrimaryKeyMixin, Base):
    """Part of a transaction assigned to one line item.

    Every transaction has one or more splits whose amounts sum to its total
    (enforced by deferred constraint triggers). Splits sync with their parent transaction.
    """

    __tablename__ = "transaction_splits"
    __table_args__ = (
        ForeignKeyConstraint(
            ["transaction_id", "user_id"],
            ["transactions.id", "transactions.user_id"],
            ondelete="CASCADE",
            name="fk_transaction_splits_transaction_id_user_id_transactions",
        ),
        ForeignKeyConstraint(
            ["line_item_id", "user_id"],
            ["line_items.id", "line_items.user_id"],
            name="fk_transaction_splits_line_item_id_user_id_line_items",
        ),
        Index("ix_transaction_splits_transaction_id", "transaction_id"),
        Index("ix_transaction_splits_line_item_id", "line_item_id"),
        CheckConstraint("amount_cents > 0", name="amount_cents_positive"),
    )

    transaction_id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), nullable=False)
    user_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("users.id", ondelete="CASCADE"), nullable=False, index=True
    )
    line_item_id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), nullable=False)
    amount_cents: Mapped[int] = mapped_column(BigInteger, nullable=False)
    memo: Mapped[str | None] = mapped_column(String(500), nullable=True)
    line_item_name_snapshot: Mapped[str | None] = mapped_column(String(120), nullable=True)
    category_group_name_snapshot: Mapped[str | None] = mapped_column(String(120), nullable=True)
    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )
    updated_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )

    transaction: Mapped[Transaction] = relationship(
        back_populates="splits",
        foreign_keys=[transaction_id],
        primaryjoin="TransactionSplit.transaction_id == Transaction.id",
    )
