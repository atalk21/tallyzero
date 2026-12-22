"""Budget page organization: reorder category groups, reorder line items, move items between groups."""

import uuid

import pytest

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


async def build(client, tok, year=2026, month_=5):
    b = await create_budget(client, tok, year, month_)
    inc = await add_group(client, tok, b["id"], "Income", "income")
    inc2 = await add_group(client, tok, b["id"], "Other Income", "income")
    housing = await add_group(client, tok, b["id"], "Housing", "expense")
    living = await add_group(client, tok, b["id"], "Living", "expense")
    funds = await add_group(client, tok, b["id"], "Sinking Funds", "savings")
    await add_line(client, tok, inc["id"], "Pay", 500_000)
    rent = await add_line(client, tok, housing["id"], "Rent", 100_000)
    await add_line(client, tok, housing["id"], "Power", 20_000)
    food = await add_line(client, tok, living["id"], "Groceries", 50_000)
    gas = await add_line(client, tok, living["id"], "Fuel", 10_000)
    fun = await add_line(client, tok, living["id"], "Fun", 5_000)
    car = await add_line(client, tok, funds["id"], "Car repairs", 15_000, is_sinking_fund=True)
    return {
        "budget": b, "inc": inc, "inc2": inc2, "housing": housing, "living": living, "funds": funds,
        "rent": rent, "food": food, "gas": gas, "fun": fun, "car": car,
    }


def group_names(d):
    return [g["name"] for g in d["groups"]]


def item_names(d, group_name):
    return [li["name"] for g in d["groups"] if g["name"] == group_name for li in g["line_items"]]


async def test_reorder_groups_persists_and_carries_over_on_copy(client, clean_tables):
    tok = await account(client)
    s = await build(client, tok)
    bid = s["budget"]["id"]
    order = [s["housing"]["id"], s["inc"]["id"], s["living"]["id"], s["funds"]["id"], s["inc2"]["id"]]
    r = await client.post(f"{API}/budgets/{bid}/groups/reorder", json={"group_ids": order}, token=tok)
    assert r.status_code == 200, r.body
    assert group_names(r.json()) == ["Housing", "Income", "Living", "Sinking Funds", "Other Income"]
    assert [g["sort_order"] for g in r.json()["groups"]] == [0, 1, 2, 3, 4]
    d = await month(client, tok)
    assert group_names(d) == ["Housing", "Income", "Living", "Sinking Funds", "Other Income"]

    # Changed groups are version-bumped so other devices see them through the sync feed.
    feed = await sync(client, tok)
    changed = {c["entity_id"] for c in feed["changes"] if c["entity_type"] == "category_groups"}
    assert s["housing"]["id"] in changed

    c = await client.post(f"{API}/budgets/2026/6/copy-from/2026/5", token=tok)
    assert c.status_code == 201, c.body
    assert group_names(c.json()) == ["Housing", "Income", "Living", "Sinking Funds", "Other Income"]
    assert item_names(c.json(), "Living") == ["Groceries", "Fuel", "Fun"]


async def test_reorder_groups_rejects_bad_lists(client, clean_tables):
    tok = await account(client)
    s = await build(client, tok)
    bid = s["budget"]["id"]
    ids = [g["id"] for g in (await month(client, tok))["groups"]]
    problem(await client.post(f"{API}/budgets/{bid}/groups/reorder", json={"group_ids": ids[:-1]}, token=tok), 422)
    dup = [ids[1], ids[1], ids[2], ids[3], ids[4]]
    problem(await client.post(f"{API}/budgets/{bid}/groups/reorder", json={"group_ids": dup}, token=tok), 422)
    foreign = [str(uuid.uuid4())] + ids[1:]
    problem(await client.post(f"{API}/budgets/{bid}/groups/reorder", json={"group_ids": foreign}, token=tok), 422)
    problem(await client.post(f"{API}/budgets/{bid}/groups/reorder", json={"group_ids": ids, "x": 1}, token=tok), 422)
    assert group_names(await month(client, tok)) == ["Income", "Other Income", "Housing", "Living", "Sinking Funds"]

    # A deleted group is no longer part of the active set.
    assert (await client.delete(f"{API}/groups/{s['inc2']['id']}", token=tok)).status_code == 204
    problem(await client.post(f"{API}/budgets/{bid}/groups/reorder", json={"group_ids": ids}, token=tok), 422)
    ok = await client.post(
        f"{API}/budgets/{bid}/groups/reorder", json={"group_ids": list(reversed([i for i in ids if i != s["inc2"]["id"]]))}, token=tok
    )
    assert ok.status_code == 200
    assert group_names(ok.json()) == ["Sinking Funds", "Living", "Housing", "Income"]


async def test_reorder_line_items(client, clean_tables):
    tok = await account(client)
    s = await build(client, tok)
    gid = s["living"]["id"]
    order = [s["fun"]["id"], s["food"]["id"], s["gas"]["id"]]
    r = await client.post(f"{API}/groups/{gid}/line-items/reorder", json={"line_item_ids": order}, token=tok)
    assert r.status_code == 200, r.body
    assert item_names(r.json(), "Living") == ["Fun", "Groceries", "Fuel"]
    d = await month(client, tok)
    assert item_names(d, "Living") == ["Fun", "Groceries", "Fuel"]
    assert item_names(d, "Housing") == ["Rent", "Power"]

    problem(
        await client.post(f"{API}/groups/{gid}/line-items/reorder", json={"line_item_ids": order[:2]}, token=tok), 422
    )
    problem(
        await client.post(
            f"{API}/groups/{gid}/line-items/reorder",
            json={"line_item_ids": [s["fun"]["id"], s["fun"]["id"], s["gas"]["id"]]},
            token=tok,
        ),
        422,
    )
    # An item from another group is not part of this group's set.
    problem(
        await client.post(
            f"{API}/groups/{gid}/line-items/reorder",
            json={"line_item_ids": [s["fun"]["id"], s["food"]["id"], s["rent"]["id"]]},
            token=tok,
        ),
        422,
    )
    assert item_names(await month(client, tok), "Living") == ["Fun", "Groceries", "Fuel"]

    c = await client.post(f"{API}/budgets/2026/6/copy-from/2026/5", token=tok)
    assert item_names(c.json(), "Living") == ["Fun", "Groceries", "Fuel"]


async def test_move_line_item_keeps_transactions_and_appends(client, engine, clean_tables):
    tok = await account(client)
    uid = await user_id_of(client, tok)
    s = await build(client, tok)
    bid = uuid.UUID(s["budget"]["id"])
    await add_txn(engine, uid, bid, "expense", [(uuid.UUID(s["food"]["id"]), 12_345)])

    # expense -> savings
    r = await client.patch(
        f"{API}/line-items/{s['food']['id']}",
        json={"version": s["food"]["version"], "group_id": s["funds"]["id"]},
        token=tok,
    )
    assert r.status_code == 200, r.body
    assert r.json()["group_id"] == s["funds"]["id"]
    assert r.json()["actual_cents"] == 12_345
    d = await month(client, tok)
    assert item_names(d, "Sinking Funds") == ["Car repairs", "Groceries"]
    assert item_names(d, "Living") == ["Fuel", "Fun"]
    funds = next(g for g in d["groups"] if g["name"] == "Sinking Funds")
    assert funds["actual_cents"] == 12_345
    assert d["actual_spent_cents"] == 12_345

    # savings -> expense, appended after existing items
    food = find_line(d, "Groceries")
    r = await client.patch(
        f"{API}/line-items/{food['id']}", json={"version": food["version"], "group_id": s["housing"]["id"]}, token=tok
    )
    assert r.status_code == 200, r.body
    d = await month(client, tok)
    assert item_names(d, "Housing") == ["Rent", "Power", "Groceries"]
    assert find_line(d, "Groceries")["actual_cents"] == 12_345

    txns = await client.get(f"{API}/transactions", params={"budget_id": str(bid)}, token=tok)
    assert txns.status_code == 200
    assert any(
        sp["line_item_id"] == food["id"] for t in txns.json()["items"] for sp in t["splits"]
    ), txns.json()


async def test_move_rejects_incompatible_and_cross_budget(client, clean_tables):
    tok = await account(client)
    s = await build(client, tok)
    pay = find_line(await month(client, tok), "Pay")
    # income -> expense / savings
    problem(
        await client.patch(
            f"{API}/line-items/{pay['id']}", json={"version": pay["version"], "group_id": s["living"]["id"]}, token=tok
        ),
        422,
    )
    # expense -> income
    problem(
        await client.patch(
            f"{API}/line-items/{s['food']['id']}",
            json={"version": s["food"]["version"], "group_id": s["inc"]["id"]},
            token=tok,
        ),
        422,
    )
    # income -> other income group is allowed
    ok = await client.patch(
        f"{API}/line-items/{pay['id']}", json={"version": pay["version"], "group_id": s["inc2"]["id"]}, token=tok
    )
    assert ok.status_code == 200 and ok.json()["group_id"] == s["inc2"]["id"]

    other = await build(client, tok, 2026, 7)
    food = find_line(await month(client, tok), "Groceries")
    problem(
        await client.patch(
            f"{API}/line-items/{food['id']}",
            json={"version": food["version"], "group_id": other["housing"]["id"]},
            token=tok,
        ),
        422,
    )
    d = await month(client, tok)
    assert item_names(d, "Living") == ["Groceries", "Fuel", "Fun"]
    assert item_names(d, "Other Income") == ["Pay"]


async def test_organization_is_isolated_per_user(client, clean_tables):
    a = await account(client)
    b = await account(client)
    s = await build(client, a)
    sb = await build(client, b)
    ids = [g["id"] for g in (await month(client, a))["groups"]]
    problem(
        await client.post(
            f"{API}/budgets/{s['budget']['id']}/groups/reorder", json={"group_ids": list(reversed(ids))}, token=b
        ),
        404,
    )
    problem(
        await client.post(
            f"{API}/groups/{s['living']['id']}/line-items/reorder",
            json={"line_item_ids": [s["fun"]["id"], s["gas"]["id"], s["food"]["id"]]},
            token=b,
        ),
        404,
    )
    # B cannot smuggle A's group into B's own reorder list.
    bids = [g["id"] for g in (await month(client, b))["groups"]]
    problem(
        await client.post(
            f"{API}/budgets/{sb['budget']['id']}/groups/reorder", json={"group_ids": bids[:-1] + [ids[0]]}, token=b
        ),
        422,
    )
    problem(
        await client.patch(
            f"{API}/line-items/{s['food']['id']}",
            json={"version": s["food"]["version"], "group_id": s["housing"]["id"]},
            token=b,
        ),
        404,
    )
    problem(
        await client.patch(
            f"{API}/line-items/{sb['food']['id']}",
            json={"version": sb["food"]["version"], "group_id": s["housing"]["id"]},
            token=b,
        ),
        422,
    )
    problem(await client.post(f"{API}/budgets/{s['budget']['id']}/groups/reorder", json={"group_ids": ids}), 401)
    assert group_names(await month(client, a)) == ["Income", "Other Income", "Housing", "Living", "Sinking Funds"]
    assert item_names(await month(client, a), "Living") == ["Groceries", "Fuel", "Fun"]
