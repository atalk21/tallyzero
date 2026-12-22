"""Spending and month-over-month reports."""

from datetime import date

from fastapi import APIRouter, Depends, Query
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.deps import get_current_user
from app.core.database import get_db
from app.core.problems import ProblemException
from app.models import Budget, User
from app.schemas.transaction import SpendingReport, TrendReport
from app.services import budgets as bsvc

router = APIRouter(prefix="/reports", tags=["reports"])


def _check_period(year: int, month: int) -> None:
    if not (1 <= month <= 12) or not (1970 <= year <= 2200):
        raise ProblemException(422, "year must be 1970..2200 and month must be 1..12")


def allocate_bps(values: list[int], total: int) -> list[int]:
    """Largest-remainder allocation of 10000 basis points, integer arithmetic only."""
    if total <= 0 or not values:
        return [0] * len(values)
    if any(v < 0 for v in values):
        # Net spending can be negative for a category that received more refunds than spending.
        # Such categories get a 0 share; the positive categories share 10000 bps among themselves.
        positives = [max(v, 0) for v in values]
        shares = allocate_bps(positives, sum(positives))
        return shares
    base = [v * 10000 // total for v in values]
    remainders = [v * 10000 % total for v in values]
    leftover = 10000 - sum(base)
    order = sorted(range(len(values)), key=lambda i: (-remainders[i], i))
    for i in order[: max(leftover, 0)]:
        base[i] += 1
    return base


@router.get("/spending", response_model=SpendingReport)
async def spending_report(
    year: int = Query(ge=1970, le=2200),
    month: int = Query(ge=1, le=12),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    budget = await bsvc.get_budget_by_month(db, user.id, year, month)
    d = await bsvc.build_detail(db, user.id, budget)
    groups = [g for g in d["groups"] if g["kind"] in ("expense", "savings")]
    total_spent = sum(g["actual_cents"] for g in groups)
    group_shares = allocate_bps([g["actual_cents"] for g in groups], total_spent)
    # Allocate line shares across all lines at once so they sum to exactly 10000.
    all_lines = [li for g in groups for li in g["line_items"]]
    flat_shares = iter(allocate_bps([li["actual_cents"] for li in all_lines], total_spent))
    out_groups = []
    for g, share in zip(groups, group_shares):
        lines = g["line_items"]
        line_shares = [next(flat_shares) for _ in lines]
        out_groups.append(
            {
                "group_id": g["id"],
                "name": g["name"],
                "kind": g["kind"],
                "planned_cents": g["planned_cents"],
                "actual_cents": g["actual_cents"],
                "share_bps": share,
                "line_items": [
                    {
                        "line_item_id": li["id"],
                        "name": li["name"],
                        "planned_cents": li["planned_cents"],
                        "actual_cents": li["actual_cents"],
                        "remaining_cents": li["remaining_cents"],
                        "share_bps": ls,
                    }
                    for li, ls in zip(lines, line_shares)
                ],
            }
        )
    return {
        "year": year,
        "month": month,
        "currency_code": budget.currency_code,
        "total_income_planned_cents": d["planned_income_cents"],
        "total_income_actual_cents": d["actual_income_cents"],
        "total_spent_planned_cents": d["planned_outflow_cents"],
        "total_spent_actual_cents": total_spent,
        "net_actual_cents": d["actual_income_cents"] - total_spent,
        "groups": out_groups,
    }


def _shift(year: int, month: int, delta: int) -> tuple[int, int]:
    idx = year * 12 + (month - 1) + delta
    return idx // 12, idx % 12 + 1


@router.get("/monthly-trend", response_model=TrendReport)
async def monthly_trend(
    months: int = Query(default=6, ge=1, le=24),
    end_year: int | None = Query(default=None, ge=1970, le=2200),
    end_month: int | None = Query(default=None, ge=1, le=12),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    if (end_year is None) != (end_month is None):
        raise ProblemException(422, "Provide both end_year and end_month, or neither")
    if end_year is not None:
        end = (end_year, end_month)
    else:
        latest = (
            await db.execute(
                select(Budget.year, Budget.month)
                .where(Budget.user_id == user.id, Budget.deleted_at.is_(None))
                .order_by(Budget.year.desc(), Budget.month.desc())
                .limit(1)
            )
        ).first()
        if latest is not None:
            end = (latest[0], latest[1])
        else:
            today = date.today()
            end = (today.year, today.month)
    _check_period(*end)

    periods = [_shift(end[0], end[1], -i) for i in range(months - 1, -1, -1)]
    start = periods[0]
    budgets = list(
        (
            await db.execute(
                select(Budget).where(
                    Budget.user_id == user.id,
                    Budget.deleted_at.is_(None),
                    (Budget.year * 12 + Budget.month) >= start[0] * 12 + start[1],
                    (Budget.year * 12 + Budget.month) <= end[0] * 12 + end[1],
                )
            )
        ).scalars()
    )
    details = {(d["year"], d["month"]): d for d in await bsvc.build_details(db, user.id, budgets)}
    out = []
    for y, m in periods:
        d = details.get((y, m))
        if d is None:
            out.append(
                {
                    "year": y,
                    "month": m,
                    "has_budget": False,
                    "planned_income_cents": 0,
                    "actual_income_cents": 0,
                    "planned_outflow_cents": 0,
                    "actual_spent_cents": 0,
                    "net_actual_cents": 0,
                }
            )
            continue
        out.append(
            {
                "year": y,
                "month": m,
                "has_budget": True,
                "planned_income_cents": d["planned_income_cents"],
                "actual_income_cents": d["actual_income_cents"],
                "planned_outflow_cents": d["planned_outflow_cents"],
                "actual_spent_cents": d["actual_spent_cents"],
                "net_actual_cents": d["actual_income_cents"] - d["actual_spent_cents"],
            }
        )
    return {"months": out}
