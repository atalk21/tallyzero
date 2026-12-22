"""Exports: transactions CSV, budget CSV, AI budget context (Markdown/JSON), isolation, secret hygiene."""

import base64
import csv
import io
import json
import uuid
from datetime import datetime, timezone

import pyotp
import pytest
from sqlalchemy import text

from app.services import export_service as ex
from app.services import simplefin as sf

pytestmark = pytest.mark.asyncio

PW = "CorrectHorse9!"
API = "/api/v1"
ACCESS_URL = "https://export-user:export-secret@bridge.example.com/simplefin"


async def account(client, prefix="exp"):
    addr = f"{prefix}-{uuid.uuid4().hex[:10]}@example.com"
    r = await client.post(f"{API}/auth/register", json={"email": addr, "password": PW})
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


def problem(resp, status):
    assert resp.status_code == status, (resp.status_code, resp.body)
    return resp.json()


async def make_month(client, tok, year, month, names):
    """Create a budget with default groups and the given line items: {key: (group, name, planned, extra)}."""
    b = (await client.post(f"{API}/budgets", json={"year": year, "month": month, "seed_default_groups": True}, token=tok)).json()
    g = {x["name"]: x for x in b["groups"]}
    lines = {}
    for key, (group, name, planned, extra) in names.items():
        r = await client.post(
            f"{API}/groups/{g[group]['id']}/line-items", json={"name": name, "planned_cents": planned, **extra}, token=tok
        )
        assert r.status_code == 201, r.body
        lines[key] = r.json()
    return b, lines


BASE_LINES = {
    "pay": ("Income", "Paycheck", 500_000, {}),
    "rent": ("Housing", "Rent", 150_000, {}),
    "food": ("Living", "Groceries", 60_000, {}),
    "home": ("Living", "Household", 20_000, {}),
    "fund": ("Sinking Funds", "Car repairs", 15_000, {"is_sinking_fund": True}),
    "save": ("Savings", "Emergency", 255_000, {}),
}


async def tx(client, tok, budget_id, kind, splits, occurred_on, merchant, memo=None):
    body = {
        "budget_id": budget_id,
        "kind": kind,
        "occurred_on": occurred_on,
        "merchant": merchant,
        "total_cents": sum(a for _, a in splits),
        "splits": [{"line_item_id": lid, "amount_cents": a} for lid, a in splits],
    }
    if memo is not None:
        body["memo"] = memo
    r = await client.post(f"{API}/transactions", json=body, token=tok)
    assert r.status_code == 201, r.body
    return r.json()


async def seed_user_a(client, tok):
    """May 2026 and June 2026 budgets with income, expenses, a split and a sinking fund."""
    may, L = await make_month(client, tok, 2026, 5, BASE_LINES)
    await tx(client, tok, may["id"], "income", [(L["pay"]["id"], 500_000)], "2026-05-01", "Employer")
    await tx(client, tok, may["id"], "expense", [(L["rent"]["id"], 150_000)], "2026-05-02", "Landlord")
    await tx(
        client, tok, may["id"], "expense",
        [(L["food"]["id"], 4_250), (L["home"]["id"], 1_575)], "2026-05-15", "Big Box Store", memo="weekly run",
    )
    await tx(client, tok, may["id"], "expense", [(L["food"]["id"], 60_000)], "2026-05-20", "Grocer")
    june_lines = dict(BASE_LINES)
    june, J = await make_month(client, tok, 2026, 6, june_lines)
    await tx(client, tok, june["id"], "income", [(J["pay"]["id"], 480_000)], "2026-06-01", "Employer")
    await tx(client, tok, june["id"], "expense", [(J["food"]["id"], 12_345)], "2026-06-03", "Market")
    r = await client.post(
        f"{API}/recurring-bills",
        json={"name": "Internet", "category_group_name": "Housing", "amount_cents": 7_999, "due_day": 12},
        token=tok,
    )
    assert r.status_code == 201, r.body
    return may, L, june, J


def parse_csv(resp):
    rows = list(csv.reader(io.StringIO(resp.body.decode("utf-8"))))
    return rows[0], rows[1:]


# ================================================================ transactions.csv
async def test_transactions_csv_headers_splits_amounts_and_sorting(client, clean_tables):
    tok = await account(client)
    await seed_user_a(client, tok)
    r = await client.get(f"{API}/exports/transactions.csv", params={"scope": "all"}, token=tok)
    assert r.status_code == 200, r.body
    assert r.headers["content-type"] == "text/csv; charset=utf-8"
    assert r.headers["content-disposition"] == 'attachment; filename="tallyzero-transactions-all.csv"'
    header, rows = parse_csv(r)
    assert header == ["date", "budget_month", "payee", "kind", "is_transfer", "is_pending", "amount", "category_group", "line_item",
                      "is_split", "transaction_total", "memo"]
    # 6 transactions, one split into 2 -> 7 rows
    assert len(rows) == 7
    dates = [row[0] for row in rows]
    assert dates == sorted(dates, reverse=True)
    split_rows = [row for row in rows if row[2] == "Big Box Store"]
    assert len(split_rows) == 2
    by_line = {row[8]: row for row in split_rows}
    assert by_line["Groceries"][4] == "false" and by_line["Groceries"][5] == "false" and by_line["Groceries"][6] == "42.50" and by_line["Groceries"][7] == "Living"
    assert by_line["Household"][6] == "15.75"
    for row in split_rows:
        assert row[9] == "true" and row[10] == "58.25" and row[11] == "weekly run" and row[1] == "2026-05"
    rent = next(row for row in rows if row[2] == "Landlord")
    assert rent[3] == "expense" and rent[4] == "false" and rent[6] == "1500.00" and rent[9] == "false" and rent[10] == "1500.00"
    pay = [row for row in rows if row[3] == "income"]
    assert {row[6] for row in pay} == {"5000.00", "4800.00"}


async def test_transactions_csv_scope_month_and_empty_scope(client, clean_tables):
    tok = await account(client)
    await seed_user_a(client, tok)
    r = await client.get(
        f"{API}/exports/transactions.csv", params={"scope": "month", "year": 2026, "month": 6}, token=tok
    )
    assert r.status_code == 200
    assert "tallyzero-transactions-month-2026-06.csv" in r.headers["content-disposition"]
    _, rows = parse_csv(r)
    assert {row[1] for row in rows} == {"2026-06"} and len(rows) == 2

    # scope=month without year/month defaults to the latest budget month (June)
    r = await client.get(f"{API}/exports/transactions.csv", params={"scope": "month"}, token=tok)
    _, rows = parse_csv(r)
    assert {row[1] for row in rows} == {"2026-06"}

    # Empty scope: header only
    r = await client.get(
        f"{API}/exports/transactions.csv", params={"scope": "month", "year": 2025, "month": 1}, token=tok
    )
    header, rows = parse_csv(r)
    assert header[0] == "date" and rows == []
    r = await client.get(f"{API}/exports/budget.csv", params={"scope": "month", "year": 2025, "month": 1}, token=tok)
    header, rows = parse_csv(r)
    assert header[0] == "budget_month" and rows == []


async def test_default_scope_and_validation(client, clean_tables):
    tok = await account(client)
    await seed_user_a(client, tok)
    r = await client.get(f"{API}/exports/budget.csv", token=tok)
    assert r.status_code == 200
    assert "last-3-months" in r.headers["content-disposition"] or "last_3_months" in r.headers["content-disposition"]
    problem(await client.get(f"{API}/exports/budget.csv", params={"scope": "week"}, token=tok), 422)
    problem(await client.get(f"{API}/exports/budget.csv", params={"scope": "month", "year": 2026}, token=tok), 422)
    problem(await client.get(f"{API}/exports/budget.csv", params={"month": 13}, token=tok), 422)
    problem(await client.get(f"{API}/exports/ai-context", params={"format": "pdf"}, token=tok), 422)
    for path in ("transactions.csv", "budget.csv", "ai-context"):
        assert (await client.get(f"{API}/exports/{path}")).status_code == 401


async def test_last_n_months_windows_end_at_latest_budget(client, clean_tables):
    tok = await account(client)
    for (y, m) in [(2025, 1), (2026, 3), (2026, 5), (2026, 6)]:
        await make_month(client, tok, y, m, {})
    r = await client.get(f"{API}/exports/ai-context", params={"scope": "last_3_months", "format": "json"}, token=tok)
    data = r.json()
    assert data["scope"]["months_included"] == ["2026-05", "2026-06"]
    r = await client.get(f"{API}/exports/ai-context", params={"scope": "last_6_months", "format": "json"}, token=tok)
    assert r.json()["scope"]["months_included"] == ["2026-03", "2026-05", "2026-06"]
    r = await client.get(f"{API}/exports/ai-context", params={"scope": "last_12_months", "format": "json"}, token=tok)
    assert r.json()["scope"]["months_included"] == ["2026-03", "2026-05", "2026-06"]
    r = await client.get(f"{API}/exports/ai-context", params={"scope": "all", "format": "json"}, token=tok)
    assert r.json()["scope"]["months_included"] == ["2025-01", "2026-03", "2026-05", "2026-06"]
    # Anchored window
    r = await client.get(
        f"{API}/exports/ai-context",
        params={"scope": "last_3_months", "year": 2026, "month": 4, "format": "json"}, token=tok,
    )
    assert r.json()["scope"]["months_included"] == ["2026-03"]


async def test_csv_formula_injection_is_neutralised_but_numbers_untouched():
    assert ex.csv_safe("=HYPERLINK(1)") == "'=HYPERLINK(1)"
    assert ex.csv_safe("+cmd") == "'+cmd"
    assert ex.csv_safe("@SUM(A1)") == "'@SUM(A1)"
    assert ex.csv_safe("-2+3+cmd|' /C calc'!A0") == "'-2+3+cmd|' /C calc'!A0"
    assert ex.csv_safe("\t=1") == "'\t=1"
    assert ex.csv_safe("-12.50") == "-12.50"
    assert ex.csv_safe("Grocer, Inc.") == "Grocer, Inc."
    assert ex.dollars(-4210) == "-42.10" and ex.dollars(5) == "0.05"
    assert ex.money(123456) == "$1,234.56" and ex.money(-4210) == "-$42.10"
    assert ex.percent_tenths(1, 3) == 333 and ex.percent_tenths(2, 3) == 667 and ex.percent_tenths(5, 0) is None


async def test_transactions_csv_sanitises_payee_and_memo(client, clean_tables):
    tok = await account(client)
    may, L = await make_month(client, tok, 2026, 5, BASE_LINES)
    await tx(client, tok, may["id"], "expense", [(L["food"]["id"], 100)], "2026-05-04", "=1+1", memo="@evil")
    await tx(client, tok, may["id"], "expense", [(L["food"]["id"], 250)], "2026-05-05", "Refund, partial", memo="-note")
    r = await client.get(f"{API}/exports/transactions.csv", params={"scope": "all"}, token=tok)
    _, rows = parse_csv(r)
    by_amt = {row[6]: row for row in rows}
    assert by_amt["1.00"][2] == "'=1+1" and by_amt["1.00"][11] == "'@evil"
    assert by_amt["2.50"][2] == "Refund, partial" and by_amt["2.50"][11] == "'-note"


# ================================================================ budget.csv
async def test_budget_csv_planned_actual_remaining_and_sinking_carryover(client, clean_tables):
    tok = await account(client)
    may, L, june, J = await seed_user_a(client, tok)
    # Carry the sinking fund into June via copy
    r = await client.get(f"{API}/exports/budget.csv", token=tok)  # smoke: default scope works
    assert r.status_code == 200

    r = await client.get(f"{API}/exports/budget.csv", params={"scope": "all"}, token=tok)
    assert r.headers["content-type"] == "text/csv; charset=utf-8"
    assert r.headers["content-disposition"] == 'attachment; filename="tallyzero-budget-all.csv"'
    header, rows = parse_csv(r)
    assert header == ["budget_month", "group_name", "group_kind", "line_item", "is_sinking_fund", "carryover",
                      "planned", "actual", "remaining", "percent_used"]
    assert len(rows) == 12
    assert [row[0] for row in rows] == ["2026-05"] * 6 + ["2026-06"] * 6
    may_rows = {row[3]: row for row in rows if row[0] == "2026-05"}
    food = may_rows["Groceries"]
    # 42.50 + 600.00 = 642.50 spent against 600.00 planned
    assert food[1] == "Living" and food[2] == "expense"
    assert food[6] == "600.00" and food[7] == "642.50" and food[8] == "-42.50"
    assert food[9] == "107.1"
    assert may_rows["Household"][7] == "15.75" and may_rows["Household"][8] == "184.25"
    fund = may_rows["Car repairs"]
    assert fund[4] == "true" and fund[5] == "0.00" and fund[6] == "150.00" and fund[8] == "150.00"
    assert may_rows["Rent"][4] == "false" and may_rows["Rent"][9] == "100.0"
    assert may_rows["Paycheck"][2] == "income" and may_rows["Paycheck"][7] == "5000.00"


async def test_budget_csv_reports_sinking_fund_carryover_after_copy(client, clean_tables):
    tok = await account(client)
    may, L = await make_month(client, tok, 2026, 5, BASE_LINES)
    await tx(client, tok, may["id"], "expense", [(L["fund"]["id"], 5_000)], "2026-05-09", "Mechanic")
    r = await client.post(f"{API}/budgets/2026/6/copy-from/2026/5", json={}, token=tok)
    assert r.status_code in (200, 201), r.body
    r = await client.get(f"{API}/exports/budget.csv", params={"scope": "month", "year": 2026, "month": 6}, token=tok)
    _, rows = parse_csv(r)
    fund = next(row for row in rows if row[3] == "Car repairs")
    assert fund[4] == "true" and fund[5] == "100.00"  # 0 + 150.00 - 50.00


# ================================================================ AI context
async def test_ai_context_markdown_contents(client, clean_tables):
    tok = await account(client)
    await seed_user_a(client, tok)
    r = await client.get(f"{API}/exports/ai-context", params={"scope": "all"}, token=tok)
    assert r.status_code == 200
    assert r.headers["content-type"] == "text/markdown; charset=utf-8"
    assert r.headers["content-disposition"] == 'attachment; filename="tallyzero-ai-context-all.md"'
    md = r.body.decode()
    for needle in [
        "## 1. AI Context & Methodology", "Exported at (UTC)", "Currency:** USD",
        "Left to Budget = Planned Income - Planned Expenses & Savings",
        "Checking Balance (reconciliation) = Starting Checking Balance + Actual Income Received - Actual Expenses Paid + Transfers In - Transfers Out",
        "Sinking funds", "integer cents",
        "## 2. Cross-Month Overview", "## 3. Category & Spending Highlights",
        "## 4. Recurring Bills & Sinking Funds", "## 5. Detailed Monthly Budgets",
        "## 6. Full Transaction Ledger", "## 7. Suggested Questions",
    ]:
        assert needle in md, needle
    # May: income 5000 received; spent 1500 + 58.25 + 600 = 2158.25 -> checking 2841.75
    assert "$2,841.75" in md
    # June spending 123.45 vs May 2158.25 -> change -2034.80
    assert "-$2,034.80" in md
    assert "Internet" in md and "$79.99" in md
    assert "[Sinking Fund, carryover $0.00" in md
    assert "Groceries" in md and "Big Box Store" in md
    assert "Split: Living / Groceries $42.50; Living / Household $15.75" in md
    assert "Over-budget line items" in md
    assert "| 2026-05 | Living | Groceries |" in md
    # Newest first within a month: May 20 before May 15
    ledger = md.split("## 6. Full Transaction Ledger")[1]
    assert ledger.index("2026-05-20") < ledger.index("2026-05-15")


async def test_ai_context_json_structure(client, clean_tables):
    tok = await account(client)
    await seed_user_a(client, tok)
    r = await client.get(f"{API}/exports/ai-context", params={"scope": "last_3_months", "format": "json"}, token=tok)
    assert r.status_code == 200
    assert r.headers["content-type"] == "application/json; charset=utf-8"
    assert r.headers["content-disposition"].endswith('.json"')
    d = r.json()
    assert d["schema_version"] == "tallyzero-ai-context/1"
    assert d["exported_at"].endswith("Z")
    assert d["currency"] == "USD"
    assert "Left to Budget" in " ".join(d["methodology_context"]["rules"])
    assert d["scope"]["scope"] == "last_3_months"
    assert [m["month"] for m in d["months"]] == ["2026-05", "2026-06"]
    may = d["months"][0]
    s = may["summary"]
    assert s["actual_income_cents"] == 500_000 and s["actual_income"] == "$5,000.00"
    assert s["actual_spent_cents"] == 215_825
    assert s["checking_balance_cents"] == 284_175 and s["checking_balance"] == "$2,841.75"
    assert s["left_to_budget_cents"] == 0 and s["status"] == "balanced"
    june = d["months"][1]["summary"]
    assert june["spending_change_cents"] == 12_345 - 215_825
    living = next(g for g in may["groups"] if g["name"] == "Living")
    food = next(li for li in living["line_items"] if li["name"] == "Groceries")
    assert food["actual_cents"] == 64_250 and food["remaining_cents"] == -4_250
    split = next(t for t in may["transactions"] if t["payee"] == "Big Box Store")
    assert split["is_split"] is True and len(split["splits"]) == 2
    assert sum(sp["amount_cents"] for sp in split["splits"]) == split["amount_cents"] == 5_825
    assert [t["date"] for t in may["transactions"]] == sorted([t["date"] for t in may["transactions"]], reverse=True)
    assert d["recurring_bills"][0]["name"] == "Internet" and d["recurring_bills"][0]["amount"] == "$79.99"
    assert any(f["name"] == "Car repairs" for f in d["sinking_funds"])
    assert d["highlights"]["over_budget_line_items"][0]["line_item"] == "Groceries"
    assert d["highlights"]["largest_expenses"][0]["amount_cents"] == 150_000
    assert d["overview"][0]["month"] == "2026-05"


async def test_ai_context_empty_account(client, clean_tables):
    tok = await account(client)
    r = await client.get(f"{API}/exports/ai-context", token=tok)
    assert r.status_code == 200 and "No budgets exist" in r.body.decode()
    r = await client.get(f"{API}/exports/ai-context", params={"format": "json"}, token=tok)
    assert r.json()["months"] == []


# ================================================================ isolation & secrets
A_MARKERS = ["AlphaSecretPayee", "AlphaOnlyLine", "AlphaOnlyGroup", "AlphaBill", "AlphaMemo"]


async def seed_marked_user_a(client, tok):
    b = (await client.post(f"{API}/budgets", json={"year": 2026, "month": 5, "seed_default_groups": False}, token=tok)).json()
    g = (await client.post(f"{API}/budgets/{b['id']}/groups", json={"name": "AlphaOnlyGroup", "kind": "expense"}, token=tok)).json()
    li = (await client.post(f"{API}/groups/{g['id']}/line-items", json={"name": "AlphaOnlyLine", "planned_cents": 1000}, token=tok)).json()
    await tx(client, tok, b["id"], "expense", [(li["id"], 777)], "2026-05-05", "AlphaSecretPayee", memo="AlphaMemo")
    r = await client.post(f"{API}/recurring-bills", json={"name": "AlphaBill", "amount_cents": 100, "due_day": 1}, token=tok)
    assert r.status_code == 201, r.body


EXPORTS = [
    ("transactions.csv", {}),
    ("budget.csv", {}),
    ("ai-context", {}),
    ("ai-context", {"format": "json"}),
]


async def test_exports_are_isolated_per_user(client, clean_tables):
    tok_a = await account(client, "a")
    tok_b = await account(client, "b")
    await seed_marked_user_a(client, tok_a)
    bb = (await client.post(f"{API}/budgets", json={"year": 2026, "month": 5, "seed_default_groups": True}, token=tok_b)).json()
    assert bb["id"]
    for path, params in EXPORTS:
        for scope in ("all", "month", "last_3_months", "last_12_months"):
            ra = await client.get(f"{API}/exports/{path}", params={**params, "scope": scope}, token=tok_a)
            assert ra.status_code == 200
            assert "AlphaOnlyLine" in ra.body.decode() or path == "transactions.csv" and "AlphaSecretPayee" in ra.body.decode()
            rb = await client.get(f"{API}/exports/{path}", params={**params, "scope": scope}, token=tok_b)
            assert rb.status_code == 200
            body = rb.body.decode()
            for marker in A_MARKERS:
                assert marker not in body, (path, scope, marker)
            assert "7.77" not in body and "$7.77" not in body


async def test_exports_never_contain_secrets(client, session, clean_tables, monkeypatch):
    tok = await account(client)
    await seed_user_a(client, tok)

    async def fake_http(url, *, method, headers=None, timeout):
        if method == "POST":
            return 200, ACCESS_URL.encode()
        return 200, json.dumps({"accounts": []}).encode()

    monkeypatch.setattr(sf, "http_request", fake_http)
    monkeypatch.setattr(sf, "_resolve", lambda host: ["8.8.8.8"])
    setup = base64.b64encode(b"https://bridge.example.com/simplefin/claim/x").decode()
    r = await client.post(f"{API}/simplefin/connect", json={"setup_token": setup}, token=tok)
    assert r.status_code == 200, r.body

    s = (await client.post(f"{API}/auth/2fa/setup", json={"label": "Phone"}, token=tok)).json()
    e = (await client.post(
        f"{API}/auth/2fa/enable", json={"code": pyotp.TOTP(s["secret"]).now(), "device_id": s["device_id"]}, token=tok
    )).json()
    recovery = e["recovery_codes"]
    assert recovery

    secrets = [s["secret"], ACCESS_URL, "export-secret", *recovery]
    for table, col in [
        ("users", "password_hash"),
        ("users", "totp_secret_enc"),
        ("simplefin_connections", "access_url_enc"),
        ("totp_recovery_codes", "code_hash"),
        ("refresh_tokens", "token_hash"),
    ]:
        try:
            vals = (await session.execute(text(f"SELECT {col} FROM {table}"))).scalars().all()
        except Exception:
            await session.rollback()
            continue
        secrets.extend(v for v in vals if v)
    secrets = [str(x) for x in secrets if x]
    assert any(x.startswith("$argon2") for x in secrets)

    for path, params in EXPORTS:
        for scope in ("all", "month", "last_6_months"):
            r = await client.get(f"{API}/exports/{path}", params={**params, "scope": scope}, token=tok)
            assert r.status_code == 200, r.body
            body = r.body.decode()
            for sec in secrets:
                assert sec not in body, (path, scope, sec[:12])
            for word in ("password_hash", "totp_secret", "access_url", "refresh_token", "$argon2", "argon2"):
                assert word not in body, (path, word)
