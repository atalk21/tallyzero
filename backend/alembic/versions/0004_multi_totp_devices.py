"""Add user_totp_devices table for multiple named TOTP authenticators per account.

Revision ID: 0004
Revises: 0003
Create Date: 2026-12-21 00:00:00+00:00
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0004"
down_revision: str | None = "0003"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.create_table(
        "user_totp_devices",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
        ),
        sa.Column(
            "user_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("users.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column("label", sa.String(length=100), nullable=False),
        sa.Column("secret_enc", sa.Text(), nullable=False),
        sa.Column("is_verified", sa.Boolean(), nullable=False, server_default=sa.text("false")),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("now()"),
        ),
        sa.Column("last_used_at", sa.DateTime(timezone=True), nullable=True),
    )
    op.create_index("ix_user_totp_devices_user_id", "user_totp_devices", ["user_id"])

    # Migrate any existing single-secret users cleanly into user_totp_devices.
    op.execute(
        sa.text(
            """
            INSERT INTO user_totp_devices (user_id, label, secret_enc, is_verified, created_at)
            SELECT id, 'Authenticator', totp_secret_enc, totp_enabled, updated_at
            FROM users
            WHERE totp_secret_enc IS NOT NULL
            """
        )
    )


def downgrade() -> None:
    op.drop_index("ix_user_totp_devices_user_id", table_name="user_totp_devices")
    op.drop_table("user_totp_devices")
