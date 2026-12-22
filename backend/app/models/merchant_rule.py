"""Per-user merchant auto-categorization rules."""

import uuid

from sqlalchemy import CheckConstraint, ForeignKey, Index, String, func, text
from sqlalchemy.dialects.postgresql import UUID
from sqlalchemy.orm import Mapped, mapped_column

from app.models.base import Base, TimestampMixin, UUIDPrimaryKeyMixin

MATCH_TYPES = ("contains", "exact")


class MerchantRule(UUIDPrimaryKeyMixin, TimestampMixin, Base):
    __tablename__ = "merchant_rules"
    __table_args__ = (
        Index("ix_merchant_rules_user_id", "user_id"),
        Index("uq_merchant_rules_user_pattern", "user_id", func.lower("merchant_pattern"), unique=True),
        CheckConstraint("match_type IN ('contains', 'exact')", name="match_type_valid"),
        CheckConstraint("char_length(merchant_pattern) BETWEEN 1 AND 200", name="pattern_length"),
        CheckConstraint("char_length(category_group_name) BETWEEN 1 AND 120", name="group_name_length"),
        CheckConstraint("char_length(line_item_name) BETWEEN 1 AND 120", name="line_item_name_length"),
    )

    user_id: Mapped[uuid.UUID] = mapped_column(
        UUID(as_uuid=True), ForeignKey("users.id", ondelete="CASCADE"), nullable=False
    )
    merchant_pattern: Mapped[str] = mapped_column(String(200), nullable=False)
    match_type: Mapped[str] = mapped_column(String(16), nullable=False, server_default=text("'contains'"))
    category_group_name: Mapped[str] = mapped_column(String(120), nullable=False)
    line_item_name: Mapped[str] = mapped_column(String(120), nullable=False)
