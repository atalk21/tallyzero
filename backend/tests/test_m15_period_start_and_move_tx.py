"""Budget period_start_date, SimpleFIN period routing, and moving transactions across budget months."""

import base64
import json
import uuid
from datetime import datetime, timezone

import pytest

from app.services import simplefin as sf

API = "/api/v1"
PW = "StrongPass123!"
ACCESS_URL = "https://user-abc:secret-pass@bridge.example.com/simplefin"
CLAIM_URL = "https://bridge.example.com/simplefin/claim/tok123"


def token_for(url: str) -> str:
    return base64.b64encode(url.encode()).decode()


def ts(y: int, m: int, d: int) -> int:
    return int(datetime(y, m, d, 12, tzinfo=timezone.utc).timestamp())


class FakeBridge:
    def __init__(self):
        self.accounts = [
            {
                "id": "CHK1",
                "name": "Everyday Checking",
                "currency": "USD",
                "balance": "1000.00",
                "available-balance": "1000.00",
                "balance-date": ts(2026, 12, 31),
                "transactions": [],
            }
        ]
        self.errors = []

    async def __call__(self, url, *, method, headers=None, timeout):
        if method == "POST":
            return 200, ACCESS_URL.encode()
        return 200, json.dumps({"errlist": self.errors, "accounts": self.accounts}).encode()


@pytest.fixture
def bridge(monkeypatch):
    fake = FakeBridge()
    monkeypatch.setattr(sf, "http_request", fake)
    monkeypatch.setattr(sf, "_resolve", lambda host: ["8.8.8.8"])
    return fake


async def register(client) -> str:
    addr = f"m15-{uuid.uuid4().hex[:10]}@example.com"
    r = await client.post(f"{API}/auth/register", json={"email": addr, "password": PW})
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


async def connect_sf(client, tok: str) -> None:
    r = await client.post(f"{API}/simplefin/connect", json={"setup_token": token_for(CLAIM_URL)}, token=tok)
    assert r.status_code == 200, r.body


def find_line(budget: dict, group_name: str, line_name: str) -> dict:
    for g in budget["groups"]:
        if g["name"].lower() == group_name.lower():
            for li in g["line_items"]:
                if li["name"].lower() == line_name.lower():
                    return li
    raise AssertionError(f"Line item {group_name}/{line_name} not found")


@pytest.mark.asyncio
async def test_period_start_date_crud_validation_and_sync(client):
    tok = await register(client)

    # Create Dec 2026 (default period_start_date = None -> 2026-12-01)
    r = await client.post(f"{API}/budgets", json={"year": 2026, "month": 12, "seed_default_groups": True}, token=tok)
    assert r.status_code == 201, r.body
    dec = r.json()
    assert dec["period_start_date"] is None

    # Copy Dec 2026 -> Jan 2027 with custom period_start_date = 2026-12-30
    r = await client.post(
        f"{API}/budgets/2027/1/copy-from/2026/12",
        json={"period_start_date": "2026-12-30"},
        token=tok,
    )
    assert r.status_code == 201, r.body
    jan = r.json()
    assert jan["period_start_date"] == "2026-12-30"

    # Out-of-range (> 31 days from YYYY-MM-01) is rejected with 422
    r = await client.patch(
        f"{API}/budgets/{jan['id']}",
        json={"version": jan["version"], "period_start_date": "2026-11-15"},
        token=tok,
    )
    assert r.status_code == 422

    # Colliding with Dec 2026's effective start date (2026-12-01) is rejected with 422
    r = await client.patch(
        f"{API}/budgets/{jan['id']}",
        json={"version": jan["version"], "period_start_date": "2026-12-01"},
        token=tok,
    )
    assert r.status_code == 422

    # Inverting chronological order (setting Dec 2026 to start on 2026-12-31 >= Jan 2027's 2026-12-30) -> 422
    r = await client.patch(
        f"{API}/budgets/{dec['id']}",
        json={"version": dec["version"], "period_start_date": "2026-12-31"},
        token=tok,
    )
    assert r.status_code == 422

    # Omitting period_start_date on PATCH leaves it unchanged
    r = await client.patch(
        f"{API}/budgets/{jan['id']}",
        json={"version": jan["version"], "starting_checking_balance_cents": 5000},
        token=tok,
    )
    assert r.status_code == 200, r.body
    jan = r.json()
    assert jan["period_start_date"] == "2026-12-30"
    assert jan["starting_checking_balance_cents"] == 5000

    # Sync changes feed exposes period_start_date
    r = await client.get(f"{API}/sync/changes?since_seq=0", token=tok)
    assert r.status_code == 200, r.body
    jan_changes = [
        c for c in r.json()["changes"] if c["entity_type"] == "budgets" and c["entity_id"] == jan["id"]
    ]
    assert jan_changes and jan_changes[-1]["record"]["period_start_date"] == "2026-12-30"

    # Setting period_start_date to null clears it back to default 1st of month
    r = await client.patch(
        f"{API}/budgets/{jan['id']}",
        json={"version": jan["version"], "period_start_date": None},
        token=tok,
    )
    assert r.status_code == 200, r.body
    assert r.json()["period_start_date"] is None


@pytest.mark.asyncio
async def test_simplefin_routes_by_period_start_date_and_never_moves_existing(client, bridge):
    tok = await register(client)
    await connect_sf(client, tok)

    # Dec 2026 (default 2026-12-01) and Jan 2027 (starts 2026-12-30)
    r = await client.post(f"{API}/budgets", json={"year": 2026, "month": 12, "seed_default_groups": True}, token=tok)
    assert r.status_code == 201
    dec = r.json()
    r = await client.post(
        f"{API}/budgets/2027/1/copy-from/2026/12",
        json={"period_start_date": "2026-12-30"},
        token=tok,
    )
    assert r.status_code == 201
    jan = r.json()

    bridge.accounts[0]["transactions"] = [
        {
            "id": "tx-dec29",
            "posted": ts(2026, 12, 29),
            "amount": "-25.00",
            "description": "Late Dec Coffee",
            "pending": False,
        },
        {
            "id": "tx-dec30-pay",
            "posted": ts(2026, 12, 30),
            "amount": "4500.00",
            "description": "Payroll Deposit",
            "pending": False,
        },
        {
            "id": "tx-dec31-exp",
            "posted": ts(2026, 12, 31),
            "amount": "-40.00",
            "description": "New Years Eve Groceries",
            "pending": False,
        },
        {
            "id": "tx-feb01-nobudget",
            "posted": ts(2027, 2, 1),
            "amount": "-15.00",
            "description": "Feb Transaction Without Budget",
            "pending": False,
        },
    ]

    r = await client.post(f"{API}/simplefin/sync", token=tok)
    assert r.status_code == 200, r.body
    res = r.json()
    assert res["imported_count"] == 3
    assert res["skipped_no_budget_count"] == 1  # 2027-02-01 must NOT be swallowed by Jan 2027

    dec_txs = (await client.get(f"{API}/transactions?budget_id={dec['id']}", token=tok)).json()["items"]
    jan_txs = (await client.get(f"{API}/transactions?budget_id={jan['id']}", token=tok)).json()["items"]
    assert [t["merchant"] for t in dec_txs] == ["Late Dec Coffee"]
    assert sorted(t["merchant"] for t in jan_txs) == ["New Years Eve Groceries", "Payroll Deposit"]


@pytest.mark.asyncio
async def test_move_transaction_across_months_balances_remapping_and_pending_sync(client, bridge):
    tok = await register(client)
    other_tok = await register(client)
    await connect_sf(client, tok)

    # Dec 2026 with starting balance $1000.00, Groceries, Paycheck, and a Dec-only line item "Holiday Gifts"
    dec = (
        await client.post(
            f"{API}/budgets",
            json={
                "year": 2026,
                "month": 12,
                "seed_default_groups": True,
                "starting_checking_balance_cents": 100_000,
            },
            token=tok,
        )
    ).json()
    living_dec = next(g for g in dec["groups"] if g["name"] == "Living")
    r = await client.post(
        f"{API}/groups/{living_dec['id']}/line-items",
        json={"name": "Groceries", "planned_cents": 50_000},
        token=tok,
    )
    assert r.status_code == 201
    groceries_dec = r.json()
    r = await client.post(
        f"{API}/groups/{living_dec['id']}/line-items",
        json={"name": "Holiday Gifts", "planned_cents": 10_000},
        token=tok,
    )
    assert r.status_code == 201
    gifts_dec = r.json()

    # Create Jan 2027 (with Groceries, without Holiday Gifts)
    jan = (
        await client.post(
            f"{API}/budgets",
            json={
                "year": 2027,
                "month": 1,
                "seed_default_groups": True,
                "starting_checking_balance_cents": 0,
            },
            token=tok,
        )
    ).json()
    living_jan = next(g for g in jan["groups"] if g["name"] == "Living")
    groceries_jan = (
        await client.post(
            f"{API}/groups/{living_jan['id']}/line-items",
            json={"name": "Groceries", "planned_cents": 60_000},
            token=tok,
        )
    ).json()

    # Another user's budget for isolation check
    other_budget = (
        await client.post(f"{API}/budgets", json={"year": 2027, "month": 1}, token=other_tok)
    ).json()

    # 1. Create a split transaction in Dec 2026: $30 Groceries + $20 Holiday Gifts on 2026-12-30
    tx1 = (
        await client.post(
            f"{API}/transactions",
            json={
                "budget_id": dec["id"],
                "kind": "expense",
                "occurred_on": "2026-12-30",
                "merchant": "Supermarket",
                "total_cents": 5000,
                "splits": [
                    {"line_item_id": groceries_dec["id"], "amount_cents": 3000, "memo": "food"},
                    {"line_item_id": gifts_dec["id"], "amount_cents": 2000, "memo": "wrap"},
                ],
            },
            token=tok,
        )
    ).json()

    # Isolation: cannot move into another user's budget
    r = await client.patch(
        f"{API}/transactions/{tx1['id']}",
        json={"version": tx1["version"], "budget_id": other_budget["id"]},
        token=tok,
    )
    assert r.status_code == 404

    # Move tx1 from Dec -> Jan WITHOUT explicit splits: Groceries maps by name, Holiday Gifts falls back to Uncategorized
    r = await client.patch(
        f"{API}/transactions/{tx1['id']}",
        json={"version": tx1["version"], "budget_id": jan["id"]},
        token=tok,
    )
    assert r.status_code == 200, r.body
    moved = r.json()
    assert moved["budget_id"] == jan["id"]
    assert moved["occurred_on"] == "2026-12-30"  # real date preserved
    split_map = {s["line_item_name"]: s["amount_cents"] for s in moved["splits"]}
    assert split_map == {"Groceries": 3000, "Uncategorized": 2000}

    # Verify both months' Checking Balances and line-item actuals updated accurately
    dec_after = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    jan_after = (await client.get(f"{API}/budgets/2027/1", token=tok)).json()
    assert dec_after["checking_balance_cents"] == 100_000
    assert dec_after["actual_spent_cents"] == 0
    assert jan_after["checking_balance_cents"] == -5000
    assert jan_after["actual_spent_cents"] == 5000
    assert find_line(jan_after, "Living", "Groceries")["actual_cents"] == 3000

    # 2. Move with explicit splits targeting target budget
    tx2 = (
        await client.post(
            f"{API}/transactions",
            json={
                "budget_id": dec["id"],
                "kind": "expense",
                "occurred_on": "2026-12-31",
                "merchant": "Corner Market",
                "total_cents": 1200,
                "splits": [{"line_item_id": gifts_dec["id"], "amount_cents": 1200}],
            },
            token=tok,
        )
    ).json()
    r = await client.patch(
        f"{API}/transactions/{tx2['id']}",
        json={
            "version": tx2["version"],
            "budget_id": jan["id"],
            "splits": [{"line_item_id": groceries_jan["id"], "amount_cents": 1200}],
        },
        token=tok,
    )
    assert r.status_code == 200, r.body
    assert r.json()["splits"][0]["line_item_id"] == groceries_jan["id"]

    # 3. Pending SimpleFIN payroll imported into Dec 2026, moved to Jan 2027, then posts in SimpleFIN
    bridge.accounts[0]["transactions"] = [
        {
            "id": "pending-payroll-id",
            "transacted_at": ts(2026, 12, 31),
            "posted": 0,
            "amount": "4576.24",
            "description": "ACME PAYROLL",
            "pending": True,
        }
    ]
    r = await client.post(f"{API}/simplefin/sync", token=tok)
    assert r.status_code == 200, r.body
    assert r.json()["imported_count"] == 1

    dec_txs = (await client.get(f"{API}/transactions?budget_id={dec['id']}", token=tok)).json()["items"]
    assert len(dec_txs) == 1
    payroll = dec_txs[0]
    assert payroll["is_pending"] is True
    orig_hash = payroll["import_hash"]

    # User moves pending payroll from Dec -> Jan
    r = await client.patch(
        f"{API}/transactions/{payroll['id']}",
        json={"version": payroll["version"], "budget_id": jan["id"]},
        token=tok,
    )
    assert r.status_code == 200, r.body
    moved_payroll = r.json()
    assert moved_payroll["budget_id"] == jan["id"]
    assert moved_payroll["import_hash"] == orig_hash
    assert moved_payroll["is_pending"] is True

    # Next sync: same pending payroll posts with a NEW SimpleFIN id on 2026-12-31
    bridge.accounts[0]["transactions"] = [
        {
            "id": "posted-payroll-id",
            "posted": ts(2026, 12, 31),
            "amount": "4576.24",
            "description": "ACME PAYROLL",
            "pending": False,
        }
    ]
    r = await client.post(f"{API}/simplefin/sync", token=tok)
    assert r.status_code == 200, r.body
    sync_res = r.json()
    assert sync_res["imported_count"] == 0