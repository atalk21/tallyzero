"""Add starting checking balance, liquidity transfer flag and SimpleFIN available balance.

Revision ID: 0006_reconciliation_and_transfers
Revises: 0005_simplefin_connections
Create Date: 2026-12-21
"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op

revision: str = "0006"
down_revision: Union[str, None] = "0005"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    op.add_column(
        "budgets",
        sa.Column(
            "starting_checking_balance_cents",
            sa.BigInteger(),
            nullable=False,
            server_default=sa.text("0"),
        ),
    )
    op.add_column(
        "transactions",
        sa.Column(
            "is_transfer",
            sa.Boolean(),
            nullable=False,
            server_default=sa.text("false"),
        ),
    )
    op.add_column(
        "simplefin_connections",
        sa.Column(
            "last_available_balance_cents",
            sa.BigInteger(),
            nullable=True,
        ),
    )


def downgrade() -> None:
    op.drop_column("simplefin_connections", "last_available_balance_cents")
    op.drop_column("transactions", "is_transfer")
    op.drop_column("budgets", "starting_checking_balance_cents")
