"""Multi-device sync feed backed by the sync_changes log."""

import uuid
from datetime import date, datetime

from fastapi import APIRouter, Depends, Query
from sqlalchemy import select, text
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.deps import get_current_user
from app.core.database import get_db
from app.models import (
    Budget,
    CategoryGroup,
    LineItem,
    RecurringBill,
    SyncChange,
    Transaction,
    TransactionSplit,
    User,
)
from app.schemas.budget import SyncChangesOut

router = APIRouter(prefix="/sync", tags=["sync"])

MODELS = {
    "budgets": Budget,
    "category_groups": CategoryGroup,
    "line_items": LineItem,
    "recurring_bills": RecurringBill,
    "transactions": Transaction,
}


def _value(v):
    if isinstance(v, uuid.UUID):
        return str(v)
    if isinstance(v, (datetime, date)):
        return v.isoformat()
    return v


def _record(obj) -> dict:
    return {c.name: _value(getattr(obj, c.name)) for c in obj.__table__.columns if c.name != "user_id"}


@router.get("/changes", response_model=SyncChangesOut)
async def sync_changes(
    since_seq: int = Query(default=0, ge=0),
    limit: int = Query(default=200, ge=1, le=1000),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    # Migration 0002 serializes sync_changes inserts so seq order == commit order.
    # The snapshot-xmin bound is kept as an extra safety net.
    rows = list(
        (
            await db.execute(
                select(SyncChange)
                .where(
                    SyncChange.user_id == user.id,
                    SyncChange.seq > since_seq,
                    SyncChange.xid
                    < text("pg_snapshot_xmin(pg_current_snapshot())::text::bigint"),
                )
                .order_by(SyncChange.seq)
                .limit(limit + 1)
            )
        ).scalars()
    )
    has_more = len(rows) > limit
    rows = rows[:limit]

    # Collapse repeated log entries for the same entity: the feed carries current state.
    latest: dict[tuple[str, uuid.UUID], SyncChange] = {}
    for r in rows:
        latest[(r.entity_type, r.entity_id)] = r

    records: dict[tuple[str, uuid.UUID], dict] = {}
    for entity_type, model in MODELS.items():
        ids = [eid for (et, eid) in latest if et == entity_type]
        if not ids:
            continue
        objs = (
            await db.execute(select(model).where(model.id.in_(ids), model.user_id == user.id))
        ).scalars()
        for o in objs:
            records[(entity_type, o.id)] = _record(o)

    txn_ids = [eid for (et, eid) in latest if et == "transactions"]
    if txn_ids:
        splits = (
            await db.execute(
                select(TransactionSplit)
                .where(TransactionSplit.transaction_id.in_(txn_ids), TransactionSplit.user_id == user.id)
                .order_by(TransactionSplit.created_at, TransactionSplit.id)
            )
        ).scalars()
        for s in splits:
            rec = records.get(("transactions", s.transaction_id))
            if rec is not None:
                rec.setdefault("splits", []).append(_record(s))
        for tid in txn_ids:
            rec = records.get(("transactions", tid))
            if rec is not None:
                rec.setdefault("splits", [])

    changes = []
    for key, change in latest.items():
        rec = records.get(key)
        operation = change.operation
        if rec is not None and rec.get("deleted_at") is not None:
            operation = "delete"
        changes.append(
            {
                "seq": change.seq,
                "entity_type": change.entity_type,
                "entity_id": change.entity_id,
                "operation": operation,
                "changed_at": change.changed_at,
                "record": rec,
            }
        )
    changes.sort(key=lambda c: c["seq"])
    next_seq = rows[-1].seq if rows else since_seq
    return {"changes": changes, "next_seq": next_seq, "has_more": has_more}
