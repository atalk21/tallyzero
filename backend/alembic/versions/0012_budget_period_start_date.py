"""Add optional period_start_date to budgets.

Lets each budget month optionally start on a custom date (for example, when a
first paycheck posts a day or two before the 1st). NULL defaults to YYYY-MM-01.

Revision ID: 0012
Revises: 0011
Create Date: 2026-12-29
"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op

revision: str = "0012"
down_revision: Union[str, None] = "0011"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    op.add_column("budgets", sa.Column("period_start_date", sa.Date(), nullable=True))


def downgrade() -> None:
    op.drop_column("budgets", "period_start_date")
