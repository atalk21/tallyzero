"""Milestone 1 verification: health, OpenAPI, schema constraints, multi-device sessions, seed."""

import uuid
from datetime import date, datetime, timedelta, timezone

import pytest
from sqlalchemy import func, select, text
from sqlalchemy.exc import DBAPIError, IntegrityError

from app.models import (
    Budget,
    CategoryGroup,
    LineItem,
    RefreshToken,
    Transaction,
    TransactionSplit,
    User,
)
from app.seed import DEMO_EMAIL, seed
from tests.conftest import run_alembic

pytestmark = pytest.mark.asyncio


# ---------------------------------------------------------------- helpers
async def make_user(session, email: str | None = None) -> User:
    user = User(email=email or f"user-{uuid.uuid4().hex[:10]}@example.com", password_hash="x")
    session.add(user)
    await session.flush()
    return user


async def make_budget_with_lines(session, user: User, year=2026, month=3):
    budget = Budget(user_id=user.id, year=year, month=month)
    session.add(budget)
    await session.flush()
    income = CategoryGroup(budget_id=budget.id, user_id=user.id, name="Income", kind="income")
    living = CategoryGroup(budget_id=budget.id, user_id=user.id, name="Living", kind="expense")
    session.add_all([income, living])
    await session.flush()
    pay = LineItem(group_id=income.id, budget_id=budget.id, user_id=user.id, name="Pay", planned_cents=100_000)
    groceries = LineItem(group_id=living.id, budget_id=budget.id, user_id=user.id, name="Groceries", planned_cents=60_000)
    household = LineItem(group_id=living.id, budget_id=budget.id, user_id=user.id, name="Household", planned_cents=40_000)
    session.add_all([pay, groceries, household])
    await session.flush()
    return budget, pay, groceries, household


# ---------------------------------------------------------------- API
async def test_health_reports_database_ok(client):
    resp = await client.get("/api/v1/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert body["database"] == "ok"
    assert body["schema_revision"] == "0011"


async def test_openapi_schema_is_served(client):
    resp = await client.get("/api/v1/openapi.json")
    assert resp.status_code == 200
    schema = resp.json()
    assert schema["openapi"].startswith("3.")
    assert schema["info"]["title"] == "TallyZero API"
    assert "/api/v1/health" in schema["paths"]
    docs = await client.get("/api/v1/docs")
    assert docs.status_code == 200


# ---------------------------------------------------------------- migrations
async def test_migrations_downgrade_and_upgrade(engine):
    run_alembic("downgrade", "base")
    async with engine.connect() as conn:
        tables = set((await conn.execute(text(
            "SELECT tablename FROM pg_tables WHERE schemaname = 'public'"))).scalars())
    assert "budgets" not in tables
    run_alembic("upgrade", "head")
    async with engine.connect() as conn:
        tables = set((await conn.execute(text(
            "SELECT tablename FROM pg_tables WHERE schemaname = 'public'"))).scalars())
    assert {"users", "refresh_tokens", "budgets", "category_groups", "line_items",
            "recurring_bills", "transactions", "transaction_splits", "sync_changes", "user_totp_devices"} <= tables


async def test_money_columns_are_bigint(engine):
    async with engine.connect() as conn:
        rows = (await conn.execute(text(
            "SELECT table_name, column_name, data_type FROM information_schema.columns "
            "WHERE table_schema='public' AND column_name LIKE '%\\_cents'"))).all()
    cols = {(t, c): d for t, c, d in rows}
    for key in [("line_items", "planned_cents"), ("line_items", "sinking_target_cents"),
                ("line_items", "sinking_carryover_cents"), ("recurring_bills", "amount_cents"),
                ("transactions", "total_cents"), ("transaction_splits", "amount_cents")]:
        assert cols[key] == "bigint", key


async def test_sync_columns_exist_on_mutable_tables(engine):
    async with engine.connect() as conn:
        for table in ("budgets", "category_groups", "line_items", "recurring_bills", "transactions"):
            cols = dict((await conn.execute(text(
                "SELECT column_name, data_type FROM information_schema.columns "
                "WHERE table_schema='public' AND table_name=:t"), {"t": table})).all())
            assert cols["updated_at"] == "timestamp with time zone", table
            assert cols["deleted_at"] == "timestamp with time zone", table
            assert cols["version"] == "integer", table


# ---------------------------------------------------------------- constraints
async def test_negative_planned_amount_rejected(session):
    user = await make_user(session)
    budget, *_ = await make_budget_with_lines(session, user)
    group = (await session.execute(select(CategoryGroup).where(
        CategoryGroup.budget_id == budget.id, CategoryGroup.kind == "expense"))).scalar_one()
    session.add(LineItem(group_id=group.id, budget_id=budget.id, user_id=user.id, name="Bad", planned_cents=-1))
    with pytest.raises(IntegrityError, match="planned_cents_non_negative"):
        await session.flush()


@pytest.mark.parametrize("total", [0, -500])
async def test_non_positive_transaction_total_rejected(session, total):
    user = await make_user(session)
    budget, *_ = await make_budget_with_lines(session, user)
    session.add(Transaction(user_id=user.id, budget_id=budget.id, kind="expense",
                            occurred_on=date(2026, 3, 2), total_cents=total))
    with pytest.raises(IntegrityError, match="total_cents_positive"):
        await session.flush()


async def test_invalid_month_and_group_kind_rejected(session):
    user = await make_user(session)
    session.add(Budget(user_id=user.id, year=2026, month=13))
    with pytest.raises(IntegrityError, match="month_range"):
        await session.flush()
    await session.rollback()
    user = await make_user(session)
    budget = Budget(user_id=user.id, year=2026, month=4)
    session.add(budget)
    await session.flush()
    session.add(CategoryGroup(budget_id=budget.id, user_id=user.id, name="X", kind="other"))
    with pytest.raises(IntegrityError, match="kind_valid"):
        await session.flush()


async def test_unique_budget_per_user_year_month(session):
    user = await make_user(session)
    session.add(Budget(user_id=user.id, year=2026, month=5))
    await session.flush()
    session.add(Budget(user_id=user.id, year=2026, month=5))
    with pytest.raises(IntegrityError, match="uq_budgets_user_id_year_month_live"):
        await session.flush()
    await session.rollback()

    # Same month for a different account is fine (isolation between accounts).
    a, b = await make_user(session), await make_user(session)
    session.add_all([Budget(user_id=a.id, year=2026, month=5), Budget(user_id=b.id, year=2026, month=5)])
    await session.flush()

    # A soft-deleted month can be recreated, and the tombstone remains for sync.
    old = (await session.execute(select(Budget).where(Budget.user_id == a.id))).scalar_one()
    old.deleted_at = datetime.now(timezone.utc)
    old.version += 1
    await session.flush()
    session.add(Budget(user_id=a.id, year=2026, month=5))
    await session.flush()
    ops = (await session.execute(text(
        "SELECT operation FROM sync_changes WHERE entity_id = :id ORDER BY seq"), {"id": old.id})).scalars().all()
    assert ops == ["upsert", "delete"]


async def test_split_sum_must_equal_total(session):
    user = await make_user(session)
    budget, _, groceries, household = await make_budget_with_lines(session, user)
    txn = Transaction(user_id=user.id, budget_id=budget.id, kind="expense",
                      occurred_on=date(2026, 3, 4), total_cents=5_000)
    session.add(txn)
    await session.flush()
    session.add_all([
        TransactionSplit(transaction_id=txn.id, user_id=user.id, line_item_id=groceries.id, amount_cents=3_000),
        TransactionSplit(transaction_id=txn.id, user_id=user.id, line_item_id=household.id, amount_cents=2_000),
    ])
    await session.flush()
    await session.commit()  # balanced split commits

    bad = Transaction(user_id=user.id, budget_id=budget.id, kind="expense",
                      occurred_on=date(2026, 3, 5), total_cents=5_000)
    session.add(bad)
    await session.flush()
    session.add(TransactionSplit(transaction_id=bad.id, user_id=user.id, line_item_id=groceries.id, amount_cents=4_000))
    await session.flush()
    with pytest.raises(DBAPIError, match="splits sum to"):
        await session.commit()
    await session.rollback()


async def test_cross_account_reference_rejected_by_database(session):
    owner, other = await make_user(session), await make_user(session)
    budget, *_ = await make_budget_with_lines(session, owner)
    # Another account cannot attach a group to someone else's budget.
    session.add(CategoryGroup(budget_id=budget.id, user_id=other.id, name="Intruder", kind="expense"))
    with pytest.raises(IntegrityError):
        await session.flush()


# ---------------------------------------------------------------- multi-device sessions
async def test_shared_account_supports_concurrent_device_sessions(session):
    user = await make_user(session)
    expires = datetime.now(timezone.utc) + timedelta(days=30)
    families = {label: uuid.uuid4() for label in ("Phone A", "Phone B", "Web browser")}
    for label, fam in families.items():
        session.add(RefreshToken(user_id=user.id, family_id=fam, token_hash=f"h-{fam}",
                                 device_label=label, expires_at=expires))
    await session.flush()

    async def active_families() -> set[uuid.UUID]:
        rows = await session.execute(
            select(RefreshToken.family_id).where(
                RefreshToken.user_id == user.id,
                RefreshToken.revoked_at.is_(None),
                RefreshToken.expires_at > func.now(),
            ).distinct())
        return set(rows.scalars())

    assert await active_families() == set(families.values())

    # Rotate "Phone A": old token revoked, successor in the same family.
    phone_a = (await session.execute(select(RefreshToken).where(
        RefreshToken.family_id == families["Phone A"]))).scalar_one()
    successor = RefreshToken(user_id=user.id, family_id=families["Phone A"], token_hash="h-a2",
                             device_label="Phone A", expires_at=expires)
    session.add(successor)
    await session.flush()
    phone_a.revoked_at = datetime.now(timezone.utc)
    phone_a.replaced_by_id = successor.id
    await session.flush()
    assert await active_families() == set(families.values())

    # Logout on "Phone A" revokes only that device's family.
    await session.execute(text(
        "UPDATE refresh_tokens SET revoked_at = now() WHERE family_id = :f AND revoked_at IS NULL"),
        {"f": families["Phone A"]})
    assert await active_families() == {families["Phone B"], families["Web browser"]}

    # logout-all revokes everything.
    await session.execute(text(
        "UPDATE refresh_tokens SET revoked_at = now() WHERE user_id = :u AND revoked_at IS NULL"), {"u": user.id})
    assert await active_families() == set()


# ---------------------------------------------------------------- seed
async def left_to_budget_by_month(session) -> dict[tuple[int, int], int]:
    rows = (await session.execute(text(
        """
        SELECT b.year, b.month,
               COALESCE(SUM(CASE WHEN g.kind = 'income' THEN li.planned_cents ELSE -li.planned_cents END), 0)
        FROM budgets b
        JOIN users u ON u.id = b.user_id AND u.email = :email
        JOIN category_groups g ON g.budget_id = b.id AND g.deleted_at IS NULL
        JOIN line_items li ON li.group_id = g.id AND li.deleted_at IS NULL
        WHERE b.deleted_at IS NULL
        GROUP BY b.year, b.month
        """), {"email": DEMO_EMAIL})).all()
    return {(y, m): int(v) for y, m, v in rows}


async def demo_counts(session) -> dict[str, int]:
    out = {}
    for table in ("users", "budgets", "category_groups", "line_items", "recurring_bills",
                  "transactions", "transaction_splits"):
        out[table] = (await session.execute(text(f"SELECT COUNT(*) FROM {table}"))).scalar_one()
    return out


async def test_seed_is_balanced_and_idempotent(session, clean_tables):
    first = await seed(session)
    await session.commit()
    assert first["users"] == 1 and first["budgets"] == 2

    ltb = await left_to_budget_by_month(session)
    assert len(ltb) == 2
    assert all(v == 0 for v in ltb.values()), ltb

    groups = set((await session.execute(select(CategoryGroup.name).distinct())).scalars())
    assert {"Income", "Housing", "Living", "Sinking Funds", "Savings"} <= groups

    split_txns = (await session.execute(text(
        "SELECT COUNT(*) FROM (SELECT transaction_id FROM transaction_splits GROUP BY transaction_id "
        "HAVING COUNT(*) > 1) s"))).scalar_one()
    assert split_txns >= 1
    bills = (await session.execute(text("SELECT COUNT(*) FROM recurring_bills"))).scalar_one()
    assert bills >= 1

    before = await demo_counts(session)
    second = await seed(session)
    await session.commit()
    assert all(v == 0 for v in second.values()), second
    assert await demo_counts(session) == before
    assert await left_to_budget_by_month(session) == ltb

    # Demo password is stored as an Argon2id hash, never plaintext.
    pw = (await session.execute(select(User.password_hash).where(User.email == DEMO_EMAIL))).scalar_one()
    assert pw.startswith("$argon2id$")
