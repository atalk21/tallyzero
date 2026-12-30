"""Milestone 4: transactions & splits, search, CSV import, reports, isolation."""

import uuid
from datetime import datetime, timedelta, timezone

import pytest

pytestmark = pytest.mark.asyncio

PW = "CorrectHorse9!"
API = "/api/v1"


async def account(client):
    addr = f"user-{uuid.uuid4().hex[:10]}@example.com"
    r = await client.post(f"{API}/auth/register", json={"email": addr, "password": PW})
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


def problem(resp, status):
    assert resp.status_code == status, (resp.status_code, resp.body)
    assert resp.headers.get("content-type", "").startswith("application/problem+json")
    return resp.json()


async def setup_month(client, tok, year=2026, month=5):
    b = (await client.post(f"{API}/budgets", json={"year": year, "month": month, "seed_default_groups": True}, token=tok)).json()
    g = {x["name"]: x for x in b["groups"]}

    async def line(group, name, planned, **kw):
        r = await client.post(f"{API}/groups/{g[group]['id']}/line-items", json={"name": name, "planned_cents": planned, **kw}, token=tok)
        assert r.status_code == 201, r.body
        return r.json()

    lines = {
        "pay": await line("Income", "Pay", 500_000),
        "rent": await line("Housing", "Rent", 150_000),
        "food": await line("Living", "Groceries", 60_000),
        "home": await line("Living", "Household", 20_000),
        "fund": await line("Sinking Funds", "Car repairs", 15_000, is_sinking_fund=True),
        "save": await line("Savings", "Emergency", 255_000),
    }
    return b, lines


async def create_tx(client, tok, budget_id, kind, splits, total=None, **kw):
    body = {
        "budget_id": budget_id,
        "kind": kind,
        "occurred_on": kw.pop("occurred_on", "2026-05-10"),
        "merchant": kw.pop("merchant", "Store"),
        "total_cents": total if total is not None else sum(sp[1] for sp in splits if isinstance(sp[1], int)),
        "splits": [
            {"line_item_id": sp[0], "amount_cents": sp[1], **({"memo": sp[2]} if len(sp) > 2 else {})} for sp in splits
        ],
        **kw,
    }
    return await client.post(f"{API}/transactions", json=body, token=tok)


async def detail(client, tok, year=2026, month=5):
    return (await client.get(f"{API}/budgets/{year}/{month}", token=tok)).json()


def line_in(d, name):
    for g in d["groups"]:
        for li in g["line_items"]:
            if li["name"] == name:
                return li
    raise AssertionError(name)


# ================================================================ create
async def test_create_single_and_split_transactions_update_actuals(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok)
    r = await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 4_250)], merchant="Grocer")
    assert r.status_code == 201, r.body
    tx = r.json()
    assert tx["version"] == 1 and len(tx["splits"]) == 1
    assert tx["splits"][0]["line_item_name"] == "Groceries" and tx["splits"][0]["group_name"] == "Living"

    r = await create_tx(
        client, tok, b["id"], "expense",
        [(L["food"]["id"], 3_000, "snacks"), (L["home"]["id"], 1_500), (L["fund"]["id"], 500)],
        merchant="Warehouse club",
    )
    assert r.status_code == 201, r.body
    assert len(r.json()["splits"]) == 3
    assert (await create_tx(client, tok, b["id"], "income", [(L["pay"]["id"], 250_000)])).status_code == 201

    d = await detail(client, tok)
    assert line_in(d, "Groceries")["actual_cents"] == 7_250
    assert line_in(d, "Groceries")["remaining_cents"] == 60_000 - 7_250
    assert line_in(d, "Household")["actual_cents"] == 1_500
    assert line_in(d, "Car repairs")["sinking_available_cents"] == 15_000 - 500
    assert line_in(d, "Pay")["actual_cents"] == 250_000
    assert d["actual_income_cents"] == 250_000
    assert d["actual_spent_cents"] == 4_250 + 5_000


async def test_create_validation_errors(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok, 2026, 5)
    other, OL = await setup_month(client, tok, 2026, 6)

    problem(await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 100)], total=200), 422)
    problem(await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 12.5)]), 422)
    problem(await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], "100")]), 422)
    problem(await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 100)], total=0), 422)
    problem(await create_tx(client, tok, b["id"], "expense", [(OL["food"]["id"], 100)]), 422)  # other budget
    problem(await create_tx(client, tok, b["id"], "expense", [(L["pay"]["id"], 100)]), 422)  # income line
    problem(await create_tx(client, tok, b["id"], "income", [(L["food"]["id"], 100)]), 422)  # expense line
    problem(await create_tx(client, tok, str(uuid.uuid4()), "expense", [(L["food"]["id"], 100)]), 404)

    gone = L["home"]["id"]
    assert (await client.delete(f"{API}/line-items/{gone}", token=tok)).status_code == 204
    problem(await create_tx(client, tok, b["id"], "expense", [(gone, 100)]), 422)

    body = {"budget_id": b["id"], "kind": "expense", "occurred_on": "2026-05-01", "total_cents": 100, "splits": []}
    problem(await client.post(f"{API}/transactions", json=body, token=tok), 422)

    cid = str(uuid.uuid4())
    assert (await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 100)], id=cid)).json()["id"] == cid
    problem(await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 100)], id=cid), 409)


# ================================================================ search
async def seed_search(client, tok):
    b, L = await setup_month(client, tok)
    await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 1_000)], merchant="Green Basket", occurred_on="2026-05-02")
    await create_tx(client, tok, b["id"], "expense", [(L["home"]["id"], 5_000)], merchant="Hardware", memo="light bulbs", occurred_on="2026-05-12")
    await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 2_000), (L["home"]["id"], 8_000, "dish soap")], merchant="Club", occurred_on="2026-05-20")
    await create_tx(client, tok, b["id"], "income", [(L["pay"]["id"], 250_000)], merchant="Payroll", occurred_on="2026-05-15")
    return b, L


async def search(client, tok, **params):
    r = await client.get(f"{API}/transactions", token=tok, params=params)
    assert r.status_code == 200, r.body
    return r.json()


async def test_search_and_filters(client, clean_tables):
    tok = await account(client)
    b, L = await seed_search(client, tok)

    allt = await search(client, tok)
    assert allt["total"] == 4 and allt["limit"] == 50 and allt["offset"] == 0
    assert [t["occurred_on"] for t in allt["items"]] == ["2026-05-20", "2026-05-15", "2026-05-12", "2026-05-02"]

    assert [t["merchant"] for t in (await search(client, tok, q="basket"))["items"]] == ["Green Basket"]
    assert [t["merchant"] for t in (await search(client, tok, q="BULBS"))["items"]] == ["Hardware"]
    assert [t["merchant"] for t in (await search(client, tok, q="soap"))["items"]] == ["Club"]
    assert (await search(client, tok, q="%"))["total"] == 0  # LIKE wildcards are escaped

    assert (await search(client, tok, **{"from_date": "2026-05-10", "to_date": "2026-05-16"}))["total"] == 2
    assert (await search(client, tok, kind="income"))["total"] == 1
    assert (await search(client, tok, line_item_id=L["home"]["id"]))["total"] == 2
    assert (await search(client, tok, min_cents=2_000, max_cents=10_000))["total"] == 2
    assert (await search(client, tok, budget_id=b["id"]))["total"] == 4
    assert (await search(client, tok, year=2026, month=5))["total"] == 4
    assert (await search(client, tok, year=2026, month=6))["total"] == 0

    page = await search(client, tok, limit=3, offset=0)
    assert len(page["items"]) == 3 and page["total"] == 4
    page2 = await search(client, tok, limit=3, offset=3)
    assert len(page2["items"]) == 1
    problem(await client.get(f"{API}/transactions", token=tok, params={"limit": 201}), 422)
    problem(await client.get(f"{API}/transactions", token=tok, params={"min_cents": "1.5"}), 422)

    future = (datetime.now(timezone.utc) + timedelta(days=1)).isoformat()
    past = (datetime.now(timezone.utc) - timedelta(days=1)).isoformat()
    assert (await search(client, tok, updated_since=past))["total"] == 4
    assert (await search(client, tok, updated_since=future))["total"] == 0


# ================================================================ update / delete
async def test_update_replace_splits_and_conflict(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok)
    tx = (await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 3_000)])).json()

    r = await client.patch(
        f"{API}/transactions/{tx['id']}",
        json={
            "version": 1,
            "merchant": "Club",
            "total_cents": 5_000,
            "splits": [
                {"line_item_id": L["food"]["id"], "amount_cents": 3_500},
                {"line_item_id": L["home"]["id"], "amount_cents": 1_500, "memo": "soap"},
            ],
        },
        token=tok,
    )
    assert r.status_code == 200, r.body
    upd = r.json()
    assert upd["version"] == 2 and upd["merchant"] == "Club" and len(upd["splits"]) == 2
    d = await detail(client, tok)
    assert line_in(d, "Groceries")["actual_cents"] == 3_500 and line_in(d, "Household")["actual_cents"] == 1_500

    stale = await client.patch(f"{API}/transactions/{tx['id']}", json={"version": 1, "merchant": "X"}, token=tok)
    assert problem(stale, 409)["current"]["version"] == 2

    # total change without splits must keep the invariant
    problem(await client.patch(f"{API}/transactions/{tx['id']}", json={"version": 2, "total_cents": 9_999}, token=tok), 422)
    problem(await client.patch(
        f"{API}/transactions/{tx['id']}",
        json={"version": 2, "splits": [{"line_item_id": L["food"]["id"], "amount_cents": 1}]}, token=tok), 422)
    # failed update left data untouched
    got = (await client.get(f"{API}/transactions/{tx['id']}", token=tok)).json()
    assert got["version"] == 2 and len(got["splits"]) == 2 and got["total_cents"] == 5_000

    # switching kind requires compatible lines
    problem(await client.patch(f"{API}/transactions/{tx['id']}", json={"version": 2, "kind": "income"}, token=tok), 422)


async def test_soft_delete_removes_from_actuals_reports_and_emits_tombstone(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok)
    tx = (await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 3_000)])).json()
    assert line_in(await detail(client, tok), "Groceries")["actual_cents"] == 3_000

    problem(await client.delete(f"{API}/transactions/{tx['id']}?version=7", token=tok), 409)
    assert (await client.delete(f"{API}/transactions/{tx['id']}?version=1", token=tok)).status_code == 204
    problem(await client.get(f"{API}/transactions/{tx['id']}", token=tok), 404)
    assert (await search(client, tok))["total"] == 0
    assert line_in(await detail(client, tok), "Groceries")["actual_cents"] == 0
    rep = (await client.get(f"{API}/reports/spending", token=tok, params={"year": 2026, "month": 5})).json()
    assert rep["total_spent_actual_cents"] == 0

    feed = (await client.get(f"{API}/sync/changes", token=tok)).json()
    entry = next(c for c in feed["changes"] if c["entity_id"] == tx["id"])
    assert entry["operation"] == "delete" and entry["record"]["deleted_at"] is not None
    problem(await client.delete(f"{API}/transactions/{tx['id']}", token=tok), 404)


# ================================================================ CSV import
CSV = """Posted Date,Description,Amount,Notes
05/02/2026,Coffee Shop,-4.75,morning
05/02/2026,Coffee Shop,-4.75,afternoon
05/03/2026,Big Store,"$1,234.56",
05/04/2026,Refund,(42.10),returned item
05/05/2026,Payroll,"2,500.00",
05/06/2026,Bad Row,abc,
not-a-date,Bad Date,-1.00,
"""


async def preview(client, tok, budget_id, csv_text=CSV, **kw):
    r = await client.post(
        f"{API}/transactions/import-csv/preview", json={"csv_text": csv_text, "budget_id": budget_id, **kw}, token=tok
    )
    assert r.status_code == 200, r.body
    return r.json()


def commit_rows(p):
    return [
        {k: row[k] for k in ("occurred_on", "merchant", "memo", "kind", "total_cents", "import_hash")}
        for row in p["rows"]
        if row["error"] is None
    ]


async def test_csv_preview_parsing_and_errors(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok)
    p = await preview(client, tok, b["id"])
    assert p["detected_headers"] == ["Posted Date", "Description", "Amount", "Notes"]
    assert p["suggested_mapping"]["date"] == "Posted Date"
    assert p["suggested_mapping"]["merchant"] == "Description"
    assert p["suggested_mapping"]["amount"] == "Amount"
    assert p["suggested_mapping"]["memo"] == "Notes"
    rows = p["rows"]
    assert len(rows) == 7
    assert rows[0]["total_cents"] == 475 and rows[0]["kind"] == "expense" and rows[0]["occurred_on"] == "2026-05-02"
    assert rows[2]["total_cents"] == 123_456
    assert rows[3]["total_cents"] == 4_210 and rows[3]["kind"] == "expense"
    assert rows[4]["total_cents"] == 250_000 and rows[4]["kind"] == "income"
    assert rows[5]["error"] and "invalid amount" in rows[5]["error"]
    assert rows[6]["error"] and "date" in rows[6]["error"]
    assert p["error_count"] == 2 and p["valid_count"] == 5 and p["duplicate_count"] == 0
    # identical same-day rows get distinct hashes
    assert rows[0]["import_hash"] != rows[1]["import_hash"]

    inv = await preview(client, tok, b["id"], invert_sign=True)
    assert inv["rows"][0]["kind"] == "income" and inv["rows"][4]["kind"] == "expense"

    custom = await preview(client, tok, b["id"], date_format="%m/%d/%Y")
    assert custom["rows"][0]["occurred_on"] == "2026-05-02"

    semi = "Date;Payee;Debit;Credit\n2026-05-02;Cafe;4.75;\n2026-05-03;Employer;;1000.00\n"
    sp = await preview(client, tok, b["id"], csv_text=semi)
    assert sp["rows"][0]["kind"] == "expense" and sp["rows"][0]["total_cents"] == 475
    assert sp["rows"][1]["kind"] == "income" and sp["rows"][1]["total_cents"] == 100_000


async def test_csv_commit_and_duplicate_detection_on_reimport(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok)
    p = await preview(client, tok, b["id"])
    rows = commit_rows(p)
    r = await client.post(
        f"{API}/transactions/import-csv/commit",
        json={"budget_id": b["id"], "default_line_item_id": L["food"]["id"],
                                    "default_income_line_item_id": L["pay"]["id"], "rows": rows},
        token=tok,
    )
    assert r.status_code == 201, r.body
    res = r.json()
    assert res["imported_count"] == 5 and res["skipped_duplicate_count"] == 0
    assert all(len(t["splits"]) == 1 and t["import_hash"] for t in res["transactions"])
    income = [t for t in res["transactions"] if t["kind"] == "income"]
    # Payroll and the positive "Big Store" amount are income; both land on the income default line.
    assert len(income) == 2 and all(t["splits"][0]["line_item_id"] == L["pay"]["id"] for t in income)

    again = await preview(client, tok, b["id"])
    assert again["duplicate_count"] == 5 and again["valid_count"] == 0
    assert all(row["is_duplicate"] for row in again["rows"] if row["error"] is None)

    r2 = await client.post(
        f"{API}/transactions/import-csv/commit",
        json={"budget_id": b["id"], "default_line_item_id": L["food"]["id"], "default_income_line_item_id": L["pay"]["id"], "rows": rows},
        token=tok,
    )
    assert r2.json()["imported_count"] == 0 and r2.json()["skipped_duplicate_count"] == 5
    problem(await client.post(
        f"{API}/transactions/import-csv/commit",
        json={"budget_id": b["id"], "default_line_item_id": L["food"]["id"], "default_income_line_item_id": L["pay"]["id"], "rows": rows, "skip_duplicates": False},
        token=tok), 409)
    assert (await search(client, tok))["total"] == 5

    # both identical coffees were imported
    coffees = (await search(client, tok, q="coffee"))["items"]
    assert len(coffees) == 2

    # deleting an imported transaction allows re-importing it
    await client.delete(f"{API}/transactions/{coffees[0]['id']}", token=tok)
    third = await preview(client, tok, b["id"])
    assert third["duplicate_count"] == 4


async def test_csv_commit_validation(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok, 2026, 5)
    other, OL = await setup_month(client, tok, 2026, 6)
    row = {"occurred_on": "2026-05-02", "merchant": "X", "kind": "expense", "total_cents": 100}
    problem(await client.post(f"{API}/transactions/import-csv/commit", json={"budget_id": b["id"], "rows": [row]}, token=tok), 422)
    problem(await client.post(
        f"{API}/transactions/import-csv/commit",
        json={"budget_id": b["id"], "default_line_item_id": OL["food"]["id"], "rows": [row]}, token=tok), 422)
    problem(await client.post(
        f"{API}/transactions/import-csv/commit",
        json={"budget_id": b["id"], "default_line_item_id": L["pay"]["id"], "rows": [row]}, token=tok), 422)
    problem(await client.post(
        f"{API}/transactions/import-csv/commit",
        json={"budget_id": b["id"], "default_line_item_id": L["food"]["id"], "rows": [{**row, "total_cents": 1.5}]},
        token=tok), 422)
    ok = await client.post(
        f"{API}/transactions/import-csv/commit",
        json={"budget_id": b["id"], "default_line_item_id": L["food"]["id"],
              "rows": [row, {**row, "line_item_id": L["home"]["id"]}]},
        token=tok)
    assert ok.status_code == 201 and ok.json()["imported_count"] == 2
    assert (await search(client, tok))["total"] == 2


# ================================================================ reports
async def test_spending_report_shares(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok)
    await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 3_333)])
    await create_tx(client, tok, b["id"], "expense", [(L["home"]["id"], 3_333)])
    await create_tx(client, tok, b["id"], "expense", [(L["rent"]["id"], 3_334)])
    await create_tx(client, tok, b["id"], "income", [(L["pay"]["id"], 20_000)])

    r = await client.get(f"{API}/reports/spending", token=tok, params={"year": 2026, "month": 5})
    assert r.status_code == 200, r.body
    rep = r.json()
    assert rep["total_income_planned_cents"] == 500_000
    assert rep["total_income_actual_cents"] == 20_000
    assert rep["total_spent_planned_cents"] == 500_000
    assert rep["total_spent_actual_cents"] == 10_000
    assert rep["net_actual_cents"] == 10_000
    assert {g["name"] for g in rep["groups"]} == {"Housing", "Living", "Sinking Funds", "Savings"}
    assert sum(g["share_bps"] for g in rep["groups"]) == 10000
    assert sum(li["share_bps"] for g in rep["groups"] for li in g["line_items"]) == 10000
    living = next(g for g in rep["groups"] if g["name"] == "Living")
    assert living["actual_cents"] == 6_666 and living["share_bps"] == 6666
    food = next(li for li in living["line_items"] if li["name"] == "Groceries")
    assert food["remaining_cents"] == 60_000 - 3_333
    problem(await client.get(f"{API}/reports/spending", token=tok, params={"year": 2026, "month": 9}), 404)


async def test_spending_report_includes_planned_per_group_and_line(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok)
    await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 3_333)])

    rep = (await client.get(f"{API}/reports/spending", token=tok, params={"year": 2026, "month": 5})).json()
    planned_by_group = {g["name"]: g["planned_cents"] for g in rep["groups"]}
    assert planned_by_group == {
        "Housing": 150_000,
        "Living": 80_000,
        "Sinking Funds": 15_000,
        "Savings": 255_000,
    }
    planned_by_line = {li["name"]: li["planned_cents"] for g in rep["groups"] for li in g["line_items"]}
    assert planned_by_line == {
        "Rent": 150_000,
        "Groceries": 60_000,
        "Household": 20_000,
        "Car repairs": 15_000,
        "Emergency": 255_000,
    }
    for g in rep["groups"]:
        assert isinstance(g["planned_cents"], int) and isinstance(g["actual_cents"], int)
        assert "share_bps" in g
        for li in g["line_items"]:
            assert isinstance(li["planned_cents"], int)
            assert {"actual_cents", "remaining_cents", "share_bps"} <= set(li)
    assert rep["total_spent_planned_cents"] == 500_000
    assert sum(planned_by_group.values()) == rep["total_spent_planned_cents"]


async def test_spending_report_zero_spending(client, clean_tables):
    tok = await account(client)
    await setup_month(client, tok)
    rep = (await client.get(f"{API}/reports/spending", token=tok, params={"year": 2026, "month": 5})).json()
    assert all(g["share_bps"] == 0 for g in rep["groups"])


async def test_monthly_trend(client, clean_tables):
    tok = await account(client)
    for m in (10, 12):
        b, L = await setup_month(client, tok, 2026, m)
        await create_tx(client, tok, b["id"], "income", [(L["pay"]["id"], 100_000)], occurred_on=f"2026-{m}-01")
        await create_tx(client, tok, b["id"], "expense", [(L["food"]["id"], 25_000)], occurred_on=f"2026-{m}-03")
    r = await client.get(
        f"{API}/reports/monthly-trend", token=tok, params={"months": 4, "end_year": 2027, "end_month": 1}
    )
    assert r.status_code == 200, r.body
    months = r.json()["months"]
    assert [(x["year"], x["month"]) for x in months] == [(2026, 10), (2026, 11), (2026, 12), (2027, 1)]
    assert [x["has_budget"] for x in months] == [True, False, True, False]
    assert months[0]["planned_income_cents"] == 500_000
    assert months[0]["actual_income_cents"] == 100_000
    assert months[0]["planned_outflow_cents"] == 500_000
    assert months[0]["actual_spent_cents"] == 25_000
    assert months[0]["net_actual_cents"] == 75_000
    assert months[1]["planned_income_cents"] == 0 and months[1]["actual_spent_cents"] == 0

    default = (await client.get(f"{API}/reports/monthly-trend", token=tok)).json()["months"]
    assert len(default) == 6 and (default[-1]["year"], default[-1]["month"]) == (2026, 12)
    problem(await client.get(f"{API}/reports/monthly-trend", token=tok, params={"months": 25}), 422)
    problem(await client.get(f"{API}/reports/monthly-trend", token=tok, params={"end_year": 2026}), 422)


# ================================================================ isolation
async def test_transaction_isolation(client, clean_tables):
    a = await account(client)
    b = await account(client)
    ba, LA = await setup_month(client, a)
    bb, LB = await setup_month(client, b)
    tx = (await create_tx(client, a, ba["id"], "expense", [(LA["food"]["id"], 3_000)], merchant="Secret shop")).json()
    await create_tx(client, a, ba["id"], "income", [(LA["pay"]["id"], 90_000)])

    problem(await client.get(f"{API}/transactions/{tx['id']}", token=b), 404)
    problem(await client.patch(f"{API}/transactions/{tx['id']}", json={"version": 1, "merchant": "X"}, token=b), 404)
    problem(await client.delete(f"{API}/transactions/{tx['id']}", token=b), 404)
    assert (await search(client, b))["total"] == 0
    assert (await search(client, b, q="secret"))["total"] == 0
    assert (await search(client, b, budget_id=ba["id"]))["total"] == 0

    problem(await create_tx(client, b, ba["id"], "expense", [(LA["food"]["id"], 100)]), 404)
    problem(await create_tx(client, b, bb["id"], "expense", [(LA["food"]["id"], 100)]), 422)

    problem(await client.post(f"{API}/transactions/import-csv/preview",
                              json={"csv_text": CSV, "budget_id": ba["id"]}, token=b), 404)
    problem(await client.post(f"{API}/transactions/import-csv/commit",
                              json={"budget_id": ba["id"], "default_line_item_id": LA["food"]["id"],
                                    "rows": [{"occurred_on": "2026-05-02", "kind": "expense", "total_cents": 100}]},
                              token=b), 404)

    rb = (await client.get(f"{API}/reports/spending", token=b, params={"year": 2026, "month": 5})).json()
    assert rb["total_spent_actual_cents"] == 0 and rb["total_income_actual_cents"] == 0
    tb = (await client.get(f"{API}/reports/monthly-trend", token=b,
                           params={"months": 1, "end_year": 2026, "end_month": 5})).json()["months"][0]
    assert tb["actual_spent_cents"] == 0 and tb["actual_income_cents"] == 0

    # A's transaction untouched
    assert (await client.get(f"{API}/transactions/{tx['id']}", token=a)).json()["merchant"] == "Secret shop"
    assert (await search(client, a))["total"] == 2

    # identical CSV rows imported by different accounts do not collide
    pa = await preview(client, a, ba["id"])
    pb = await preview(client, b, bb["id"])
    assert pa["rows"][0]["import_hash"] != pb["rows"][0]["import_hash"]


async def test_m4_requires_auth(client, clean_tables):
    for path in ("/transactions", "/reports/spending?year=2026&month=5", "/reports/monthly-trend"):
        problem(await client.get(f"{API}{path}"), 401)


async def test_checking_balance_tracks_income_minus_spent(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok, 2026, 5)

    async def detail():
        d = (await client.get(f"{API}/budgets/2026/5", token=tok)).json()
        assert d["checking_balance_cents"] == d["actual_income_cents"] - d["actual_spent_cents"]
        listed = (await client.get(f"{API}/budgets", token=tok)).json()
        row = next(x for x in listed if x["id"] == b["id"])
        assert row["checking_balance_cents"] == d["checking_balance_cents"]
        return d

    d = await detail()
    assert d["checking_balance_cents"] == 0

    inc = await create_tx(client, tok, b["id"], "income", [(L["pay"]["id"], 300_000)])
    assert inc.status_code == 201, inc.body
    assert (await detail())["checking_balance_cents"] == 300_000

    exp = await create_tx(
        client, tok, b["id"], "expense", [(L["food"]["id"], 4_250), (L["fund"]["id"], 5_000)]
    )
    assert exp.status_code == 201, exp.body
    assert (await detail())["checking_balance_cents"] == 300_000 - 9_250

    rent = (await create_tx(client, tok, b["id"], "expense", [(L["rent"]["id"], 150_000)])).json()
    assert (await detail())["checking_balance_cents"] == 300_000 - 159_250

    # Deleting an expense restores the balance; deleting income lowers it.
    assert (await client.delete(f"{API}/transactions/{rent['id']}", token=tok)).status_code == 204
    assert (await detail())["checking_balance_cents"] == 290_750
    inc2 = inc.json()
    assert (await client.delete(f"{API}/transactions/{inc2['id']}", token=tok)).status_code == 204
    assert (await detail())["checking_balance_cents"] == -9_250
