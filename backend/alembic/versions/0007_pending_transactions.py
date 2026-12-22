"""Track pending bank transactions and the SimpleFIN account they came from.

Revision ID: 0007
Revises: 0006
Create Date: 2026-12-21
"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op

revision: str = "0007"
down_revision: Union[str, None] = "0006"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    op.add_column(
        "transactions",
        sa.Column("is_pending", sa.Boolean(), nullable=False, server_default=sa.text("false")),
    )
    # Stored import hashes are SHA-256 digests, so they cannot be prefix-matched to a
    # SimpleFIN account. Recording the account id lets pending reconciliation (upgrade on
    # post, removal of dropped holds) stay scoped to the account that was synced.
    op.add_column(
        "transactions",
        sa.Column("simplefin_account_id", sa.String(255), nullable=True),
    )
    op.create_index(
        "ix_transactions_user_id_pending_simplefin",
        "transactions",
        ["user_id", "simplefin_account_id"],
        postgresql_where=sa.text("is_pending AND deleted_at IS NULL"),
    )


def downgrade() -> None:
    op.drop_index("ix_transactions_user_id_pending_simplefin", table_name="transactions")
    op.drop_column("transactions", "simplefin_account_id")
    op.drop_column("transactions", "is_pending")
