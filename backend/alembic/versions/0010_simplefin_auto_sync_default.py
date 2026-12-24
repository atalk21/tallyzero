"""Turn SimpleFIN automatic sync on by default and scope older pending rows to the account.

Existing self-hosted deployments get automatic sync enabled for every connection that
already has a checking account selected, so bank data refreshes without anyone having to
find the setting. Connections without a selected account are left alone (nothing to sync).

Pending rows imported before the account column existed carry no simplefin_account_id, so
pending-to-posted matching and dropped-hold cleanup skipped them and their pending tag
could stick forever. Those rows are attached to the user's selected SimpleFIN account.
SimpleFIN transaction ids are only stored as SHA-256 import hashes, so an imported bank
row is recognised by is_pending plus a non-null import_hash.

Revision ID: 0010
Revises: 0009
Create Date: 2026-12-23
"""

from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op

revision: str = "0010"
down_revision: Union[str, None] = "0009"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    op.alter_column(
        "simplefin_connections",
        "auto_sync_enabled",
        existing_type=sa.Boolean(),
        existing_nullable=False,
        server_default=sa.text("true"),
    )
    op.execute(
        "UPDATE simplefin_connections SET auto_sync_enabled = true "
        "WHERE selected_account_id IS NOT NULL AND auto_sync_enabled = false"
    )
    op.execute(
        """
        UPDATE transactions AS t
        SET simplefin_account_id = c.selected_account_id
        FROM simplefin_connections AS c
        WHERE c.user_id = t.user_id
          AND c.selected_account_id IS NOT NULL
          AND t.is_pending = true
          AND t.import_hash IS NOT NULL
          AND t.simplefin_account_id IS NULL
        """
    )


def downgrade() -> None:
    # Data backfills are not reversed; only the column default goes back.
    op.alter_column(
        "simplefin_connections",
        "auto_sync_enabled",
        existing_type=sa.Boolean(),
        existing_nullable=False,
        server_default=sa.text("false"),
    )
