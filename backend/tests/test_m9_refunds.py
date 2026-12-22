"""Native refund transactions (kind='refund'): validation, integer-cent math, reports, exports, sync."""

import base64
import csv
import io
import json
import uuid
from datetime import datetime, timedelta, timezone

import pytest

from app.services import simplefin as sf

API = "/api/v1"
PW = "StrongPass123!"
ACCESS_URL = "https://user-abc:secret-pass@bridge.example.com/simplefin"
CLAIM_URL = "https://bridge.example.com/simplefin/claim/tok-m9"


async def account(client) -> str:
    r = await client.post(f"{API}/auth/register", json={"email": f"m9-{uuid.uuid4().hex[:10]}@example.com", "password": PW})
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


async def setup_month(client, tok, year, month, starting_cents=0):
    r = await client.post(
        f"{API}/budgets",
        json={"year": year, "month": month, "seed_default_groups": True, "starting_checking_balance_cents": starting_cents},
        token=tok,
    )
    assert r.status_code == 201, r.body
    b = r.json()
    g = {x["name"]: x for x in b["groups"]}

    async def line(group, name, planned=0, **extra):
        lr = await client.post(
            f"{API}/groups/{g[group]['id']}/line-items", json={"name": name, "planned_cents": planned, **extra}, token=tok
        )
        assert lr.status_code == 201, lr.body
        return lr.json()

    return b, {
        "pay": await line("Income", "Paycheck", 500_000),
        "food": await line("Living", "Groceries", 40_000),
        "clothes": await line("Living", "Clothing", 20_000),
        "fund": await line("Savings", "Car repairs", 10_000, is_sinking_fund=True, sinking_carryover_cents=5_000),
    }


async def tx(client, tok, budget_id, kind, splits, occurred_on="2026-12-05", merchant="Store", **extra):
    body = {
        "budget_id": budget_id,
        "kind": kind,
        "occurred_on": occurred_on,
        "merchant": merchant,
        "total_cents": sum(a for _, a in splits),
        "splits": [{"line_item_id": lid, "amount_cents": a} for lid, a in splits],
        **extra,
    }
    return await client.post(f"{API}/transactions", json=body, token=tok)


def line_of(detail, line_id):
    for g in detail["groups"]:
        for li in g["line_items"]:
            if li["id"] == line_id:
                return li
    raise AssertionError("line not found")


async def detail(client, tok, y=2026, m=12):
    r = await client.get(f"{API}/budgets/{y}/{m}", token=tok)
    assert r.status_code == 200, r.body
    return r.json()


# ------------------------------------------------------------------ validation
async def test_refund_create_validation(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok, 2026, 12)
    r = await tx(client, tok, b["id"], "refund", [(L["clothes"]["id"], 3_000)])
    assert r.status_code == 201, r.body
    assert r.json()["kind"] == "refund" and r.json()["total_cents"] == 3_000
    r = await tx(client, tok, b["id"], "refund", [(L["fund"]["id"], 1_000)])
    assert r.status_code == 201, r.body
    # Refund on an income line item is rejected
    r = await tx(client, tok, b["id"], "refund", [(L["pay"]["id"], 1_000)])
    assert r.status_code == 422, r.body
    # Refund cannot be a liquidity transfer
    r = await tx(client, tok, b["id"], "refund", [(L["clothes"]["id"], 1_000)], is_transfer=True)
    assert r.status_code == 422, r.body
    # Unknown kind still rejected
    r = await tx(client, tok, b["id"], "rebate", [(L["clothes"]["id"], 1_000)])
    assert r.status_code == 422, r.body
    # Filter by kind
    lst = (await client.get(f"{API}/transactions", params={"kind": "refund"}, token=tok)).json()
    assert lst["total"] == 2 and all(t["kind"] == "refund" for t in lst["items"])


# ------------------------------------------------------------------ math
async def test_refund_math_line_items_budget_reports_and_exports(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok, 2026, 12, starting_cents=100_000)
    assert (await tx(client, tok, b["id"], "income", [(L["pay"]["id"], 500_000)])).status_code == 201
    assert (await tx(client, tok, b["id"], "expense", [(L["food"]["id"], 30_000)])).status_code == 201
    assert (await tx(client, tok, b["id"], "expense", [(L["clothes"]["id"], 12_000)])).status_code == 201
    assert (await tx(client, tok, b["id"], "expense", [(L["fund"]["id"], 4_000)])).status_code == 201
    before = await detail(client, tok)
    assert before["actual_spent_cents"] == 46_000
    assert before["checking_balance_cents"] == 100_000 + 500_000 - 46_000

    # Split refund across clothing (3,000) and sinking fund (1,500)
    r = await tx(client, tok, b["id"], "refund", [(L["clothes"]["id"], 3_000), (L["fund"]["id"], 1_500)])
    assert r.status_code == 201, r.body
    # Refund larger than spending in groceries -> net negative
    assert (await tx(client, tok, b["id"], "refund", [(L["food"]["id"], 35_000)])).status_code == 201

    d = await detail(client, tok)
    clothes = line_of(d, L["clothes"]["id"])
    assert clothes["actual_cents"] == 9_000 and clothes["spent_cents"] == 9_000
    assert clothes["remaining_cents"] == 20_000 - 9_000
    food = line_of(d, L["food"]["id"])
    assert food["actual_cents"] == -5_000 and food["remaining_cents"] == 45_000
    fund = line_of(d, L["fund"]["id"])
    assert fund["actual_cents"] == 2_500
    assert fund["sinking_available_cents"] == 5_000 + 10_000 - 2_500
    pay = line_of(d, L["pay"]["id"])
    assert pay["actual_cents"] == 500_000

    assert d["actual_income_cents"] == 500_000  # refunds never inflate income
    assert d["actual_spent_cents"] == 46_000 - 4_500 - 35_000
    assert d["checking_balance_cents"] == 100_000 + 500_000 - 6_500
    # Budget list uses the same math
    lst = (await client.get(f"{API}/budgets", token=tok)).json()
    items = lst["items"] if isinstance(lst, dict) else lst
    row = next(x for x in items if x["id"] == b["id"])
    assert row["checking_balance_cents"] == d["checking_balance_cents"]
    assert row["actual_spent_cents"] == 6_500 and row["actual_income_cents"] == 500_000

    # Spending by category (net of refunds)
    sp = (await client.get(f"{API}/reports/spending", params={"year": 2026, "month": 12}, token=tok)).json()
    assert sp["total_spent_actual_cents"] == 6_500
    assert sp["total_income_actual_cents"] == 500_000
    assert sp["net_actual_cents"] == 500_000 - 6_500
    groups = {g["name"]: g for g in sp["groups"]}
    assert groups["Living"]["actual_cents"] == 4_000
    assert groups["Savings"]["actual_cents"] == 2_500
    assert sum(g["share_bps"] for g in sp["groups"]) == 10_000
    lines = {li["name"]: li for g in sp["groups"] for li in g["line_items"]}
    assert lines["Groceries"]["actual_cents"] == -5_000 and lines["Groceries"]["share_bps"] == 0

    # Month over month
    tr = (await client.get(f"{API}/reports/monthly-trend", params={"months": 3, "end_year": 2026, "end_month": 12}, token=tok)).json()
    dec = next(m for m in tr["months"] if m["month"] == 12)
    assert dec["actual_spent_cents"] == 6_500 and dec["actual_income_cents"] == 500_000

    # Copy next month carries sinking fund balance net of refunds and starting checking incl. refunds
    cp = await client.post(f"{API}/budgets/2027/1/copy-from/2026/12", json={}, token=tok)
    assert cp.status_code in (200, 201), cp.body
    jan = await detail(client, tok, 2027, 1)
    assert line_of(jan, next(li["id"] for g in jan["groups"] for li in g["line_items"] if li["name"] == "Car repairs"))[
        "sinking_carryover_cents"
    ] == 5_000 + 10_000 - 2_500
    assert jan["starting_checking_balance_cents"] == d["checking_balance_cents"]

    # Exports keep kind=refund and net spending
    q = {"scope": "month", "year": 2026, "month": 12}
    csv_text = (await client.get(f"{API}/exports/transactions.csv", params=q, token=tok)).body.decode()
    rows = list(csv.reader(io.StringIO(csv_text)))
    refund_rows = [r for r in rows[1:] if r[3] == "refund"]
    assert len(refund_rows) == 3
    ai = (await client.get(f"{API}/exports/ai-context", params={**q, "format": "json"}, token=tok)).body.decode()
    assert '"refund"' in ai and "Refunds (kind=refund)" in ai
    md = (await client.get(f"{API}/exports/ai-context", params=q, token=tok)).body.decode()
    assert "refund" in md
    budget_csv = (await client.get(f"{API}/exports/budget.csv", params=q, token=tok)).body.decode()
    assert "Groceries" in budget_csv


# ------------------------------------------------------------------ reclassify + merchant rules
async def test_reclassify_income_to_refund_and_merchant_rule(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok, 2026, 12)
    r = await tx(client, tok, b["id"], "income", [(L["pay"]["id"], 2_500)], merchant="Return Depot")
    t = r.json()
    # Switching to refund while keeping the income split is rejected
    bad = await client.patch(f"{API}/transactions/{t['id']}", json={"version": t["version"], "kind": "refund"}, token=tok)
    assert bad.status_code == 422, bad.body
    ok = await client.patch(
        f"{API}/transactions/{t['id']}",
        json={"version": t["version"], "kind": "refund", "splits": [{"line_item_id": L["clothes"]["id"], "amount_cents": 2_500}]},
        token=tok,
    )
    assert ok.status_code == 200, ok.body
    assert ok.json()["kind"] == "refund"
    d = await detail(client, tok)
    assert d["actual_income_cents"] == 0 and d["actual_spent_cents"] == -2_500
    assert line_of(d, L["clothes"]["id"])["actual_cents"] == -2_500
    # Turning a refund into a transfer is rejected
    cur = ok.json()
    bad = await client.patch(f"{API}/transactions/{cur['id']}", json={"version": cur["version"], "is_transfer": True}, token=tok)
    assert bad.status_code == 422, bad.body
    # Back to income with an income line
    back = await client.patch(
        f"{API}/transactions/{cur['id']}",
        json={"version": cur["version"], "kind": "income", "splits": [{"line_item_id": L["pay"]["id"], "amount_cents": 2_500}]},
        token=tok,
    )
    assert back.status_code == 200 and back.json()["kind"] == "income"

    # Merchant rule targeting an expense line applies to new refunds
    rule = await client.post(
        f"{API}/merchant-rules",
        json={"merchant_pattern": "Return Depot", "match_type": "contains", "category_group_name": "Living", "line_item_name": "Clothing"},
        token=tok,
    )
    assert rule.status_code in (200, 201), rule.body
    body = {"budget_id": b["id"], "kind": "refund", "occurred_on": "2026-12-09", "merchant": "RETURN DEPOT #4", "total_cents": 700}
    r = await client.post(f"{API}/transactions", json=body, token=tok)
    assert r.status_code == 201, r.body
    assert r.json()["splits"][0]["line_item_id"] == L["clothes"]["id"]


# ------------------------------------------------------------------ isolation
async def test_refunds_are_per_user_isolated(client, clean_tables):
    a = await account(client)
    btok = await account(client)
    ba, LA = await setup_month(client, a, 2026, 12)
    bb, LB = await setup_month(client, btok, 2026, 12)
    r = await tx(client, a, ba["id"], "refund", [(LA["clothes"]["id"], 1_234)])
    t = r.json()
    # B cannot read, edit or delete A's refund
    assert (await client.get(f"{API}/transactions/{t['id']}", token=btok)).status_code == 404
    assert (await client.patch(f"{API}/transactions/{t['id']}", json={"version": 1, "memo": "x"}, token=btok)).status_code == 404
    assert (await client.delete(f"{API}/transactions/{t['id']}", token=btok)).status_code == 404
    # B cannot assign a refund to A's line item
    assert (await tx(client, btok, bb["id"], "refund", [(LA["clothes"]["id"], 100)])).status_code == 422
    assert (await tx(client, btok, ba["id"], "refund", [(LB["clothes"]["id"], 100)])).status_code == 404
    lst = (await client.get(f"{API}/transactions", params={"kind": "refund"}, token=btok)).json()
    assert lst["total"] == 0
    db_ = await detail(client, btok)
    assert db_["actual_spent_cents"] == 0


# ------------------------------------------------------------------ SimpleFIN pending -> posted
class FakeBridge:
    def __init__(self):
        self.accounts = [{"id": "CHK1", "name": "Everyday Checking", "currency": "USD", "balance": "1234.56",
                          "balance-date": 0, "transactions": []}]

    async def __call__(self, url, *, method, headers=None, timeout):
        if method == "POST":
            return 200, ACCESS_URL.encode()
        return 200, json.dumps({"errlist": [], "accounts": self.accounts}).encode()


@pytest.fixture
def bridge(monkeypatch):
    fake = FakeBridge()
    monkeypatch.setattr(sf, "http_request", fake)
    monkeypatch.setattr(sf, "_resolve", lambda host: ["8.8.8.8"])
    return fake


async def test_simplefin_pending_refund_preserved_when_posted(client, clean_tables, bridge):
    tok = await account(client)
    r = await client.post(f"{API}/simplefin/connect", json={"setup_token": base64.b64encode(CLAIM_URL.encode()).decode()}, token=tok)
    assert r.status_code == 200, r.body
    now = datetime.now(timezone.utc)
    b, L = await setup_month(client, tok, now.year, now.month)
    day = lambda n: int((now - timedelta(days=n)).timestamp())

    bridge.accounts[0]["transactions"] = [
        {"id": "PEND-A", "posted": 0, "transacted_at": day(2), "amount": "30.00", "description": "Shoe Store", "pending": True},
        {"id": "PEND-B", "posted": 0, "transacted_at": day(2), "amount": "12.00", "description": "Gadget Shop", "pending": True},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 2
    items = {t["merchant"]: t for t in (await client.get(f"{API}/transactions", params={"budget_id": b["id"]}, token=tok)).json()["items"]}
    for name, lid in (("Shoe Store", L["clothes"]["id"]), ("Gadget Shop", L["food"]["id"])):
        t = items[name]
        assert t["kind"] == "income"
        rr = await client.patch(
            f"{API}/transactions/{t['id']}",
            json={"version": t["version"], "kind": "refund", "splits": [{"line_item_id": lid, "amount_cents": t["total_cents"]}]},
            token=tok,
        )
        assert rr.status_code == 200, rr.body

    # A posts with the same id; B posts with a changed id.
    bridge.accounts[0]["transactions"] = [
        {"id": "PEND-A", "posted": day(1), "amount": "30.00", "description": "Shoe Store"},
        {"id": "POSTED-B", "posted": day(1), "amount": "12.00", "description": "GADGET SHOP LLC"},
    ]
    res = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert res["imported_count"] == 0, res
    items = {t["merchant"]: t for t in (await client.get(f"{API}/transactions", params={"budget_id": b["id"]}, token=tok)).json()["items"]}
    assert len(items) == 2
    for name, lid in (("Shoe Store", L["clothes"]["id"]), ("Gadget Shop", L["food"]["id"])):
        assert items[name]["kind"] == "refund", items[name]
        assert items[name]["is_pending"] is False
        assert items[name]["splits"][0]["line_item_id"] == lid
    d = (await client.get(f"{API}/budgets/{now.year}/{now.month}", token=tok)).json()
    assert d["actual_income_cents"] == 0 and d["actual_spent_cents"] == -4_200
