"""Recurring bill templates and applying them to a monthly budget."""

import uuid
from datetime import datetime

from fastapi import APIRouter, Depends, Query, Response, status
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.deps import get_current_user
from app.api.v1.budgets import _check_version
from app.core.database import get_db
from app.core.problems import ProblemException
from app.models import RecurringBill, User
from app.schemas.budget import (
    ApplyRecurringResult,
    RecurringBillCreate,
    RecurringBillOut,
    RecurringBillUpdate,
)
from app.services import budgets as svc

router = APIRouter(tags=["recurring-bills"])


def _validate_cadence_due_month(cadence: str, due_month: int | None) -> int | None:
    if cadence == "monthly":
        return None
    if due_month is None:
        raise ProblemException(
            422, f"due_month (1..12) is required when cadence is '{cadence}'"
        )
    return due_month


def _out(b: RecurringBill) -> dict:
    return {
        "id": b.id,
        "name": b.name,
        "category_group_name": b.category_group_name,
        "amount_cents": b.amount_cents,
        "due_day": b.due_day,
        "cadence": b.cadence,
        "due_month": b.due_month,
        "last_paid_amount_cents": b.last_paid_amount_cents,
        "monthly_set_aside_cents": svc.monthly_set_aside_cents(b.amount_cents, b.cadence),
        "line_item_name": b.line_item_name,
        "next_due_date": svc.next_due_date_for_bill(b.cadence, b.due_day, b.due_month),
        "is_active": b.is_active,
        "version": b.version,
        "created_at": b.created_at,
        "updated_at": b.updated_at,
    }


@router.get("/recurring-bills", response_model=list[RecurringBillOut])
async def list_recurring_bills(
    updated_since: datetime | None = Query(default=None),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> list[dict]:
    stmt = select(RecurringBill).where(RecurringBill.user_id == user.id, RecurringBill.deleted_at.is_(None))
    if updated_since is not None:
        stmt = stmt.where(RecurringBill.updated_at >= updated_since)
    rows = (await db.execute(stmt.order_by(RecurringBill.due_day, RecurringBill.name))).scalars()
    return [_out(b) for b in rows]


@router.post("/recurring-bills", response_model=RecurringBillOut, status_code=status.HTTP_201_CREATED)
async def create_recurring_bill(
    body: RecurringBillCreate, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    await svc.ensure_id_available(db, RecurringBill, body.id)
    due_month = _validate_cadence_due_month(body.cadence, body.due_month)
    bill = RecurringBill(
        user_id=user.id,
        name=body.name,
        category_group_name=body.category_group_name,
        amount_cents=body.amount_cents,
        due_day=body.due_day,
        cadence=body.cadence,
        due_month=due_month,
        last_paid_amount_cents=body.last_paid_amount_cents,
        line_item_name=body.line_item_name,
        is_active=body.is_active,
    )
    if body.id is not None:
        bill.id = body.id
    db.add(bill)
    await db.flush()
    await db.refresh(bill)
    out = _out(bill)
    await db.commit()
    return out


@router.patch("/recurring-bills/{bill_id}", response_model=RecurringBillOut)
async def update_recurring_bill(
    bill_id: uuid.UUID,
    body: RecurringBillUpdate,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    bill = await svc.get_recurring_bill(db, user.id, bill_id)
    _check_version(body.version, bill.version, _jsonable(_out(bill)))
    fields = body.model_fields_set
    new_cadence = body.cadence if ("cadence" in fields and body.cadence is not None) else bill.cadence
    new_due_month = body.due_month if "due_month" in fields else bill.due_month
    validated_due_month = _validate_cadence_due_month(new_cadence, new_due_month)

    for field in ("name", "amount_cents", "due_day", "is_active"):
        if field in fields and getattr(body, field) is not None:
            setattr(bill, field, getattr(body, field))
    if "category_group_name" in fields:
        bill.category_group_name = body.category_group_name
    if "last_paid_amount_cents" in fields:
        bill.last_paid_amount_cents = body.last_paid_amount_cents
    if "line_item_name" in fields:
        bill.line_item_name = body.line_item_name
    bill.cadence = new_cadence
    bill.due_month = validated_due_month
    bill.version += 1
    await db.flush()
    await db.refresh(bill)
    out = _out(bill)
    await db.commit()
    return out


@router.delete("/recurring-bills/{bill_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_recurring_bill(
    bill_id: uuid.UUID,
    version: int | None = Query(default=None, ge=1),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    bill = await svc.get_recurring_bill(db, user.id, bill_id)
    if version is not None:
        _check_version(version, bill.version, _jsonable(_out(bill)))
    bill.deleted_at = svc.utcnow()
    bill.version += 1
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.post("/budgets/{budget_id}/apply-recurring", response_model=ApplyRecurringResult)
async def apply_recurring(
    budget_id: uuid.UUID, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    await svc.lock_account_writes(db, user.id)
    budget = await svc.get_budget(db, user.id, budget_id)
    added, skipped = await svc.apply_recurring_bills(db, budget)
    detail = await svc.build_detail(db, user.id, budget)
    await db.commit()
    return {"added_count": added, "skipped_count": skipped, "budget": detail}


def _jsonable(d: dict) -> dict:
    from fastapi.encoders import jsonable_encoder

    return jsonable_encoder(d)
