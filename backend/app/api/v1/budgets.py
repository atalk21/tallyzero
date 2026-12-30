"""Monthly budgets, category groups and line items."""

import uuid
from datetime import datetime

from fastapi import APIRouter, Depends, Query, Response, status
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.deps import get_current_user
from app.core.database import get_db
from app.core.problems import ProblemException
from app.models import Budget, CategoryGroup, LineItem, Transaction, TransactionSplit, User
from app.schemas.budget import (
    BudgetCopyRequest,
    BudgetCreate,
    BudgetDetail,
    BudgetSummary,
    BudgetUpdate,
    GroupCreate,
    GroupOut,
    GroupReorder,
    GroupUpdate,
    LineItemCreate,
    LineItemOut,
    LineItemReorder,
    LineItemUpdate,
)
from app.services import budgets as svc

router = APIRouter(tags=["budgets"])


def _check_version(expected: int, current: int, record: dict) -> None:
    if expected != current:
        raise ProblemException(
            409,
            f"Version mismatch: expected {expected}, current version is {current}",
            title="Conflict",
            extra={"current": record},
        )


async def _month_taken(db: AsyncSession, user_id: uuid.UUID, year: int, month: int) -> bool:
    return (
        await db.scalar(
            select(Budget.id).where(
                Budget.user_id == user_id, Budget.year == year, Budget.month == month, Budget.deleted_at.is_(None)
            )
        )
    ) is not None


def _validate_month(year: int, month: int) -> None:
    if not (1 <= month <= 12) or not (1970 <= year <= 2200):
        raise ProblemException(422, "year must be 1970..2200 and month must be 1..12")


# ====================================================================== budgets
@router.get("/budgets", response_model=list[BudgetSummary])
async def list_budgets(
    updated_since: datetime | None = Query(default=None, description="Only budgets updated at or after this time"),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> list[dict]:
    stmt = select(Budget).where(Budget.user_id == user.id, Budget.deleted_at.is_(None))
    if updated_since is not None:
        stmt = stmt.where(Budget.updated_at >= updated_since)
    budgets = list((await db.execute(stmt.order_by(Budget.year.desc(), Budget.month.desc()))).scalars())
    details = await svc.build_details(db, user.id, budgets)
    return details


@router.post("/budgets", response_model=BudgetDetail, status_code=status.HTTP_201_CREATED)
async def create_budget(
    body: BudgetCreate, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    await svc.lock_account_writes(db, user.id)
    if await _month_taken(db, user.id, body.year, body.month):
        raise ProblemException(409, "A budget for this month already exists")
    await svc.validate_period_start_date(db, user.id, body.year, body.month, body.period_start_date)
    await svc.ensure_id_available(db, Budget, body.id)
    budget = Budget(
        user_id=user.id,
        year=body.year,
        month=body.month,
        currency_code=body.currency_code,
        starting_checking_balance_cents=body.starting_checking_balance_cents,
        period_start_date=body.period_start_date,
    )
    if body.id is not None:
        budget.id = body.id
    db.add(budget)
    await db.flush()
    if body.seed_default_groups:
        await svc.seed_default_groups(db, budget)
    if body.apply_recurring_bills:
        # Explicit opt-in keeps the manual-apply semantics (periodic bills as sinking funds).
        await svc.apply_recurring_bills(db, budget)
    # Every new month gets the active recurring bills that are due in it (no duplicates).
    await svc.populate_due_recurring_bills(db, budget)
    await db.refresh(budget)
    detail = await svc.build_detail(db, user.id, budget)
    await db.commit()
    return detail


@router.get("/budgets/{year}/{month}", response_model=BudgetDetail)
async def get_budget_month(
    year: int, month: int, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    _validate_month(year, month)
    budget = await svc.get_budget_by_month(db, user.id, year, month)
    return await svc.build_detail(db, user.id, budget)


@router.patch("/budgets/{budget_id}", response_model=BudgetDetail)
async def update_budget(
    budget_id: uuid.UUID,
    body: BudgetUpdate,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    budget = await svc.get_budget(db, user.id, budget_id)
    _check_version(body.version, budget.version, await svc.build_detail(db, user.id, budget))
    fields = body.model_fields_set
    if "currency_code" in fields and body.currency_code is not None:
        budget.currency_code = body.currency_code
    if "starting_checking_balance_cents" in fields and body.starting_checking_balance_cents is not None:
        budget.starting_checking_balance_cents = body.starting_checking_balance_cents
    if "period_start_date" in fields:
        await svc.validate_period_start_date(
            db, user.id, budget.year, budget.month, body.period_start_date, exclude_budget_id=budget.id
        )
        budget.period_start_date = body.period_start_date
    budget.version += 1
    await db.flush()
    await db.refresh(budget)
    detail = await svc.build_detail(db, user.id, budget)
    await db.commit()
    return detail


@router.delete("/budgets/{budget_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_budget(
    budget_id: uuid.UUID,
    version: int | None = Query(default=None, ge=1),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    budget = await svc.get_budget(db, user.id, budget_id)
    if version is not None:
        _check_version(version, budget.version, await svc.build_detail(db, user.id, budget))
    await svc.soft_delete_budget_cascade(db, budget)
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.post("/budgets/{budget_id}/zero-planned", response_model=BudgetDetail)
async def zero_budget_planned(
    budget_id: uuid.UUID,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    """Set every live line item's planned amount in this month to 0."""
    await svc.lock_account_writes(db, user.id)
    budget = await svc.get_budget(db, user.id, budget_id)
    await svc.zero_planned(db, budget)
    await db.refresh(budget)
    detail = await svc.build_detail(db, user.id, budget)
    await db.commit()
    return detail


@router.post(
    "/budgets/{year}/{month}/copy-from/{src_year}/{src_month}",
    response_model=BudgetDetail,
    status_code=status.HTTP_201_CREATED,
)
async def copy_budget(
    year: int,
    month: int,
    src_year: int,
    src_month: int,
    overwrite: bool = Query(
        default=False,
        description="Replace an existing target month: its budget, groups, line items and tracked "
        "transactions are soft-deleted before the source month is copied in.",
    ),
    body: BudgetCopyRequest | None = None,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    for y, m in ((year, month), (src_year, src_month)):
        _validate_month(y, m)
    if (year, month) == (src_year, src_month):
        raise ProblemException(422, "Source and target month must differ")
    await svc.lock_account_writes(db, user.id)
    source = await svc.get_budget_by_month(db, user.id, src_year, src_month)
    existing = await db.scalar(
        select(Budget).where(
            Budget.user_id == user.id, Budget.year == year, Budget.month == month, Budget.deleted_at.is_(None)
        )
    )
    if existing is not None:
        if not overwrite:
            raise ProblemException(409, "A budget for the target month already exists")
        # Soft-delete the old target (and its children + transactions) with sync tombstones, then
        # flush so the partial unique index (user_id, year, month) WHERE deleted_at IS NULL frees
        # the month before the fresh copy is inserted in this same transaction.
        await svc.soft_delete_budget_cascade(db, existing)
        await db.flush()
    period_start_date = body.period_start_date if body is not None else None
    await svc.validate_period_start_date(
        db, user.id, year, month, period_start_date, exclude_budget_id=existing.id if existing is not None else None
    )
    target = await svc.copy_month(db, user.id, source, year, month, period_start_date=period_start_date)
    await db.refresh(target)
    detail = await svc.build_detail(db, user.id, target)
    await db.commit()
    return detail


# ====================================================================== groups
async def _group_payload(db: AsyncSession, user_id: uuid.UUID, group: CategoryGroup) -> dict:
    budget = await db.get(Budget, group.budget_id)
    detail = await svc.build_detail(db, user_id, budget)
    for g in detail["groups"]:
        if g["id"] == group.id:
            return g
    raise svc.not_found("Group")


@router.post("/budgets/{budget_id}/groups", response_model=GroupOut, status_code=status.HTTP_201_CREATED)
async def create_group(
    budget_id: uuid.UUID,
    body: GroupCreate,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    budget = await svc.get_budget(db, user.id, budget_id)
    await svc.ensure_id_available(db, CategoryGroup, body.id)
    sort_order = body.sort_order
    if sort_order is None:
        current = await db.scalar(
            select(func.max(CategoryGroup.sort_order)).where(
                CategoryGroup.budget_id == budget.id, CategoryGroup.deleted_at.is_(None)
            )
        )
        sort_order = (current if current is not None else -1) + 1
    group = CategoryGroup(
        budget_id=budget.id, user_id=user.id, name=body.name, kind=body.kind, sort_order=sort_order
    )
    if body.id is not None:
        group.id = body.id
    db.add(group)
    await db.flush()
    await db.refresh(group)
    payload = await _group_payload(db, user.id, group)
    await db.commit()
    return payload


def _check_exact_set(requested: list[uuid.UUID], active: set[uuid.UUID], what: str) -> None:
    if len(requested) != len(set(requested)):
        raise ProblemException(422, f"The {what} list contains duplicate ids")
    if set(requested) != active:
        raise ProblemException(
            422,
            f"The {what} list must contain exactly the active {what} ids (it is missing some, "
            "or includes unknown or deleted ones). Refresh and try again.",
        )


@router.post("/budgets/{budget_id}/groups/reorder", response_model=BudgetDetail)
async def reorder_groups(
    budget_id: uuid.UUID,
    body: GroupReorder,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    """Atomically set the display order of every active category group in a budget month."""
    await svc.lock_account_writes(db, user.id)
    budget = await svc.get_budget(db, user.id, budget_id)
    groups = list(
        (
            await db.execute(
                select(CategoryGroup).where(
                    CategoryGroup.budget_id == budget.id,
                    CategoryGroup.user_id == user.id,
                    CategoryGroup.deleted_at.is_(None),
                )
            )
        ).scalars()
    )
    _check_exact_set(body.group_ids, {g.id for g in groups}, "group")
    by_id = {g.id: g for g in groups}
    for idx, gid in enumerate(body.group_ids):
        g = by_id[gid]
        if g.sort_order != idx:
            g.sort_order = idx
            g.version += 1
    await db.flush()
    await db.refresh(budget)
    detail = await svc.build_detail(db, user.id, budget)
    await db.commit()
    return detail


@router.patch("/groups/{group_id}", response_model=GroupOut)
async def update_group(
    group_id: uuid.UUID,
    body: GroupUpdate,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    group = await svc.get_group(db, user.id, group_id)
    _check_version(body.version, group.version, await _group_payload(db, user.id, group))
    fields = body.model_fields_set
    if "name" in fields and body.name is not None:
        group.name = body.name
    if "sort_order" in fields and body.sort_order is not None:
        group.sort_order = body.sort_order
    group.version += 1
    await db.flush()
    await db.refresh(group)
    payload = await _group_payload(db, user.id, group)
    await db.commit()
    return payload


@router.delete("/groups/{group_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_group(
    group_id: uuid.UUID,
    version: int | None = Query(default=None, ge=1),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    group = await svc.get_group(db, user.id, group_id)
    if version is not None:
        _check_version(version, group.version, await _group_payload(db, user.id, group))
    now = svc.utcnow()
    children = list(
        (
            await db.execute(
                select(LineItem).where(
                    LineItem.group_id == group.id, LineItem.user_id == user.id, LineItem.deleted_at.is_(None)
                )
            )
        ).scalars()
    )
    child_ids = [li.id for li in children]
    used_ids: set[uuid.UUID] = set()
    if child_ids:
        used_rows = (
            await db.execute(
                select(TransactionSplit.line_item_id)
                .join(Transaction, Transaction.id == TransactionSplit.transaction_id)
                .where(
                    TransactionSplit.line_item_id.in_(child_ids),
                    TransactionSplit.user_id == user.id,
                    Transaction.deleted_at.is_(None),
                )
                .distinct()
            )
        ).scalars()
        used_ids = set(used_rows)
    for li in children:
        if li.id in used_ids:
            li.archived_at = now
            li.planned_cents = 0
            li.auto_remainder = False
            li.version += 1
        else:
            li.deleted_at = now
            li.auto_remainder = False
            li.version += 1
    if not used_ids:
        group.deleted_at = now
        group.version += 1
    await db.flush()
    await svc.recalculate_auto_remainder(db, user.id, group.budget_id)
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)


# ====================================================================== line items
async def _line_payload(db: AsyncSession, user_id: uuid.UUID, item: LineItem) -> dict:
    budget = await db.get(Budget, item.budget_id)
    detail = await svc.build_detail(db, user_id, budget)
    for g in detail["groups"]:
        for li in g["line_items"]:
            if li["id"] == item.id:
                return li
    raise svc.not_found("Line item")



@router.post("/groups/{group_id}/line-items/reorder", response_model=BudgetDetail)
async def reorder_line_items(
    group_id: uuid.UUID,
    body: LineItemReorder,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    """Atomically set the display order of every active line item in a category group."""
    await svc.lock_account_writes(db, user.id)
    group = await svc.get_group(db, user.id, group_id)
    items = list(
        (
            await db.execute(
                select(LineItem).where(
                    LineItem.group_id == group.id,
                    LineItem.user_id == user.id,
                    LineItem.deleted_at.is_(None),
                    LineItem.archived_at.is_(None),
                )
            )
        ).scalars()
    )
    _check_exact_set(body.line_item_ids, {li.id for li in items}, "line item")
    by_id = {li.id: li for li in items}
    for idx, lid in enumerate(body.line_item_ids):
        li = by_id[lid]
        if li.sort_order != idx:
            li.sort_order = idx
            li.version += 1
    await db.flush()
    budget = await db.get(Budget, group.budget_id)
    await db.refresh(budget)
    detail = await svc.build_detail(db, user.id, budget)
    await db.commit()
    return detail


@router.post("/groups/{group_id}/line-items", response_model=LineItemOut, status_code=status.HTTP_201_CREATED)
async def create_line_item(
    group_id: uuid.UUID,
    body: LineItemCreate,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    group = await svc.get_group(db, user.id, group_id)
    await svc.ensure_id_available(db, LineItem, body.id)
    await svc.check_recurring_bill_link(db, user.id, body.recurring_bill_id)
    if body.auto_remainder and group.kind == "income":
        raise ProblemException(422, "Income line items cannot use auto_remainder")
    if body.auto_remainder:
        await svc.clear_other_auto_remainders(db, user.id, group.budget_id)
    sort_order = body.sort_order
    if sort_order is None:
        current = await db.scalar(
            select(func.max(LineItem.sort_order)).where(
                LineItem.group_id == group.id, LineItem.deleted_at.is_(None)
            )
        )
        sort_order = (current if current is not None else -1) + 1
    item = LineItem(
        group_id=group.id,
        budget_id=group.budget_id,
        user_id=user.id,
        name=body.name,
        planned_cents=body.planned_cents,
        is_sinking_fund=body.is_sinking_fund,
        sinking_target_cents=body.sinking_target_cents,
        sinking_carryover_cents=body.sinking_carryover_cents,
        due_day=body.due_day,
        recurring_bill_id=body.recurring_bill_id,
        auto_remainder=body.auto_remainder,
        sort_order=sort_order,
    )
    if body.id is not None:
        item.id = body.id
    db.add(item)
    await db.flush()
    await svc.recalculate_auto_remainder(db, user.id, group.budget_id)
    await db.refresh(item)
    payload = await _line_payload(db, user.id, item)
    await db.commit()
    return payload


@router.patch("/line-items/{item_id}", response_model=LineItemOut)
async def update_line_item(
    item_id: uuid.UUID,
    body: LineItemUpdate,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    item = await svc.get_line_item(db, user.id, item_id)
    _check_version(body.version, item.version, await _line_payload(db, user.id, item))
    fields = body.model_fields_set
    moved_sort_order: int | None = None

    if "group_id" in fields and body.group_id is not None and body.group_id != item.group_id:
        target = await db.scalar(
            select(CategoryGroup).where(
                CategoryGroup.id == body.group_id,
                CategoryGroup.user_id == user.id,
                CategoryGroup.deleted_at.is_(None),
            )
        )
        if target is None or target.budget_id != item.budget_id:
            raise ProblemException(422, "Line items can only move to another active group in the same budget")
        current_kind = await db.scalar(select(CategoryGroup.kind).where(CategoryGroup.id == item.group_id))
        if (current_kind == "income") != (target.kind == "income"):
            raise ProblemException(
                422,
                "Income line items can only move between income groups, and expense or savings "
                "line items can only move between expense and savings groups",
            )
        item.group_id = target.id
        target_max = await db.scalar(
            select(func.max(LineItem.sort_order)).where(
                LineItem.group_id == target.id, LineItem.deleted_at.is_(None)
            )
        )
        moved_sort_order = (target_max if target_max is not None else -1) + 1

    if "recurring_bill_id" in fields:
        await svc.check_recurring_bill_link(db, user.id, body.recurring_bill_id)
        item.recurring_bill_id = body.recurring_bill_id

    if "auto_remainder" in fields and body.auto_remainder is not None:
        if body.auto_remainder:
            if item.archived_at is not None:
                raise ProblemException(422, "Archived line items cannot use auto_remainder")
            eff_group = await db.get(CategoryGroup, item.group_id)
            if eff_group is not None and eff_group.kind == "income":
                raise ProblemException(422, "Income line items cannot use auto_remainder")
            await svc.clear_other_auto_remainders(db, user.id, item.budget_id, keep_item_id=item.id)
        item.auto_remainder = body.auto_remainder

    for field in ("name", "planned_cents", "is_sinking_fund", "sinking_carryover_cents", "sort_order"):
        if field in fields and getattr(body, field) is not None:
            setattr(item, field, getattr(body, field))
    # Nullable fields may be explicitly cleared with null.
    for field in ("sinking_target_cents", "due_day"):
        if field in fields:
            setattr(item, field, getattr(body, field))

    if moved_sort_order is not None and "sort_order" not in fields:
        item.sort_order = moved_sort_order

    item.version += 1
    await db.flush()
    await svc.recalculate_auto_remainder(db, user.id, item.budget_id)
    await db.refresh(item)
    payload = await _line_payload(db, user.id, item)
    await db.commit()
    return payload


@router.delete("/line-items/{item_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_line_item(
    item_id: uuid.UUID,
    version: int | None = Query(default=None, ge=1),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    item = await svc.get_line_item(db, user.id, item_id)
    if version is not None:
        _check_version(version, item.version, await _line_payload(db, user.id, item))
    split_count = await db.scalar(
        select(func.count(TransactionSplit.id))
        .join(Transaction, Transaction.id == TransactionSplit.transaction_id)
        .where(
            TransactionSplit.line_item_id == item.id,
            TransactionSplit.user_id == user.id,
            Transaction.deleted_at.is_(None),
        )
    )
    now = svc.utcnow()
    if int(split_count or 0) > 0:
        item.archived_at = now
        item.planned_cents = 0
        item.auto_remainder = False
        item.version += 1
    else:
        item.deleted_at = now
        item.auto_remainder = False
        item.version += 1
    await db.flush()
    await svc.recalculate_auto_remainder(db, user.id, item.budget_id)
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)
