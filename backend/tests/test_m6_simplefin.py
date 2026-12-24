"""SimpleFIN Bridge import, SSRF protection, encryption, auto-sync and isolation tests."""

import base64
import uuid
from datetime import datetime, timedelta, timezone

import pytest
from cryptography.fernet import Fernet
from sqlalchemy import select, text

from app.core.config import get_settings
from app.core.security import decrypt_totp_secret
from app.models import SimplefinConnection
from app.rotate_keys import rotate_all_totp_secrets
from app.services import simplefin as sf

API = "/api/v1"
PW = "StrongPass123!"
ACCESS_URL = "https://user-abc:secret-pass@bridge.example.com/simplefin"
CLAIM_URL = "https://bridge.example.com/simplefin/claim/tok123"


def token_for(url: str) -> str:
    return base64.b64encode(url.encode()).decode()


def problem(resp, status):
    assert resp.status_code == status, (resp.status_code, resp.body)
    assert resp.headers.get("content-type", "").startswith("application/problem+json")
    return resp.json()


async def account(client):
    addr = f"sf-{uuid.uuid4().hex[:10]}@example.com"
    r = await client.post(f"{API}/auth/register", json={"email": addr, "password": PW})
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


async def setup_month(client, tok, year, month):
    b = (await client.post(f"{API}/budgets", json={"year": year, "month": month, "seed_default_groups": True}, token=tok)).json()
    g = {x["name"]: x for x in b["groups"]}

    async def line(group, name):
        r = await client.post(f"{API}/groups/{g[group]['id']}/line-items", json={"name": name, "planned_cents": 0}, token=tok)
        assert r.status_code == 201, r.body
        return r.json()

    return b, {"pay": await line("Income", "Pay"), "food": await line("Living", "Groceries")}


def ts(y, m, d):
    return int(datetime(y, m, d, 12, tzinfo=timezone.utc).timestamp())


class FakeBridge:
    def __init__(self):
        self.accounts = [{"id": "CHK1", "name": "Everyday Checking", "currency": "USD", "balance": "1234.56",
                          "balance-date": ts(2026, 12, 20), "transactions": []}]
        self.calls = []
        self.errors = []

    async def __call__(self, url, *, method, headers=None, timeout):
        import json
        self.calls.append((method, url, dict(headers or {})))
        if method == "POST":
            assert url == CLAIM_URL
            return 200, ACCESS_URL.encode()
        assert headers["Authorization"].startswith("Basic ")
        assert "user-abc" not in url and "secret-pass" not in url
        return 200, json.dumps({"errlist": self.errors, "accounts": self.accounts}).encode()


@pytest.fixture
def bridge(monkeypatch):
    fake = FakeBridge()
    monkeypatch.setattr(sf, "http_request", fake)
    monkeypatch.setattr(sf, "_resolve", lambda host: ["8.8.8.8"])
    return fake


async def connect(client, tok):
    r = await client.post(f"{API}/simplefin/connect", json={"setup_token": token_for(CLAIM_URL)}, token=tok)
    assert r.status_code == 200, r.body
    return r.json()


async def test_claim_encrypts_access_url_and_status_hides_it(client, session, clean_tables, bridge):
    tok = await account(client)
    st = (await client.get(f"{API}/simplefin/status", token=tok)).json()
    assert st["connected"] is False
    res = await connect(client, tok)
    assert res["status"]["connected"] is True
    assert res["status"]["selected_account_id"] == "CHK1"  # auto-selected single account
    assert res["status"]["last_balance_cents"] == 123456
    assert "secret-pass" not in str(res) and "user-abc" not in str(res)
    session.expire_all()
    conn = (await session.execute(select(SimplefinConnection))).scalar_one()
    assert "secret-pass" not in conn.access_url_enc and "bridge.example.com" not in conn.access_url_enc
    assert decrypt_totp_secret(conn.access_url_enc) == ACCESS_URL
    st = (await client.get(f"{API}/simplefin/status", token=tok)).json()
    assert "access_url" not in st and "secret-pass" not in str(st)
    assert (await client.delete(f"{API}/simplefin/connection", token=tok)).status_code == 204
    assert (await client.get(f"{API}/simplefin/status", token=tok)).json()["connected"] is False


@pytest.mark.parametrize(
    "claim",
    [
        "http://bridge.example.com/claim/x",
        "https://127.0.0.1/claim/x",
        "https://10.0.0.1/claim/x",
        "https://169.254.169.254/latest/meta-data",
        "https://[::1]/claim/x",
    ],
)
async def test_ssrf_rejects_unsafe_claim_urls(client, clean_tables, bridge, claim):
    tok = await account(client)
    problem(await client.post(f"{API}/simplefin/connect", json={"setup_token": token_for(claim)}, token=tok), 422)
    assert bridge.calls == []


async def test_ssrf_rejects_invalid_base64_and_private_dns(client, clean_tables, bridge, monkeypatch):
    tok = await account(client)
    problem(await client.post(f"{API}/simplefin/connect", json={"setup_token": "!!!not base64!!!"}, token=tok), 422)
    monkeypatch.setattr(sf, "_resolve", lambda host: ["192.168.1.20"])
    problem(await client.post(f"{API}/simplefin/connect", json={"setup_token": token_for(CLAIM_URL)}, token=tok), 422)
    assert bridge.calls == []


async def test_rotate_keys_rotates_simplefin_access_url(client, session, clean_tables, bridge, monkeypatch):
    settings = get_settings()
    k1, k2 = Fernet.generate_key().decode(), Fernet.generate_key().decode()
    monkeypatch.setattr(settings, "totp_encryption_key", k1)
    tok = await account(client)
    await connect(client, tok)
    session.expire_all()
    old = (await session.execute(select(SimplefinConnection))).scalar_one().access_url_enc
    monkeypatch.setattr(settings, "totp_encryption_key", f"{k2},{k1}")
    assert await rotate_all_totp_secrets(session) >= 1
    monkeypatch.setattr(settings, "totp_encryption_key", k2)
    session.expire_all()
    new = (await session.execute(select(SimplefinConnection))).scalar_one().access_url_enc
    assert new != old
    assert decrypt_totp_secret(new) == ACCESS_URL


async def test_accounts_listing_and_selection(client, clean_tables, bridge):
    tok = await account(client)
    problem(await client.get(f"{API}/simplefin/accounts", token=tok), 404)
    bridge.accounts.append({"id": "SAV1", "name": "Savings", "currency": "USD", "balance": "-5.00",
                            "balance-date": ts(2026, 12, 20), "transactions": []})
    res = await connect(client, tok)
    assert res["status"]["selected_account_id"] is None  # two accounts: user chooses
    lst = (await client.get(f"{API}/simplefin/accounts", token=tok)).json()
    assert [a["id"] for a in lst["accounts"]] == ["CHK1", "SAV1"]
    assert lst["accounts"][1]["balance_cents"] == -500
    st = (await client.request("PUT", f"{API}/simplefin/account", json_body={"account_id": "CHK1", "account_name": "Everyday Checking"}, token=tok)).json()
    assert st["selected_account_id"] == "CHK1" and st["selected_account_name"] == "Everyday Checking"
    st = (await client.request("PUT", f"{API}/simplefin/settings", json_body={"auto_sync_enabled": True, "sync_interval_hours": 12,
                                                             "default_expense_line_name": "Groceries"}, token=tok)).json()
    assert st["auto_sync_enabled"] is True and st["sync_interval_hours"] == 12 and st["default_expense_line_name"] == "Groceries"
    problem(await client.request("PUT", f"{API}/simplefin/settings", json_body={"sync_interval_hours": 48}, token=tok), 422)


def sample_transactions():
    return [
        {"id": "T1", "posted": ts(2026, 12, 3), "amount": "-42.10", "description": "Corner Market"},
        {"id": "T2", "posted": ts(2026, 12, 5), "amount": "1500.00", "description": "Payroll"},
        {"id": "T3", "posted": ts(2026, 12, 6), "amount": "-0.29", "payee": "Coffee", "description": "COFFEE SHOP 123", "memo": "latte"},
        {"id": "T4", "posted": 0, "transacted_at": ts(2026, 12, 7), "amount": "-9.99", "description": "Pending Shop", "pending": True},
        {"id": "T5", "posted": ts(2026, 12, 8), "amount": "0.00", "description": "Zero"},
    ]


async def test_preview_parsing_pending_and_duplicates_then_commit(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    b, L = await setup_month(client, tok, 2026, 12)
    bridge.accounts[0]["transactions"] = sample_transactions()
    bridge.errors = [{"code": "con.auth", "msg": "Bank needs re-authentication"}]

    pv = await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)
    assert pv.status_code == 200, pv.body
    p = pv.json()
    assert p["account_id"] == "CHK1" and p["balance_cents"] == 123456
    assert p["errors"] == ["Bank needs re-authentication"]
    rows = {r["simplefin_id"]: r for r in p["rows"]}
    assert "T4" in rows and rows["T4"]["is_pending"] is True and rows["T4"]["status"] == "pending"  # pending always included
    assert "pending=1" in bridge.calls[-1][1]
    assert rows["T4"]["occurred_on"] == "2026-12-07"  # posted=0 falls back to transacted_at
    assert rows["T1"]["kind"] == "expense" and rows["T1"]["total_cents"] == 4210
    assert rows["T2"]["kind"] == "income" and rows["T2"]["total_cents"] == 150000
    assert rows["T3"]["total_cents"] == 29 and rows["T3"]["merchant"] == "Coffee" and rows["T3"]["memo"] == "latte"
    assert rows["T5"]["error"]
    assert p["valid_count"] == 4 and p["error_count"] == 1 and p["duplicate_count"] == 0
    assert "start-date=" in bridge.calls[-1][1]

    pv2 = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"], "include_pending": True}, token=tok)).json()
    pend = next(r for r in pv2["rows"] if r["simplefin_id"] == "T4")
    assert pend["pending"] is True and "pending=1" in bridge.calls[-1][1]

    commit_rows = [
        {"occurred_on": r["occurred_on"], "merchant": r["merchant"], "memo": r["memo"], "kind": r["kind"],
         "total_cents": r["total_cents"], "import_hash": r["import_hash"], "is_pending": r["is_pending"]}
        for r in p["rows"] if not r["error"]
    ]
    c = await client.post(f"{API}/simplefin/commit", json={"budget_id": b["id"], "default_line_item_id": L["food"]["id"],
                                                           "default_income_line_item_id": L["pay"]["id"], "rows": commit_rows}, token=tok)
    assert c.status_code == 201, c.body
    assert c.json()["imported_count"] == 4
    d = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    assert d["checking_balance_cents"] == 150000 - 4210 - 29 - 999
    assert d["checking_balance_cents"] == d["actual_income_cents"] - d["actual_spent_cents"]

    again = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)).json()
    assert again["duplicate_count"] == 4 and again["valid_count"] == 0
    c2 = await client.post(f"{API}/simplefin/commit", json={"budget_id": b["id"], "default_line_item_id": L["food"]["id"],
                                                            "default_income_line_item_id": L["pay"]["id"], "rows": commit_rows}, token=tok)
    assert c2.json()["imported_count"] == 0 and c2.json()["skipped_duplicate_count"] == 4


async def test_session_start_auto_sync_cooldown_and_dedup(client, session, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now = datetime.now(timezone.utc)
    b, L = await setup_month(client, tok, now.year, now.month)
    bridge.accounts[0]["transactions"] = [
        {"id": "A1", "posted": int(now.timestamp()) - 3600, "amount": "-12.34", "description": "Grocer"},
        {"id": "A2", "posted": int(now.timestamp()) - 7200, "amount": "2000.00", "description": "Paycheck"},
    ]
    # Auto-sync is on by default for new connections.
    assert (await client.get(f"{API}/simplefin/status", token=tok)).json()["auto_sync_enabled"] is True
    # Auto-sync switched off: session start does nothing.
    await client.request("PUT", f"{API}/simplefin/settings", json_body={"auto_sync_enabled": False}, token=tok)
    r = (await client.post(f"{API}/simplefin/sync?if_stale=true", token=tok)).json()
    assert r["synced"] is False and r["skipped_reason"] == "auto_sync_disabled"

    await client.request("PUT", f"{API}/simplefin/settings", json_body={"auto_sync_enabled": True}, token=tok)
    r = (await client.post(f"{API}/simplefin/sync?if_stale=true", token=tok)).json()
    assert r["synced"] is True and r["imported_count"] == 2, r
    assert r["balance_cents"] == 123456
    d = (await client.get(f"{API}/budgets/{now.year}/{now.month}", token=tok)).json()
    names = {li["name"]: li for g in d["groups"] for li in g["line_items"]}
    assert names["Uncategorized"]["actual_cents"] == 1234  # auto-created fallback line
    assert names["Pay"]["actual_cents"] == 200000  # first income line
    assert d["checking_balance_cents"] == 200000 - 1234

    # Second device opening the app right away is within the cooldown.
    calls = len(bridge.calls)
    r2 = (await client.post(f"{API}/simplefin/sync?mode=session", token=tok)).json()
    assert r2["synced"] is False and r2["skipped_reason"] == "cooldown"
    assert len(bridge.calls) == calls

    # Forced Sync Now runs and dedups everything.
    r3 = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r3["synced"] is True and r3["imported_count"] == 0 and r3["skipped_duplicate_count"] == 2

    # Once stale beyond the cooldown, session start syncs again.
    await session.execute(text("UPDATE simplefin_connections SET last_synced_at = :t"), {"t": now - timedelta(hours=3)})
    await session.commit()
    bridge.accounts[0]["transactions"].append(
        {"id": "A3", "posted": int(now.timestamp()) - 60, "amount": "-5.00", "description": "Bakery"}
    )
    r4 = (await client.post(f"{API}/simplefin/sync?if_stale=true", token=tok)).json()
    assert r4["synced"] is True and r4["imported_count"] == 1 and r4["skipped_duplicate_count"] == 2
    st = (await client.get(f"{API}/simplefin/status", token=tok)).json()
    assert st["last_imported_count"] == 1 and st["last_sync_error"] is None


async def test_cross_user_isolation(client, clean_tables, bridge):
    a = await account(client)
    bb = await account(client)
    await connect(client, a)
    ba, _ = await setup_month(client, a, 2026, 12)
    assert (await client.get(f"{API}/simplefin/status", token=bb)).json()["connected"] is False
    problem(await client.get(f"{API}/simplefin/accounts", token=bb), 404)
    problem(await client.request("PUT", f"{API}/simplefin/account", json_body={"account_id": "CHK1"}, token=bb), 404)
    problem(await client.request("PUT", f"{API}/simplefin/settings", json_body={"auto_sync_enabled": True}, token=bb), 404)
    problem(await client.post(f"{API}/simplefin/preview", json={"budget_id": ba["id"]}, token=bb), 404)
    problem(await client.post(f"{API}/simplefin/commit", json={"budget_id": ba["id"], "rows": [
        {"occurred_on": "2026-12-01", "kind": "expense", "total_cents": 100}]}, token=bb), 404)
    r = (await client.post(f"{API}/simplefin/sync", token=bb)).json()
    assert r["synced"] is False and r["skipped_reason"] == "not_connected"
    await client.delete(f"{API}/simplefin/connection", token=bb)
    assert (await client.get(f"{API}/simplefin/status", token=a)).json()["connected"] is True
    problem(await client.get(f"{API}/simplefin/status"), 401)


# ================================================================ pending transactions (migration 0007)
async def _current_month(client, tok):
    now = datetime.now(timezone.utc)
    b, L = await setup_month(client, tok, now.year, now.month)
    return now, b, L


async def _txs(client, tok, budget_id):
    r = await client.get(f"{API}/transactions", params={"budget_id": budget_id, "limit": 200}, token=tok)
    assert r.status_code == 200, r.body
    return r.json()["items"]


async def _recategorize(client, tok, tx, line_id):
    r = await client.patch(
        f"{API}/transactions/{tx['id']}",
        json={"version": tx["version"], "splits": [{"line_item_id": line_id, "amount_cents": tx["total_cents"]}]},
        token=tok,
    )
    assert r.status_code == 200, r.body
    return r.json()


def _day(now, offset_days):
    return int((now - timedelta(days=offset_days)).timestamp())


async def test_pending_param_sent_and_pending_affects_checking_balance(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, L = await _current_month(client, tok)
    bridge.accounts[0]["transactions"] = [
        {"id": "P1", "posted": 0, "transacted_at": _day(now, 0), "amount": "-25.50", "description": "Gas Hold", "pending": True},
    ]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["synced"] is True and r["imported_count"] == 1, r
    assert "pending=1" in bridge.calls[-1][1]
    assert r["updated_pending_count"] == 0 and r["removed_pending_count"] == 0
    items = await _txs(client, tok, b["id"])
    assert len(items) == 1 and items[0]["is_pending"] is True and items[0]["total_cents"] == 2550
    d = (await client.get(f"{API}/budgets/{now.year}/{now.month}", token=tok)).json()
    assert d["checking_balance_cents"] == -2550
    only_pending = (await client.get(f"{API}/transactions", params={"is_pending": "true"}, token=tok)).json()
    assert only_pending["total"] == 1
    none_pending = (await client.get(f"{API}/transactions", params={"is_pending": "false"}, token=tok)).json()
    assert none_pending["total"] == 0

    pv = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)).json()
    assert "pending=1" in bridge.calls[-1][1]
    assert pv["rows"][0]["is_pending"] is True and pv["rows"][0]["is_duplicate"] is True


async def test_pending_posts_with_same_id_updates_in_place(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, L = await _current_month(client, tok)
    bridge.accounts[0]["transactions"] = [
        {"id": "R1", "posted": 0, "transacted_at": _day(now, 1), "amount": "-40.00", "description": "Restaurant", "pending": True},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 1
    tx = (await _txs(client, tok, b["id"]))[0]
    await _recategorize(client, tok, tx, L["food"]["id"])

    # Tip added while still pending: amount changes in place.
    bridge.accounts[0]["transactions"][0]["amount"] = "-47.00"
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["imported_count"] == 0 and r["updated_pending_count"] == 1, r
    items = await _txs(client, tok, b["id"])
    assert len(items) == 1 and items[0]["total_cents"] == 4700 and items[0]["is_pending"] is True
    assert items[0]["splits"][0]["amount_cents"] == 4700

    # Posts with the same id.
    bridge.accounts[0]["transactions"][0].update({"posted": _day(now, 0), "pending": False})
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["imported_count"] == 0 and r["updated_pending_count"] == 1 and r["skipped_duplicate_count"] == 0, r
    items = await _txs(client, tok, b["id"])
    assert len(items) == 1 and items[0]["id"] == tx["id"]
    assert items[0]["is_pending"] is False
    assert items[0]["splits"][0]["line_item_id"] == L["food"]["id"]
    assert items[0]["occurred_on"] == (now - timedelta(days=0)).date().isoformat()

    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["imported_count"] == 0 and r["updated_pending_count"] == 0 and r["skipped_duplicate_count"] == 1, r


async def test_pending_posts_with_changed_id_upgrades_match(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, L = await _current_month(client, tok)
    bridge.accounts[0]["transactions"] = [
        {"id": "PEND-77", "posted": 0, "transacted_at": _day(now, 2), "amount": "-18.25", "description": "Corner Market", "pending": True},
        {"id": "PEND-78", "posted": 0, "transacted_at": _day(now, 2), "amount": "-18.25", "description": "Other Store", "pending": True},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 2
    items = {t["merchant"]: t for t in await _txs(client, tok, b["id"])}
    await _recategorize(client, tok, items["Corner Market"], L["food"]["id"])

    bridge.accounts[0]["transactions"] = [
        {"id": "POSTED-900", "posted": _day(now, 1), "amount": "-18.25", "description": "CORNER MARKET #12"},
        {"id": "PEND-78", "posted": 0, "transacted_at": _day(now, 2), "amount": "-18.25", "description": "Other Store", "pending": True},
    ]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["imported_count"] == 0 and r["updated_pending_count"] == 1 and r["removed_pending_count"] == 0, r
    items = {t["merchant"]: t for t in await _txs(client, tok, b["id"])}
    assert len(items) == 2
    up = items["Corner Market"]
    assert up["is_pending"] is False
    assert up["splits"][0]["line_item_id"] == L["food"]["id"]
    assert up["import_hash"] == sf.compute_import_hash(
        (await client.get(f"{API}/auth/me", token=tok)).json()["id"], "CHK1", "POSTED-900"
    )
    assert items["Other Store"]["is_pending"] is True

    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["imported_count"] == 0 and r["updated_pending_count"] == 0, r
    assert len(await _txs(client, tok, b["id"])) == 2


async def test_vanished_pending_hold_is_soft_deleted(client, session, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, L = await _current_month(client, tok)
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-1", "posted": 0, "transacted_at": _day(now, 0), "amount": "-75.00", "description": "Hotel Preauth", "pending": True},
        {"id": "OK-1", "posted": _day(now, 0), "amount": "-10.00", "description": "Pharmacy"},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 2
    bridge.accounts[0]["transactions"] = [
        {"id": "OK-1", "posted": _day(now, 0), "amount": "-10.00", "description": "Pharmacy"},
    ]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["removed_pending_count"] == 1 and r["imported_count"] == 0, r
    items = await _txs(client, tok, b["id"])
    assert [t["merchant"] for t in items] == ["Pharmacy"]
    d = (await client.get(f"{API}/budgets/{now.year}/{now.month}", token=tok)).json()
    assert d["checking_balance_cents"] == -1000
    tomb = await session.scalar(text("SELECT count(*) FROM transactions WHERE merchant = 'Hotel Preauth' AND deleted_at IS NOT NULL"))
    assert tomb == 1

    # A provider error suppresses removal so a partial response cannot delete real pending rows.
    bridge.accounts[0]["transactions"].append(
        {"id": "HOLD-2", "posted": 0, "transacted_at": _day(now, 0), "amount": "-30.00", "description": "Fuel Hold", "pending": True}
    )
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 1
    bridge.accounts[0]["transactions"] = [{"id": "OK-1", "posted": _day(now, 0), "amount": "-10.00", "description": "Pharmacy"}]
    bridge.errors = [{"code": "con.auth", "msg": "Bank needs re-authentication"}]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["removed_pending_count"] == 0, r
    assert len(await _txs(client, tok, b["id"])) == 2


async def test_manual_commit_imports_pending_and_upgrades_on_post(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    b, L = await setup_month(client, tok, 2026, 12)
    bridge.accounts[0]["transactions"] = [
        {"id": "M1", "posted": 0, "transacted_at": ts(2026, 12, 9), "amount": "-22.00", "description": "Cafe", "pending": True},
    ]
    pv = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)).json()
    row = pv["rows"][0]
    assert row["status"] == "pending" and row["is_pending"] is True
    body = {"budget_id": b["id"], "default_line_item_id": L["food"]["id"], "rows": [{
        "occurred_on": row["occurred_on"], "merchant": row["merchant"], "kind": row["kind"],
        "total_cents": row["total_cents"], "import_hash": row["import_hash"], "is_pending": row["is_pending"]}]}
    c = await client.post(f"{API}/simplefin/commit", json=body, token=tok)
    assert c.status_code == 201 and c.json()["imported_count"] == 1, c.body
    assert c.json()["transactions"][0]["is_pending"] is True

    bridge.accounts[0]["transactions"] = [
        {"id": "M1", "posted": ts(2026, 12, 10), "amount": "-22.00", "description": "Cafe"},
    ]
    pv = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)).json()
    row = pv["rows"][0]
    assert row["status"] == "update" and row["is_duplicate"] is False
    body["rows"][0].update({"occurred_on": row["occurred_on"], "is_pending": row["is_pending"]})
    c = await client.post(f"{API}/simplefin/commit", json=body, token=tok)
    assert c.json()["imported_count"] == 0 and c.json()["updated_pending_count"] == 1, c.body
    items = await _txs(client, tok, b["id"])
    assert len(items) == 1 and items[0]["is_pending"] is False and items[0]["occurred_on"] == "2026-12-10"


async def test_pending_reconciliation_is_per_user(client, clean_tables, bridge):
    a = await account(client)
    other = await account(client)
    await connect(client, a)
    await connect(client, other)
    now, ba, _ = await _current_month(client, a)
    _, bo, _ = await _current_month(client, other)
    hold = {"id": "HOLD-X", "posted": 0, "transacted_at": _day(now, 0), "amount": "-12.00", "description": "Hold", "pending": True}
    bridge.accounts[0]["transactions"] = [hold]
    assert (await client.post(f"{API}/simplefin/sync", token=a)).json()["imported_count"] == 1
    assert (await client.post(f"{API}/simplefin/sync", token=other)).json()["imported_count"] == 1
    bridge.accounts[0]["transactions"] = []
    r = (await client.post(f"{API}/simplefin/sync", token=a)).json()
    assert r["removed_pending_count"] == 1
    assert len(await _txs(client, a, ba["id"])) == 0
    assert len(await _txs(client, other, bo["id"])) == 1
