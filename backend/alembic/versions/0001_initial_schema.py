"""Initial TallyZero schema.

Revision ID: 0001
Revises:
Create Date: 2026-12-21
"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0001"
down_revision: Union[str, None] = None
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None

UUID = postgresql.UUID(as_uuid=True)
TZ = sa.DateTime(timezone=True)
GEN_UUID = sa.text("gen_random_uuid()")
NOW = sa.text("now()")

SYNC_TABLES = ("budgets", "category_groups", "line_items", "recurring_bills", "transactions")


def _sync_columns() -> list[sa.Column]:
    return [
        sa.Column("created_at", TZ, server_default=NOW, nullable=False),
        sa.Column("updated_at", TZ, server_default=NOW, nullable=False),
        sa.Column("version", sa.Integer(), server_default=sa.text("1"), nullable=False),
        sa.Column("deleted_at", TZ, nullable=True),
    ]


def _id() -> sa.Column:
    return sa.Column("id", UUID, server_default=GEN_UUID, nullable=False)


def upgrade() -> None:
    # ---------------------------------------------------------------- users
    op.create_table(
        "users",
        _id(),
        sa.Column("email", sa.String(320), nullable=False),
        sa.Column("password_hash", sa.Text(), nullable=False),
        sa.Column("display_name", sa.String(120), nullable=True),
        sa.Column("totp_secret_enc", sa.Text(), nullable=True),
        sa.Column("totp_enabled", sa.Boolean(), server_default=sa.text("false"), nullable=False),
        sa.Column("created_at", TZ, server_default=NOW, nullable=False),
        sa.Column("updated_at", TZ, server_default=NOW, nullable=False),
        sa.CheckConstraint("email = lower(email)", name="ck_users_email_lowercase"),
        sa.CheckConstraint("char_length(email) BETWEEN 3 AND 320", name="ck_users_email_length"),
        sa.PrimaryKeyConstraint("id", name="pk_users"),
        sa.UniqueConstraint("email", name="uq_users_email"),
    )

    # ------------------------------------------------------- refresh_tokens
    op.create_table(
        "refresh_tokens",
        _id(),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("family_id", UUID, server_default=GEN_UUID, nullable=False),
        sa.Column("token_hash", sa.String(128), nullable=False),
        sa.Column("device_label", sa.String(120), nullable=True),
        sa.Column("user_agent", sa.String(400), nullable=True),
        sa.Column("created_at", TZ, server_default=NOW, nullable=False),
        sa.Column("last_used_at", TZ, server_default=NOW, nullable=False),
        sa.Column("expires_at", TZ, nullable=False),
        sa.Column("revoked_at", TZ, nullable=True),
        sa.Column("replaced_by_id", UUID, nullable=True),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"], name="fk_refresh_tokens_user_id_users", ondelete="CASCADE"),
        sa.ForeignKeyConstraint(
            ["replaced_by_id"], ["refresh_tokens.id"], name="fk_refresh_tokens_replaced_by_id_refresh_tokens",
            ondelete="SET NULL",
        ),
        sa.PrimaryKeyConstraint("id", name="pk_refresh_tokens"),
        sa.UniqueConstraint("token_hash", name="uq_refresh_tokens_token_hash"),
    )
    op.create_index("ix_refresh_tokens_user_id", "refresh_tokens", ["user_id"])
    op.create_index("ix_refresh_tokens_user_id_family_id", "refresh_tokens", ["user_id", "family_id"])
    op.create_index(
        "ix_refresh_tokens_active_by_user", "refresh_tokens", ["user_id"],
        postgresql_where=sa.text("revoked_at IS NULL"),
    )

    # ------------------------------------------------ password_reset_tokens
    op.create_table(
        "password_reset_tokens",
        _id(),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("token_hash", sa.String(128), nullable=False),
        sa.Column("created_at", TZ, server_default=NOW, nullable=False),
        sa.Column("expires_at", TZ, nullable=False),
        sa.Column("used_at", TZ, nullable=True),
        sa.ForeignKeyConstraint(
            ["user_id"], ["users.id"], name="fk_password_reset_tokens_user_id_users", ondelete="CASCADE"
        ),
        sa.PrimaryKeyConstraint("id", name="pk_password_reset_tokens"),
        sa.UniqueConstraint("token_hash", name="uq_password_reset_tokens_token_hash"),
    )
    op.create_index("ix_password_reset_tokens_user_id", "password_reset_tokens", ["user_id"])

    # -------------------------------------------------- totp_recovery_codes
    op.create_table(
        "totp_recovery_codes",
        _id(),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("code_hash", sa.String(128), nullable=False),
        sa.Column("created_at", TZ, server_default=NOW, nullable=False),
        sa.Column("used_at", TZ, nullable=True),
        sa.ForeignKeyConstraint(
            ["user_id"], ["users.id"], name="fk_totp_recovery_codes_user_id_users", ondelete="CASCADE"
        ),
        sa.PrimaryKeyConstraint("id", name="pk_totp_recovery_codes"),
        sa.UniqueConstraint("user_id", "code_hash", name="uq_totp_recovery_codes_user_id_code_hash"),
    )
    op.create_index("ix_totp_recovery_codes_user_id", "totp_recovery_codes", ["user_id"])

    # -------------------------------------------------------------- budgets
    op.create_table(
        "budgets",
        _id(),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("year", sa.SmallInteger(), nullable=False),
        sa.Column("month", sa.SmallInteger(), nullable=False),
        sa.Column("currency_code", sa.String(3), server_default=sa.text("'USD'"), nullable=False),
        *_sync_columns(),
        sa.CheckConstraint("month BETWEEN 1 AND 12", name="ck_budgets_month_range"),
        sa.CheckConstraint("year BETWEEN 1970 AND 2200", name="ck_budgets_year_range"),
        sa.CheckConstraint("currency_code ~ '^[A-Z]{3}$'", name="ck_budgets_currency_code_format"),
        sa.CheckConstraint("version >= 1", name="ck_budgets_version_positive"),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"], name="fk_budgets_user_id_users", ondelete="CASCADE"),
        sa.PrimaryKeyConstraint("id", name="pk_budgets"),
        sa.UniqueConstraint("id", "user_id", name="uq_budgets_id_user_id"),
    )
    op.create_index("ix_budgets_user_id", "budgets", ["user_id"])
    op.create_index("ix_budgets_user_id_updated_at", "budgets", ["user_id", "updated_at"])
    op.create_index(
        "uq_budgets_user_id_year_month_live", "budgets", ["user_id", "year", "month"],
        unique=True, postgresql_where=sa.text("deleted_at IS NULL"),
    )

    # ------------------------------------------------------ category_groups
    op.create_table(
        "category_groups",
        _id(),
        sa.Column("budget_id", UUID, nullable=False),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("name", sa.String(120), nullable=False),
        sa.Column("kind", sa.String(16), nullable=False),
        sa.Column("sort_order", sa.Integer(), server_default=sa.text("0"), nullable=False),
        *_sync_columns(),
        sa.CheckConstraint("kind IN ('income', 'expense', 'savings')", name="ck_category_groups_kind_valid"),
        sa.CheckConstraint("char_length(name) BETWEEN 1 AND 120", name="ck_category_groups_name_length"),
        sa.CheckConstraint("version >= 1", name="ck_category_groups_version_positive"),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"], name="fk_category_groups_user_id_users", ondelete="CASCADE"),
        sa.ForeignKeyConstraint(
            ["budget_id", "user_id"], ["budgets.id", "budgets.user_id"],
            name="fk_category_groups_budget_id_user_id_budgets", ondelete="CASCADE",
        ),
        sa.PrimaryKeyConstraint("id", name="pk_category_groups"),
        sa.UniqueConstraint("id", "user_id", name="uq_category_groups_id_user_id"),
        sa.UniqueConstraint("id", "budget_id", name="uq_category_groups_id_budget_id"),
    )
    op.create_index("ix_category_groups_user_id", "category_groups", ["user_id"])
    op.create_index("ix_category_groups_budget_id", "category_groups", ["budget_id"])
    op.create_index("ix_category_groups_user_id_updated_at", "category_groups", ["user_id", "updated_at"])

    # ------------------------------------------------------ recurring_bills
    op.create_table(
        "recurring_bills",
        _id(),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("name", sa.String(120), nullable=False),
        sa.Column("category_group_name", sa.String(120), nullable=True),
        sa.Column("amount_cents", sa.BigInteger(), nullable=False),
        sa.Column("due_day", sa.SmallInteger(), nullable=False),
        sa.Column("is_active", sa.Boolean(), server_default=sa.text("true"), nullable=False),
        *_sync_columns(),
        sa.CheckConstraint("amount_cents >= 0", name="ck_recurring_bills_amount_cents_non_negative"),
        sa.CheckConstraint("due_day BETWEEN 1 AND 31", name="ck_recurring_bills_due_day_range"),
        sa.CheckConstraint("char_length(name) BETWEEN 1 AND 120", name="ck_recurring_bills_name_length"),
        sa.CheckConstraint("version >= 1", name="ck_recurring_bills_version_positive"),
        sa.ForeignKeyConstraint(
            ["user_id"], ["users.id"], name="fk_recurring_bills_user_id_users", ondelete="CASCADE"
        ),
        sa.PrimaryKeyConstraint("id", name="pk_recurring_bills"),
        sa.UniqueConstraint("id", "user_id", name="uq_recurring_bills_id_user_id"),
    )
    op.create_index("ix_recurring_bills_user_id", "recurring_bills", ["user_id"])
    op.create_index("ix_recurring_bills_user_id_updated_at", "recurring_bills", ["user_id", "updated_at"])

    # ----------------------------------------------------------- line_items
    op.create_table(
        "line_items",
        _id(),
        sa.Column("group_id", UUID, nullable=False),
        sa.Column("budget_id", UUID, nullable=False),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("name", sa.String(120), nullable=False),
        sa.Column("planned_cents", sa.BigInteger(), server_default=sa.text("0"), nullable=False),
        sa.Column("is_sinking_fund", sa.Boolean(), server_default=sa.text("false"), nullable=False),
        sa.Column("sinking_target_cents", sa.BigInteger(), nullable=True),
        sa.Column("sinking_carryover_cents", sa.BigInteger(), server_default=sa.text("0"), nullable=False),
        sa.Column("due_day", sa.SmallInteger(), nullable=True),
        sa.Column("sort_order", sa.Integer(), server_default=sa.text("0"), nullable=False),
        sa.Column("recurring_bill_id", UUID, nullable=True),
        *_sync_columns(),
        sa.CheckConstraint("planned_cents >= 0", name="ck_line_items_planned_cents_non_negative"),
        sa.CheckConstraint(
            "sinking_target_cents IS NULL OR sinking_target_cents >= 0",
            name="ck_line_items_sinking_target_cents_non_negative",
        ),
        sa.CheckConstraint("due_day IS NULL OR due_day BETWEEN 1 AND 31", name="ck_line_items_due_day_range"),
        sa.CheckConstraint("char_length(name) BETWEEN 1 AND 120", name="ck_line_items_name_length"),
        sa.CheckConstraint("version >= 1", name="ck_line_items_version_positive"),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"], name="fk_line_items_user_id_users", ondelete="CASCADE"),
        sa.ForeignKeyConstraint(
            ["group_id", "user_id"], ["category_groups.id", "category_groups.user_id"],
            name="fk_line_items_group_id_user_id_category_groups", ondelete="CASCADE",
        ),
        sa.ForeignKeyConstraint(
            ["group_id", "budget_id"], ["category_groups.id", "category_groups.budget_id"],
            name="fk_line_items_group_id_budget_id_category_groups", ondelete="CASCADE",
        ),
        sa.ForeignKeyConstraint(
            ["budget_id", "user_id"], ["budgets.id", "budgets.user_id"],
            name="fk_line_items_budget_id_user_id_budgets", ondelete="CASCADE",
        ),
        sa.ForeignKeyConstraint(
            ["recurring_bill_id", "user_id"], ["recurring_bills.id", "recurring_bills.user_id"],
            name="fk_line_items_recurring_bill_id_user_id_recurring_bills",
        ),
        sa.PrimaryKeyConstraint("id", name="pk_line_items"),
        sa.UniqueConstraint("id", "user_id", name="uq_line_items_id_user_id"),
    )
    op.create_index("ix_line_items_user_id", "line_items", ["user_id"])
    op.create_index("ix_line_items_budget_id", "line_items", ["budget_id"])
    op.create_index("ix_line_items_group_id", "line_items", ["group_id"])
    op.create_index("ix_line_items_user_id_updated_at", "line_items", ["user_id", "updated_at"])

    # --------------------------------------------------------- transactions
    op.create_table(
        "transactions",
        _id(),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("budget_id", UUID, nullable=False),
        sa.Column("kind", sa.String(16), nullable=False),
        sa.Column("occurred_on", sa.Date(), nullable=False),
        sa.Column("merchant", sa.String(200), nullable=True),
        sa.Column("memo", sa.String(500), nullable=True),
        sa.Column("total_cents", sa.BigInteger(), nullable=False),
        sa.Column("import_hash", sa.String(128), nullable=True),
        *_sync_columns(),
        sa.CheckConstraint("kind IN ('income', 'expense')", name="ck_transactions_kind_valid"),
        sa.CheckConstraint("total_cents > 0", name="ck_transactions_total_cents_positive"),
        sa.CheckConstraint("version >= 1", name="ck_transactions_version_positive"),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"], name="fk_transactions_user_id_users", ondelete="CASCADE"),
        sa.ForeignKeyConstraint(
            ["budget_id", "user_id"], ["budgets.id", "budgets.user_id"],
            name="fk_transactions_budget_id_user_id_budgets", ondelete="CASCADE",
        ),
        sa.PrimaryKeyConstraint("id", name="pk_transactions"),
        sa.UniqueConstraint("id", "user_id", name="uq_transactions_id_user_id"),
    )
    op.create_index("ix_transactions_user_id", "transactions", ["user_id"])
    op.create_index("ix_transactions_budget_id", "transactions", ["budget_id"])
    op.create_index("ix_transactions_user_id_updated_at", "transactions", ["user_id", "updated_at"])
    op.create_index("ix_transactions_user_id_occurred_on", "transactions", ["user_id", "occurred_on"])
    op.create_index(
        "uq_transactions_user_id_import_hash", "transactions", ["user_id", "import_hash"],
        unique=True, postgresql_where=sa.text("import_hash IS NOT NULL"),
    )

    # --------------------------------------------------- transaction_splits
    op.create_table(
        "transaction_splits",
        _id(),
        sa.Column("transaction_id", UUID, nullable=False),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("line_item_id", UUID, nullable=False),
        sa.Column("amount_cents", sa.BigInteger(), nullable=False),
        sa.Column("memo", sa.String(500), nullable=True),
        sa.Column("created_at", TZ, server_default=NOW, nullable=False),
        sa.Column("updated_at", TZ, server_default=NOW, nullable=False),
        sa.CheckConstraint("amount_cents > 0", name="ck_transaction_splits_amount_cents_positive"),
        sa.ForeignKeyConstraint(
            ["user_id"], ["users.id"], name="fk_transaction_splits_user_id_users", ondelete="CASCADE"
        ),
        sa.ForeignKeyConstraint(
            ["transaction_id", "user_id"], ["transactions.id", "transactions.user_id"],
            name="fk_transaction_splits_transaction_id_user_id_transactions", ondelete="CASCADE",
        ),
        sa.ForeignKeyConstraint(
            ["line_item_id", "user_id"], ["line_items.id", "line_items.user_id"],
            name="fk_transaction_splits_line_item_id_user_id_line_items",
        ),
        sa.PrimaryKeyConstraint("id", name="pk_transaction_splits"),
    )
    op.create_index("ix_transaction_splits_user_id", "transaction_splits", ["user_id"])
    op.create_index("ix_transaction_splits_transaction_id", "transaction_splits", ["transaction_id"])
    op.create_index("ix_transaction_splits_line_item_id", "transaction_splits", ["line_item_id"])

    # --------------------------------------------------------- sync_changes
    op.create_table(
        "sync_changes",
        sa.Column("seq", sa.BigInteger(), sa.Identity(always=False), nullable=False),
        sa.Column("user_id", UUID, nullable=False),
        sa.Column("entity_type", sa.String(32), nullable=False),
        sa.Column("entity_id", UUID, nullable=False),
        sa.Column("operation", sa.String(8), nullable=False),
        sa.Column("changed_at", TZ, server_default=NOW, nullable=False),
        sa.Column("xid", sa.BigInteger(), server_default=sa.text("pg_current_xact_id()::text::bigint"), nullable=False),
        sa.CheckConstraint(
            "entity_type IN ('budgets', 'category_groups', 'line_items', 'recurring_bills', 'transactions')",
            name="ck_sync_changes_entity_type_valid",
        ),
        sa.CheckConstraint("operation IN ('upsert', 'delete')", name="ck_sync_changes_operation_valid"),
        sa.ForeignKeyConstraint(["user_id"], ["users.id"], name="fk_sync_changes_user_id_users", ondelete="CASCADE"),
        sa.PrimaryKeyConstraint("seq", name="pk_sync_changes"),
    )
    op.create_index("ix_sync_changes_user_id_seq", "sync_changes", ["user_id", "seq"])

    _create_triggers()


def _create_triggers() -> None:
    # Keep updated_at current on every UPDATE.
    op.execute(
        """
        CREATE OR REPLACE FUNCTION tallyzero_set_updated_at() RETURNS trigger
        LANGUAGE plpgsql AS $$
        BEGIN
          NEW.updated_at := now();
          RETURN NEW;
        END;
        $$;
        """
    )
    for table in ("users", *SYNC_TABLES, "transaction_splits"):
        op.execute(
            f"CREATE TRIGGER trg_{table}_set_updated_at BEFORE UPDATE ON {table} "
            f"FOR EACH ROW EXECUTE FUNCTION tallyzero_set_updated_at()"
        )

    # Append every change on a syncable table to sync_changes (tombstones included).
    op.execute(
        """
        CREATE OR REPLACE FUNCTION tallyzero_log_sync_change() RETURNS trigger
        LANGUAGE plpgsql AS $$
        DECLARE
          v_row RECORD;
          v_op TEXT;
        BEGIN
          IF TG_OP = 'DELETE' THEN
            v_row := OLD;
            v_op := 'delete';
          ELSE
            v_row := NEW;
            v_op := CASE WHEN NEW.deleted_at IS NOT NULL THEN 'delete' ELSE 'upsert' END;
          END IF;
          INSERT INTO sync_changes (user_id, entity_type, entity_id, operation)
          VALUES (v_row.user_id, TG_TABLE_NAME, v_row.id, v_op);
          RETURN NULL;
        END;
        $$;
        """
    )
    for table in SYNC_TABLES:
        op.execute(
            f"CREATE TRIGGER trg_{table}_sync_log AFTER INSERT OR UPDATE OR DELETE ON {table} "
            f"FOR EACH ROW EXECUTE FUNCTION tallyzero_log_sync_change()"
        )

    # Split edits are surfaced as a change to the parent transaction.
    op.execute(
        """
        CREATE OR REPLACE FUNCTION tallyzero_log_split_change() RETURNS trigger
        LANGUAGE plpgsql AS $$
        DECLARE
          v_txn UUID;
          v_user UUID;
        BEGIN
          IF TG_OP = 'DELETE' THEN
            v_txn := OLD.transaction_id; v_user := OLD.user_id;
          ELSE
            v_txn := NEW.transaction_id; v_user := NEW.user_id;
          END IF;
          -- Skip when the parent is already gone (cascade from a hard delete).
          IF EXISTS (SELECT 1 FROM transactions WHERE id = v_txn) THEN
            INSERT INTO sync_changes (user_id, entity_type, entity_id, operation)
            SELECT user_id, 'transactions', id,
                   CASE WHEN deleted_at IS NOT NULL THEN 'delete' ELSE 'upsert' END
            FROM transactions WHERE id = v_txn;
          END IF;
          RETURN NULL;
        END;
        $$;
        """
    )
    op.execute(
        "CREATE TRIGGER trg_transaction_splits_sync_log AFTER INSERT OR UPDATE OR DELETE ON transaction_splits "
        "FOR EACH ROW EXECUTE FUNCTION tallyzero_log_split_change()"
    )

    # Every transaction must have >= 1 split and splits must sum to total_cents (checked at COMMIT).
    op.execute(
        """
        CREATE OR REPLACE FUNCTION tallyzero_check_split_sum() RETURNS trigger
        LANGUAGE plpgsql AS $$
        DECLARE
          v_ids UUID[];
          v_id UUID;
          v_total BIGINT;
          v_sum BIGINT;
          v_count INT;
        BEGIN
          IF TG_TABLE_NAME = 'transactions' THEN
            IF TG_OP = 'DELETE' THEN RETURN NULL; END IF;
            v_ids := ARRAY[NEW.id];
          ELSE
            v_ids := ARRAY[]::UUID[];
            IF TG_OP IN ('INSERT', 'UPDATE') THEN v_ids := v_ids || NEW.transaction_id; END IF;
            IF TG_OP IN ('UPDATE', 'DELETE') THEN v_ids := v_ids || OLD.transaction_id; END IF;
          END IF;

          FOREACH v_id IN ARRAY v_ids LOOP
            SELECT total_cents INTO v_total FROM transactions WHERE id = v_id;
            IF NOT FOUND THEN CONTINUE; END IF;
            SELECT COALESCE(SUM(amount_cents), 0), COUNT(*) INTO v_sum, v_count
              FROM transaction_splits WHERE transaction_id = v_id;
            IF v_count = 0 THEN
              RAISE EXCEPTION 'transaction % has no splits', v_id USING ERRCODE = 'check_violation';
            END IF;
            IF v_sum <> v_total THEN
              RAISE EXCEPTION 'transaction % splits sum to % but total is %', v_id, v_sum, v_total
                USING ERRCODE = 'check_violation';
            END IF;
          END LOOP;
          RETURN NULL;
        END;
        $$;
        """
    )
    op.execute(
        "CREATE CONSTRAINT TRIGGER trg_transactions_split_sum "
        "AFTER INSERT OR UPDATE OF total_cents ON transactions "
        "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION tallyzero_check_split_sum()"
    )
    op.execute(
        "CREATE CONSTRAINT TRIGGER trg_transaction_splits_split_sum "
        "AFTER INSERT OR UPDATE OR DELETE ON transaction_splits "
        "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION tallyzero_check_split_sum()"
    )


def downgrade() -> None:
    op.execute("DROP FUNCTION IF EXISTS tallyzero_check_split_sum() CASCADE")
    op.execute("DROP FUNCTION IF EXISTS tallyzero_log_split_change() CASCADE")
    op.execute("DROP FUNCTION IF EXISTS tallyzero_log_sync_change() CASCADE")
    op.execute("DROP FUNCTION IF EXISTS tallyzero_set_updated_at() CASCADE")
    for table in (
        "sync_changes",
        "transaction_splits",
        "transactions",
        "line_items",
        "recurring_bills",
        "category_groups",
        "budgets",
        "totp_recovery_codes",
        "password_reset_tokens",
        "refresh_tokens",
        "users",
    ):
        op.drop_table(table)
