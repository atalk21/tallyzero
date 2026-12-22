"""Idempotent demo/seed data for TallyZero.

Run with:  python -m app.seed

Creates (or leaves untouched) a DEMO-ONLY account with two months of balanced
zero-based budgets, recurring bills, and transactions including a split.
Re-running the script never duplicates data: every row uses a deterministic UUID
derived from its natural key and is skipped if it already exists.
"""

import asyncio
import uuid
from dataclasses import dataclass, field
from datetime import date

from argon2 import PasswordHasher
from sqlalchemy import select, text
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.database import dispose_engine, get_sessionmaker
from app.models import (
    Budget,
    CategoryGroup,
    LineItem,
    RecurringBill,
    Transaction,
    TransactionSplit,
    User,
)

DEMO_EMAIL = "demo@tallyzero.local"
DEMO_PASSWORD = "DemoPass123!"  # DEMO ONLY - never use on a real deployment
DEMO_NAMESPACE = uuid.UUID("6f1c2a4e-9b3d-4c7e-8a51-2d0e7f9b4c11")
SEED_LOCK_KEY = 7_420_001


def det_id(*parts: object) -> uuid.UUID:
    return uuid.uuid5(DEMO_NAMESPACE, ":".join(str(p) for p in parts))


@dataclass
class Line:
    name: str
    planned_cents: int
    due_day: int | None = None
    sinking_target_cents: int | None = None
    sinking_carryover_cents: int = 0
    recurring: str | None = None

    @property
    def is_sinking(self) -> bool:
        return self.sinking_target_cents is not None


@dataclass
class Group:
    name: str
    kind: str
    lines: list[Line] = field(default_factory=list)


@dataclass
class Split:
    line: str
    amount_cents: int
    memo: str | None = None


@dataclass
class Txn:
    key: str
    day: int
    kind: str
    merchant: str
    splits: list[Split]
    memo: str | None = None

    @property
    def total_cents(self) -> int:
        return sum(s.amount_cents for s in self.splits)


RECURRING = [
    # name, group, amount_cents, due_day
    ("Rent", "Housing", 165_000, 1),
    ("Electricity", "Housing", 9_500, 15),
    ("Internet", "Housing", 7_000, 8),
    ("Mobile phones", "Living", 8_500, 20),
    ("Car insurance", "Housing", 11_000, 5),
]


def november() -> list[Group]:
    return [
        Group("Income", "income", [Line("Paychecks", 530_000)]),
        Group("Housing", "expense", [
            Line("Rent", 165_000, 1, recurring="Rent"),
            Line("Electricity", 9_500, 15, recurring="Electricity"),
            Line("Internet", 7_000, 8, recurring="Internet"),
            Line("Car insurance", 11_000, 5, recurring="Car insurance"),
        ]),
        Group("Living", "expense", [
            Line("Groceries", 55_000),
            Line("Household supplies", 12_000),
            Line("Transportation", 18_000),
            Line("Dining out", 14_000),
            Line("Mobile phones", 8_500, 20, recurring="Mobile phones"),
        ]),
        Group("Sinking Funds", "savings", [
            Line("Car repairs", 15_000, sinking_target_cents=120_000),
            Line("Holiday gifts", 20_000, sinking_target_cents=60_000),
            Line("Medical", 10_000, sinking_target_cents=60_000),
        ]),
        Group("Savings", "savings", [Line("Emergency fund", 185_000)]),
    ]


def december(november_actuals: dict[str, int], november_groups: list[Group]) -> list[Group]:
    """December rolls each November sinking fund's unspent balance forward."""
    carry: dict[str, int] = {}
    for g in november_groups:
        for ln in g.lines:
            if ln.is_sinking:
                carry[ln.name] = ln.sinking_carryover_cents + ln.planned_cents - november_actuals.get(ln.name, 0)
    return [
        Group("Income", "income", [Line("Paychecks", 530_000)]),
        Group("Housing", "expense", [
            Line("Rent", 165_000, 1, recurring="Rent"),
            Line("Electricity", 12_000, 15, recurring="Electricity"),
            Line("Internet", 7_000, 8, recurring="Internet"),
            Line("Car insurance", 11_000, 5, recurring="Car insurance"),
        ]),
        Group("Living", "expense", [
            Line("Groceries", 60_000),
            Line("Household supplies", 12_000),
            Line("Transportation", 18_000),
            Line("Dining out", 18_000),
            Line("Mobile phones", 8_500, 20, recurring="Mobile phones"),
        ]),
        Group("Sinking Funds", "savings", [
            Line("Car repairs", 15_000, sinking_target_cents=120_000, sinking_carryover_cents=carry["Car repairs"]),
            Line("Holiday gifts", 25_000, sinking_target_cents=60_000, sinking_carryover_cents=carry["Holiday gifts"]),
            Line("Medical", 10_000, sinking_target_cents=60_000, sinking_carryover_cents=carry["Medical"]),
        ]),
        Group("Savings", "savings", [Line("Emergency fund", 168_500)]),
    ]


NOVEMBER_TXNS = [
    Txn("pay1", 1, "income", "Employer payroll", [Split("Paychecks", 265_000)]),
    Txn("pay2", 15, "income", "Employer payroll", [Split("Paychecks", 265_000)]),
    Txn("rent", 1, "expense", "Maple Court Apartments", [Split("Rent", 165_000)]),
    Txn("carins", 5, "expense", "Shield Mutual", [Split("Car insurance", 11_000)]),
    Txn("net", 8, "expense", "Fiberlink", [Split("Internet", 7_000)]),
    Txn("power", 15, "expense", "City Power & Light", [Split("Electricity", 8_742)]),
    Txn("phone", 20, "expense", "Mobile carrier", [Split("Mobile phones", 8_500)]),
    Txn("groc1", 3, "expense", "Green Basket Market", [Split("Groceries", 14_236)]),
    Txn("groc2", 10, "expense", "Green Basket Market", [Split("Groceries", 12_810)]),
    Txn("groc3", 17, "expense", "Corner Grocer", [Split("Groceries", 6_455)]),
    Txn("groc4", 24, "expense", "Green Basket Market", [Split("Groceries", 15_120)]),
    # One store run split across two line items.
    Txn("warehouse", 21, "expense", "Bulk warehouse club", [
        Split("Groceries", 9_845, "Pantry staples"),
        Split("Household supplies", 4_312, "Paper goods and detergent"),
    ], memo="Split between groceries and household"),
    Txn("house1", 12, "expense", "Hardware & Home", [Split("Household supplies", 3_699)]),
    Txn("fuel1", 6, "expense", "Fuel station", [Split("Transportation", 4_820)]),
    Txn("fuel2", 19, "expense", "Fuel station", [Split("Transportation", 5_115)]),
    Txn("transit", 2, "expense", "Transit pass", [Split("Transportation", 6_000)]),
    Txn("dine1", 7, "expense", "Noodle House", [Split("Dining out", 4_265)]),
    Txn("dine2", 14, "expense", "Pizza corner", [Split("Dining out", 3_180)]),
    Txn("dine3", 28, "expense", "Cafe Luna", [Split("Dining out", 2_940)]),
    Txn("tires", 22, "expense", "Tire shop", [Split("Car repairs", 8_950)]),
    Txn("pharmacy", 11, "expense", "Neighborhood pharmacy", [Split("Medical", 2_375)]),
    Txn("gift1", 27, "expense", "Bookshop", [Split("Holiday gifts", 3_499)]),
    Txn("save", 16, "expense", "Transfer to savings", [Split("Emergency fund", 185_000)]),
]

DECEMBER_TXNS = [
    Txn("pay1", 1, "income", "Employer payroll", [Split("Paychecks", 265_000)]),
    Txn("pay2", 15, "income", "Employer payroll", [Split("Paychecks", 265_000)]),
    Txn("rent", 1, "expense", "Maple Court Apartments", [Split("Rent", 165_000)]),
    Txn("carins", 5, "expense", "Shield Mutual", [Split("Car insurance", 11_000)]),
    Txn("net", 8, "expense", "Fiberlink", [Split("Internet", 7_000)]),
    Txn("power", 15, "expense", "City Power & Light", [Split("Electricity", 11_208)]),
    Txn("groc1", 4, "expense", "Green Basket Market", [Split("Groceries", 16_402)]),
    Txn("groc2", 11, "expense", "Green Basket Market", [Split("Groceries", 13_975)]),
    Txn("warehouse", 18, "expense", "Bulk warehouse club", [
        Split("Groceries", 11_230, "Holiday baking supplies"),
        Split("Household supplies", 5_180, "Cleaning supplies"),
        Split("Holiday gifts", 2_499, "Gift wrap"),
    ], memo="Split three ways"),
    Txn("fuel1", 9, "expense", "Fuel station", [Split("Transportation", 4_990)]),
    Txn("dine1", 12, "expense", "Noodle House", [Split("Dining out", 5_640)]),
    Txn("gift1", 6, "expense", "Toy store", [Split("Holiday gifts", 7_825)]),
    Txn("gift2", 13, "expense", "Online marketplace", [Split("Holiday gifts", 12_310)]),
    Txn("save", 16, "expense", "Transfer to savings", [Split("Emergency fund", 168_500)]),
]


def left_to_budget(groups: list[Group]) -> int:
    income = sum(ln.planned_cents for g in groups if g.kind == "income" for ln in g.lines)
    outflow = sum(ln.planned_cents for g in groups if g.kind != "income" for ln in g.lines)
    return income - outflow


def actuals_by_line(txns: list[Txn]) -> dict[str, int]:
    out: dict[str, int] = {}
    for t in txns:
        if t.kind == "expense":
            for s in t.splits:
                out[s.line] = out.get(s.line, 0) + s.amount_cents
    return out


async def _get_or_add(session: AsyncSession, model, pk: uuid.UUID, **values):
    obj = await session.get(model, pk)
    if obj is None:
        obj = model(id=pk, **values)
        session.add(obj)
        await session.flush()
        return obj, True
    return obj, False


async def _seed_month(
    session: AsyncSession,
    user_id: uuid.UUID,
    year: int,
    month: int,
    groups: list[Group],
    txns: list[Txn],
    bill_ids: dict[str, uuid.UUID],
    stats: dict[str, int],
) -> None:
    budget, created = await _get_or_add(
        session, Budget, det_id("budget", year, month), user_id=user_id, year=year, month=month
    )
    stats["budgets"] += created
    line_ids: dict[str, uuid.UUID] = {}
    for gi, g in enumerate(groups):
        group, created = await _get_or_add(
            session, CategoryGroup, det_id("group", year, month, g.name),
            budget_id=budget.id, user_id=user_id, name=g.name, kind=g.kind, sort_order=gi,
        )
        stats["groups"] += created
        for li, ln in enumerate(g.lines):
            line_id = det_id("line", year, month, g.name, ln.name)
            line_ids[ln.name] = line_id
            _, created = await _get_or_add(
                session, LineItem, line_id,
                group_id=group.id, budget_id=budget.id, user_id=user_id, name=ln.name,
                planned_cents=ln.planned_cents, due_day=ln.due_day, sort_order=li,
                is_sinking_fund=ln.is_sinking, sinking_target_cents=ln.sinking_target_cents,
                sinking_carryover_cents=ln.sinking_carryover_cents,
                recurring_bill_id=bill_ids.get(ln.recurring) if ln.recurring else None,
            )
            stats["line_items"] += created

    for t in txns:
        txn_id = det_id("txn", year, month, t.key)
        existing = await session.get(Transaction, txn_id)
        if existing is not None:
            continue
        session.add(Transaction(
            id=txn_id, user_id=user_id, budget_id=budget.id, kind=t.kind,
            occurred_on=date(year, month, t.day), merchant=t.merchant, memo=t.memo,
            total_cents=t.total_cents,
        ))
        await session.flush()
        for si, s in enumerate(t.splits):
            session.add(TransactionSplit(
                id=det_id("split", year, month, t.key, si), transaction_id=txn_id, user_id=user_id,
                line_item_id=line_ids[s.line], amount_cents=s.amount_cents, memo=s.memo,
            ))
        await session.flush()
        stats["transactions"] += 1


async def seed(session: AsyncSession) -> dict[str, int]:
    stats = {"users": 0, "recurring_bills": 0, "budgets": 0, "groups": 0, "line_items": 0, "transactions": 0}
    # Serialize concurrent seed runs (e.g. two API replicas starting together).
    await session.execute(text("SELECT pg_advisory_xact_lock(:k)"), {"k": SEED_LOCK_KEY})

    user = (await session.execute(select(User).where(User.email == DEMO_EMAIL))).scalar_one_or_none()
    if user is None:
        user = User(
            id=det_id("user"),
            email=DEMO_EMAIL,
            password_hash=PasswordHasher().hash(DEMO_PASSWORD),
            display_name="Demo household (demo only)",
        )
        session.add(user)
        await session.flush()
        stats["users"] += 1

    bill_ids: dict[str, uuid.UUID] = {}
    for name, group_name, amount, due in RECURRING:
        bill_id = det_id("bill", name)
        bill_ids[name] = bill_id
        _, created = await _get_or_add(
            session, RecurringBill, bill_id, user_id=user.id, name=name,
            category_group_name=group_name, amount_cents=amount, due_day=due,
        )
        stats["recurring_bills"] += created

    nov = november()
    dec = december(actuals_by_line(NOVEMBER_TXNS), nov)
    for label, groups in (("2026-11", nov), ("2026-12", dec)):
        ltb = left_to_budget(groups)
        if ltb != 0:
            raise RuntimeError(f"demo budget {label} is not balanced: left_to_budget_cents={ltb}")

    await _seed_month(session, user.id, 2026, 11, nov, NOVEMBER_TXNS, bill_ids, stats)
    await _seed_month(session, user.id, 2026, 12, dec, DECEMBER_TXNS, bill_ids, stats)
    return stats


async def main() -> None:
    async with get_sessionmaker()() as session:
        async with session.begin():
            stats = await seed(session)
    await dispose_engine()
    created = ", ".join(f"{k}={v}" for k, v in stats.items())
    print(f"Seed complete (created rows: {created}).")
    print(f"Demo-only login: {DEMO_EMAIL} / {DEMO_PASSWORD}")


if __name__ == "__main__":
    asyncio.run(main())
