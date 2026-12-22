"""UX upgrades: auto_remainder, archived line items, split snapshots, merchant rules, recurring cadences.

Revision ID: 0008
Revises: 0007
Create Date: 2026-12-21
"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0008"
down_revision: Union[str, None] = "0007"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    # 1. line_items: auto_remainder + archived_at
    op.add_column(
        "line_items",
        sa.Column("auto_remainder", sa.Boolean(), nullable=False, server_default=sa.text("false")),
    )
    op.add_column(
        "line_items",
        sa.Column("archived_at", sa.DateTime(timezone=True), nullable=True),
    )
    op.create_index(
        "uq_line_items_budget_auto_remainder",
        "line_items",
        ["budget_id"],
        unique=True,
        postgresql_where=sa.text("auto_remainder IS TRUE AND deleted_at IS NULL AND archived_at IS NULL"),
    )

    # 2. transaction_splits: snapshot line item & category group names for historical preservation
    op.add_column(
        "transaction_splits",
        sa.Column("line_item_name_snapshot", sa.String(120), nullable=True),
    )
    op.add_column(
        "transaction_splits",
        sa.Column("category_group_name_snapshot", sa.String(120), nullable=True),
    )
    op.execute(
        sa.text(
            """
            UPDATE transaction_splits AS ts
            SET line_item_name_snapshot = li.name,
                category_group_name_snapshot = cg.name
            FROM line_items AS li
            JOIN category_groups AS cg ON cg.id = li.group_id
            WHERE ts.line_item_id = li.id
              AND ts.line_item_name_snapshot IS NULL
            """
        )
    )

    # 3. recurring_bills: cadence (monthly / semi_annual / annual), due_month, last_paid_amount_cents
    op.add_column(
        "recurring_bills",
        sa.Column("cadence", sa.String(16), nullable=False, server_default=sa.text("'monthly'")),
    )
    op.add_column(
        "recurring_bills",
        sa.Column("due_month", sa.SmallInteger(), nullable=True),
    )
    op.add_column(
        "recurring_bills",
        sa.Column("last_paid_amount_cents", sa.BigInteger(), nullable=True),
    )
    op.create_check_constraint(
        "ck_recurring_bills_cadence_valid",
        "recurring_bills",
        "cadence IN ('monthly', 'semi_annual', 'annual')",
    )
    op.create_check_constraint(
        "ck_recurring_bills_due_month_range",
        "recurring_bills",
        "due_month IS NULL OR due_month BETWEEN 1 AND 12",
    )
    op.create_check_constraint(
        "ck_recurring_bills_last_paid_amount_cents_non_negative",
        "recurring_bills",
        "last_paid_amount_cents IS NULL OR last_paid_amount_cents >= 0",
    )

    # 4. merchant_rules: per-user merchant auto-categorization rules
    op.create_table(
        "merchant_rules",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
            nullable=False,
        ),
        sa.Column(
            "user_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("users.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column("merchant_pattern", sa.String(200), nullable=False),
        sa.Column("match_type", sa.String(16), nullable=False, server_default=sa.text("'contains'")),
        sa.Column("category_group_name", sa.String(120), nullable=False),
        sa.Column("line_item_name", sa.String(120), nullable=False),
        sa.Column("created_at", sa.DateTime(timezone=True), nullable=False, server_default=sa.func.now()),
        sa.Column("updated_at", sa.DateTime(timezone=True), nullable=False, server_default=sa.func.now()),
        sa.CheckConstraint("match_type IN ('contains', 'exact')", name="ck_merchant_rules_match_type_valid"),
        sa.CheckConstraint(
            "char_length(merchant_pattern) BETWEEN 1 AND 200", name="ck_merchant_rules_pattern_length"
        ),
        sa.CheckConstraint(
            "char_length(category_group_name) BETWEEN 1 AND 120", name="ck_merchant_rules_group_name_length"
        ),
        sa.CheckConstraint(
            "char_length(line_item_name) BETWEEN 1 AND 120", name="ck_merchant_rules_line_item_name_length"
        ),
    )
    op.create_index("ix_merchant_rules_user_id", "merchant_rules", ["user_id"])
    op.execute(
        sa.text(
            "CREATE UNIQUE INDEX uq_merchant_rules_user_pattern "
            "ON merchant_rules (user_id, lower(merchant_pattern))"
        )
    )


def downgrade() -> None:
    op.drop_index("uq_merchant_rules_user_pattern", table_name="merchant_rules")
    op.drop_index("ix_merchant_rules_user_id", table_name="merchant_rules")
    op.drop_table("merchant_rules")

    op.drop_constraint("ck_recurring_bills_last_paid_amount_cents_non_negative", "recurring_bills", type_="check")
    op.drop_constraint("ck_recurring_bills_due_month_range", "recurring_bills", type_="check")
    op.drop_constraint("ck_recurring_bills_cadence_valid", "recurring_bills", type_="check")
    op.drop_column("recurring_bills", "last_paid_amount_cents")
    op.drop_column("recurring_bills", "due_month")
    op.drop_column("recurring_bills", "cadence")

    op.drop_column("transaction_splits", "category_group_name_snapshot")
    op.drop_column("transaction_splits", "line_item_name_snapshot")

    op.drop_index("uq_line_items_budget_auto_remainder", table_name="line_items")
    op.drop_column("line_items", "archived_at")
    op.drop_column("line_items", "auto_remainder")
