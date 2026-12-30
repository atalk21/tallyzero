"""Budget workspace queries, calculations, copy/rollover and recurring-bill application."""

import calendar
import uuid
from datetime import date, datetime, timezone

from sqlalchemy import case, func, select, text
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.problems import ProblemException
from app.models import Budget, CategoryGroup, LineItem, RecurringBill, Transaction, TransactionSplit

DEFAULT_GROUPS: list[tuple[str, str]] = [
    ("Income", "income"),
    ("Housing", "expense"),
    ("Living", "expense"),
    ("Sinking Funds", "savings"),
    ("Savings", "savings"),
]
DEFAULT_RECURRING_GROUP = "Bills"



MAX_PERIOD_START_OFFSET_DAYS = 31


def effective_start_date(year: int, month: int, period_start_date: date | None) -> date:
    """Return a budget's effective period start date (defaults to YYYY-MM-01)."""
    return period_start_date if period_start_date is not None else date(year, month, 1)


def budget_effective_start(budget: Budget) -> date:
    return effective_start_date(budget.year, budget.month, budget.period_start_date)


async def validate_period_start_date(
    db: AsyncSession,
    user_id: uuid.UUID,
    year: int,
    month: int,
    period_start_date: date | None,
    *,
    exclude_budget_id: uuid.UUID | None = None,
) -> None:
    """Ensure period_start_date is within +-31 days of YYYY-MM-01 and preserves strict chronological order."""
    if period_start_date is not None:
        anchor = date(year, month, 1)
        if abs((period_start_date - anchor).days) > MAX_PERIOD_START_OFFSET_DAYS:
            raise ProblemException(
                422,
                f"period_start_date must be within {MAX_PERIOD_START_OFFSET_DAYS} days of {anchor.isoformat()}",
            )
    eff = effective_start_date(year, month, period_start_date)
    stmt = select(Budget).where(Budget.user_id == user_id, Budget.deleted_at.is_(None))
    if exclude_budget_id is not None:
        stmt = stmt.where(Budget.id != exclude_budget_id)
    others = list((await db.execute(stmt)).scalars())
    for other in others:
        other_eff = budget_effective_start(other)
        if other_eff == eff:
            raise ProblemException(
                422,
                f"Start date {eff.isoformat()} conflicts with {other.year:04d}-{other.month:02d}",
            )
        if (other.year, other.month) < (year, month) and eff <= other_eff:
            raise ProblemException(
                422,
                f"Start date {eff.isoformat()} must be after {other.year:04d}-{other.month:02d}'s start date ({other_eff.isoformat()})",
            )
        if (other.year, other.month) > (year, month) and eff >= other_eff:
            raise ProblemException(
                422,
                f"Start date {eff.isoformat()} must be before {other.year:04d}-{other.month:02d}'s start date ({other_eff.isoformat()})",
            )


def resolve_budget_for_date(budgets: list[Budget], occurred_on: date) -> Budget | None:
    """Return the live budget whose period covers occurred_on, or None if no budget covers it.

    Each budget starts on effective_start_date(b) and runs until the next calendar month's
    budget starts (if that next month exists), or through the end of its own calendar month
    otherwise.
    """
    if not budgets:
        return None
    ordered = sorted(budgets, key=lambda b: (budget_effective_start(b), b.year, b.month))
    by_ym = {(b.year, b.month): b for b in ordered}
    chosen: Budget | None = None
    for b in ordered:
        if budget_effective_start(b) <= occurred_on:
            chosen = b
        else:
            break
    if chosen is None:
        return None
    next_ym = (chosen.year + 1, 1) if chosen.month == 12 else (chosen.year, chosen.month + 1)
    if next_ym in by_ym:
        # Since chosen is the latest budget with start <= occurred_on, occurred_on < start(next_ym) holds.
        return chosen
    if (occurred_on.year, occurred_on.month) <= (chosen.year, chosen.month):
        return chosen
    return None


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def not_found(what: str = "Resource") -> ProblemException:
    return ProblemException(404, f"{what} not found")


def status_for(left_to_budget_cents: int) -> str:
    if left_to_budget_cents > 0:
        return "unassigned"
    if left_to_budget_cents == 0:
        return "balanced"
    return "over_allocated"


def monthly_set_aside_cents(amount_cents: int, cadence: str) -> int:
    """Integer-cents monthly set-aside using half-up integer rounding (never floats)."""
    if cadence == "semi_annual":
        return (amount_cents + 3) // 6
    if cadence == "annual":
        return (amount_cents + 6) // 12
    return amount_cents


def due_months_for_bill(cadence: str, due_month: int | None) -> list[int]:
    if cadence == "monthly":
        return list(range(1, 13))
    m = due_month if due_month is not None else 1
    if cadence == "semi_annual":
        other = ((m - 1 + 6) % 12) + 1
        return sorted([m, other])
    return [m]


def next_due_date_for_bill(
    cadence: str, due_day: int, due_month: int | None, today: date | None = None
) -> date:
    ref = today or utcnow().date()
    months = due_months_for_bill(cadence, due_month)
    for year in (ref.year, ref.year + 1):
        for m in months:
            last_day = calendar.monthrange(year, m)[1]
            candidate = date(year, m, min(due_day, last_day))
            if candidate >= ref:
                return candidate
    # Fallback (unreachable with valid 1..12 months)
    m = months[0]
    last_day = calendar.monthrange(ref.year + 1, m)[1]
    return date(ref.year + 1, m, min(due_day, last_day))


async def clear_other_auto_remainders(
    db: AsyncSession,
    user_id: uuid.UUID,
    budget_id: uuid.UUID,
    *,
    keep_item_id: uuid.UUID | None = None,
) -> None:
    """Ensure no other active line item in this budget month has auto_remainder enabled."""
    stmt = select(LineItem).where(
        LineItem.budget_id == budget_id,
        LineItem.user_id == user_id,
        LineItem.deleted_at.is_(None),
        LineItem.archived_at.is_(None),
        LineItem.auto_remainder.is_(True),
    )
    if keep_item_id is not None:
        stmt = stmt.where(LineItem.id != keep_item_id)
    others = list((await db.execute(stmt)).scalars())
    for other in others:
        other.auto_remainder = False
        other.version += 1
    if others:
        await db.flush()


async def recalculate_auto_remainder(
    db: AsyncSession, user_id: uuid.UUID, budget_id: uuid.UUID
) -> LineItem | None:
    """Recompute the auto_remainder line item's planned_cents to absorb remaining monthly margin."""
    rows = (
        await db.execute(
            select(LineItem, CategoryGroup.kind)
            .join(CategoryGroup, CategoryGroup.id == LineItem.group_id)
            .where(
                LineItem.budget_id == budget_id,
                LineItem.user_id == user_id,
                LineItem.deleted_at.is_(None),
                LineItem.archived_at.is_(None),
                CategoryGroup.deleted_at.is_(None),
            )
        )
    ).all()
    auto_item: LineItem | None = None
    planned_income = 0
    other_outflow = 0
    for li, kind in rows:
        if li.auto_remainder and kind != "income":
            auto_item = li
            continue
        if kind == "income":
            planned_income += li.planned_cents
        else:
            other_outflow += li.planned_cents
    if auto_item is None:
        return None
    new_planned = max(0, planned_income - other_outflow)
    if auto_item.planned_cents != new_planned:
        auto_item.planned_cents = new_planned
        auto_item.version += 1
        await db.flush()
    return auto_item


async def lock_account_writes(db: AsyncSession, user_id: uuid.UUID) -> None:
    """Serialize structural writes per account (create/copy/apply) to avoid duplicate races."""
    await db.execute(
        text("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0))"), {"k": f"tallyzero-budget:{user_id}"}
    )


# ------------------------------------------------------------------ lookups (always user-scoped)
async def get_budget(db: AsyncSession, user_id: uuid.UUID, budget_id: uuid.UUID) -> Budget:
    b = await db.scalar(
        select(Budget).where(Budget.id == budget_id, Budget.user_id == user_id, Budget.deleted_at.is_(None))
    )
    if b is None:
        raise not_found("Budget")
    return b


async def get_budget_by_month(db: AsyncSession, user_id: uuid.UUID, year: int, month: int) -> Budget:
    b = await db.scalar(
        select(Budget).where(
            Budget.user_id == user_id, Budget.year == year, Budget.month == month, Budget.deleted_at.is_(None)
        )
    )
    if b is None:
        raise not_found("Budget")
    return b


async def get_group(db: AsyncSession, user_id: uuid.UUID, group_id: uuid.UUID) -> CategoryGroup:
    g = await db.scalar(
        select(CategoryGroup)
        .join(Budget, Budget.id == CategoryGroup.budget_id)
        .where(
            CategoryGroup.id == group_id,
            CategoryGroup.user_id == user_id,
            CategoryGroup.deleted_at.is_(None),
            Budget.deleted_at.is_(None),
        )
    )
    if g is None:
        raise not_found("Group")
    return g


async def get_line_item(db: AsyncSession, user_id: uuid.UUID, item_id: uuid.UUID) -> LineItem:
    li = await db.scalar(
        select(LineItem)
        .join(CategoryGroup, CategoryGroup.id == LineItem.group_id)
        .join(Budget, Budget.id == LineItem.budget_id)
        .where(
            LineItem.id == item_id,
            LineItem.user_id == user_id,
            LineItem.deleted_at.is_(None),
            CategoryGroup.deleted_at.is_(None),
            Budget.deleted_at.is_(None),
        )
    )
    if li is None:
        raise not_found("Line item")
    return li


async def get_recurring_bill(db: AsyncSession, user_id: uuid.UUID, bill_id: uuid.UUID) -> RecurringBill:
    b = await db.scalar(
        select(RecurringBill).where(
            RecurringBill.id == bill_id, RecurringBill.user_id == user_id, RecurringBill.deleted_at.is_(None)
        )
    )
    if b is None:
        raise not_found("Recurring bill")
    return b


async def ensure_id_available(db: AsyncSession, model, pk: uuid.UUID | None) -> None:
    if pk is not None and await db.get(model, pk) is not None:
        raise ProblemException(409, "A record with this id already exists")


async def check_recurring_bill_link(db: AsyncSession, user_id: uuid.UUID, bill_id: uuid.UUID | None) -> None:
    if bill_id is None:
        return
    found = await db.scalar(
        select(RecurringBill.id).where(RecurringBill.id == bill_id, RecurringBill.user_id == user_id)
    )
    if found is None:
        raise ProblemException(422, "recurring_bill_id does not reference one of your recurring bills")


# ------------------------------------------------------------------ actuals
async def actuals_by_line_item(
    db: AsyncSession, user_id: uuid.UUID, budget_ids: list[uuid.UUID]
) -> dict[uuid.UUID, int]:
    """Net split amounts per line item, ignoring soft-deleted and liquidity-transfer transactions.

    Expense and income splits add their amount; refund splits subtract theirs, so a line
    item's actual is net of refunds (and its Remaining grows by the refunded amount).
    """
    if not budget_ids:
        return {}
    rows = await db.execute(
        select(
            TransactionSplit.line_item_id,
            func.coalesce(
                func.sum(
                    case(
                        (Transaction.kind == "refund", -TransactionSplit.amount_cents),
                        else_=TransactionSplit.amount_cents,
                    )
                ),
                0,
            ),
        )
        .join(Transaction, Transaction.id == TransactionSplit.transaction_id)
        .where(
            Transaction.user_id == user_id,
            Transaction.budget_id.in_(budget_ids),
            Transaction.deleted_at.is_(None),
            Transaction.is_transfer.is_(False),
        )
        .group_by(TransactionSplit.line_item_id)
    )
    return {lid: int(total) for lid, total in rows.all()}


async def actuals_by_budget(
    db: AsyncSession, user_id: uuid.UUID, budget_ids: list[uuid.UUID]
) -> dict[uuid.UUID, dict[str, int]]:
    if not budget_ids:
        return {}
    rows = await db.execute(
        select(
            Transaction.budget_id,
            func.coalesce(
                func.sum(
                    case(
                        ((Transaction.is_transfer.is_(False)) & (Transaction.kind == "income"), Transaction.total_cents),
                        else_=0,
                    )
                ),
                0,
            ),
            func.coalesce(
                func.sum(
                    case(
                        ((Transaction.is_transfer.is_(False)) & (Transaction.kind == "expense"), Transaction.total_cents),
                        ((Transaction.is_transfer.is_(False)) & (Transaction.kind == "refund"), -Transaction.total_cents),
                        else_=0,
                    )
                ),
                0,
            ),
            func.coalesce(
                func.sum(
                    case(
                        ((Transaction.is_transfer.is_(True)) & (Transaction.kind == "income"), Transaction.total_cents),
                        else_=0,
                    )
                ),
                0,
            ),
            func.coalesce(
                func.sum(
                    case(
                        ((Transaction.is_transfer.is_(True)) & (Transaction.kind == "expense"), Transaction.total_cents),
                        else_=0,
                    )
                ),
                0,
            ),
        )
        .where(
            Transaction.user_id == user_id,
            Transaction.budget_id.in_(budget_ids),
            Transaction.deleted_at.is_(None),
        )
        .group_by(Transaction.budget_id)
    )
    return {
        bid: {
            "income": int(inc),
            "expense": int(exp),
            "transfer_in": int(tin),
            "transfer_out": int(tout),
        }
        for bid, inc, exp, tin, tout in rows.all()
    }


async def transaction_counts_by_budget(
    db: AsyncSession, user_id: uuid.UUID, budget_ids: list[uuid.UUID]
) -> dict[uuid.UUID, int]:
    """Number of live (non-deleted) transactions tracked in each budget."""
    if not budget_ids:
        return {}
    rows = await db.execute(
        select(Transaction.budget_id, func.count(Transaction.id))
        .where(
            Transaction.user_id == user_id,
            Transaction.budget_id.in_(budget_ids),
            Transaction.deleted_at.is_(None),
        )
        .group_by(Transaction.budget_id)
    )
    return {bid: int(n) for bid, n in rows.all()}


# ------------------------------------------------------------------ payload assembly
async def build_details(db: AsyncSession, user_id: uuid.UUID, budgets: list[Budget]) -> list[dict]:
    ids = [b.id for b in budgets]
    groups: list[CategoryGroup] = []
    items: list[LineItem] = []
    if ids:
        groups = list(
            (
                await db.execute(
                    select(CategoryGroup)
                    .where(
                        CategoryGroup.user_id == user_id,
                        CategoryGroup.budget_id.in_(ids),
                        CategoryGroup.deleted_at.is_(None),
                    )
                    .order_by(CategoryGroup.sort_order, CategoryGroup.created_at, CategoryGroup.name)
                )
            ).scalars()
        )
        items = list(
            (
                await db.execute(
                    select(LineItem)
                    .where(
                        LineItem.user_id == user_id,
                        LineItem.budget_id.in_(ids),
                        LineItem.deleted_at.is_(None),
                    )
                    .order_by(LineItem.sort_order, LineItem.created_at, LineItem.name)
                )
            ).scalars()
        )
    line_actuals = await actuals_by_line_item(db, user_id, ids)
    budget_actuals = await actuals_by_budget(db, user_id, ids)
    txn_counts = await transaction_counts_by_budget(db, user_id, ids)

    items_by_group: dict[uuid.UUID, list[LineItem]] = {}
    for li in items:
        items_by_group.setdefault(li.group_id, []).append(li)

    out: list[dict] = []
    for b in budgets:
        planned = {"income": 0, "expense": 0, "savings": 0}
        group_payloads = []
        for g in (g for g in groups if g.budget_id == b.id):
            g_planned = 0
            g_actual = 0
            line_payloads = []
            for li in items_by_group.get(g.id, []):
                actual = line_actuals.get(li.id, 0)
                g_planned += li.planned_cents
                g_actual += actual
                line_payloads.append(
                    {
                        "id": li.id,
                        "group_id": li.group_id,
                        "budget_id": li.budget_id,
                        "name": li.name,
                        "planned_cents": li.planned_cents,
                        "actual_cents": actual,
                        "spent_cents": actual,
                        "remaining_cents": li.planned_cents - actual,
                        "is_sinking_fund": li.is_sinking_fund,
                        "sinking_target_cents": li.sinking_target_cents,
                        "sinking_carryover_cents": li.sinking_carryover_cents,
                        "sinking_available_cents": (
                            li.sinking_carryover_cents + li.planned_cents - actual if li.is_sinking_fund else None
                        ),
                        "due_day": li.due_day,
                        "recurring_bill_id": li.recurring_bill_id,
                        "auto_remainder": bool(li.auto_remainder),
                        "archived_at": li.archived_at,
                        "sort_order": li.sort_order,
                        "version": li.version,
                        "created_at": li.created_at,
                        "updated_at": li.updated_at,
                    }
                )
            planned[g.kind] += g_planned
            group_payloads.append(
                {
                    "id": g.id,
                    "budget_id": g.budget_id,
                    "name": g.name,
                    "kind": g.kind,
                    "sort_order": g.sort_order,
                    "version": g.version,
                    "created_at": g.created_at,
                    "updated_at": g.updated_at,
                    "planned_cents": g_planned,
                    "actual_cents": g_actual,
                    "spent_cents": g_actual,
                    "line_items": line_payloads,
                }
            )
        outflow = planned["expense"] + planned["savings"]
        left = planned["income"] - outflow
        actual = budget_actuals.get(
            b.id, {"income": 0, "expense": 0, "transfer_in": 0, "transfer_out": 0}
        )
        starting = b.starting_checking_balance_cents
        transfer_in = actual["transfer_in"]
        transfer_out = actual["transfer_out"]
        net_transfers = transfer_in - transfer_out
        checking_balance = starting + actual["income"] - actual["expense"] + net_transfers
        out.append(
            {
                "id": b.id,
                "year": b.year,
                "month": b.month,
                "currency_code": b.currency_code,
                "period_start_date": b.period_start_date,
                "version": b.version,
                "created_at": b.created_at,
                "updated_at": b.updated_at,
                "planned_income_cents": planned["income"],
                "planned_expense_cents": planned["expense"],
                "planned_savings_cents": planned["savings"],
                "planned_outflow_cents": outflow,
                "left_to_budget_cents": left,
                "status": status_for(left),
                "starting_checking_balance_cents": starting,
                "actual_income_cents": actual["income"],
                "actual_spent_cents": actual["expense"],
                "transfer_in_cents": transfer_in,
                "transfer_out_cents": transfer_out,
                "net_transfers_cents": net_transfers,
                "checking_balance_cents": checking_balance,
                "transaction_count": txn_counts.get(b.id, 0),
                "groups": group_payloads,
            }
        )
    return out


async def build_detail(db: AsyncSession, user_id: uuid.UUID, budget: Budget) -> dict:
    return (await build_details(db, user_id, [budget]))[0]


# ------------------------------------------------------------------ creation helpers
async def seed_default_groups(db: AsyncSession, budget: Budget) -> None:
    for i, (name, kind) in enumerate(DEFAULT_GROUPS):
        db.add(CategoryGroup(budget_id=budget.id, user_id=budget.user_id, name=name, kind=kind, sort_order=i))
    await db.flush()


async def active_groups(db: AsyncSession, budget: Budget) -> list[CategoryGroup]:
    return list(
        (
            await db.execute(
                select(CategoryGroup)
                .where(
                    CategoryGroup.budget_id == budget.id,
                    CategoryGroup.user_id == budget.user_id,
                    CategoryGroup.deleted_at.is_(None),
                )
                .order_by(CategoryGroup.sort_order, CategoryGroup.created_at)
            )
        ).scalars()
    )


def _norm_name(name: str | None) -> str:
    return (name or "").strip().lower()


def bill_due_in_month(bill: RecurringBill, month: int) -> bool:
    """True when an active bill has an occurrence in calendar month (1..12).

    monthly: every month; annual: due_month; semi_annual: due_month and six months later.
    """
    if not bill.is_active:
        return False
    return month in due_months_for_bill(bill.cadence, bill.due_month)


async def _active_bills(db: AsyncSession, user_id: uuid.UUID) -> list[RecurringBill]:
    return list(
        (
            await db.execute(
                select(RecurringBill)
                .where(
                    RecurringBill.user_id == user_id,
                    RecurringBill.deleted_at.is_(None),
                    RecurringBill.is_active.is_(True),
                )
                .order_by(RecurringBill.due_day, RecurringBill.name)
            )
        ).scalars()
    )


async def _budget_line_items(db: AsyncSession, budget: Budget) -> list[LineItem]:
    """Live (not deleted) line items of a budget, archived ones included."""
    return list(
        (
            await db.execute(
                select(LineItem).where(
                    LineItem.budget_id == budget.id,
                    LineItem.user_id == budget.user_id,
                    LineItem.deleted_at.is_(None),
                )
            )
        ).scalars()
    )


async def _add_bill_line(
    db: AsyncSession,
    budget: Budget,
    bill: RecurringBill,
    groups: list[CategoryGroup],
    *,
    planned_cents: int,
    as_sinking_fund: bool,
    due_day: int | None,
) -> None:
    """Place a recurring bill's line item in its expense group (matched case-insensitively,
    created when missing; group name defaults to "Bills")."""
    user_id = budget.user_id
    wanted = (bill.category_group_name or "").strip() or DEFAULT_RECURRING_GROUP
    target = next(
        (g for g in groups if g.kind == "expense" and g.name.strip().lower() == wanted.lower()), None
    )
    if target is None:
        next_order = max((g.sort_order for g in groups), default=-1) + 1
        target = CategoryGroup(
            budget_id=budget.id, user_id=user_id, name=wanted, kind="expense", sort_order=next_order
        )
        db.add(target)
        await db.flush()
        groups.append(target)
    max_line_order = await db.scalar(
        select(func.max(LineItem.sort_order)).where(
            LineItem.group_id == target.id, LineItem.deleted_at.is_(None)
        )
    )
    db.add(
        LineItem(
            group_id=target.id,
            budget_id=budget.id,
            user_id=user_id,
            name=bill.name,
            planned_cents=planned_cents,
            is_sinking_fund=as_sinking_fund,
            sinking_target_cents=bill.amount_cents if as_sinking_fund else None,
            due_day=due_day,
            sort_order=(max_line_order if max_line_order is not None else -1) + 1,
            recurring_bill_id=bill.id,
        )
    )
    await db.flush()


# ------------------------------------------------------------------ designated line items
def designated_line_item_name(bill: RecurringBill) -> str | None:
    """The budget line item a bill is designated to, or None when the bill is standalone."""
    name = (getattr(bill, "line_item_name", None) or "").strip()
    return name or None


def _bill_group_name(bill: RecurringBill) -> str:
    return (bill.category_group_name or "").strip() or DEFAULT_RECURRING_GROUP


def _aware(dt: datetime | None) -> datetime | None:
    if dt is not None and dt.tzinfo is None:
        return dt.replace(tzinfo=timezone.utc)
    return dt


def _find_designated_item(
    bill: RecurringBill, groups: list[CategoryGroup], items: list[LineItem]
) -> LineItem | None:
    """Locate the designated line item: same name inside the bill's group first, then the same
    name in any non-income group (so a renamed/moved group does not create a duplicate)."""
    target = _norm_name(designated_line_item_name(bill))
    group_by_id = {g.id: g for g in groups}
    wanted_group = _norm_name(_bill_group_name(bill))
    candidates = [
        li
        for li in items
        if li.deleted_at is None
        and _norm_name(li.name) == target
        and li.group_id in group_by_id
        and group_by_id[li.group_id].kind != "income"
    ]
    for li in candidates:
        if _norm_name(group_by_id[li.group_id].name) == wanted_group:
            return li
    live = [li for li in candidates if li.archived_at is None]
    return (live or candidates or [None])[0]


async def _ensure_group(
    db: AsyncSession, budget: Budget, groups: list[CategoryGroup], wanted: str
) -> CategoryGroup:
    target = next(
        (g for g in groups if g.kind != "income" and _norm_name(g.name) == _norm_name(wanted)), None
    )
    if target is None:
        next_order = max((g.sort_order for g in groups), default=-1) + 1
        target = CategoryGroup(
            budget_id=budget.id, user_id=budget.user_id, name=wanted, kind="expense", sort_order=next_order
        )
        db.add(target)
        await db.flush()
        groups.append(target)
    return target


async def _add_designated_amount(
    db: AsyncSession,
    budget: Budget,
    bill: RecurringBill,
    groups: list[CategoryGroup],
    items: list[LineItem],
    amount_cents: int,
) -> LineItem:
    """Add amount_cents on top of the bill's designated line item, creating it when missing."""
    li = _find_designated_item(bill, groups, items)
    if li is not None:
        li.planned_cents = li.planned_cents + amount_cents
        li.version += 1
        await db.flush()
        return li
    group = await _ensure_group(db, budget, groups, _bill_group_name(bill))
    max_line_order = await db.scalar(
        select(func.max(LineItem.sort_order)).where(
            LineItem.group_id == group.id, LineItem.deleted_at.is_(None)
        )
    )
    li = LineItem(
        group_id=group.id,
        budget_id=budget.id,
        user_id=budget.user_id,
        name=designated_line_item_name(bill),
        planned_cents=amount_cents,
        is_sinking_fund=False,
        due_day=bill.due_day,
        sort_order=(max_line_order if max_line_order is not None else -1) + 1,
    )
    db.add(li)
    await db.flush()
    items.append(li)
    return li


def _linked_sinking_fund(bill: RecurringBill, items: list[LineItem]) -> bool:
    """True when this budget keeps a sinking-fund set-aside for the bill (manual apply)."""
    return any(
        li.is_sinking_fund
        and li.deleted_at is None
        and (li.recurring_bill_id == bill.id or _norm_name(li.name) == _norm_name(bill.name))
        for li in items
    )


async def apply_recurring_bills(db: AsyncSession, budget: Budget) -> tuple[int, int]:
    """Idempotently add active recurring bills to a budget. Returns (added, skipped).

    Manual "apply" keeps its long-standing behaviour: every active bill is added once, monthly bills
    at their full amount and semi-annual/annual bills as sinking funds with the monthly set-aside
    (due_day is set only in months the bill is due). A bill is skipped when a live line item is
    already linked to it or already carries its name (case-insensitive, trimmed).
    """
    user_id = budget.user_id
    bills = await _active_bills(db, user_id)
    items = await _budget_line_items(db, budget)
    linked = {li.recurring_bill_id for li in items if li.recurring_bill_id is not None}
    names = {_norm_name(li.name) for li in items}
    groups = await active_groups(db, budget)
    added = skipped = 0
    for bill in bills:
        if designated_line_item_name(bill) is not None:
            # Designated bills live inside their designated line item (added on top when due by
            # populate_due_recurring_bills); never add a separate line named after the bill.
            skipped += 1
            continue
        if bill.id in linked or _norm_name(bill.name) in names:
            skipped += 1
            continue
        is_periodic = bill.cadence in ("semi_annual", "annual")
        due_months = due_months_for_bill(bill.cadence, bill.due_month)
        await _add_bill_line(
            db,
            budget,
            bill,
            groups,
            planned_cents=monthly_set_aside_cents(bill.amount_cents, bill.cadence),
            as_sinking_fund=is_periodic,
            due_day=bill.due_day if budget.month in due_months else None,
        )
        linked.add(bill.id)
        names.add(_norm_name(bill.name))
        added += 1
    if added > 0:
        await recalculate_auto_remainder(db, user_id, budget.id)
    return added, skipped


async def populate_due_recurring_bills(db: AsyncSession, budget: Budget) -> int:
    """Automatically add every active recurring bill that is due in this budget's month.

    - Monthly bills are added every month with their full amount.
    - Semi-annual / annual bills are added only in a month they are due, as a regular (non
      sinking-fund) line item planned at the full bill amount, because that is the month the
      bill is paid. In other months their monthly set-aside lives in a sinking-fund line item
      (created by the manual apply action or carried over by copy), which is never duplicated.
    - A bill is skipped when the budget already has a live line item linked to it or with the
      same name (case-insensitive, trimmed), in any group.
    Returns the number of line items added.
    """
    user_id = budget.user_id
    due = [b for b in await _active_bills(db, user_id) if bill_due_in_month(b, budget.month)]
    designated = [b for b in due if designated_line_item_name(b) is not None]
    bills = [b for b in due if designated_line_item_name(b) is None]
    if not due:
        return 0
    items = await _budget_line_items(db, budget)
    linked = {li.recurring_bill_id for li in items if li.recurring_bill_id is not None}
    names = {_norm_name(li.name) for li in items}
    groups = await active_groups(db, budget)
    added = 0
    for bill in designated:
        if _linked_sinking_fund(bill, items):
            continue  # a sinking-fund set-aside already covers this bill
        await _add_designated_amount(db, budget, bill, groups, items, bill.amount_cents)
        added += 1
    for bill in bills:
        if bill.id in linked or _norm_name(bill.name) in names:
            continue
        await _add_bill_line(
            db,
            budget,
            bill,
            groups,
            planned_cents=bill.amount_cents,
            as_sinking_fund=False,
            due_day=bill.due_day,
        )
        linked.add(bill.id)
        names.add(_norm_name(bill.name))
        added += 1
    if added > 0:
        await recalculate_auto_remainder(db, user_id, budget.id)
    return added


async def copy_month(
    db: AsyncSession,
    user_id: uuid.UUID,
    source: Budget,
    year: int,
    month: int,
    *,
    period_start_date: date | None = None,
) -> Budget:
    src_totals = (await actuals_by_budget(db, user_id, [source.id])).get(
        source.id, {"income": 0, "expense": 0, "transfer_in": 0, "transfer_out": 0}
    )
    src_ending_checking = (
        source.starting_checking_balance_cents
        + src_totals["income"]
        - src_totals["expense"]
        + src_totals["transfer_in"]
        - src_totals["transfer_out"]
    )
    target = Budget(
        user_id=user_id,
        year=year,
        month=month,
        currency_code=source.currency_code,
        starting_checking_balance_cents=src_ending_checking,
        period_start_date=period_start_date,
    )
    db.add(target)
    await db.flush()

    src_actuals = await actuals_by_line_item(db, user_id, [source.id])
    periodic_bills = [b for b in await _active_bills(db, user_id) if b.cadence in ("semi_annual", "annual")]
    groups = await active_groups(db, source)
    for g in groups:
        ng = CategoryGroup(
            budget_id=target.id, user_id=user_id, name=g.name, kind=g.kind, sort_order=g.sort_order
        )
        db.add(ng)
        await db.flush()
        items = (
            await db.execute(
                select(LineItem)
                .where(
                    LineItem.group_id == g.id,
                    LineItem.user_id == user_id,
                    LineItem.deleted_at.is_(None),
                    LineItem.archived_at.is_(None),
                )
                .order_by(LineItem.sort_order, LineItem.created_at)
            )
        ).scalars()
        for li in items:
            if _skip_copied_periodic_bill(li, periodic_bills, month):
                continue
            carry = 0
            if li.is_sinking_fund:
                carry = li.sinking_carryover_cents + li.planned_cents - src_actuals.get(li.id, 0)
            db.add(
                LineItem(
                    group_id=ng.id,
                    budget_id=target.id,
                    user_id=user_id,
                    name=li.name,
                    planned_cents=li.planned_cents,
                    is_sinking_fund=li.is_sinking_fund,
                    sinking_target_cents=li.sinking_target_cents,
                    sinking_carryover_cents=carry,
                    due_day=li.due_day,
                    sort_order=li.sort_order,
                    recurring_bill_id=li.recurring_bill_id,
                    auto_remainder=bool(li.auto_remainder),
                )
            )
        await db.flush()
    await _remove_source_designated_amounts(db, source, target)
    await recalculate_auto_remainder(db, user_id, target.id)
    # Recurring bills due in the target month are added even when the source month lacked them.
    await populate_due_recurring_bills(db, target)
    return target


async def _remove_source_designated_amounts(db: AsyncSession, source: Budget, target: Budget) -> None:
    """Undo the designated recurring bills that were folded into the source month's line items.

    Copied planned amounts include every designated bill that was due in the source month (and
    existed when the source month was created). Subtracting those amounts leaves the item's base
    planned amount; populate_due_recurring_bills then adds the designated bills due in the target
    month on top. So a due-month spike never carries into the next month, and a monthly
    designated bill is never added twice. The result is floored at 0.
    """
    await db.refresh(source, ["created_at"])
    src_created = _aware(source.created_at)
    bills = [
        b
        for b in await _active_bills(db, source.user_id)
        if designated_line_item_name(b) is not None and bill_due_in_month(b, source.month)
    ]
    if not bills:
        return
    src_items = await _budget_line_items(db, source)
    src_groups = await active_groups(db, source)
    tgt_items = await _budget_line_items(db, target)
    tgt_groups = await active_groups(db, target)
    changed = False
    for bill in bills:
        created = _aware(bill.created_at)
        if (
            bill.cadence == "monthly"
            and created is not None
            and src_created is not None
            and created > src_created
        ):
            # A monthly bill added after the source month existed was never folded into it.
            # Periodic bills are always removed when the source month was one of their due months.
            continue
        if _linked_sinking_fund(bill, src_items):
            continue
        src_li = _find_designated_item(bill, src_groups, src_items)
        if src_li is None or src_li.archived_at is not None:
            continue  # the source month no longer carries this bill's amount
        tgt_li = _find_designated_item(bill, tgt_groups, tgt_items)
        if tgt_li is None:
            continue
        tgt_li.planned_cents = max(0, tgt_li.planned_cents - bill.amount_cents)
        tgt_li.version += 1
        changed = True
    if changed:
        await db.flush()


def _skip_copied_periodic_bill(li: LineItem, periodic_bills: list[RecurringBill], target_month: int) -> bool:
    """A non-sinking-fund line item that represents an active semi-annual/annual bill (linked by id
    or same name) is the bill planned for a month it is due. Do not carry it into a target month
    where that bill is not due. Sinking-fund set-asides always carry over with their balance."""
    if li.is_sinking_fund or not periodic_bills:
        return False
    for bill in periodic_bills:
        if designated_line_item_name(bill) is not None:
            continue  # designated bills are adjusted by amount, never dropped wholesale
        if li.recurring_bill_id == bill.id or _norm_name(li.name) == _norm_name(bill.name):
            return target_month not in due_months_for_bill(bill.cadence, bill.due_month)
    return False


async def soft_delete_budget_cascade(db: AsyncSession, budget: Budget) -> None:
    """Soft-delete a budget and its live groups, line items and transactions (tombstones for sync)."""
    now = utcnow()
    budget.deleted_at = now
    budget.version += 1
    for model in (CategoryGroup, LineItem, Transaction):
        rows = (
            await db.execute(
                select(model).where(
                    model.budget_id == budget.id, model.user_id == budget.user_id, model.deleted_at.is_(None)
                )
            )
        ).scalars()
        for row in rows:
            row.deleted_at = now
            row.version += 1
    await db.flush()


async def zero_planned(db: AsyncSession, budget: Budget) -> int:
    """Set planned_cents to 0 on every live line item of a budget.

    Groups, line items, sinking-fund carryovers and transactions are left untouched.
    Line items already at 0 are skipped so they are not needlessly version-bumped.
    Each changed row is logged to sync_changes by the database trigger.
    Returns the number of line items changed.
    """
    items = (
        await db.execute(
            select(LineItem)
            .join(CategoryGroup, CategoryGroup.id == LineItem.group_id)
            .where(
                LineItem.budget_id == budget.id,
                LineItem.user_id == budget.user_id,
                LineItem.deleted_at.is_(None),
                LineItem.archived_at.is_(None),
                CategoryGroup.deleted_at.is_(None),
                LineItem.planned_cents != 0,
            )
        )
    ).scalars()
    changed = 0
    for li in items:
        li.planned_cents = 0
        li.version += 1
        changed += 1
    await db.flush()
    await recalculate_auto_remainder(db, budget.user_id, budget.id)
    return changed


async def create_budget(
    db: AsyncSession,
    user_id: uuid.UUID,
    *,
    year: int,
    month: int,
    currency_code: str = "USD",
    starting_checking_balance_cents: int = 0,
    seed_default_groups_flag: bool = True,
    seed_default_groups: bool | None = None,
    apply_recurring_bills_flag: bool = False,
    budget_id: uuid.UUID | None = None,
) -> Budget:
    """Create a monthly budget, optionally seeding default groups and auto-populating due recurring bills."""
    do_seed = seed_default_groups if seed_default_groups is not None else seed_default_groups_flag
    budget = Budget(
        user_id=user_id,
        year=year,
        month=month,
        currency_code=currency_code,
        starting_checking_balance_cents=starting_checking_balance_cents,
    )
    if budget_id is not None:
        budget.id = budget_id
    db.add(budget)
    await db.flush()
    if do_seed:
        await globals()["seed_default_groups"](db, budget)
    if apply_recurring_bills_flag:
        await globals()["apply_recurring_bills"](db, budget)
    await populate_due_recurring_bills(db, budget)
    return budget
