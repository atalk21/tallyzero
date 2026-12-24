"""SimpleFIN Bridge connection (one per account, Access URL stored encrypted)."""

import uuid
from datetime import datetime

from sqlalchemy import BigInteger, Boolean, CheckConstraint, DateTime, ForeignKey, Integer, String, Text, text
from sqlalchemy.dialects.postgresql import UUID
from sqlalchemy.orm import Mapped, mapped_column

from app.models.base import Base, TimestampMixin, UUIDPrimaryKeyMixin


class SimplefinConnection(UUIDPrimaryKeyMixin, TimestampMixin, Base):
    __tablename__ = "simplefin_connections"
    __table_args__ = (
        CheckConstraint("sync_interval_hours BETWEEN 1 AND 24", name="sync_interval_hours_range"),
    )

    user_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("users.id", ondelete="CASCADE"), nullable=False, unique=True
    )
    # SimpleFIN Access URL (contains Basic Auth credentials), encrypted with MultiFernet.
    access_url_enc: Mapped[str] = mapped_column(Text, nullable=False)
    selected_account_id: Mapped[str | None] = mapped_column(String(255), nullable=True)
    selected_account_name: Mapped[str | None] = mapped_column(String(255), nullable=True)
    last_synced_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    last_balance_cents: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    last_available_balance_cents: Mapped[int | None] = mapped_column(BigInteger, nullable=True)
    last_balance_date: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    auto_sync_enabled: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True, server_default=text("true"))
    sync_interval_hours: Mapped[int] = mapped_column(Integer, nullable=False, server_default=text("6"))
    default_expense_line_name: Mapped[str | None] = mapped_column(String(120), nullable=True)
    default_income_line_name: Mapped[str | None] = mapped_column(String(120), nullable=True)
    last_sync_error: Mapped[str | None] = mapped_column(Text, nullable=True)
    last_imported_count: Mapped[int] = mapped_column(Integer, nullable=False, server_default=text("0"))
