"""Checking balance reconciliation, liquidity transfers, SimpleFIN available balance and Uncategorized group."""

import base64
import csv
import io
import json
import uuid
from datetime import datetime, timezone

import pytest

from app.services import simplefin as sf

API = "/api/v1"
PW = "StrongPass123!"
ACCESS_URL = "https://user-abc:secret-pass@bridge.example.com/simplefin"
CLAIM_URL = "https://bridge.example.com/simplefin/claim/tok-m7"


def token_for(url: str) -> str:
    return base64.b64encode(url.encode()).decode()


def ts(y, m, d):
    return int(datetime(y, m, d, 12, tzinfo=timezone.utc).timestamp())


async def account(client):
    addr = f"m7-{uuid.uuid4().hex[:10]}@example.com"
    r = await client.post(f"{API}/auth/register", json={"email": addr, "password": PW})
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


async def setup_month(client, tok, year, month, starting_cents=0):
    r = await client.post(
        f"{API}/budgets",
        json={
            "year": year,
            "month": month,
            "seed_default_groups": True,
            "starting_checking_balance_cents": starting_cents,
        },
        token=tok,
    )
    assert r.status_code == 201, r.body
    b = r.json()
    g = {x["name"]: x for x in b["groups"]}

    async def line(group, name, planned=0):
        lr = await client.post(
            f"{API}/groups/{g[group]['id']}/line-items",
            json={"name": name, "planned_cents": planned},
            token=tok,
        )
        assert lr.status_code == 201, lr.body
        return lr.json()

    return b, {
        "pay": await line("Income", "Paycheck", 12_262_48),
        "loan": await line("Housing", "Auto Loan", 512_47),
        "groceries": await line("Living", "Groceries", 500_00),
    }


class FakeBridge:
    def __init__(self):
        self.accounts = [
            {
                "id": "CHK1",
                "name": "Credit Union Checking",
                "currency": "USD",
                "balance": "2102.37",
                "available-balance": "1834.33",
                "balance-date": ts(2026, 12, 21),
                "transactions": [],
            }
        ]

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


# ------------------------------------------------------------------ 1. Unit tests for is_liquidity_transfer
def test_is_liquidity_transfer_rules():
    # Share / savings liquidity moves -> True
    assert sf.is_liquidity_transfer("Transfer to Share 0000", None) is True
    assert sf.is_liquidity_transfer("Transfer from Share 0000", None) is True
    assert sf.is_liquidity_transfer("Home Banking", "WITHDRAWAL HOME BANKING TRANSFER TO SHARE 0000") is True
    assert sf.is_liquidity_transfer("Savings Transfer", None) is True
    assert sf.is_liquidity_transfer("Transfer to Savings", None) is True
    assert sf.is_liquidity_transfer("Transfer from Savings", None) is True
    assert sf.is_liquidity_transfer("Share Transfer", None) is True

    # Loan payments -> ALWAYS False
    assert sf.is_liquidity_transfer("Transfer To Loan", None) is False
    assert sf.is_liquidity_transfer("Transfer To Loan", "WITHDRAWAL HOME BANKING TRANSFER TO LOAN 0004") is False
    assert sf.is_liquidity_transfer("Transfer to Share Loan", None) is False

    # Normal spending/income -> False
    assert sf.is_liquidity_transfer("Safeway", "Groceries") is False
    assert sf.is_liquidity_transfer("Capital One Credit Card Payment", None) is False
    assert sf.is_liquidity_transfer(None, None) is False


# ------------------------------------------------------------------ 2. Starting balance, transfers & reconciliation math
async def test_checking_reconciliation_transfers_reports_and_copy_carryover(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok, 2026, 12, starting_cents=0)

    # Set starting checking balance via PATCH /budgets/{id}
    r = await client.patch(
        f"{API}/budgets/{b['id']}",
        json={"version": b["version"], "starting_checking_balance_cents": 736_47},
        token=tok,
    )
    assert r.status_code == 200, r.body
    b = r.json()
    assert b["starting_checking_balance_cents"] == 736_47
    assert b["checking_balance_cents"] == 736_47
    assert b["version"] == 2

    # Real income: $12,262.48
    r = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b["id"],
            "kind": "income",
            "occurred_on": "2026-12-01",
            "merchant": "Employer Payroll",
            "total_cents": 1_226_248,
            "splits": [{"line_item_id": L["pay"]["id"], "amount_cents": 1_226_248}],
        },
        token=tok,
    )
    assert r.status_code == 201, r.body
    assert r.json()["is_transfer"] is False

    # Real expense (loan payment): $512.47
    r = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b["id"],
            "kind": "expense",
            "occurred_on": "2026-12-01",
            "merchant": "Transfer To Loan",
            "memo": "WITHDRAWAL HOME BANKING TRANSFER TO LOAN 0004",
            "total_cents": 51_247,
            "is_transfer": False,
            "splits": [{"line_item_id": L["loan"]["id"], "amount_cents": 51_247}],
        },
        token=tok,
    )
    assert r.status_code == 201, r.body

    # Real expense (other): $9,684.35 -> total real expenses = $10,196.82
    r = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b["id"],
            "kind": "expense",
            "occurred_on": "2026-12-10",
            "merchant": "Safeway & Bills",
            "total_cents": 968_435,
            "splits": [{"line_item_id": L["groceries"]["id"], "amount_cents": 968_435}],
        },
        token=tok,
    )
    assert r.status_code == 201, r.body

    # Liquidity transfer IN from Share 0000: +$700.00
    r = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b["id"],
            "kind": "income",
            "occurred_on": "2026-12-05",
            "merchant": "Transfer from Share 0000",
            "total_cents": 70_000,
            "is_transfer": True,
            "splits": [{"line_item_id": L["pay"]["id"], "amount_cents": 70_000}],
        },
        token=tok,
    )
    assert r.status_code == 201, r.body
    assert r.json()["is_transfer"] is True

    # Liquidity transfer OUT to Share 0000: -$1,399.76
    r = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b["id"],
            "kind": "expense",
            "occurred_on": "2026-12-16",
            "merchant": "Transfer to Share 0000",
            "total_cents": 139_976,
            "is_transfer": True,
            "splits": [{"line_item_id": L["groceries"]["id"], "amount_cents": 139_976}],
        },
        token=tok,
    )
    assert r.status_code == 201, r.body
    assert r.json()["is_transfer"] is True

    # Check exact reconciliation math on GET /budgets/2026/12
    d = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    assert d["starting_checking_balance_cents"] == 73_647
    assert d["actual_income_cents"] == 1_226_248  # excludes $700 transfer in
    assert d["actual_spent_cents"] == 1_019_682   # excludes $1,399.76 transfer out
    assert d["transfer_in_cents"] == 70_000
    assert d["transfer_out_cents"] == 139_976
    assert d["net_transfers_cents"] == -69_976
    # 736.47 + 12262.48 - 10196.82 + 700.00 - 1399.76 = 2102.37
    assert d["checking_balance_cents"] == 210_237

    # Line-item actuals must exclude liquidity transfers
    by_name = {li["name"]: li for g in d["groups"] for li in g["line_items"]}
    assert by_name["Paycheck"]["actual_cents"] == 1_226_248
    assert by_name["Auto Loan"]["actual_cents"] == 51_247
    assert by_name["Groceries"]["actual_cents"] == 968_435

    # Reports must exclude liquidity transfers
    sp = (await client.get(f"{API}/reports/spending", params={"year": 2026, "month": 12}, token=tok)).json()
    assert sp["total_income_actual_cents"] == 1_226_248
    assert sp["total_spent_actual_cents"] == 1_019_682

    tr = (await client.get(f"{API}/reports/monthly-trend", params={"months": 1, "end_year": 2026, "end_month": 12}, token=tok)).json()
    assert tr["months"][0]["actual_income_cents"] == 1_226_248
    assert tr["months"][0]["actual_spent_cents"] == 1_019_682

    # Filter GET /transactions?is_transfer=true|false
    only_xfers = (await client.get(f"{API}/transactions", params={"budget_id": b["id"], "is_transfer": "true"}, token=tok)).json()
    assert only_xfers["total"] == 2
    assert all(x["is_transfer"] is True for x in only_xfers["items"])
    non_xfers = (await client.get(f"{API}/transactions", params={"budget_id": b["id"], "is_transfer": "false"}, token=tok)).json()
    assert non_xfers["total"] == 3
    assert all(x["is_transfer"] is False for x in non_xfers["items"])

    # Copy December -> January carries forward ending checking balance ($2,102.37)
    jan = (await client.post(f"{API}/budgets/2027/1/copy-from/2026/12", token=tok)).json()
    assert jan["starting_checking_balance_cents"] == 210_237
    assert jan["checking_balance_cents"] == 210_237


# ------------------------------------------------------------------ 3. SimpleFIN available-balance, auto-sync groups & reclassify
async def test_simplefin_available_balance_uncategorized_group_and_transfers(client, clean_tables, bridge):
    tok = await account(client)
    b, _ = await setup_month(client, tok, 2026, 12)

    # Connect -> persists both actual and available balance + pending_difference_cents
    c = (await client.post(f"{API}/simplefin/connect", json={"setup_token": token_for(CLAIM_URL)}, token=tok)).json()
    st = c["status"]
    assert st["last_balance_cents"] == 210_237
    assert st["last_available_balance_cents"] == 183_433
    assert st["pending_difference_cents"] == 26_804

    # Preview returns available_balance_cents, pending_difference_cents, and auto-detected is_transfer
    bridge.accounts[0]["transactions"] = [
        {"id": "t-share-out", "posted": ts(2026, 12, 16), "amount": "-700.00", "payee": "Transfer to Share 0000", "memo": "WITHDRAWAL HOME BANKING TRANSFER TO SHARE 0000"},
        {"id": "t-share-in", "posted": ts(2026, 12, 15), "amount": "300.00", "payee": "Transfer from Share 0000"},
        {"id": "t-loan", "posted": ts(2026, 12, 1), "amount": "-512.47", "payee": "Transfer To Loan", "memo": "WITHDRAWAL HOME BANKING TRANSFER TO LOAN 0004"},
        {"id": "t-grocery", "posted": ts(2026, 12, 20), "amount": "-125.00", "payee": "Safeway"},
    ]
    prev = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)).json()
    assert prev["balance_cents"] == 210_237
    assert prev["available_balance_cents"] == 183_433
    assert prev["pending_difference_cents"] == 26_804
    by_id = {r["simplefin_id"]: r for r in prev["rows"]}
    assert by_id["t-share-out"]["is_transfer"] is True
    assert by_id["t-share-in"]["is_transfer"] is True
    assert by_id["t-loan"]["is_transfer"] is False
    assert by_id["t-grocery"]["is_transfer"] is False

    # Auto-sync imports transactions:
    # - Regular expenses land in dedicated "Uncategorized" group (NOT inside "Housing"!)
    # - Liquidity transfers land in dedicated "Transfers" / "Transfers (In)" groups with is_transfer=True
    sync_r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert sync_r["synced"] is True
    assert sync_r["imported_count"] == 4
    assert sync_r["balance_cents"] == 210_237
    assert sync_r["available_balance_cents"] == 183_433
    assert sync_r["pending_difference_cents"] == 26_804

    detail = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    groups_by_name = {g["name"]: g for g in detail["groups"]}
    # Housing must NOT contain Uncategorized!
    housing_lines = [li["name"] for li in groups_by_name["Housing"]["line_items"]]
    assert "Uncategorized" not in housing_lines
    assert "Uncategorized" in groups_by_name
    assert [li["name"] for li in groups_by_name["Uncategorized"]["line_items"]] == ["Uncategorized"]
    # Uncategorized actual = $512.47 (loan) + $125.00 (Safeway) = $637.47 (transfers excluded!)
    assert groups_by_name["Uncategorized"]["actual_cents"] == 63_747
    # Transfers groups exist and have actual_cents == 0 (excluded from budget spending/income)
    assert "Transfers" in groups_by_name
    assert groups_by_name["Transfers"]["actual_cents"] == 0
    assert "Transfers (In)" in groups_by_name
    assert groups_by_name["Transfers (In)"]["actual_cents"] == 0
    # Checking balance reflects both expenses and transfers: 0 + 0 - 637.47 + 300.00 - 700.00 = -1037.47
    assert detail["actual_spent_cents"] == 63_747
    assert detail["transfer_in_cents"] == 30_000
    assert detail["transfer_out_cents"] == 70_000
    assert detail["checking_balance_cents"] == -103_747


# ------------------------------------------------------------------ 4. Reclassify existing share transfers + user isolation
async def test_reclassify_transfers_idempotent_and_user_isolated(client, clean_tables):
    tok_a = await account(client)
    tok_b = await account(client)
    b_a, L_a = await setup_month(client, tok_a, 2026, 12)
    b_b, L_b = await setup_month(client, tok_b, 2026, 12)

    # User A has already-imported untagged share transfers + a loan transfer
    for kind, line_id, merchant, memo, cents in [
        ("expense", L_a["groceries"]["id"], "Transfer to Share 0000", "WITHDRAWAL HOME BANKING TRANSFER TO SHARE 0000", 70_000),
        ("income", L_a["pay"]["id"], "Transfer from Share 0000", None, 40_000),
        ("expense", L_a["loan"]["id"], "Transfer To Loan", "WITHDRAWAL HOME BANKING TRANSFER TO LOAN 0004", 51_247),
    ]:
        r = await client.post(
            f"{API}/transactions",
            json={
                "budget_id": b_a["id"],
                "kind": kind,
                "occurred_on": "2026-12-01",
                "merchant": merchant,
                "memo": memo,
                "total_cents": cents,
                "is_transfer": False,
                "splits": [{"line_item_id": line_id, "amount_cents": cents}],
            },
            token=tok_a,
        )
        assert r.status_code == 201, r.body

    # User B also has an untagged share transfer
    r = await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b_b["id"],
            "kind": "expense",
            "occurred_on": "2026-12-01",
            "merchant": "Transfer to Share 0000",
            "total_cents": 25_000,
            "is_transfer": False,
            "splits": [{"line_item_id": L_b["groceries"]["id"], "amount_cents": 25_000}],
        },
        token=tok_b,
    )
    assert r.status_code == 201, r.body
    tx_b_id = r.json()["id"]

    # First run for User A: tags the 2 share transfers, leaves loan untouched
    r1 = await client.post(f"{API}/simplefin/reclassify-transfers", token=tok_a)
    assert r1.status_code == 200, r1.body
    assert r1.json() == {"updated_count": 2, "already_tagged_count": 0, "scanned_count": 3}

    # Second run for User A: idempotent
    r2 = await client.post(f"{API}/simplefin/reclassify-transfers", token=tok_a)
    assert r2.status_code == 200, r2.body
    assert r2.json() == {"updated_count": 0, "already_tagged_count": 2, "scanned_count": 3}

    # User A's budget now excludes the 2 share transfers, keeps loan as real expense
    d_a = (await client.get(f"{API}/budgets/2026/12", token=tok_a)).json()
    assert d_a["actual_spent_cents"] == 51_247
    assert d_a["actual_income_cents"] == 0
    assert d_a["transfer_in_cents"] == 40_000
    assert d_a["transfer_out_cents"] == 70_000

    # User B's transaction must remain untouched (strict per-user isolation)
    tx_b = (await client.get(f"{API}/transactions/{tx_b_id}", token=tok_b)).json()
    assert tx_b["is_transfer"] is False


# ------------------------------------------------------------------ 5. Exports include starting balance, transfers & exclude transfers from largest expenses
async def test_exports_include_starting_balance_and_transfers(client, clean_tables):
    tok = await account(client)
    b, L = await setup_month(client, tok, 2026, 12, starting_cents=73_647)

    await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b["id"],
            "kind": "expense",
            "occurred_on": "2026-12-01",
            "merchant": "Transfer to Share 0000",
            "total_cents": 70_000,
            "is_transfer": True,
            "splits": [{"line_item_id": L["groceries"]["id"], "amount_cents": 70_000}],
        },
        token=tok,
    )
    await client.post(
        f"{API}/transactions",
        json={
            "budget_id": b["id"],
            "kind": "expense",
            "occurred_on": "2026-12-02",
            "merchant": "Safeway",
            "total_cents": 12_000,
            "is_transfer": False,
            "splits": [{"line_item_id": L["groceries"]["id"], "amount_cents": 12_000}],
        },
        token=tok,
    )

    # CSV
    csv_r = await client.get(f"{API}/exports/transactions.csv", params={"scope": "all"}, token=tok)
    rows = list(csv.reader(io.StringIO(csv_r.body.decode())))
    assert rows[0][4] == "is_transfer"
    by_payee = {r[2]: r for r in rows[1:]}
    assert by_payee["Transfer to Share 0000"][4] == "true"
    assert by_payee["Safeway"][4] == "false"

    # Markdown
    md = (await client.get(f"{API}/exports/ai-context", params={"scope": "all"}, token=tok)).body.decode()
    assert "Starting Checking Balance: $736.47" in md
    assert "Net Liquidity Transfers: -$700.00" in md
    assert "expense [Transfer]" in md
    # Transfer should NOT appear in Largest individual expenses
    largest_section = md.split("### Largest individual expenses")[1].split("## 4.")[0]
    assert "Transfer to Share 0000" not in largest_section
    assert "Safeway" in largest_section

    # JSON
    doc = (await client.get(f"{API}/exports/ai-context", params={"scope": "all", "format": "json"}, token=tok)).json()
    ov = doc["overview"][0]
    assert ov["starting_checking_balance_cents"] == 73_647
    assert ov["net_transfers_cents"] == -70_000
    assert ov["checking_balance_cents"] == 73_647 - 12_000 - 70_000
    tx_by_payee = {t["payee"]: t for t in doc["months"][0]["transactions"]}
    assert tx_by_payee["Transfer to Share 0000"]["is_transfer"] is True
    assert tx_by_payee["Safeway"]["is_transfer"] is False
