"""Serialize sync_changes inserts so seq order matches commit order.

Revision ID: 0002
Revises: 0001
Create Date: 2026-12-21

``seq`` is assigned at insert time, but a row only becomes visible when its
transaction commits. Without ordering, transaction A could take seq 10, transaction
B take seq 11 and commit first, a client could read seq 11 and advance its cursor,
and then A commits seq 10 — which the client would never see.

Taking a transaction-scoped advisory lock inside the BEFORE INSERT trigger makes
writers of ``sync_changes`` commit in the same order they were assigned ``seq``:
the next writer cannot obtain a ``seq`` until the previous writer has committed or
rolled back. The sync feed can then safely return every committed row in ``seq``
order (optionally still bounded by the snapshot xmin watermark).
"""

from typing import Sequence, Union

from alembic import op

revision: str = "0002"
down_revision: Union[str, None] = "0001"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None

SYNC_LOG_LOCK_KEY = 7_420_002


def upgrade() -> None:
    op.execute(
        f"""
        CREATE OR REPLACE FUNCTION tallyzero_sync_changes_serialize() RETURNS trigger
        LANGUAGE plpgsql AS $$
        BEGIN
          PERFORM pg_advisory_xact_lock({SYNC_LOG_LOCK_KEY});
          RETURN NEW;
        END;
        $$;
        """
    )
    op.execute(
        "CREATE TRIGGER trg_sync_changes_serialize BEFORE INSERT ON sync_changes "
        "FOR EACH ROW EXECUTE FUNCTION tallyzero_sync_changes_serialize()"
    )


def downgrade() -> None:
    op.execute("DROP TRIGGER IF EXISTS trg_sync_changes_serialize ON sync_changes")
    op.execute("DROP FUNCTION IF EXISTS tallyzero_sync_changes_serialize()")
