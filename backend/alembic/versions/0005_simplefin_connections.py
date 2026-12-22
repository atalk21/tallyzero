"""Add simplefin_connections for encrypted SimpleFIN Bridge access URLs and auto-sync settings.

Revision ID: 0005
Revises: 0004
Create Date: 2026-12-21 00:00:00+00:00
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0005"
down_revision: str | None = "0004"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.create_table(
        "simplefin_connections",
        sa.Column("id", postgresql.UUID(as_uuid=True), primary_key=True, server_default=sa.text("gen_random_uuid()")),
        sa.Column(
            "user_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("users.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column("access_url_enc", sa.Text(), nullable=False),
        sa.Column("selected_account_id", sa.String(length=255), nullable=True),
        sa.Column("selected_account_name", sa.String(length=255), nullable=True),
        sa.Column("last_synced_at", sa.DateTime(timezone=True), nullable=True),
        sa.Column("last_balance_cents", sa.BigInteger(), nullable=True),
        sa.Column("last_balance_date", sa.DateTime(timezone=True), nullable=True),
        sa.Column("auto_sync_enabled", sa.Boolean(), nullable=False, server_default=sa.text("false")),
        sa.Column("sync_interval_hours", sa.Integer(), nullable=False, server_default=sa.text("6")),
        sa.Column("default_expense_line_name", sa.String(length=120), nullable=True),
        sa.Column("default_income_line_name", sa.String(length=120), nullable=True),
        sa.Column("last_sync_error", sa.Text(), nullable=True),
        sa.Column("last_imported_count", sa.Integer(), nullable=False, server_default=sa.text("0")),
        sa.Column("created_at", sa.DateTime(timezone=True), nullable=False, server_default=sa.text("now()")),
        sa.Column("updated_at", sa.DateTime(timezone=True), nullable=False, server_default=sa.text("now()")),
        sa.UniqueConstraint("user_id", name="uq_simplefin_connections_user_id"),
        sa.CheckConstraint("sync_interval_hours BETWEEN 1 AND 24", name="sync_interval_hours_range"),
    )


def downgrade() -> None:
    op.drop_table("simplefin_connections")
