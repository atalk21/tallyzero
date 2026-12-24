"""Let a recurring bill designate the budget line item it feeds into.

Adds nullable recurring_bills.line_item_name. When set, the bill's amount is added on top of
that line item (inside category_group_name) in any month the bill is due, instead of the bill
getting a line item of its own. NULL keeps the previous behaviour (the line item is the bill's
own name).

Revision ID: 0011
Revises: 0010
Create Date: 2026-12-23
"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op

revision: str = "0011"
down_revision: Union[str, None] = "0010"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    op.add_column("recurring_bills", sa.Column("line_item_name", sa.String(length=120), nullable=True))
    op.create_check_constraint(
        "line_item_name_length",
        "recurring_bills",
        "line_item_name IS NULL OR char_length(line_item_name) BETWEEN 1 AND 120",
    )


def downgrade() -> None:
    op.drop_constraint("line_item_name_length", "recurring_bills", type_="check")
    op.drop_column("recurring_bills", "line_item_name")
