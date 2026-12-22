"""Append-only change log that feeds the multi-device sync endpoint."""

import uuid
from datetime import datetime

from sqlalchemy import BigInteger, CheckConstraint, DateTime, ForeignKey, Identity, Index, String, func, text
from sqlalchemy.dialects.postgresql import UUID
from sqlalchemy.orm import Mapped, mapped_column

from app.models.base import Base

SYNC_ENTITY_TYPES = ("budgets", "category_groups", "line_items", "recurring_bills", "transactions")


class SyncChange(Base):
    __tablename__ = "sync_changes"
    __table_args__ = (
        Index("ix_sync_changes_user_id_seq", "user_id", "seq"),
        CheckConstraint(
            "entity_type IN ('budgets', 'category_groups', 'line_items', 'recurring_bills', 'transactions')",
            name="entity_type_valid",
        ),
        CheckConstraint("operation IN ('upsert', 'delete')", name="operation_valid"),
    )

    seq: Mapped[int] = mapped_column(BigInteger, Identity(always=False), primary_key=True)
    user_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("users.id", ondelete="CASCADE"), nullable=False
    )
    entity_type: Mapped[str] = mapped_column(String(32), nullable=False)
    entity_id: Mapped[uuid.UUID] = mapped_column(UUID(as_uuid=True), nullable=False)
    operation: Mapped[str] = mapped_column(String(8), nullable=False)
    changed_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )
    # Transaction that wrote the change; lets the feed stop at a safe commit watermark.
    xid: Mapped[int] = mapped_column(
        BigInteger, nullable=False, server_default=text("pg_current_xact_id()::text::bigint")
    )
