"""Tests for personal-name scrubbing in AI exports and multi-month CSV import."""

import json
import uuid

import pytest

from app.services import export_service as ex

PW = "CorrectHorse9!"
API = "/api/v1"


async def register_user(client, *, email: str | None = None, display_name: str | None = None) -> str:
    addr = email or f"m11-{uuid.uuid4().hex[:10]}@example.com"
    payload = {"email": addr, "password": PW}
    if display_name is not None:
        payload["display_name"] = display_name
    r = await client.post(f"{API}/auth/register", json=payload)
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


async def create_budget(client, tok, year: int, month: int) -> dict:
    r = await client.post(
        f"{API}/budgets",
        json={"year": year, "month": month, "seed_default_groups": True},
        token=tok,
    )
    assert r.status_code == 201, r.body
    return r.json()


async def add_line(client, tok, group_id: str, name: str, planned_cents: int = 0) -> dict:
    r = await client.post(
        f"{API}/groups/{group_id}/line-items",
        json={"name": name, "planned_cents": planned_cents},
        token=tok,
    )
    assert r.status_code == 201, r.body
    return r.json()


# ====================================================================== 1. Personal-name scrubbing
def test_sanitize_bank_personal_name_labels_and_extra_names():
    # Bank personal-name tags stripped cleanly
    assert ex.sanitize_text_for_ai("ACH DEBIT INDIVIDUAL NAME: ALEX MORGAN CO ID: 998877") == "ACH DEBIT"
    assert ex.sanitize_text_for_ai("CREDIT UNION MEMBER NAME: JANE DOE REF# 123456") == "CREDIT UNION"
    assert ex.sanitize_text_for_ai("TRANSFER ACCT HOLDER: JOHN DOE TRACE 99887766") == "TRANSFER"
    assert ex.sanitize_text_for_ai("WIRE PAYEE NAME: BOB JONES") == "WIRE"
    assert ex.sanitize_text_for_ai("DIRECT DEP NAME: ALICE JOHNSON SEC PPD") == "DIRECT DEP"

    # Merchant containing "Name" without a colon is NOT stripped
    assert ex.sanitize_text_for_ai("Namecheap Domain Renewal") == "Namecheap Domain Renewal"
    assert ex.sanitize_text_for_ai("No Name Pizza") == "No Name Pizza"

    # Empty after scrubbing falls back to [Redacted]
    assert ex.sanitize_text_for_ai("INDIVIDUAL NAME: ALEX MORGAN") == "[Redacted]"

    # Owner display_name + reversed forms + individual parts
    owner_terms = ex.extract_user_name_terms("Alex Morgan", "alex.morgan@example.com")
    assert "Alex Morgan" in owner_terms
    assert ex.sanitize_text_for_ai("Zelle from Alex Morgan for dinner", owner_terms) == "Zelle from [Name] for dinner"
    assert ex.sanitize_text_for_ai("ACH MORGAN, ALEX PAYROLL", owner_terms) == "ACH [Name] PAYROLL"
    assert ex.sanitize_text_for_ai("MORGAN ALEX TRANSFER", owner_terms) == "[Name] TRANSFER"
    assert ex.sanitize_text_for_ai("Reimbursement to Alex", owner_terms) == "Reimbursement to [Name]"
    assert ex.sanitize_text_for_ai("Corner Grocery Market", owner_terms) == "Corner Grocery Market"

    # Email-derived name parts even when display_name is None
    email_terms = ex.extract_user_name_terms(None, "jordan.parker@example.com")
    assert ex.sanitize_text_for_ai("Venmo from Jordan Parker", email_terms) == "Venmo from [Name]"

    # Custom redact_names (comma and newline separated)
    custom = ex.parse_redact_names("Maria Alvarez, Acme Robotics\nDavid Chen")
    assert custom == ["Maria Alvarez", "Acme Robotics", "David Chen"]
    cleaned = ex.sanitize_text_for_ai("Venmo to Alvarez, Maria for groceries", owner_terms + custom)
    assert cleaned == "Venmo to [Name] for groceries"
    assert "Maria" not in cleaned
    assert "Alvarez" not in cleaned


@pytest.mark.asyncio
async def test_ai_exports_scrub_owner_and_custom_names_without_touching_db_or_csv(client):
    uniq = uuid.uuid4().hex[:6]
    email = f"alex.morgan.{uniq}@example.com"
    tok = await register_user(client, email=email, display_name="Alex Morgan")

    b = await create_budget(client, tok, 2026, 11)
    living = next(g for g in b["groups"] if g["name"] == "Living")
    groceries = await add_line(client, tok, living["id"], "Groceries", 50_000)

    # Create a transaction containing owner name, reversed owner name, bank NAME: tag, and spouse name
    tx_resp = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b["id"],
            "kind": "expense",
            "occurred_on": "2026-11-12",
            "merchant": "Corner Market - Alex Morgan",
            "memo": "Paid by MORGAN, ALEX and Sarah Thompson INDIVIDUAL NAME: ALEX MORGAN",
            "total_cents": 12_500,
            "splits": [
                {
                    "line_item_id": groceries["id"],
                    "amount_cents": 12_500,
                    "memo": "Split with Sarah Thompson for Alex",
                }
            ],
        },
        token=tok,
    )
    assert tx_resp.status_code == 201, tx_resp.body
    tx_id = tx_resp.json()["id"]

    # 1. Markdown AI export with custom redact_names
    md_resp = await client.get(
        f"{API}/exports/ai-context",
        params={"scope": "month", "year": 2026, "month": 11, "format": "markdown", "redact_names": "Sarah Thompson"},
        token=tok,
    )
    assert md_resp.status_code == 200
    md = md_resp.body.decode("utf-8")
    for forbidden in ("Alex", "Morgan", "MORGAN", "Sarah", "Thompson"):
        assert forbidden not in md, f"Leaked {forbidden!r} in Markdown export"
    ledger_section = md.split("## 6. Full Transaction Ledger", 1)[1]
    assert "INDIVIDUAL NAME" not in ledger_section
    assert "Corner Market" in ledger_section
    assert "[Name]" in ledger_section
    assert "redact_names" in md
    assert "account-owner personal names" in md

    # 2. JSON AI export with custom redact_names
    js_resp = await client.get(
        f"{API}/exports/ai-context",
        params={"scope": "month", "year": 2026, "month": 11, "format": "json", "redact_names": "Sarah Thompson"},
        token=tok,
    )
    assert js_resp.status_code == 200
    js_text = js_resp.body.decode("utf-8")
    for forbidden in ("Alex", "Morgan", "MORGAN", "Sarah", "Thompson"):
        assert forbidden not in js_text, f"Leaked {forbidden!r} in JSON export"
    doc = json.loads(js_text)
    tx_doc = doc["months"][0]["transactions"][0]
    assert "Corner Market" in tx_doc["payee"]
    assert "INDIVIDUAL NAME" not in tx_doc["memo"]
    assert "[Name]" in tx_doc["memo"]
    assert "[Name]" in tx_doc["splits"][0]["memo"]
    assert "Corner Market" in doc["highlights"]["largest_expenses"][0]["payee"]
    assert "Alex" not in doc["highlights"]["largest_expenses"][0]["payee"]

    # 3. DB transaction is untouched
    get_tx = await client.get(f"{API}/transactions/{tx_id}", token=tok)
    assert get_tx.status_code == 200
    assert "Alex Morgan" in get_tx.json()["merchant"]
    assert "Sarah Thompson" in get_tx.json()["memo"]

    # 4. Standard CSV export is untouched
    csv_resp = await client.get(
        f"{API}/exports/transactions.csv",
        params={"scope": "month", "year": 2026, "month": 11},
        token=tok,
    )
    assert csv_resp.status_code == 200
    csv_text = csv_resp.body.decode("utf-8")
    assert "Alex Morgan" in csv_text
    assert "Sarah Thompson" in csv_text


# ====================================================================== 2. Multi-month CSV import
@pytest.mark.asyncio
async def test_multimonth_csv_preview_and_commit_auto_routes_and_creates_budgets(client):
    tok = await register_user(client)

    # Pre-create only 2026-01 with a custom line item and a saved merchant rule
    b_jan = await create_budget(client, tok, 2026, 1)
    living_jan = next(g for g in b_jan["groups"] if g["name"] == "Living")
    groceries_jan = await add_line(client, tok, living_jan["id"], "Groceries", 40_000)

    # Create a merchant rule: "Trader Joe" -> Living / Groceries
    rule_resp = await client.post(
        f"{API}/merchant-rules",
        json={
            "merchant_pattern": "Trader Joe",
            "match_type": "contains",
            "category_group_name": "Living",
            "line_item_name": "Groceries",
        },
        token=tok,
    )
    assert rule_resp.status_code == 201, rule_resp.body

    csv_data = (
        "Date,Merchant,Amount,Type,Memo\n"
        "2026-01-05,Trader Joe's,-85.40,expense,Weekly groceries\n"
        "2026-01-15,Acme Payroll,2500.00,income,Paycheck\n"
        "2026-02-03,Corner Coffee,-6.75,expense,Latte\n"
        "2026-02-10,Target Store,24.50,refund,Returned item\n"
        "2026-03-01,City Utilities,-120.00,expense,Electric\n"
        "2026-03-15,Acme Payroll,2500.00,income,Paycheck\n"
    )

    # Preview without budget_id and auto_route_by_date=False -> 422
    bad_prev = await client.post(
        f"{API}/transactions/import-csv/preview",
        json={"csv_text": csv_data, "auto_route_by_date": False},
        token=tok,
    )
    assert bad_prev.status_code == 422

    # Preview with auto_route_by_date=True (no budget_id required!)
    prev_resp = await client.post(
        f"{API}/transactions/import-csv/preview",
        json={"csv_text": csv_data, "auto_route_by_date": True},
        token=tok,
    )
    assert prev_resp.status_code == 200, prev_resp.body
    prev = prev_resp.json()
    assert prev["valid_count"] == 6
    assert prev["duplicate_count"] == 0
    assert prev["error_count"] == 0

    # Verify refund kind alias parsed properly
    refund_row = next(r for r in prev["rows"] if r["merchant"] == "Target Store")
    assert refund_row["kind"] == "refund"
    assert refund_row["total_cents"] == 2450

    # Verify months summary
    months = prev["months"]
    assert [(m["year"], m["month"], m["budget_exists"], m["valid_count"]) for m in months] == [
        (2026, 1, True, 2),
        (2026, 2, False, 2),
        (2026, 3, False, 2),
    ]
    assert months[0]["budget_id"] == b_jan["id"]
    assert months[1]["budget_id"] is None

    # Commit all 6 rows in one request
    commit_rows = [
        {
            "occurred_on": r["occurred_on"],
            "merchant": r["merchant"],
            "memo": r["memo"],
            "kind": r["kind"],
            "total_cents": r["total_cents"],
            "import_hash": r["import_hash"],
        }
        for r in prev["rows"]
    ]
    commit_resp = await client.post(
        f"{API}/transactions/import-csv/commit",
        json={
            "auto_route_by_date": True,
            "default_expense_line_item_name": "Uncategorized",
            "default_income_line_item_name": "Other Income",
            "skip_duplicates": True,
            "rows": commit_rows,
        },
        token=tok,
    )
    assert commit_resp.status_code == 201, commit_resp.body
    res = commit_resp.json()
    assert res["imported_count"] == 6
    assert res["skipped_duplicate_count"] == 0
    assert len(res["transaction_ids"]) == 6
    assert res["budgets_created"] == ["2026-02", "2026-03"]
    assert res["months_touched"] == ["2026-01", "2026-02", "2026-03"]

    # Check 2026-01 transactions: Trader Joe's matched Merchant Rule -> Groceries!
    jan_txs = (await client.get(f"{API}/transactions", params={"year": 2026, "month": 1}, token=tok)).json()["items"]
    assert len(jan_txs) == 2
    tj = next(t for t in jan_txs if t["merchant"] == "Trader Joe's")
    assert tj["splits"][0]["line_item_id"] == groceries_jan["id"]
    assert tj["splits"][0]["line_item_name"] == "Groceries"

    # Check 2026-02 budget was auto-created and received expense + refund cleanly in Uncategorized
    feb_budget = (await client.get(f"{API}/budgets/2026/2", token=tok)).json()
    feb_txs = (await client.get(f"{API}/transactions", params={"budget_id": feb_budget["id"]}, token=tok)).json()["items"]
    assert len(feb_txs) == 2
    kinds_feb = {t["merchant"]: (t["kind"], t["splits"][0]["line_item_name"]) for t in feb_txs}
    assert kinds_feb["Corner Coffee"] == ("expense", "Uncategorized")
    assert kinds_feb["Target Store"] == ("refund", "Uncategorized")

    # Check 2026-03 budget was auto-created and income went to Other Income fallback
    mar_budget = (await client.get(f"{API}/budgets/2026/3", token=tok)).json()
    mar_txs = (await client.get(f"{API}/transactions", params={"budget_id": mar_budget["id"]}, token=tok)).json()["items"]
    assert len(mar_txs) == 2
    inc_mar = next(t for t in mar_txs if t["kind"] == "income")
    assert inc_mar["splits"][0]["line_item_name"] == "Other Income"

    # Re-importing the exact same CSV deduplicates all 6 rows and creates 0 new budgets
    re_commit = await client.post(
        f"{API}/transactions/import-csv/commit",
        json={"auto_route_by_date": True, "skip_duplicates": True, "rows": commit_rows},
        token=tok,
    )
    assert re_commit.status_code == 201, re_commit.body
    re_res = re_commit.json()
    assert re_res["imported_count"] == 0
    assert re_res["skipped_duplicate_count"] == 6
    assert re_res["budgets_created"] == []
    assert re_res["months_touched"] == []


@pytest.mark.asyncio
async def test_multimonth_csv_per_user_isolation_and_single_month_compat(client):
    tok_a = await register_user(client)
    tok_b = await register_user(client)

    csv_data = (
        "Date,Merchant,Amount,Memo\n"
        "2026-04-02,Bakery,-15.00,Bread\n"
        "2026-05-04,Bakery,-20.00,Cake\n"
    )

    # User A imports across 2026-04 and 2026-05
    prev_a = (
        await client.post(
            f"{API}/transactions/import-csv/preview",
            json={"csv_text": csv_data, "auto_route_by_date": True},
            token=tok_a,
        )
    ).json()
    com_a = await client.post(
        f"{API}/transactions/import-csv/commit",
        json={
            "auto_route_by_date": True,
            "rows": [
                {
                    "occurred_on": r["occurred_on"],
                    "merchant": r["merchant"],
                    "memo": r["memo"],
                    "kind": r["kind"],
                    "total_cents": r["total_cents"],
                    "import_hash": r["import_hash"],
                }
                for r in prev_a["rows"]
            ],
        },
        token=tok_a,
    )
    assert com_a.status_code == 201
    assert com_a.json()["budgets_created"] == ["2026-04", "2026-05"]

    # User B previews the identical CSV: sees 0 duplicates and both budgets as non-existent
    prev_b = (
        await client.post(
            f"{API}/transactions/import-csv/preview",
            json={"csv_text": csv_data, "auto_route_by_date": True},
            token=tok_b,
        )
    ).json()
    assert prev_b["valid_count"] == 2
    assert prev_b["duplicate_count"] == 0
    assert all(not m["budget_exists"] for m in prev_b["months"])

    # Backwards-compatible single-month import with explicit budget_id
    b_b = await create_budget(client, tok_b, 2026, 6)
    living_b = next(g for g in b_b["groups"] if g["name"] == "Living")
    misc_b = await add_line(client, tok_b, living_b["id"], "Misc", 10_000)

    single_prev = await client.post(
        f"{API}/transactions/import-csv/preview",
        json={"csv_text": "Date,Merchant,Amount\n2026-06-10,Hardware,-33.00\n", "budget_id": b_b["id"]},
        token=tok_b,
    )
    assert single_prev.status_code == 200
    srow = single_prev.json()["rows"][0]

    single_com = await client.post(
        f"{API}/transactions/import-csv/commit",
        json={
            "budget_id": b_b["id"],
            "default_line_item_id": misc_b["id"],
            "rows": [
                {
                    "occurred_on": srow["occurred_on"],
                    "merchant": srow["merchant"],
                    "kind": srow["kind"],
                    "total_cents": srow["total_cents"],
                    "import_hash": srow["import_hash"],
                }
            ],
        },
        token=tok_b,
    )
    assert single_com.status_code == 201, single_com.body
    sres = single_com.json()
    assert sres["imported_count"] == 1
    assert sres["budgets_created"] == []
    assert sres["months_touched"] == ["2026-06"]
    assert sres["transactions"][0]["budget_id"] == b_b["id"]
