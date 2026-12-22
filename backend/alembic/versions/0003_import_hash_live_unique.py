"""Import-hash uniqueness applies to live transactions only.

Revision ID: 0003
Revises: 0002
Create Date: 2026-12-21

A soft-deleted imported transaction should not block re-importing the same CSV
row, so the partial unique index on (user_id, import_hash) now also requires
deleted_at IS NULL.
"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op

revision: str = "0003"
down_revision: Union[str, None] = "0002"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    op.drop_index("uq_transactions_user_id_import_hash", table_name="transactions")
    op.create_index(
        "uq_transactions_user_id_import_hash",
        "transactions",
        ["user_id", "import_hash"],
        unique=True,
        postgresql_where=sa.text("import_hash IS NOT NULL AND deleted_at IS NULL"),
    )


def downgrade() -> None:
    op.drop_index("uq_transactions_user_id_import_hash", table_name="transactions")
    op.create_index(
        "uq_transactions_user_id_import_hash",
        "transactions",
        ["user_id", "import_hash"],
        unique=True,
        postgresql_where=sa.text("import_hash IS NOT NULL"),
    )
