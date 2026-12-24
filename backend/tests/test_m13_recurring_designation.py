"""Recurring bills designated to a budget line item are added on top of that item when due."""

import json
import uuid
from datetime import date

import pytest
from sqlalchemy import text

from app.services import export_service as ex

pytestmark = pytest.mark.asyncio

PW = "CorrectHorse9!"
API = "/api/v1"


async def account(client):
    addr = f"m13-{uuid.uuid4().hex[:10]}@example.com"
    r = await client.post(f"{API}/auth/register", json={"email": addr, "password": PW})
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


async def bill(client, tok, **kw):
    r = await client.post(f"{API}/recurring-bills", json=kw, token=tok)
    assert r.status_code == 201, r.body
    return r.json()


async def create(client, tok, y, m, **kw):
    r = await client.post(f"{API}/budgets", json={"year": y, "month": m, "seed_default_groups": True, **kw}, token=tok)
    assert r.status_code == 201, r.body
    return r.json()


async def copy(client, tok, y, m, sy, sm):
    r = await client.post(f"{API}/budgets/{y}/{m}/copy-from/{sy}/{sm}", token=tok)
    assert r.status_code == 201, r.body
    return r.json()


def item(d, group, name):
    for g in d["groups"]:
        if g["name"].strip().lower() == group.strip().lower():
            for li in g["line_items"]:
                if li["name"].strip().lower() == name.strip().lower():
                    return li
    return None


def count_named(d, name):
    return sum(1 for g in d["groups"] for li in g["line_items"] if li["name"].strip().lower() == name.strip().lower())


async def add_item(client, tok, budget, group, name, planned):
    g = next(g for g in budget["groups"] if g["name"] == group)
    r = await client.post(
        f"{API}/groups/{g['id']}/line-items", json={"name": name, "planned_cents": planned}, token=tok
    )
    assert r.status_code == 201, r.body
    return r.json()


async def set_planned(client, tok, li, planned):
    r = await client.patch(
        f"{API}/line-items/{li['id']}", json={"version": li["version"], "planned_cents": planned}, token=tok
    )
    assert r.status_code == 200, r.body
    return r.json()


async def test_designation_create_update_clear_and_validation(client, clean_tables):
    tok = await account(client)
    b = await bill(client, tok, name="Prime", amount_cents=15_000, due_day=3, cadence="annual", due_month=1,
                   category_group_name="Subscriptions", line_item_name="  Memberships  ")
    assert b["line_item_name"] == "Memberships"
    plain = await bill(client, tok, name="Rent", amount_cents=100_000, due_day=1, line_item_name="   ")
    assert plain["line_item_name"] is None

    r = await client.patch(f"{API}/recurring-bills/{b['id']}", json={"version": b["version"], "line_item_name": ""},
                           token=tok)
    assert r.status_code == 200, r.body
    assert r.json()["line_item_name"] is None
    v = r.json()["version"]
    # omitting the field leaves it unchanged
    r = await client.patch(f"{API}/recurring-bills/{b['id']}", json={"version": v, "line_item_name": "Memberships"},
                           token=tok)
    assert r.json()["line_item_name"] == "Memberships"
    r = await client.patch(f"{API}/recurring-bills/{b['id']}", json={"version": r.json()["version"], "due_day": 4},
                           token=tok)
    assert r.json()["line_item_name"] == "Memberships"
    r = await client.patch(f"{API}/recurring-bills/{b['id']}", json={"version": r.json()["version"],
                                                                      "line_item_name": None}, token=tok)
    assert r.status_code == 200 and r.json()["line_item_name"] is None

    listed = (await client.get(f"{API}/recurring-bills", token=tok)).json()
    assert all("line_item_name" in x for x in listed)
    r = await client.post(f"{API}/recurring-bills", json={"name": "X", "amount_cents": 1, "due_day": 1,
                                                          "line_item_name": "y" * 121}, token=tok)
    assert r.status_code == 422


async def test_designation_is_user_isolated(client, clean_tables):
    a = await account(client)
    b = await account(client)
    mine = await bill(client, a, name="Prime", amount_cents=15_000, due_day=3, line_item_name="Memberships")
    r = await client.patch(f"{API}/recurring-bills/{mine['id']}", json={"version": 1, "line_item_name": "Other"},
                           token=b)
    assert r.status_code == 404
    assert (await client.get(f"{API}/recurring-bills", token=b)).json() == []


async def test_copy_into_due_month_adds_on_top_and_out_of_due_month_drops_back(client, clean_tables):
    tok = await account(client)
    dec = await create(client, tok, 2026, 12)
    await add_item(client, tok, dec, "Living", "Memberships", 10_000)
    await bill(client, tok, name="Club Annual", amount_cents=15_000, due_day=10, cadence="annual", due_month=1,
               category_group_name="Living", line_item_name="memberships")

    jan = await copy(client, tok, 2027, 1, 2026, 12)
    li = item(jan, "Living", "Memberships")
    assert li["planned_cents"] == 25_000  # $100 base + $150 annual bill
    assert count_named(jan, "Club Annual") == 0  # no separate line for the bill

    feb = await copy(client, tok, 2027, 2, 2027, 1)
    assert item(feb, "Living", "Memberships")["planned_cents"] == 10_000  # spike does not carry over
    mar = await copy(client, tok, 2027, 3, 2027, 2)
    assert item(mar, "Living", "Memberships")["planned_cents"] == 10_000


async def test_multiple_due_bills_targeting_same_item_sum(client, clean_tables):
    tok = await account(client)
    dec = await create(client, tok, 2026, 12)
    await add_item(client, tok, dec, "Living", "Memberships", 10_000)
    for name, amt in (("A", 5_000), ("B", 7_500)):
        await bill(client, tok, name=name, amount_cents=amt, due_day=2, cadence="annual", due_month=1,
                   category_group_name="Living", line_item_name="Memberships")
    jan = await copy(client, tok, 2027, 1, 2026, 12)
    assert item(jan, "Living", "Memberships")["planned_cents"] == 22_500
    feb = await copy(client, tok, 2027, 2, 2027, 1)
    assert item(feb, "Living", "Memberships")["planned_cents"] == 10_000


async def test_monthly_designated_bill_is_not_doubled_on_copy(client, clean_tables):
    tok = await account(client)
    await bill(client, tok, name="Streaming", amount_cents=2_000, due_day=8, category_group_name="Living",
               line_item_name="Memberships")
    dec = await create(client, tok, 2026, 12)
    li = item(dec, "Living", "Memberships")
    assert li is not None and li["planned_cents"] == 2_000
    assert count_named(dec, "Streaming") == 0
    await set_planned(client, tok, li, 10_000)  # $80 base + $20 bill
    jan = await copy(client, tok, 2027, 1, 2026, 12)
    assert item(jan, "Living", "Memberships")["planned_cents"] == 10_000
    feb = await copy(client, tok, 2027, 2, 2027, 1)
    assert item(feb, "Living", "Memberships")["planned_cents"] == 10_000


async def test_monthly_designated_bill_added_after_source_month_is_added_on_copy(client, clean_tables):
    tok = await account(client)
    dec = await create(client, tok, 2026, 12)
    await add_item(client, tok, dec, "Living", "Memberships", 10_000)
    await bill(client, tok, name="Streaming", amount_cents=2_000, due_day=8, category_group_name="Living",
               line_item_name="Memberships")
    jan = await copy(client, tok, 2027, 1, 2026, 12)
    assert item(jan, "Living", "Memberships")["planned_cents"] == 12_000
    feb = await copy(client, tok, 2027, 2, 2027, 1)
    assert item(feb, "Living", "Memberships")["planned_cents"] == 12_000


async def test_designated_periodic_bill_whose_item_shares_its_name_keeps_base(client, clean_tables):
    tok = await account(client)
    # The designated item has the same name as the bill; the legacy "drop periodic line" rule
    # must not remove the whole item (and its base) in non-due months.
    jan = await create(client, tok, 2027, 1)
    li = await add_item(client, tok, jan, "Living", "Registration", 4_000)
    await bill(client, tok, name="Registration", amount_cents=12_000, due_day=8, cadence="annual", due_month=1,
               category_group_name="Living", line_item_name="Registration")
    await set_planned(client, tok, li, 16_000)
    feb = await copy(client, tok, 2027, 2, 2027, 1)
    assert item(feb, "Living", "Registration")["planned_cents"] == 4_000


async def test_create_budget_with_apply_recurring_sums_designated_bills(client, clean_tables):
    tok = await account(client)
    for name, amt in (("A", 5_000), ("B", 7_500)):
        await bill(client, tok, name=name, amount_cents=amt, due_day=2, cadence="annual", due_month=1,
                   category_group_name="Subs", line_item_name="Memberships")
    await bill(client, tok, name="Monthly box", amount_cents=1_000, due_day=5, category_group_name="Subs",
               line_item_name="Memberships")
    await bill(client, tok, name="Later annual", amount_cents=9_900, due_day=5, cadence="annual", due_month=6,
               category_group_name="Subs", line_item_name="Memberships")
    jan = await create(client, tok, 2027, 1, apply_recurring_bills=True)
    assert item(jan, "Subs", "Memberships")["planned_cents"] == 13_500
    assert count_named(jan, "A") == 0 and count_named(jan, "Monthly box") == 0
    jun = await create(client, tok, 2027, 6)
    assert item(jun, "Subs", "Memberships")["planned_cents"] == 10_900


async def test_designated_item_found_in_other_group_when_group_differs(client, clean_tables):
    tok = await account(client)
    dec = await create(client, tok, 2026, 12)
    await add_item(client, tok, dec, "Living", "Memberships", 10_000)
    await bill(client, tok, name="Club", amount_cents=3_000, due_day=8, category_group_name="Nowhere",
               line_item_name="Memberships")
    jan = await copy(client, tok, 2027, 1, 2026, 12)
    assert item(jan, "Living", "Memberships")["planned_cents"] == 13_000
    assert count_named(jan, "Memberships") == 1


async def test_sinking_funds_unchanged_with_designation(client, clean_tables):
    tok = await account(client)
    await bill(client, tok, name="Car Insurance", category_group_name="Auto", amount_cents=181_000, due_day=12,
               cadence="annual", due_month=12)
    octo = await create(client, tok, 2026, 10, apply_recurring_bills=True)
    ol = item(octo, "Auto", "Car Insurance")
    assert ol["is_sinking_fund"] is True and ol["planned_cents"] == (181_000 + 6) // 12
    # A designated periodic bill does not get a sinking-fund line of its own; it is added on top
    # of its designated item in its due month instead.
    await bill(client, tok, name="Club", amount_cents=12_000, due_day=1, cadence="annual", due_month=11,
               category_group_name="Living", line_item_name="Memberships")
    res = (await client.post(f"{API}/budgets/{octo['id']}/apply-recurring", token=tok)).json()
    assert res["added_count"] == 0
    nov = await copy(client, tok, 2026, 11, 2026, 10)
    assert item(nov, "Living", "Club") is None
    assert item(nov, "Living", "Memberships")["planned_cents"] == 12_000
    assert item(nov, "Auto", "Car Insurance")["is_sinking_fund"] is True
    dec = await copy(client, tok, 2026, 12, 2026, 11)
    assert item(dec, "Living", "Memberships") is None or item(dec, "Living", "Memberships")["planned_cents"] == 0
    assert count_named(dec, "Car Insurance") == 1
    assert item(dec, "Auto", "Car Insurance")["is_sinking_fund"] is True


async def test_ai_export_shows_designated_budget_item(client, session, clean_tables):
    tok = await account(client)
    await bill(client, tok, name="Club Annual", amount_cents=15_000, due_day=10, cadence="annual", due_month=1,
               category_group_name="Subscriptions", line_item_name="Memberships")
    await bill(client, tok, name="Rent", amount_cents=100_000, due_day=1)
    uid = (await session.execute(text("SELECT user_id FROM recurring_bills WHERE name = 'Club Annual'"))).scalar_one()
    sc = await ex.resolve_scope(session, uid, "all", None, None)
    ds = await ex.build_dataset(session, uid, sc)
    rows = {r["name"]: r for r in ex._recurring_rows(ds, date(2026, 12, 23))}
    assert rows["Club Annual"]["budget_line_item"] == "Subscriptions / Memberships"
    assert rows["Rent"]["budget_line_item"] is None
    md = ex.ai_context_markdown(ds, ex.exported_at_now())
    assert "Subscriptions / Memberships" in md
    js = json.loads(ex.ai_context_json(ds, ex.exported_at_now()))
    assert any(r.get("budget_line_item") == "Subscriptions / Memberships" for r in js["recurring_bills"])
