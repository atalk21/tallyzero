"""Refund transactions: allow transactions.kind = 'refund'.

A refund is money returned against an expense or savings line item. It is stored
with a positive total_cents like every other transaction; its effect is applied
as a negative amount in line-item actuals, budget spending and reports.

Revision ID: 0009
Revises: 0008
Create Date: 2026-12-21
"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op

revision: str = "0009"
down_revision: Union[str, None] = "0008"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None

# The original constraint was created as "ck_transactions_kind_valid", which the metadata
# naming convention ("ck_%(table_name)s_%(constraint_name)s") expanded once more, so in the
# database it is named "ck_transactions_ck_transactions_kind_valid". Look the name up instead
# of assuming it, and recreate it under that same doubled name so the chain stays consistent.
NEW_KINDS = "kind IN ('income', 'expense', 'refund')"
OLD_KINDS = "kind IN ('income', 'expense')"


def _kind_check_names() -> list[str]:
    rows = op.get_bind().execute(
        sa.text(
            "SELECT conname FROM pg_constraint "
            "WHERE conrelid = 'transactions'::regclass AND contype = 'c' "
            "AND pg_get_constraintdef(oid) ILIKE '%kind%'"
        )
    )
    return [r[0] for r in rows]


def _replace(expr: str) -> None:
    for name in _kind_check_names():
        op.execute(f'ALTER TABLE transactions DROP CONSTRAINT "{name}"')
    op.execute(f"ALTER TABLE transactions ADD CONSTRAINT ck_transactions_ck_transactions_kind_valid CHECK ({expr})")


def upgrade() -> None:
    _replace(NEW_KINDS)


def downgrade() -> None:
    # Refunds are inflows; without refund support they fall back to income so no row is lost.
    op.execute("UPDATE transactions SET kind = 'income' WHERE kind = 'refund'")
    _replace(OLD_KINDS)
