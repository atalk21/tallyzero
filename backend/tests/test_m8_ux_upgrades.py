"""Tests for M8 UX upgrades: auto-remainder, merchant rules, periodic recurring bills, archived line items."""

import uuid
from datetime import date

import pytest

from app.services.budgets import due_months_for_bill, monthly_set_aside_cents, next_due_date_for_bill
from app.services import simplefin as sf
from app.services import simplefin_sync as sfsync

API = "/api/v1"


async def register(client, email: str, password: str = "StrongPass123!") -> str:
    r = await client.post(f"{API}/auth/register", json={"email": email, "password": password})
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


async def make_budget(client, tok: str, year: int = 2026, month: int = 12):
    r = await client.post(
        f"{API}/budgets",
        json={"year": year, "month": month, "seed_default_groups": True},
        token=tok,
    )
    assert r.status_code == 201, r.body
    b = r.json()
    groups = {g["name"]: g for g in b["groups"]}
    return b, groups


async def add_item(client, tok: str, group_id: str, name: str, planned_cents: int = 0, **extra):
    r = await client.post(
        f"{API}/groups/{group_id}/line-items",
        json={"name": name, "planned_cents": planned_cents, **extra},
        token=tok,
    )
    assert r.status_code == 201, r.body
    return r.json()


# ====================================================================== 1. Auto-remainder
@pytest.mark.asyncio
async def test_auto_remainder_recalculation_single_item_floor_and_copy(client):
    tok = await register(client, f"auto-{uuid.uuid4().hex[:8]}@example.com")
    b, groups = await make_budget(client, tok, 2026, 12)

    pay = await add_item(client, tok, groups["Income"]["id"], "Paycheck", 500_000)
    rent = await add_item(client, tok, groups["Housing"]["id"], "Rent", 150_000)
    food = await add_item(client, tok, groups["Living"]["id"], "Groceries", 50_000)
    debt = await add_item(client, tok, groups["Savings"]["id"], "Extra Debt", 0, auto_remainder=True)

    # Extra Debt should automatically absorb 500,000 - 200,000 = 300,000
    assert debt["auto_remainder"] is True
    assert debt["planned_cents"] == 300_000

    detail = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    assert detail["left_to_budget_cents"] == 0
    assert detail["status"] == "balanced"

    # Disallowed on income line items
    bad_inc = await client.patch(
        f"{API}/line-items/{pay['id']}",
        json={"version": pay["version"], "auto_remainder": True},
        token=tok,
    )
    assert bad_inc.status_code == 422

    # Editing Groceries from 50,000 to 75,000 automatically shrinks Extra Debt to 275,000
    r = await client.patch(
        f"{API}/line-items/{food['id']}",
        json={"version": food["version"], "planned_cents": 75_000},
        token=tok,
    )
    assert r.status_code == 200
    detail = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    assert detail["left_to_budget_cents"] == 0
    debt_now = next(
        li for g in detail["groups"] for li in g["line_items"] if li["id"] == debt["id"]
    )
    assert debt_now["planned_cents"] == 275_000

    # Editing income from 500,000 to 600,000 grows Extra Debt to 375,000
    r = await client.patch(
        f"{API}/line-items/{pay['id']}",
        json={"version": pay["version"], "planned_cents": 600_000},
        token=tok,
    )
    assert r.status_code == 200
    detail = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    assert detail["left_to_budget_cents"] == 0
    debt_now = next(
        li for g in detail["groups"] for li in g["line_items"] if li["id"] == debt["id"]
    )
    assert debt_now["planned_cents"] == 375_000

    # Enabling auto_remainder on a second item clears it on the first
    invest = await add_item(client, tok, groups["Savings"]["id"], "Investing", 10_000)
    r = await client.patch(
        f"{API}/line-items/{invest['id']}",
        json={"version": invest["version"], "auto_remainder": True},
        token=tok,
    )
    assert r.status_code == 200
    detail = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    items_by_name = {li["name"]: li for g in detail["groups"] for li in g["line_items"]}
    assert items_by_name["Extra Debt"]["auto_remainder"] is False
    assert items_by_name["Investing"]["auto_remainder"] is True
    # When Investing (10,000) was added, Extra Debt shrank to 365,000; switching auto_remainder keeps Investing at 10,000
    assert items_by_name["Extra Debt"]["planned_cents"] == 365_000
    assert items_by_name["Investing"]["planned_cents"] == 10_000

    # Non-negative floor when other expenses exceed income
    r = await client.patch(
        f"{API}/line-items/{rent['id']}",
        json={"version": rent["version"], "planned_cents": 900_000},
        token=tok,
    )
    assert r.status_code == 200
    detail = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    items_by_name = {li["name"]: li for g in detail["groups"] for li in g["line_items"]}
    assert items_by_name["Investing"]["planned_cents"] == 0
    assert detail["left_to_budget_cents"] < 0

    # Reset Rent to 100,000 so Investing absorbs 600,000 - (100,000 + 75,000 + 365,000) = 60,000
    r = await client.patch(
        f"{API}/line-items/{rent['id']}",
        json={"version": items_by_name["Rent"]["version"], "planned_cents": 100_000},
        token=tok,
    )
    assert r.status_code == 200

    # Copy month preserves auto_remainder and recalculates
    copied = (await client.post(f"{API}/budgets/2027/1/copy-from/2026/12", token=tok)).json()
    copied_items = {li["name"]: li for g in copied["groups"] for li in g["line_items"]}
    assert copied_items["Investing"]["auto_remainder"] is True
    assert copied_items["Investing"]["planned_cents"] == 60_000
    assert copied["left_to_budget_cents"] == 0

    # Sync feed includes auto_remainder
    sync = (await client.get(f"{API}/sync/changes?since_seq=0", token=tok)).json()
    li_changes = [c for c in sync["changes"] if c["entity_type"] == "line_items" and c["record"]]
    assert any(c["record"].get("auto_remainder") is True for c in li_changes)


# ====================================================================== 2. Merchant rules
@pytest.mark.asyncio
async def test_merchant_rules_crud_precedence_auto_categorize_and_isolation(client):
    tok_a = await register(client, f"mr-a-{uuid.uuid4().hex[:8]}@example.com")
    tok_b = await register(client, f"mr-b-{uuid.uuid4().hex[:8]}@example.com")

    b_a, groups_a = await make_budget(client, tok_a, 2026, 12)
    groceries = await add_item(client, tok_a, groups_a["Living"]["id"], "Groceries", 50_000)
    dining = await add_item(client, tok_a, groups_a["Living"]["id"], "Dining Out", 20_000)
    uncat_group = (
        await client.post(
            f"{API}/budgets/{b_a['id']}/groups",
            json={"name": "Uncategorized", "kind": "expense"},
            token=tok_a,
        )
    ).json()
    uncat_item = await add_item(client, tok_a, uncat_group["id"], "Uncategorized", 0)

    # Create contains rule + longer contains rule + exact rule
    r1 = await client.post(
        f"{API}/merchant-rules",
        json={
            "merchant_pattern": "Trader",
            "match_type": "contains",
            "category_group_name": "Living",
            "line_item_name": "Dining Out",
        },
        token=tok_a,
    )
    assert r1.status_code == 201
    r2 = await client.post(
        f"{API}/merchant-rules",
        json={
            "merchant_pattern": "Trader Joe",
            "match_type": "contains",
            "category_group_name": "Living",
            "line_item_name": "Groceries",
        },
        token=tok_a,
    )
    assert r2.status_code == 201
    r3 = await client.post(
        f"{API}/merchant-rules",
        json={
            "merchant_pattern": "Trader Joe's Cafe",
            "match_type": "exact",
            "category_group_name": "Living",
            "line_item_name": "Dining Out",
        },
        token=tok_a,
    )
    assert r3.status_code == 201

    # Upsert same pattern (case-insensitive) updates existing row rather than duplicating
    r_upd = await client.post(
        f"{API}/merchant-rules",
        json={
            "merchant_pattern": "trader",
            "match_type": "contains",
            "category_group_name": "Living",
            "line_item_name": "Dining Out",
        },
        token=tok_a,
    )
    assert r_upd.status_code == 201
    assert r_upd.json()["id"] == r1.json()["id"]

    rules_a = (await client.get(f"{API}/merchant-rules", token=tok_a)).json()
    assert len(rules_a) == 3

    # Strict per-user isolation: User B sees 0 rules and cannot delete User A's rule
    assert (await client.get(f"{API}/merchant-rules", token=tok_b)).json() == []
    assert (await client.delete(f"{API}/merchant-rules/{r1.json()['id']}", token=tok_b)).status_code == 404

    # Manual transaction creation with empty splits auto-categorizes using longest contains
    tx1 = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b_a["id"],
            "kind": "expense",
            "occurred_on": "2026-12-05",
            "merchant": "TRADER JOE'S #402",
            "total_cents": 4250,
            "splits": [],
        },
        token=tok_a,
    )
    assert tx1.status_code == 201, tx1.body
    assert tx1.json()["splits"][0]["line_item_id"] == groceries["id"]

    # Exact match beats contains
    tx2 = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b_a["id"],
            "kind": "expense",
            "occurred_on": "2026-12-06",
            "merchant": "Trader Joe's Cafe",
            "total_cents": 1200,
            "splits": [],
        },
        token=tok_a,
    )
    assert tx2.status_code == 201
    assert tx2.json()["splits"][0]["line_item_id"] == dining["id"]

    # CSV import auto-categorizes when row line_item_id is omitted
    csv_res = await client.post(
        f"{API}/transactions/import-csv/commit",
        json={
            "budget_id": b_a["id"],
            "default_line_item_id": uncat_item["id"],
            "rows": [
                {
                    "occurred_on": "2026-12-07",
                    "merchant": "Trader Joe's Market",
                    "kind": "expense",
                    "total_cents": 3300,
                },
                {
                    "occurred_on": "2026-12-08",
                    "merchant": "Unknown Corner Shop",
                    "kind": "expense",
                    "total_cents": 999,
                },
            ],
        },
        token=tok_a,
    )
    assert csv_res.status_code == 201, csv_res.body
    csv_txs = csv_res.json()["transactions"]
    assert csv_txs[0]["splits"][0]["line_item_id"] == groceries["id"]
    assert csv_txs[1]["splits"][0]["line_item_id"] == uncat_item["id"]

    # apply_to_existing_uncategorized retroactively categorizes the Unknown Corner Shop tx
    retro = await client.post(
        f"{API}/merchant-rules",
        json={
            "merchant_pattern": "Corner Shop",
            "match_type": "contains",
            "category_group_name": "Living",
            "line_item_name": "Groceries",
            "apply_to_existing_uncategorized": True,
        },
        token=tok_a,
    )
    assert retro.status_code == 201
    assert retro.json()["applied_count"] == 1
    refetched = (await client.get(f"{API}/transactions/{csv_txs[1]['id']}", token=tok_a)).json()
    assert refetched["splits"][0]["line_item_id"] == groceries["id"]

    # Delete rule
    assert (await client.delete(f"{API}/merchant-rules/{retro.json()['id']}", token=tok_a)).status_code == 204


# ====================================================================== 3. Semi-annual & Annual Recurring Bills
def test_recurring_bill_math_helpers():
    # Integer half-up rounding, no floats
    assert monthly_set_aside_cents(120_000, "monthly") == 120_000
    assert monthly_set_aside_cents(60_000, "semi_annual") == 10_000
    assert monthly_set_aside_cents(60_001, "semi_annual") == 10_000
    assert monthly_set_aside_cents(60_003, "semi_annual") == 10_001
    assert monthly_set_aside_cents(120_000, "annual") == 10_000
    assert monthly_set_aside_cents(10_000, "annual") == 833
    assert monthly_set_aside_cents(10_006, "annual") == 834

    assert due_months_for_bill("semi_annual", 3) == [3, 9]
    assert due_months_for_bill("semi_annual", 11) == [5, 11]
    assert due_months_for_bill("annual", 7) == [7]

    assert next_due_date_for_bill("annual", 15, 3, today=date(2026, 2, 1)) == date(2026, 3, 15)
    assert next_due_date_for_bill("annual", 15, 3, today=date(2026, 4, 1)) == date(2027, 3, 15)
    assert next_due_date_for_bill("semi_annual", 31, 2, today=date(2026, 2, 1)) == date(2026, 2, 28)
    assert next_due_date_for_bill("semi_annual", 15, 3, today=date(2026, 4, 1)) == date(2026, 9, 15)


@pytest.mark.asyncio
async def test_periodic_recurring_bills_api_and_apply(client):
    tok = await register(client, f"rec-{uuid.uuid4().hex[:8]}@example.com")
    b, _ = await make_budget(client, tok, 2026, 12)

    # semi_annual without due_month -> 422
    bad = await client.post(
        f"{API}/recurring-bills",
        json={"name": "Auto Insurance", "amount_cents": 72_000, "due_day": 15, "cadence": "semi_annual"},
        token=tok,
    )
    assert bad.status_code == 422

    # semi_annual with due_month
    semi = await client.post(
        f"{API}/recurring-bills",
        json={
            "name": "Auto Insurance",
            "category_group_name": "Bills",
            "amount_cents": 72_000,
            "last_paid_amount_cents": 68_500,
            "due_day": 15,
            "cadence": "semi_annual",
            "due_month": 6,
        },
        token=tok,
    )
    assert semi.status_code == 201, semi.body
    sd = semi.json()
    assert sd["cadence"] == "semi_annual"
    assert sd["due_month"] == 6
    assert sd["last_paid_amount_cents"] == 68_500
    assert sd["monthly_set_aside_cents"] == 12_000
    assert sd["next_due_date"]

    # annual bill
    ann = await client.post(
        f"{API}/recurring-bills",
        json={
            "name": "Amazon Prime",
            "category_group_name": "Bills",
            "amount_cents": 13_900,
            "due_day": 10,
            "cadence": "annual",
            "due_month": 9,
        },
        token=tok,
    )
    assert ann.status_code == 201
    assert ann.json()["monthly_set_aside_cents"] == 1158

    # Apply recurring to Dec 2026: creates sinking fund items with monthly set-aside
    applied = await client.post(f"{API}/budgets/{b['id']}/apply-recurring", token=tok)
    assert applied.status_code == 200
    assert applied.json()["added_count"] == 2
    items = {li["name"]: li for g in applied.json()["budget"]["groups"] for li in g["line_items"]}
    assert items["Auto Insurance"]["is_sinking_fund"] is True
    assert items["Auto Insurance"]["planned_cents"] == 12_000
    assert items["Auto Insurance"]["sinking_target_cents"] == 72_000
    assert items["Auto Insurance"]["due_day"] == 15  # June + 6 = December!
    assert items["Amazon Prime"]["planned_cents"] == 1158
    assert items["Amazon Prime"]["due_day"] is None  # Due in September, not December


# ====================================================================== 4. Archive line items & preserve history
@pytest.mark.asyncio
async def test_delete_line_item_archives_when_used_and_excludes_from_copy(client):
    tok = await register(client, f"arch-{uuid.uuid4().hex[:8]}@example.com")
    b_dec, groups_dec = await make_budget(client, tok, 2026, 12)

    unused = await add_item(client, tok, groups_dec["Living"]["id"], "Unused Item", 5_000)
    used = await add_item(client, tok, groups_dec["Living"]["id"], "Old Gym", 6_000)

    # Record a transaction against Old Gym
    tx = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b_dec["id"],
            "kind": "expense",
            "occurred_on": "2026-12-03",
            "merchant": "Old Gym LLC",
            "total_cents": 6_000,
            "splits": [{"line_item_id": used["id"], "amount_cents": 6_000}],
        },
        token=tok,
    )
    assert tx.status_code == 201

    # Deleting unused item removes it completely
    assert (await client.delete(f"{API}/line-items/{unused['id']}", token=tok)).status_code == 204
    # Deleting used item archives it instead of losing transaction history
    assert (await client.delete(f"{API}/line-items/{used['id']}", token=tok)).status_code == 204

    dec = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    living_items = {li["name"]: li for g in dec["groups"] if g["name"] == "Living" for li in g["line_items"]}
    assert "Unused Item" not in living_items
    assert "Old Gym" in living_items
    assert living_items["Old Gym"]["archived_at"] is not None
    assert living_items["Old Gym"]["planned_cents"] == 0
    assert living_items["Old Gym"]["actual_cents"] == 6_000

    # Spending report still includes the historical $60.00 spend
    rep = (await client.get(f"{API}/reports/spending?year=2026&month=12", token=tok)).json()
    assert rep["total_spent_actual_cents"] == 6_000

    # Transaction still displays line item & group snapshot names
    tx_get = (await client.get(f"{API}/transactions/{tx.json()['id']}", token=tok)).json()
    assert tx_get["splits"][0]["line_item_name"] == "Old Gym"
    assert tx_get["splits"][0]["group_name"] == "Living"

    # Cannot create a NEW transaction against an archived line item
    bad_tx = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b_dec["id"],
            "kind": "expense",
            "occurred_on": "2026-12-10",
            "merchant": "Old Gym LLC",
            "total_cents": 1_000,
            "splits": [{"line_item_id": used["id"], "amount_cents": 1_000}],
        },
        token=tok,
    )
    assert bad_tx.status_code == 422

    # Copying Dec 2026 -> Jan 2027 excludes the archived item!
    jan = (await client.post(f"{API}/budgets/2027/1/copy-from/2026/12", token=tok)).json()
    jan_names = {li["name"] for g in jan["groups"] for li in g["line_items"]}
    assert "Old Gym" not in jan_names


@pytest.mark.asyncio
async def test_simplefin_auto_sync_applies_merchant_rules(client, monkeypatch):
    tok = await register(client, f"sf-mr-{uuid.uuid4().hex[:8]}@example.com")
    b, groups = await make_budget(client, tok, 2026, 12)
    groceries = await add_item(client, tok, groups["Living"]["id"], "Groceries", 40_000)

    # Create a merchant rule for Trader Joe
    r = await client.post(
        f"{API}/merchant-rules",
        json={
            "merchant_pattern": "Trader Joe",
            "match_type": "contains",
            "category_group_name": "Living",
            "line_item_name": "Groceries",
        },
        token=tok,
    )
    assert r.status_code == 201

    async def fake_claim(_token: str) -> str:
        return "https://user:pass@bridge.simplefin.org/simplefin"

    async def fake_fetch(_url: str, **_kw) -> dict:
        return {
            "errors": [],
            "accounts": [
                {
                    "id": "acct-1",
                    "name": "Checking",
                    "currency": "USD",
                    "balance": "1000.00",
                    "balance-date": 1796083200,
                    "transactions": [
                        {
                            "id": "sf-tx-1",
                            "posted": 1796515200,  # 2026-12-06
                            "amount": "-55.25",
                            "description": "TRADER JOE'S #123",
                        },
                        {
                            "id": "sf-tx-2",
                            "posted": 1796601600,  # 2026-12-07
                            "amount": "-12.00",
                            "description": "RANDOM COFFEE SHOP",
                        },
                    ],
                }
            ],
        }

    monkeypatch.setattr(sf, "claim_setup_token", fake_claim)
    monkeypatch.setattr(sf, "fetch_accounts", fake_fetch)

    conn = await client.post(f"{API}/simplefin/connect", json={"setup_token": "aHR0cHM6Ly9leGFtcGxlLmNvbQ=="}, token=tok)
    assert conn.status_code == 200, conn.body
    sel = await client.request("PUT", f"{API}/simplefin/account", json_body={"account_id": "acct-1"}, token=tok)
    assert sel.status_code == 200, sel.body

    synced = await client.post(f"{API}/simplefin/sync", token=tok)
    assert synced.status_code == 200, synced.body
    assert synced.json()["imported_count"] == 2

    txs = (await client.get(f"{API}/transactions?budget_id={b['id']}", token=tok)).json()["items"]
    by_merchant = {t["merchant"]: t for t in txs}
    assert by_merchant["TRADER JOE'S #123"]["splits"][0]["line_item_id"] == groceries["id"]
    assert by_merchant["RANDOM COFFEE SHOP"]["splits"][0]["line_item_name"] == "Uncategorized"
