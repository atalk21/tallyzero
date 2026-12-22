"""Budget month actions: zero planned amounts, reset/delete a month, copy-from with overwrite."""

import uuid

import pytest
from sqlalchemy import text

from tests.test_m3_budgets_and_sync import (
    API,
    account,
    add_group,
    add_line,
    add_txn,
    create_budget,
    find_line,
    month,
    problem,
    sync,
    user_id_of,
)

pytestmark = pytest.mark.asyncio


async def build_month(client, tok, year, month_, income=500_000, rent=150_000, seed_carry=10_000):
    b = await create_budget(client, tok, year, month_)
    inc = await add_group(client, tok, b["id"], "Income", "income")
    exp = await add_group(client, tok, b["id"], "Housing", "expense")
    sink = await add_group(client, tok, b["id"], "Funds", "savings")
    await add_line(client, tok, inc["id"], "Pay", income)
    await add_line(client, tok, exp["id"], "Rent", rent)
    await add_line(
        client, tok, sink["id"], "Car repairs", 15_000, is_sinking_fund=True, sinking_carryover_cents=seed_carry
    )
    return await month(client, tok, year, month_)


async def live_counts(session, budget_id):
    out = {}
    for table in ("category_groups", "line_items", "transactions"):
        out[table] = (
            await session.execute(
                text(f"SELECT COUNT(*) FROM {table} WHERE budget_id = :b AND deleted_at IS NULL"), {"b": budget_id}
            )
        ).scalar_one()
    return out


# ====================================================================== zero planned
async def test_zero_planned_resets_amounts_only(client, engine, session, clean_tables):
    tok = await account(client)
    uid = await user_id_of(client, tok)
    b = await build_month(client, tok, 2026, 5)
    rent = find_line(b, "Rent")
    await add_txn(engine, uid, uuid.UUID(b["id"]), "expense", [(uuid.UUID(rent["id"]), 7_800)])
    # one line already at zero: it must not be version-bumped
    g = b["groups"][1]
    zero = await add_line(client, tok, g["id"], "Already zero", 0)
    before = await month(client, tok, 2026, 5)
    assert before["transaction_count"] == 1
    start = (await sync(client, tok))["next_seq"]

    r = await client.post(f"{API}/budgets/{b['id']}/zero-planned", token=tok)
    assert r.status_code == 200, r.body
    d = r.json()
    lines = [li for grp in d["groups"] for li in grp["line_items"]]
    assert len(lines) == 4
    assert all(li["planned_cents"] == 0 for li in lines)
    assert [grp["name"] for grp in d["groups"]] == [grp["name"] for grp in before["groups"]]
    assert find_line(d, "Car repairs")["sinking_carryover_cents"] == 10_000
    assert find_line(d, "Car repairs")["is_sinking_fund"] is True
    assert find_line(d, "Rent")["actual_cents"] == 7_800
    assert d["transaction_count"] == 1
    assert d["planned_income_cents"] == 0 and d["left_to_budget_cents"] == 0

    for name in ("Pay", "Rent", "Car repairs"):
        assert find_line(d, name)["version"] == find_line(before, name)["version"] + 1
    assert find_line(d, "Already zero")["version"] == zero["version"]

    feed = await sync(client, tok, start)
    changed = {c["entity_id"]: c for c in feed["changes"] if c["entity_type"] == "line_items"}
    assert set(changed) == {find_line(b, n)["id"] for n in ("Pay", "Rent", "Car repairs")}
    assert all(c["operation"] == "upsert" and c["record"]["planned_cents"] == 0 for c in changed.values())

    # idempotent second call changes nothing
    again = (await client.post(f"{API}/budgets/{b['id']}/zero-planned", token=tok)).json()
    assert [li["version"] for grp in again["groups"] for li in grp["line_items"]] == [li["version"] for li in lines]


async def test_zero_planned_requires_auth_and_live_budget(client, clean_tables):
    tok = await account(client)
    b = await build_month(client, tok, 2026, 5)
    problem(await client.post(f"{API}/budgets/{b['id']}/zero-planned"), 401)
    await client.delete(f"{API}/budgets/{b['id']}", token=tok)
    problem(await client.post(f"{API}/budgets/{b['id']}/zero-planned", token=tok), 404)


# ====================================================================== copy with overwrite
async def test_copy_overwrite_false_keeps_409(client, clean_tables):
    tok = await account(client)
    await build_month(client, tok, 2026, 5)
    await build_month(client, tok, 2026, 6)
    p = problem(await client.post(f"{API}/budgets/2026/6/copy-from/2026/5", token=tok), 409)
    assert "already exists" in p["detail"]
    problem(await client.post(f"{API}/budgets/2026/6/copy-from/2026/5?overwrite=false", token=tok), 409)


async def test_copy_overwrite_replaces_target_with_transactions(client, engine, session, clean_tables):
    tok = await account(client)
    uid = await user_id_of(client, tok)
    src = await build_month(client, tok, 2026, 5, income=600_000, rent=160_000, seed_carry=2_000)
    car = find_line(src, "Car repairs")
    await add_txn(engine, uid, uuid.UUID(src["id"]), "expense", [(uuid.UUID(car["id"]), 5_000)])
    tgt = await build_month(client, tok, 2026, 7, income=100, rent=200)
    rent = find_line(tgt, "Rent")
    await add_txn(engine, uid, uuid.UUID(tgt["id"]), "expense", [(uuid.UUID(rent["id"]), 100)])
    await add_txn(engine, uid, uuid.UUID(tgt["id"]), "expense", [(uuid.UUID(rent["id"]), 50)])
    await add_txn(engine, uid, uuid.UUID(tgt["id"]), "expense", [(uuid.UUID(rent["id"]), 25)], deleted=True)
    assert (await month(client, tok, 2026, 7))["transaction_count"] == 2
    start = (await sync(client, tok))["next_seq"]

    r = await client.post(f"{API}/budgets/2026/7/copy-from/2026/5?overwrite=true", token=tok)
    assert r.status_code == 201, r.body
    d = r.json()
    assert d["id"] != tgt["id"] and (d["year"], d["month"]) == (2026, 7)
    assert find_line(d, "Pay")["planned_cents"] == 600_000
    assert find_line(d, "Rent")["planned_cents"] == 160_000
    # sinking carryover = source carryover + planned - spent = 2000 + 15000 - 5000
    assert find_line(d, "Car repairs")["sinking_carryover_cents"] == 12_000
    assert d["transaction_count"] == 0 and d["actual_spent_cents"] == 0

    # old target is gone, including its transactions
    old = await live_counts(session, tgt["id"])
    assert old == {"category_groups": 0, "line_items": 0, "transactions": 0}
    assert (await session.execute(
        text("SELECT deleted_at FROM budgets WHERE id = :b"), {"b": tgt["id"]}
    )).scalar_one() is not None
    listed = (await client.get(f"{API}/transactions", token=tok, params={"budget_id": tgt["id"]})).json()
    items = listed["items"] if isinstance(listed, dict) else listed
    assert items == []

    # sync: tombstones for old target + its children/transactions, upserts for the new copy
    feed = await sync(client, tok, start)
    by_id = {c["entity_id"]: c for c in feed["changes"]}
    assert by_id[tgt["id"]]["operation"] == "delete"
    assert by_id[rent["id"]]["operation"] == "delete"
    assert by_id[d["id"]]["operation"] == "upsert"
    assert by_id[find_line(d, "Rent")["id"]]["operation"] == "upsert"

    # source untouched
    s = await month(client, tok, 2026, 5)
    assert s["id"] == src["id"] and find_line(s, "Car repairs")["sinking_carryover_cents"] == 2_000
    assert s["transaction_count"] == 1

    # only one live budget row for the month
    n = (await session.execute(text(
        "SELECT COUNT(*) FROM budgets WHERE user_id = :u AND year = 2026 AND month = 7 AND deleted_at IS NULL"
    ), {"u": uid})).scalar_one()
    assert n == 1


async def test_copy_overwrite_on_empty_target_acts_like_copy(client, clean_tables):
    tok = await account(client)
    await build_month(client, tok, 2026, 5)
    r = await client.post(f"{API}/budgets/2026/8/copy-from/2026/5?overwrite=true", token=tok)
    assert r.status_code == 201 and find_line(r.json(), "Rent")["planned_cents"] == 150_000


async def test_copy_overwrite_validation(client, clean_tables):
    tok = await account(client)
    await build_month(client, tok, 2026, 5)
    problem(await client.post(f"{API}/budgets/2026/5/copy-from/2026/5?overwrite=true", token=tok), 422)
    problem(await client.post(f"{API}/budgets/2026/6/copy-from/2025/1?overwrite=true", token=tok), 404)
    problem(await client.post(f"{API}/budgets/2026/13/copy-from/2026/5?overwrite=true", token=tok), 422)


# ====================================================================== delete / reset
async def test_delete_month_with_transactions_allows_recreate(client, engine, session, clean_tables):
    tok = await account(client)
    uid = await user_id_of(client, tok)
    b = await build_month(client, tok, 2026, 9)
    rent = find_line(b, "Rent")
    tid = await add_txn(engine, uid, uuid.UUID(b["id"]), "expense", [(uuid.UUID(rent["id"]), 9_900)])
    assert b["transaction_count"] == 0
    assert (await month(client, tok, 2026, 9))["transaction_count"] == 1
    start = (await sync(client, tok))["next_seq"]

    assert (await client.delete(f"{API}/budgets/{b['id']}", token=tok)).status_code == 204
    assert await live_counts(session, b["id"]) == {"category_groups": 0, "line_items": 0, "transactions": 0}
    problem(await client.get(f"{API}/budgets/2026/9", token=tok), 404)
    feed = await sync(client, tok, start)
    by_id = {c["entity_id"]: c for c in feed["changes"]}
    assert by_id[b["id"]]["operation"] == "delete"
    assert by_id[str(tid)]["operation"] == "delete"
    assert by_id[rent["id"]]["operation"] == "delete"

    # transactions list no longer shows the deleted month's transaction
    listed = (await client.get(f"{API}/transactions", token=tok)).json()
    items = listed["items"] if isinstance(listed, dict) else listed
    assert all(t["id"] != str(tid) for t in items)

    fresh = await create_budget(client, tok, 2026, 9, seed_default_groups=True)
    assert fresh["id"] != b["id"] and fresh["transaction_count"] == 0
    # copying into the reset month also works
    await build_month(client, tok, 2026, 8)
    assert (await client.delete(f"{API}/budgets/{fresh['id']}", token=tok)).status_code == 204
    r = await client.post(f"{API}/budgets/2026/9/copy-from/2026/8", token=tok)
    assert r.status_code == 201


# ====================================================================== isolation
async def test_budget_actions_are_isolated_per_user(client, clean_tables):
    a = await account(client)
    btok = await account(client)
    src = await build_month(client, a, 2026, 5)
    tgt = await build_month(client, a, 2026, 6)

    problem(await client.post(f"{API}/budgets/{tgt['id']}/zero-planned", token=btok), 404)
    problem(await client.delete(f"{API}/budgets/{tgt['id']}", token=btok), 404)
    # B has no source month of its own -> 404; and cannot touch A's months
    problem(await client.post(f"{API}/budgets/2026/6/copy-from/2026/5?overwrite=true", token=btok), 404)

    # B has its own source; overwriting its own June must not affect A's June
    await build_month(client, btok, 2026, 5, income=1)
    r = await client.post(f"{API}/budgets/2026/6/copy-from/2026/5?overwrite=true", token=btok)
    assert r.status_code == 201
    a_june = await month(client, a, 2026, 6)
    assert a_june["id"] == tgt["id"] and find_line(a_june, "Pay")["planned_cents"] == 500_000
    assert (await month(client, a, 2026, 5))["id"] == src["id"]
    b_list = (await client.get(f"{API}/budgets", token=btok)).json()
    assert all("transaction_count" in x for x in b_list)
