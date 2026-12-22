"""Milestone 3: budgets, groups, line items, copy/rollover, recurring bills, sync feed, isolation."""

import uuid
from datetime import date, datetime, timedelta, timezone

import pytest
from sqlalchemy import select, text
from sqlalchemy.ext.asyncio import async_sessionmaker

from app.models import Budget, CategoryGroup, LineItem, Transaction, TransactionSplit

pytestmark = pytest.mark.asyncio

PW = "CorrectHorse9!"
API = "/api/v1"


async def account(client, label="dev"):
    addr = f"user-{uuid.uuid4().hex[:10]}@example.com"
    r = await client.post(f"{API}/auth/register", json={"email": addr, "password": PW, "device_label": label})
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


def problem(resp, status):
    assert resp.status_code == status, (resp.status_code, resp.body)
    assert resp.headers.get("content-type", "").startswith("application/problem+json")
    return resp.json()


async def create_budget(client, tok, year=2026, month=5, **kw):
    r = await client.post(f"{API}/budgets", json={"year": year, "month": month, **kw}, token=tok)
    assert r.status_code == 201, r.body
    return r.json()


async def add_group(client, tok, budget_id, name, kind):
    r = await client.post(f"{API}/budgets/{budget_id}/groups", json={"name": name, "kind": kind}, token=tok)
    assert r.status_code == 201, r.body
    return r.json()


async def add_line(client, tok, group_id, name, planned, **kw):
    r = await client.post(
        f"{API}/groups/{group_id}/line-items", json={"name": name, "planned_cents": planned, **kw}, token=tok
    )
    assert r.status_code == 201, r.body
    return r.json()


async def month(client, tok, year=2026, month_=5):
    r = await client.get(f"{API}/budgets/{year}/{month_}", token=tok)
    assert r.status_code == 200, r.body
    return r.json()


def find_line(detail, name):
    for g in detail["groups"]:
        for li in g["line_items"]:
            if li["name"] == name:
                return li
    raise AssertionError(f"line {name} not found")


async def add_txn(engine, user_id, budget_id, kind, splits, deleted=False):
    """Insert a transaction with splits directly (transaction API arrives in M4)."""
    maker = async_sessionmaker(engine, expire_on_commit=False)
    async with maker() as s:
        txn = Transaction(
            user_id=user_id, budget_id=budget_id, kind=kind, occurred_on=date(2026, 5, 10),
            total_cents=sum(a for _, a in splits),
        )
        s.add(txn)
        await s.flush()
        for lid, amt in splits:
            s.add(TransactionSplit(transaction_id=txn.id, user_id=user_id, line_item_id=lid, amount_cents=amt))
        await s.flush()
        if deleted:
            txn.deleted_at = datetime.now(timezone.utc)
        await s.commit()
        return txn.id


async def user_id_of(client, tok):
    return uuid.UUID((await client.get(f"{API}/auth/me", token=tok)).json()["id"])


# ================================================================ budget lifecycle & math
async def test_left_to_budget_transitions(client, clean_tables):
    tok = await account(client)
    b = await create_budget(client, tok, seed_default_groups=True)
    assert [g["name"] for g in b["groups"]] == ["Income", "Housing", "Living", "Sinking Funds", "Savings"]
    assert b["left_to_budget_cents"] == 0 and b["status"] == "balanced"

    income = next(g for g in b["groups"] if g["kind"] == "income")
    housing = next(g for g in b["groups"] if g["name"] == "Housing")
    savings = next(g for g in b["groups"] if g["name"] == "Savings")
    await add_line(client, tok, income["id"], "Pay", 500_000)
    d = await month(client, tok)
    assert d["left_to_budget_cents"] == 500_000 and d["status"] == "unassigned"

    rent = await add_line(client, tok, housing["id"], "Rent", 300_000, due_day=1)
    await add_line(client, tok, savings["id"], "Emergency", 200_000)
    d = await month(client, tok)
    assert d["planned_income_cents"] == 500_000
    assert d["planned_expense_cents"] == 300_000
    assert d["planned_savings_cents"] == 200_000
    assert d["planned_outflow_cents"] == 500_000
    assert d["left_to_budget_cents"] == 0 and d["status"] == "balanced"

    r = await client.patch(f"{API}/line-items/{rent['id']}", json={"version": rent["version"], "planned_cents": 300_001}, token=tok)
    assert r.status_code == 200
    d = await month(client, tok)
    assert d["left_to_budget_cents"] == -1 and d["status"] == "over_allocated"

    lst = await client.get(f"{API}/budgets", token=tok)
    assert lst.status_code == 200
    assert lst.json()[0]["status"] == "over_allocated"


async def test_create_budget_duplicate_and_validation(client, clean_tables):
    tok = await account(client)
    b = await create_budget(client, tok, 2026, 7)
    assert b["currency_code"] == "USD" and b["version"] == 1
    problem(await client.post(f"{API}/budgets", json={"year": 2026, "month": 7}, token=tok), 409)
    problem(await client.post(f"{API}/budgets", json={"year": 2026, "month": 13}, token=tok), 422)
    problem(await client.get(f"{API}/budgets/2026/8", token=tok), 404)
    problem(await client.get(f"{API}/budgets", token=None), 401)
    # client-supplied id (offline creation)
    cid = str(uuid.uuid4())
    b2 = await create_budget(client, tok, 2026, 8, id=cid, currency_code="eur")
    assert b2["id"] == cid and b2["currency_code"] == "EUR"
    problem(await client.post(f"{API}/budgets", json={"year": 2026, "month": 9, "id": cid}, token=tok), 409)


async def test_money_must_be_integer_cents(client, clean_tables):
    tok = await account(client)
    b = await create_budget(client, tok)
    g = await add_group(client, tok, b["id"], "Living", "expense")
    for bad in (12.5, "1000", -1, True):
        problem(await client.post(f"{API}/groups/{g['id']}/line-items", json={"name": "X", "planned_cents": bad}, token=tok), 422)


async def test_budget_patch_and_soft_delete_allows_recreate(client, clean_tables):
    tok = await account(client)
    b = await create_budget(client, tok, 2026, 3)
    r = await client.patch(f"{API}/budgets/{b['id']}", json={"version": 1, "currency_code": "CAD"}, token=tok)
    assert r.status_code == 200 and r.json()["currency_code"] == "CAD" and r.json()["version"] == 2
    problem(await client.patch(f"{API}/budgets/{b['id']}", json={"version": 1, "currency_code": "USD"}, token=tok), 409)

    problem(await client.delete(f"{API}/budgets/{b['id']}?version=1", token=tok), 409)
    assert (await client.delete(f"{API}/budgets/{b['id']}?version=2", token=tok)).status_code == 204
    problem(await client.get(f"{API}/budgets/2026/3", token=tok), 404)
    again = await create_budget(client, tok, 2026, 3)
    assert again["id"] != b["id"]
    problem(await client.delete(f"{API}/budgets/{b['id']}", token=tok), 404)


async def test_budget_delete_cascades_tombstones(client, session, clean_tables):
    tok = await account(client)
    b = await create_budget(client, tok, 2026, 4, seed_default_groups=True)
    g = b["groups"][1]
    await add_line(client, tok, g["id"], "Rent", 100)
    assert (await client.delete(f"{API}/budgets/{b['id']}", token=tok)).status_code == 204
    live_groups = (await session.execute(text(
        "SELECT COUNT(*) FROM category_groups WHERE budget_id = :b AND deleted_at IS NULL"), {"b": b["id"]})).scalar_one()
    live_lines = (await session.execute(text(
        "SELECT COUNT(*) FROM line_items WHERE budget_id = :b AND deleted_at IS NULL"), {"b": b["id"]})).scalar_one()
    assert live_groups == 0 and live_lines == 0


# ================================================================ groups & line items
async def test_line_item_optimistic_concurrency(client, clean_tables):
    tok = await account(client)
    b = await create_budget(client, tok)
    g = await add_group(client, tok, b["id"], "Living", "expense")
    li = await add_line(client, tok, g["id"], "Groceries", 50_000)
    assert li["version"] == 1

    ok = await client.patch(f"{API}/line-items/{li['id']}", json={"version": 1, "planned_cents": 55_000}, token=tok)
    assert ok.status_code == 200 and ok.json()["version"] == 2 and ok.json()["planned_cents"] == 55_000

    stale = await client.patch(f"{API}/line-items/{li['id']}", json={"version": 1, "planned_cents": 1}, token=tok)
    data = problem(stale, 409)
    assert data["current"]["planned_cents"] == 55_000 and data["current"]["version"] == 2

    # group concurrency
    assert (await client.patch(f"{API}/groups/{g['id']}", json={"version": 1, "name": "Everyday"}, token=tok)).json()["version"] == 2
    problem(await client.patch(f"{API}/groups/{g['id']}", json={"version": 1, "name": "Nope"}, token=tok), 409)


async def test_group_delete_cascades_to_line_items(client, clean_tables):
    tok = await account(client)
    b = await create_budget(client, tok)
    g = await add_group(client, tok, b["id"], "Living", "expense")
    li = await add_line(client, tok, g["id"], "Groceries", 50_000)
    assert (await client.delete(f"{API}/groups/{g['id']}", token=tok)).status_code == 204
    d = await month(client, tok)
    assert d["groups"] == []
    problem(await client.patch(f"{API}/line-items/{li['id']}", json={"version": 1, "name": "X"}, token=tok), 404)
    assert d["left_to_budget_cents"] == 0


async def test_line_item_delete_updates_totals(client, clean_tables):
    tok = await account(client)
    b = await create_budget(client, tok)
    inc = await add_group(client, tok, b["id"], "Income", "income")
    exp = await add_group(client, tok, b["id"], "Living", "expense")
    await add_line(client, tok, inc["id"], "Pay", 1000)
    li = await add_line(client, tok, exp["id"], "Food", 400)
    assert (await month(client, tok))["left_to_budget_cents"] == 600
    assert (await client.delete(f"{API}/line-items/{li['id']}", token=tok)).status_code == 204
    assert (await month(client, tok))["left_to_budget_cents"] == 1000
    problem(await client.delete(f"{API}/line-items/{li['id']}", token=tok), 404)


async def test_move_line_item_between_groups(client, clean_tables):
    a = await account(client)
    b = await account(client)
    bud = await create_budget(client, a, 2026, 5)
    other_month = await create_budget(client, a, 2026, 6)
    g1 = await add_group(client, a, bud["id"], "Living", "expense")
    g2 = await add_group(client, a, bud["id"], "Housing", "expense")
    g_other = await add_group(client, a, other_month["id"], "Living", "expense")
    bbud = await create_budget(client, b, 2026, 5)
    g_b = await add_group(client, b, bbud["id"], "Living", "expense")
    li = await add_line(client, a, g1["id"], "Internet", 7_000)

    moved = await client.patch(f"{API}/line-items/{li['id']}", json={"version": 1, "group_id": g2["id"]}, token=a)
    assert moved.status_code == 200 and moved.json()["group_id"] == g2["id"] and moved.json()["version"] == 2
    d = await month(client, a, 2026, 5)
    assert [x["name"] for x in next(g for g in d["groups"] if g["id"] == g2["id"])["line_items"]] == ["Internet"]

    problem(await client.patch(f"{API}/line-items/{li['id']}", json={"version": 2, "group_id": g_other["id"]}, token=a), 422)
    problem(await client.patch(f"{API}/line-items/{li['id']}", json={"version": 2, "group_id": g_b["id"]}, token=a), 422)
    problem(await client.patch(f"{API}/line-items/{li['id']}", json={"version": 2, "group_id": str(uuid.uuid4())}, token=a), 422)
    assert (await client.get(f"{API}/line-items/{li['id']}", token=a)).status_code in (404, 405)


async def test_actuals_on_line_items(client, engine, clean_tables):
    tok = await account(client)
    uid = await user_id_of(client, tok)
    b = await create_budget(client, tok)
    inc = await add_group(client, tok, b["id"], "Income", "income")
    exp = await add_group(client, tok, b["id"], "Living", "expense")
    pay = await add_line(client, tok, inc["id"], "Pay", 100_000)
    food = await add_line(client, tok, exp["id"], "Food", 30_000)
    house = await add_line(client, tok, exp["id"], "Household", 10_000)
    bid = uuid.UUID(b["id"])
    await add_txn(engine, uid, bid, "income", [(uuid.UUID(pay["id"]), 60_000)])
    await add_txn(engine, uid, bid, "expense", [(uuid.UUID(food["id"]), 5_000), (uuid.UUID(house["id"]), 2_500)])
    await add_txn(engine, uid, bid, "expense", [(uuid.UUID(food["id"]), 9_999)], deleted=True)

    d = await month(client, tok)
    f = find_line(d, "Food")
    assert f["actual_cents"] == 5_000 == f["spent_cents"]
    assert f["remaining_cents"] == 25_000
    p = find_line(d, "Pay")
    assert p["actual_cents"] == 60_000 and p["remaining_cents"] == 40_000
    assert p["sinking_available_cents"] is None
    assert d["actual_income_cents"] == 60_000 and d["actual_spent_cents"] == 7_500
    living = next(g for g in d["groups"] if g["name"] == "Living")
    assert living["planned_cents"] == 40_000 and living["actual_cents"] == 7_500


# ================================================================ copy month + sinking rollover
async def test_copy_month_with_sinking_fund_rollover(client, engine, clean_tables):
    tok = await account(client)
    uid = await user_id_of(client, tok)
    src = await create_budget(client, tok, 2026, 11, currency_code="USD")
    inc = await add_group(client, tok, src["id"], "Income", "income")
    exp = await add_group(client, tok, src["id"], "Housing", "expense")
    sink = await add_group(client, tok, src["id"], "Sinking Funds", "savings")
    await add_line(client, tok, inc["id"], "Pay", 500_000)
    rent = await add_line(client, tok, exp["id"], "Rent", 150_000, due_day=1)
    car = await add_line(client, tok, sink["id"], "Car repairs", 15_000, is_sinking_fund=True,
                         sinking_target_cents=120_000, sinking_carryover_cents=10_000)
    gifts = await add_line(client, tok, sink["id"], "Gifts", 10_000, is_sinking_fund=True, sinking_carryover_cents=5_000)
    vet = await add_line(client, tok, sink["id"], "Vet", 5_000, is_sinking_fund=True)
    gone = await add_line(client, tok, exp["id"], "Removed", 1)
    await client.delete(f"{API}/line-items/{gone['id']}", token=tok)
    bid = uuid.UUID(src["id"])
    await add_txn(engine, uid, bid, "expense", [(uuid.UUID(car["id"]), 8_000)])      # leftover
    await add_txn(engine, uid, bid, "expense", [(uuid.UUID(gifts["id"]), 20_000)])    # overspent
    await add_txn(engine, uid, bid, "expense", [(uuid.UUID(vet["id"]), 50_000)], deleted=True)  # ignored
    await add_txn(engine, uid, bid, "expense", [(uuid.UUID(rent["id"]), 150_000)])

    src_detail = await month(client, tok, 2026, 11)
    assert find_line(src_detail, "Car repairs")["sinking_available_cents"] == 10_000 + 15_000 - 8_000
    assert find_line(src_detail, "Gifts")["sinking_available_cents"] == 5_000 + 10_000 - 20_000

    r = await client.post(f"{API}/budgets/2026/12/copy-from/2026/11", token=tok)
    assert r.status_code == 201, r.body
    d = r.json()
    assert (d["year"], d["month"]) == (2026, 12)
    assert [g["name"] for g in d["groups"]] == ["Income", "Housing", "Sinking Funds"]
    assert find_line(d, "Car repairs")["sinking_carryover_cents"] == 17_000
    assert find_line(d, "Gifts")["sinking_carryover_cents"] == -5_000
    assert find_line(d, "Vet")["sinking_carryover_cents"] == 5_000
    assert find_line(d, "Car repairs")["sinking_target_cents"] == 120_000
    assert find_line(d, "Rent")["sinking_carryover_cents"] == 0
    assert find_line(d, "Rent")["due_day"] == 1
    assert find_line(d, "Rent")["planned_cents"] == 150_000
    assert all(li["name"] != "Removed" for g in d["groups"] for li in g["line_items"])
    assert d["left_to_budget_cents"] == src_detail["left_to_budget_cents"]
    assert d["actual_spent_cents"] == 0  # transactions are not copied
    # source untouched
    assert find_line(await month(client, tok, 2026, 11), "Car repairs")["sinking_carryover_cents"] == 10_000

    problem(await client.post(f"{API}/budgets/2026/12/copy-from/2026/11", token=tok), 409)
    problem(await client.post(f"{API}/budgets/2027/1/copy-from/2025/1", token=tok), 404)


# ================================================================ recurring bills
async def test_recurring_bills_crud_and_apply_idempotent(client, clean_tables):
    tok = await account(client)
    bills = [
        {"name": "Rent", "category_group_name": "housing", "amount_cents": 150_000, "due_day": 1},
        {"name": "Internet", "category_group_name": "Utilities", "amount_cents": 7_000, "due_day": 8},
        {"name": "Old gym", "category_group_name": "Living", "amount_cents": 3_000, "due_day": 3, "is_active": False},
    ]
    ids = []
    for b in bills:
        r = await client.post(f"{API}/recurring-bills", json=b, token=tok)
        assert r.status_code == 201, r.body
        ids.append(r.json()["id"])
    listed = (await client.get(f"{API}/recurring-bills", token=tok)).json()
    assert [b["name"] for b in listed] == ["Rent", "Old gym", "Internet"]

    upd = await client.patch(f"{API}/recurring-bills/{ids[1]}", json={"version": 1, "amount_cents": 7_500}, token=tok)
    assert upd.status_code == 200 and upd.json()["version"] == 2 and upd.json()["amount_cents"] == 7_500
    problem(await client.patch(f"{API}/recurring-bills/{ids[1]}", json={"version": 1, "amount_cents": 1}, token=tok), 409)
    problem(await client.post(f"{API}/recurring-bills", json={"name": "Bad", "amount_cents": 10.5, "due_day": 1}, token=tok), 422)
    problem(await client.post(f"{API}/recurring-bills", json={"name": "Bad", "amount_cents": 10, "due_day": 32}, token=tok), 422)

    bud = await create_budget(client, tok, 2027, 1)
    # Since due recurring bills are auto-populated on budget creation, both active monthly bills
    # are already present; the manual apply is idempotent and skips them.
    auto_groups = {g["name"]: g for g in bud["groups"]}
    assert set(auto_groups) == {"housing", "Utilities"}  # new group keeps the bill's group name
    first = await client.post(f"{API}/budgets/{bud['id']}/apply-recurring", token=tok)
    assert first.status_code == 200, first.body
    assert first.json()["added_count"] == 0 and first.json()["skipped_count"] == 2
    groups = {g["name"]: g for g in first.json()["budget"]["groups"]}
    assert set(groups) == {"housing", "Utilities"}
    assert groups["housing"]["line_items"][0]["recurring_bill_id"] == ids[0]
    assert groups["Utilities"]["line_items"][0]["planned_cents"] == 7_500
    assert groups["Utilities"]["line_items"][0]["due_day"] == 8

    second = await client.post(f"{API}/budgets/{bud['id']}/apply-recurring", token=tok)
    assert second.json()["added_count"] == 0 and second.json()["skipped_count"] == 2
    n_lines = sum(len(g["line_items"]) for g in second.json()["budget"]["groups"])
    assert n_lines == 2

    # create with apply_recurring_bills
    b2 = await create_budget(client, tok, 2027, 2, apply_recurring_bills=True)
    assert sum(len(g["line_items"]) for g in b2["groups"]) == 2

    assert (await client.delete(f"{API}/recurring-bills/{ids[0]}", token=tok)).status_code == 204
    names = [b["name"] for b in (await client.get(f"{API}/recurring-bills", token=tok)).json()]
    assert "Rent" not in names
    problem(await client.patch(f"{API}/recurring-bills/{ids[0]}", json={"version": 1, "name": "x"}, token=tok), 404)


async def test_updated_since_filters(client, clean_tables):
    tok = await account(client)
    await create_budget(client, tok, 2026, 1)
    future = (datetime.now(timezone.utc) + timedelta(days=1)).isoformat()
    past = (datetime.now(timezone.utc) - timedelta(days=1)).isoformat()
    assert (await client.get(f"{API}/budgets", token=tok, params={"updated_since": past})).json().__len__() == 1
    assert (await client.get(f"{API}/budgets", token=tok, params={"updated_since": future})).json() == []
    await client.post(f"{API}/recurring-bills", json={"name": "R", "amount_cents": 1, "due_day": 1}, token=tok)
    assert len((await client.get(f"{API}/recurring-bills", token=tok, params={"updated_since": past})).json()) == 1
    assert (await client.get(f"{API}/recurring-bills", token=tok, params={"updated_since": future})).json() == []


# ================================================================ sync feed
async def sync(client, tok, since=0, limit=200):
    r = await client.get(f"{API}/sync/changes", token=tok, params={"since_seq": since, "limit": limit})
    assert r.status_code == 200, r.body
    return r.json()


async def test_sync_feed_inserts_updates_tombstones(client, clean_tables):
    tok = await account(client)
    start = (await sync(client, tok))["next_seq"]
    b = await create_budget(client, tok, 2026, 5)
    g = await add_group(client, tok, b["id"], "Living", "expense")
    li = await add_line(client, tok, g["id"], "Food", 100)
    await client.patch(f"{API}/line-items/{li['id']}", json={"version": 1, "planned_cents": 200}, token=tok)
    bill = (await client.post(f"{API}/recurring-bills", json={"name": "R", "amount_cents": 1, "due_day": 2}, token=tok)).json()
    await client.delete(f"{API}/line-items/{li['id']}", token=tok)

    feed = await sync(client, tok, start)
    kinds = {(c["entity_type"], c["entity_id"]): c for c in feed["changes"]}
    assert kinds[("budgets", b["id"])]["operation"] == "upsert"
    assert kinds[("category_groups", g["id"])]["record"]["name"] == "Living"
    line = kinds[("line_items", li["id"])]
    assert line["operation"] == "delete"
    assert line["record"]["deleted_at"] is not None
    assert line["record"]["planned_cents"] == 200 and line["record"]["version"] == 3
    assert ("recurring_bills", bill["id"]) in kinds
    seqs = [c["seq"] for c in feed["changes"]]
    assert seqs == sorted(seqs) and feed["next_seq"] == max(seqs)
    assert feed["has_more"] is False

    # cursor advances: nothing new afterwards
    empty = await sync(client, tok, feed["next_seq"])
    assert empty["changes"] == [] and empty["next_seq"] == feed["next_seq"]

    # pagination
    page = await sync(client, tok, start, limit=2)
    assert page["has_more"] is True and len(page["changes"]) <= 2
    rest = await sync(client, tok, page["next_seq"])
    assert rest["has_more"] is False
    seen = {c["entity_id"] for c in page["changes"]} | {c["entity_id"] for c in rest["changes"]}
    assert {b["id"], g["id"], li["id"], bill["id"]} <= seen


async def test_sync_feed_includes_transactions_with_splits(client, engine, clean_tables):
    tok = await account(client)
    uid = await user_id_of(client, tok)
    b = await create_budget(client, tok)
    g = await add_group(client, tok, b["id"], "Living", "expense")
    li = await add_line(client, tok, g["id"], "Food", 100)
    tid = await add_txn(engine, uid, uuid.UUID(b["id"]), "expense", [(uuid.UUID(li["id"]), 100)])
    feed = await sync(client, tok)
    tx = next(c for c in feed["changes"] if c["entity_type"] == "transactions" and c["entity_id"] == str(tid))
    assert len(tx["record"]["splits"]) == 1 and tx["record"]["splits"][0]["amount_cents"] == 100


async def test_sync_feed_does_not_skip_late_committing_writer(client, engine, clean_tables):
    """Writer A logs a change but commits after writer B; the feed must not skip A."""
    import asyncio

    tok = await account(client)
    uid = await user_id_of(client, tok)
    start = (await sync(client, tok))["next_seq"]
    maker = async_sessionmaker(engine, expire_on_commit=False)

    a = maker()
    await a.__aenter__()
    ba = Budget(user_id=uid, year=2026, month=1)
    a.add(ba)
    await a.flush()  # A's sync_changes row exists but is uncommitted; A holds the ordering lock

    async def writer_b():
        async with maker() as b:
            bb = Budget(user_id=uid, year=2026, month=2)
            b.add(bb)
            await b.flush()
            await b.commit()
            return bb.id

    task = asyncio.create_task(writer_b())
    await asyncio.sleep(0.5)
    assert not task.done(), "writer B should wait behind writer A"
    mid = await sync(client, tok, start)
    assert mid["changes"] == []  # nothing visible yet, cursor must not advance

    await a.commit()
    await a.__aexit__(None, None, None)
    bid_b = await task

    feed = await sync(client, tok, start)
    ids = [c["entity_id"] for c in feed["changes"] if c["entity_type"] == "budgets"]
    assert str(ba.id) in ids and str(bid_b) in ids
    assert ids.index(str(ba.id)) < ids.index(str(bid_b))


# ================================================================ isolation
async def test_cross_account_isolation(client, clean_tables):
    a = await account(client)
    b = await account(client)
    bud = await create_budget(client, a, 2026, 5)
    g = await add_group(client, a, bud["id"], "Living", "expense")
    li = await add_line(client, a, g["id"], "Food", 100)
    bill = (await client.post(f"{API}/recurring-bills", json={"name": "R", "amount_cents": 1, "due_day": 2}, token=a)).json()

    # reads
    problem(await client.get(f"{API}/budgets/2026/5", token=b), 404)
    assert (await client.get(f"{API}/budgets", token=b)).json() == []
    assert (await client.get(f"{API}/recurring-bills", token=b)).json() == []
    # budget writes
    problem(await client.patch(f"{API}/budgets/{bud['id']}", json={"version": 1, "currency_code": "EUR"}, token=b), 404)
    problem(await client.delete(f"{API}/budgets/{bud['id']}", token=b), 404)
    problem(await client.post(f"{API}/budgets/2026/6/copy-from/2026/5", token=b), 404)
    problem(await client.post(f"{API}/budgets/{bud['id']}/apply-recurring", token=b), 404)
    # groups
    problem(await client.post(f"{API}/budgets/{bud['id']}/groups", json={"name": "X", "kind": "expense"}, token=b), 404)
    problem(await client.patch(f"{API}/groups/{g['id']}", json={"version": 1, "name": "X"}, token=b), 404)
    problem(await client.delete(f"{API}/groups/{g['id']}", token=b), 404)
    # line items
    problem(await client.post(f"{API}/groups/{g['id']}/line-items", json={"name": "X"}, token=b), 404)
    problem(await client.patch(f"{API}/line-items/{li['id']}", json={"version": 1, "planned_cents": 1}, token=b), 404)
    problem(await client.delete(f"{API}/line-items/{li['id']}", token=b), 404)
    # recurring bills
    problem(await client.patch(f"{API}/recurring-bills/{bill['id']}", json={"version": 1, "name": "X"}, token=b), 404)
    problem(await client.delete(f"{API}/recurring-bills/{bill['id']}", token=b), 404)
    # linking another account's bill is rejected
    problem(await client.post(f"{API}/groups/{g['id']}/line-items",
                              json={"name": "Y", "recurring_bill_id": bill["id"]}, token=b), 404)  # group is A's
    bb = await create_budget(client, b, 2026, 5)
    assert bb["id"] != bud["id"]
    bg = bb
    bgroup = await add_group(client, b, bb["id"], "Living", "expense")
    problem(await client.post(f"{API}/groups/{bgroup['id']}/line-items",
                              json={"name": "Y", "recurring_bill_id": bill["id"]}, token=b), 422)

    # A's data unchanged
    d = await month(client, a, 2026, 5)
    assert find_line(d, "Food")["planned_cents"] == 100 and d["currency_code"] == "USD"
    assert [x["name"] for x in (await client.get(f"{API}/recurring-bills", token=a)).json()] == ["R"]

    # sync feeds never leak across accounts
    b_ids_expected = {bb["id"], bg["id"], bgroup["id"]}
    b_feed = await sync(client, b)
    b_ids = {c["entity_id"] for c in b_feed["changes"]}
    assert b_ids == b_ids_expected
    assert not b_ids & {bud["id"], g["id"], li["id"], bill["id"]}
    a_ids = {c["entity_id"] for c in (await sync(client, a))["changes"]}
    assert {bud["id"], g["id"], li["id"], bill["id"]} <= a_ids

    # (B created its own 2026-05 budget above, independently of A.)


async def test_m3_endpoints_require_auth(client, clean_tables):
    for path in ("/budgets", "/recurring-bills", "/sync/changes", "/budgets/2026/5"):
        problem(await client.get(f"{API}{path}"), 401)
