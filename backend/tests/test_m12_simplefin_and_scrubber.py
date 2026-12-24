"""SimpleFIN automatic sync defaults, preview side effects, pending matching and name scrubbing."""

import asyncio
import base64
import os
import subprocess
import sys
import uuid
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

import pytest
from sqlalchemy import text

from app.services import export_service as ex
from app.services import simplefin as sf
from app.services import simplefin_pending as pend
from app.services import simplefin_sync as syncsvc

API = "/api/v1"
PW = "StrongPass123!"
ACCESS_URL = "https://user-abc:secret-pass@bridge.example.com/simplefin"
CLAIM_URL = "https://bridge.example.com/simplefin/claim/tok123"
BACKEND_DIR = Path(__file__).resolve().parents[1]


def token_for(url: str) -> str:
    return base64.b64encode(url.encode()).decode()


def ts(y, m, d):
    return int(datetime(y, m, d, 12, tzinfo=timezone.utc).timestamp())


def day(now, offset_days):
    return int((now - timedelta(days=offset_days)).timestamp())


class FakeBridge:
    def __init__(self):
        self.accounts = [{"id": "CHK1", "name": "Everyday Checking", "currency": "USD", "balance": "500.00",
                          "available-balance": "480.00", "balance-date": ts(2026, 12, 20), "transactions": []}]
        self.calls = []
        self.errors = []

    async def __call__(self, url, *, method, headers=None, timeout):
        import json
        self.calls.append((method, url, dict(headers or {})))
        if method == "POST":
            return 200, ACCESS_URL.encode()
        return 200, json.dumps({"errlist": self.errors, "accounts": self.accounts}).encode()


@pytest.fixture
def bridge(monkeypatch):
    fake = FakeBridge()
    monkeypatch.setattr(sf, "http_request", fake)
    monkeypatch.setattr(sf, "_resolve", lambda host: ["8.8.8.8"])
    return fake


async def account(client, display_name=None):
    addr = f"sf12-{uuid.uuid4().hex[:10]}@example.com"
    body = {"email": addr, "password": PW}
    if display_name:
        body["display_name"] = display_name
    r = await client.post(f"{API}/auth/register", json=body)
    assert r.status_code == 201, r.body
    return r.json()["access_token"]


async def connect(client, tok):
    r = await client.post(f"{API}/simplefin/connect", json={"setup_token": token_for(CLAIM_URL)}, token=tok)
    assert r.status_code == 200, r.body
    return r.json()


async def setup_month(client, tok, year, month):
    b = (await client.post(f"{API}/budgets", json={"year": year, "month": month, "seed_default_groups": True}, token=tok)).json()
    g = {x["name"]: x for x in b["groups"]}
    r = await client.post(f"{API}/groups/{g['Living']['id']}/line-items", json={"name": "Groceries", "planned_cents": 0}, token=tok)
    assert r.status_code == 201, r.body
    return b, r.json()


async def current_month(client, tok):
    now = datetime.now(timezone.utc)
    b, food = await setup_month(client, tok, now.year, now.month)
    return now, b, food


async def txs(client, tok, budget_id):
    r = await client.get(f"{API}/transactions", params={"budget_id": budget_id, "limit": 200}, token=tok)
    assert r.status_code == 200, r.body
    return r.json()["items"]


async def all_txs(client, tok):
    r = await client.get(f"{API}/transactions", params={"limit": 200}, token=tok)
    assert r.status_code == 200, r.body
    return r.json()["items"]


# ====================================================================== automatic sync defaults
async def test_new_connection_enables_auto_sync_and_session_mode_syncs(client, clean_tables, bridge):
    tok = await account(client)
    res = await connect(client, tok)
    assert res["status"]["auto_sync_enabled"] is True
    st = (await client.get(f"{API}/simplefin/status", token=tok)).json()
    assert st["auto_sync_enabled"] is True and st["selected_account_id"] == "CHK1"
    now, b, food = await current_month(client, tok)
    bridge.accounts[0]["transactions"] = [
        {"id": "S1", "posted": day(now, 0), "amount": "-4.00", "description": "Corner Bakery"},
    ]
    r = (await client.post(f"{API}/simplefin/sync?mode=session", token=tok)).json()
    assert r["synced"] is True and r["imported_count"] == 1, r
    assert r["auto_sync_enabled"] is True and r["connected"] is True
    assert r["last_synced_at"] is not None and r["last_sync_error"] is None
    assert "last_balance_date" in r and r["skipped_reason"] is None
    # Within the session cooldown the next session-mode call is skipped, with status fields.
    r2 = (await client.post(f"{API}/simplefin/sync?mode=session", token=tok)).json()
    assert r2["synced"] is False and r2["skipped_reason"] == "cooldown"
    assert r2["auto_sync_enabled"] is True and r2["last_synced_at"] == r["last_synced_at"]
    # Legacy if_stale flag keeps working.
    r3 = (await client.post(f"{API}/simplefin/sync?if_stale=true", token=tok)).json()
    assert r3["skipped_reason"] == "cooldown"


async def test_explicitly_disabled_auto_sync_skips_session_but_not_manual(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    await current_month(client, tok)
    st = (await client.request("PUT", f"{API}/simplefin/settings", json_body={"auto_sync_enabled": False}, token=tok)).json()
    assert st["auto_sync_enabled"] is False
    r = (await client.post(f"{API}/simplefin/sync?mode=session", token=tok)).json()
    assert r["synced"] is False and r["skipped_reason"] == "auto_sync_disabled"
    assert r["auto_sync_enabled"] is False
    r = (await client.post(f"{API}/simplefin/sync?if_stale=true", token=tok)).json()
    assert r["skipped_reason"] == "auto_sync_disabled"
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["synced"] is True
    bad = await client.post(f"{API}/simplefin/sync?mode=background", token=tok)
    assert bad.status_code == 422


async def test_first_account_selection_turns_auto_sync_on(client, session, clean_tables, bridge):
    tok = await account(client)
    bridge.accounts.append({"id": "SAV1", "name": "Savings", "currency": "USD", "balance": "1.00",
                            "balance-date": ts(2026, 12, 20), "transactions": []})
    res = await connect(client, tok)
    assert res["status"]["selected_account_id"] is None
    await session.execute(text("UPDATE simplefin_connections SET auto_sync_enabled = false"))
    await session.commit()
    st = (await client.request("PUT", f"{API}/simplefin/account",
                               json_body={"account_id": "CHK1", "account_name": "Everyday Checking"}, token=tok)).json()
    assert st["selected_account_id"] == "CHK1" and st["auto_sync_enabled"] is True
    # Changing the account later keeps the user's own choice.
    await client.request("PUT", f"{API}/simplefin/settings", json_body={"auto_sync_enabled": False}, token=tok)
    st = (await client.request("PUT", f"{API}/simplefin/account",
                               json_body={"account_id": "SAV1", "account_name": "Savings"}, token=tok)).json()
    assert st["auto_sync_enabled"] is False


async def test_preview_and_account_listing_do_not_touch_sync_state(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, food = await current_month(client, tok)
    synced = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    before = (await client.get(f"{API}/simplefin/status", token=tok)).json()
    assert before["last_synced_at"] == synced["last_synced_at"]
    assert before["last_available_balance_cents"] == 48000

    bridge.accounts[0]["balance"] = "900.00"
    bridge.accounts[0]["available-balance"] = "850.00"
    pv = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)).json()
    assert pv["available_balance_cents"] == 85000  # preview still reports the live figure
    await client.get(f"{API}/simplefin/accounts", token=tok)
    after = (await client.get(f"{API}/simplefin/status", token=tok)).json()
    assert after["last_synced_at"] == before["last_synced_at"]
    assert after["last_available_balance_cents"] == 48000
    assert after["last_balance_cents"] == before["last_balance_cents"]
    assert after["last_balance_date"] == before["last_balance_date"]

    # A real sync then refreshes the stored balances together with the reconciled ledger.
    await client.post(f"{API}/simplefin/sync", token=tok)
    fresh = (await client.get(f"{API}/simplefin/status", token=tok)).json()
    assert fresh["last_available_balance_cents"] == 85000 and fresh["last_balance_cents"] == 90000


async def test_background_loop_first_check_runs_soon_after_startup(monkeypatch):
    sleeps = []
    runs = []

    async def fake_sleep(seconds):
        sleeps.append(seconds)
        if len(sleeps) >= 3:
            raise asyncio.CancelledError

    async def fake_run():
        runs.append(1)
        return 0

    monkeypatch.setattr(syncsvc.asyncio, "sleep", fake_sleep)
    monkeypatch.setattr(syncsvc, "run_due_syncs", fake_run)
    with pytest.raises(asyncio.CancelledError):
        await syncsvc.background_loop()
    assert sleeps[0] == syncsvc.BACKGROUND_FIRST_CHECK_SECONDS == 30
    assert sleeps[1] == sleeps[2] == 15 * 60
    assert len(runs) == 2


def _alembic(*args):
    env = dict(os.environ)
    env["DATABASE_URL"] = os.environ["TEST_DATABASE_URL"] if "TEST_DATABASE_URL" in os.environ else env["DATABASE_URL"]
    subprocess.run([sys.executable, "-m", "alembic", *args], cwd=BACKEND_DIR, env=env, check=True,
                   capture_output=True)


async def test_migration_0010_enables_auto_sync_and_backfills_pending_account(client, session, clean_tables, bridge):
    tok_sel = await account(client)
    await connect(client, tok_sel)
    now, b, food = await current_month(client, tok_sel)
    tok_none = await account(client)
    bridge.accounts.append({"id": "SAV1", "name": "Savings", "currency": "USD", "balance": "1.00",
                            "balance-date": ts(2026, 12, 20), "transactions": []})
    await connect(client, tok_none)  # two accounts now: nothing selected
    await session.execute(text("UPDATE simplefin_connections SET auto_sync_enabled = false"))
    # A pending bank row imported before the account column existed.
    await session.execute(
        text(
            "INSERT INTO transactions (id, user_id, budget_id, kind, occurred_on, merchant, total_cents, "
            "is_transfer, is_pending, import_hash, version, created_at, updated_at) "
            "SELECT gen_random_uuid(), b.user_id, b.id, 'expense', b.year * 0 + CURRENT_DATE, 'Old Hold', 1500, "
            "false, true, 'legacyhash', 1, now(), now() FROM budgets b WHERE b.id = :b"
        ),
        {"b": b["id"]},
    )
    await session.execute(
        text(
            "INSERT INTO transaction_splits (id, transaction_id, user_id, line_item_id, amount_cents, created_at, updated_at) "
            "SELECT gen_random_uuid(), t.id, t.user_id, :li, t.total_cents, now(), now() "
            "FROM transactions t WHERE t.merchant = 'Old Hold'"
        ),
        {"li": food["id"]},
    )
    await session.commit()
    try:
        _alembic("downgrade", "0009")
        default = await session.scalar(
            text("SELECT column_default FROM information_schema.columns WHERE table_name='simplefin_connections' "
                 "AND column_name='auto_sync_enabled'")
        )
        assert default == "false"
        _alembic("upgrade", "head")
    finally:
        _alembic("upgrade", "head")
    session.expire_all()
    default = await session.scalar(
        text("SELECT column_default FROM information_schema.columns WHERE table_name='simplefin_connections' "
             "AND column_name='auto_sync_enabled'")
    )
    assert default == "true"
    rows = (await session.execute(text("SELECT selected_account_id, auto_sync_enabled FROM simplefin_connections"))).all()
    by_sel = {sel: enabled for sel, enabled in rows}
    assert by_sel["CHK1"] is True
    assert by_sel[None] is False
    acct = await session.scalar(text("SELECT simplefin_account_id FROM transactions WHERE merchant = 'Old Hold'"))
    assert acct == "CHK1"


# ====================================================================== pending matching
def test_sync_window_always_looks_back_at_least_14_days():
    mid = datetime(2026, 12, 23, 9, tzinfo=timezone.utc)
    assert syncsvc.sync_window_start(mid) == datetime(2026, 12, 1, tzinfo=timezone.utc)
    early = datetime(2026, 12, 3, 9, tzinfo=timezone.utc)
    assert syncsvc.sync_window_start(early) == datetime(2026, 11, 19, 0, tzinfo=timezone.utc)
    jan = datetime(2027, 1, 10, 9, tzinfo=timezone.utc)
    assert syncsvc.sync_window_start(jan) == datetime(2026, 12, 27, tzinfo=timezone.utc)


def test_fuzzy_helpers():
    assert pend.MATCH_WINDOW_DAYS == 7
    assert pend.merchants_match("TST* BLUEBIRD BISTRO 001", "Bluebird Bistro")
    assert pend.merchants_match("Corner Market", "CORNER MARKET #12")
    assert not pend.merchants_match("Corner Market", "Fuel Station")
    assert not pend.merchants_match("Harbor Hardware", "Lakeside Inn")
    assert pend.fuzzy_amount_tolerance_cents(2000, 2400) == 2500
    assert pend.fuzzy_amount_tolerance_cents(20000, 21000) == 4200


async def test_posted_with_tip_and_new_id_clears_pending_in_place(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, food = await current_month(client, tok)
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-A", "posted": 0, "transacted_at": day(now, 2), "amount": "-40.00",
         "description": "BLUEBIRD BISTRO", "pending": True},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 1
    held = (await txs(client, tok, b["id"]))[0]
    r = await client.patch(f"{API}/transactions/{held['id']}",
                           json={"version": held["version"], "splits": [{"line_item_id": food["id"], "amount_cents": 4000}]},
                           token=tok)
    assert r.status_code == 200, r.body
    # Posts under a new id with an 18% tip added.
    bridge.accounts[0]["transactions"] = [
        {"id": "POST-A", "posted": day(now, 1), "amount": "-47.20", "description": "TST* BLUEBIRD BISTRO"},
    ]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["imported_count"] == 0 and r["updated_pending_count"] == 1 and r["removed_pending_count"] == 0, r
    items = await txs(client, tok, b["id"])
    assert len(items) == 1
    assert items[0]["is_pending"] is False and items[0]["total_cents"] == 4720
    assert items[0]["splits"][0]["line_item_id"] == food["id"]
    assert items[0]["splits"][0]["amount_cents"] == 4720


async def test_fuzzy_match_requires_merchant_and_amount_tolerance(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, food = await current_month(client, tok)
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-B", "posted": 0, "transacted_at": day(now, 1), "amount": "-10.00",
         "description": "Corner Market", "pending": True},
        {"id": "HOLD-C", "posted": 0, "transacted_at": day(now, 1), "amount": "-100.00",
         "description": "Harbor Hardware", "pending": True},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 2
    bridge.accounts[0]["transactions"] = [
        # Different merchant, close amount: no match.
        {"id": "POST-B", "posted": day(now, 0), "amount": "-11.00", "description": "Fuel Station"},
        # Same merchant but far outside tolerance: no match.
        {"id": "POST-C", "posted": day(now, 0), "amount": "-180.00", "description": "HARBOR HARDWARE #4"},
    ]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["updated_pending_count"] == 0 and r["imported_count"] == 2, r
    items = await txs(client, tok, b["id"])
    assert sum(1 for t in items if t["is_pending"]) == 0  # vanished holds were cleaned up
    assert len(items) == 2


async def test_changed_id_exact_amount_matches_within_seven_days(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, food = await current_month(client, tok)
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-D", "posted": 0, "transacted_at": day(now, 7), "amount": "-33.00",
         "description": "Riverside Books", "pending": True},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 1
    bridge.accounts[0]["transactions"] = [
        {"id": "POST-D", "posted": day(now, 0), "amount": "-33.00", "description": "RIVERSIDE BOOKS"},
    ]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["imported_count"] == 0 and r["updated_pending_count"] == 1, r
    items = await all_txs(client, tok)
    assert len(items) == 1 and items[0]["is_pending"] is False


async def test_lookback_clears_prior_month_hold_early_in_new_month(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now = datetime.now(timezone.utc)
    prev = (now.replace(day=1) - timedelta(days=1))
    pb, _ = await setup_month(client, tok, prev.year, prev.month)
    cb, _ = await setup_month(client, tok, now.year, now.month)
    hold_day = now.replace(day=1) - timedelta(days=2)
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-E", "posted": 0, "transacted_at": int(hold_day.timestamp()), "amount": "-60.00",
         "description": "Lakeside Inn", "pending": True},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 1
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-E", "posted": day(now, 0), "amount": "-60.00", "description": "Lakeside Inn"},
    ]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["updated_pending_count"] == 1, r
    url = bridge.calls[-1][1]
    start = int(url.split("start-date=")[1].split("&")[0])
    assert start <= int((now - timedelta(days=14)).timestamp()) + 5
    items = await all_txs(client, tok)
    assert len(items) == 1 and items[0]["is_pending"] is False


async def test_unrelated_account_warning_does_not_block_cleanup(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, food = await current_month(client, tok)
    bridge.accounts[0]["conn_id"] = "CONN-CHK"
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-F", "posted": 0, "transacted_at": day(now, 0), "amount": "-12.00",
         "description": "Fuel Hold", "pending": True},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 1
    bridge.accounts[0]["transactions"] = []
    bridge.errors = [{"code": "con.auth", "msg": "Other bank needs attention", "conn_id": "CONN-OTHER"},
                     {"code": "act.missing", "msg": "Savings unavailable", "account_id": "SAV9"}]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["removed_pending_count"] == 1, r
    assert await txs(client, tok, b["id"]) == []

    # An error naming the selected account still blocks cleanup.
    bridge.errors = []
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-G", "posted": 0, "transacted_at": day(now, 0), "amount": "-9.00",
         "description": "Hotel Hold", "pending": True},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 1
    bridge.accounts[0]["transactions"] = []
    bridge.errors = [{"code": "act.failed", "msg": "Account unavailable", "account_id": "CHK1"}]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["removed_pending_count"] == 0, r
    bridge.errors = [{"code": "con.auth", "msg": "Connection failed", "conn_id": "CONN-CHK"}]
    r = (await client.post(f"{API}/simplefin/sync", token=tok)).json()
    assert r["removed_pending_count"] == 0, r
    assert len(await txs(client, tok, b["id"])) == 1


async def test_manual_commit_cleans_up_vanished_holds(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    now, b, food = await current_month(client, tok)
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-H", "posted": 0, "transacted_at": day(now, 0), "amount": "-20.00",
         "description": "Rental Hold", "pending": True},
        {"id": "OK-H", "posted": day(now, 0), "amount": "-5.00", "description": "Pharmacy"},
    ]
    assert (await client.post(f"{API}/simplefin/sync", token=tok)).json()["imported_count"] == 2
    bridge.accounts[0]["transactions"] = [
        {"id": "OK-H", "posted": day(now, 0), "amount": "-5.00", "description": "Pharmacy"},
    ]
    pv = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)).json()
    row = pv["rows"][0]
    c = await client.post(f"{API}/simplefin/commit", json={"budget_id": b["id"], "default_line_item_id": food["id"], "rows": [{
        "occurred_on": row["occurred_on"], "merchant": row["merchant"], "kind": row["kind"],
        "total_cents": row["total_cents"], "import_hash": row["import_hash"], "is_pending": row["is_pending"]}]}, token=tok)
    assert c.status_code == 201, c.body
    assert c.json()["removed_pending_count"] == 1, c.json()
    assert [t["merchant"] for t in await txs(client, tok, b["id"])] == ["Pharmacy"]


async def test_manual_commit_fuzzy_tip_updates_amount(client, clean_tables, bridge):
    tok = await account(client)
    await connect(client, tok)
    b, food = await setup_month(client, tok, 2026, 12)
    bridge.accounts[0]["transactions"] = [
        {"id": "HOLD-I", "posted": 0, "transacted_at": ts(2026, 12, 9), "amount": "-30.00",
         "description": "Bluebird Bistro", "pending": True},
    ]
    pv = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)).json()
    row = pv["rows"][0]
    body = {"budget_id": b["id"], "default_line_item_id": food["id"], "rows": [{
        "occurred_on": row["occurred_on"], "merchant": row["merchant"], "kind": row["kind"],
        "total_cents": row["total_cents"], "import_hash": row["import_hash"], "is_pending": row["is_pending"]}]}
    assert (await client.post(f"{API}/simplefin/commit", json=body, token=tok)).json()["imported_count"] == 1
    bridge.accounts[0]["transactions"] = [
        {"id": "POST-I", "posted": ts(2026, 12, 10), "amount": "-36.00", "description": "BLUEBIRD BISTRO"},
    ]
    pv = (await client.post(f"{API}/simplefin/preview", json={"budget_id": b["id"]}, token=tok)).json()
    row = pv["rows"][0]
    assert row["status"] == "update"
    body["rows"][0].update({"occurred_on": row["occurred_on"], "total_cents": row["total_cents"],
                            "import_hash": row["import_hash"], "is_pending": row["is_pending"]})
    c = (await client.post(f"{API}/simplefin/commit", json=body, token=tok)).json()
    assert c["imported_count"] == 0 and c["updated_pending_count"] == 1, c
    items = await txs(client, tok, b["id"])
    assert len(items) == 1 and items[0]["is_pending"] is False and items[0]["total_cents"] == 3600


# ====================================================================== truncated name scrubbing
def test_truncated_uppercase_name_fragments_are_scrubbed():
    terms = ex.extract_user_name_terms("Alexander Morgan", None)
    for memo in ("FIDELITY BROKERAGE MORGAN,ALEXA", "ALLY BANK ACH MORGAN,ALEXA", "FIDELITY BROKERAGE MORGAN, ALEXAN"):
        cleaned = ex.sanitize_text_for_ai(memo, terms)
        assert cleaned.endswith("[Name]"), (memo, cleaned)
        assert "ALEX" not in cleaned.upper() and "MORGAN" not in cleaned.upper(), (memo, cleaned)
    assert ex.sanitize_text_for_ai("FIDELITY BROKERAGE MORGAN,ALEXA", terms) == "FIDELITY BROKERAGE [Name]"
    assert ex.sanitize_text_for_ai("ALLY BANK ACH MORGAN,ALEXA", terms) == "ALLY BANK ACH [Name]"
    assert ex.sanitize_text_for_ai("DEPOSIT X,MORG", terms) == "DEPOSIT X,[Name]"
    assert ex.sanitize_text_for_ai("TRANSFER/ALEXAN REF", terms) == "TRANSFER/[Name] REF"
    # Mixed-case words after a comma are not treated as bank-truncated fragments.
    assert ex.sanitize_text_for_ai("Playlist, Alexa devices", ["Alexandra Morgan"]) == "Playlist, Alexa devices"
    # Common merchant words are untouched.
    assert ex.sanitize_text_for_ai("CORNER, MARKET", terms) == "CORNER, MARKET"
    assert ex.sanitize_text_for_ai("ALEXANDRIA LIBRARY", terms) == "ALEXANDRIA LIBRARY"


def test_truncated_fragment_that_is_a_common_word_only_after_scrubbed_name():
    terms = ex.extract_user_name_terms("William Carter", None)
    assert ex.sanitize_text_for_ai("DRIVE THRU, WILL CALL", terms) == "DRIVE THRU, WILL CALL"
    assert ex.sanitize_text_for_ai("ACH CARTER,WILL", terms) == "ACH [Name]"


async def test_ai_export_scrubs_truncated_owner_name(client):
    tok = await account(client, display_name="Alexander Morgan")
    b, food = await setup_month(client, tok, 2026, 11)
    for merchant, memo in (("Fidelity Brokerage", "FIDELITY BROKERAGE MORGAN,ALEXA"),
                           ("Ally Bank", "ALLY BANK ACH MORGAN,ALEXA")):
        r = await client.post(f"{API}/transactions", json={
            "budget_id": b["id"], "kind": "expense", "occurred_on": "2026-11-05", "merchant": merchant,
            "memo": memo, "total_cents": 1000, "splits": [{"line_item_id": food["id"], "amount_cents": 1000}]}, token=tok)
        assert r.status_code == 201, r.body
    for fmt in ("markdown", "json"):
        r = await client.get(f"{API}/exports/ai-context", params={"year": 2026, "month": 11, "format": fmt}, token=tok)
        path = fmt
        assert r.status_code == 200, (path, r.body)
        body = r.body.decode() if isinstance(r.body, bytes) else str(r.body)
        assert "ALEXA" not in body.upper(), path
        assert "MORGAN" not in body.upper(), path


# ---- SimpleFIN timestamp -> calendar date (timezone handling) ----

def _epoch(y, m, d, hh=0, mm=0):
    return int(datetime(y, m, d, hh, mm, tzinfo=timezone.utc).timestamp())


def test_pending_midnight_utc_next_day_becomes_local_previous_day():
    denver = sf.ZoneInfo("America/Denver")
    hold = {"id": "H1", "posted": 0, "transacted_at": _epoch(2026, 12, 24), "pending": True, "amount": "-21.99"}
    assert sf.transaction_date(hold, tz=denver, today=date(2026, 12, 23)) == date(2026, 12, 23)
    # Flagged pending with a non-zero posted stamp behaves the same.
    hold2 = {"id": "H2", "posted": _epoch(2026, 12, 24), "pending": True, "amount": "-10.49"}
    assert sf.transaction_date(hold2, tz=denver, today=date(2026, 12, 23)) == date(2026, 12, 23)


def test_pending_future_date_is_clamped_to_today_even_in_utc():
    hold = {"id": "H1", "posted": 0, "transacted_at": _epoch(2026, 12, 24), "pending": True, "amount": "-21.99"}
    assert sf.transaction_date(hold, tz=timezone.utc, today=date(2026, 12, 23)) == date(2026, 12, 23)
    # Once it really is Dec 24 (UTC), the same stamp is simply Dec 24.
    assert sf.transaction_date(hold, tz=timezone.utc, today=date(2026, 12, 24)) == date(2026, 12, 24)


def test_pending_evening_authorization_uses_local_day():
    denver = sf.ZoneInfo("America/Denver")
    # Dec 23 7:30 PM MST == Dec 24 02:30 UTC; synced at 8 PM MST when UTC is already Dec 24.
    hold = {"id": "H3", "posted": 0, "transacted_at": _epoch(2026, 12, 24, 2, 30), "pending": True}
    assert sf.transaction_date(hold, tz=denver, today=date(2026, 12, 23)) == date(2026, 12, 23)


def test_posted_noon_utc_keeps_same_day_in_us_and_eu_timezones():
    posted = {"id": "P1", "posted": _epoch(2026, 12, 22, 12), "amount": "-149.52"}
    for name in ("America/Denver", "America/Los_Angeles", "Pacific/Honolulu", "UTC", "Europe/Berlin"):
        assert sf.transaction_date(posted, tz=sf.ZoneInfo(name), today=date(2026, 12, 23)) == date(2026, 12, 22), name


def test_posted_midnight_utc_date_only_is_not_shifted_back():
    posted = {"id": "P2", "posted": _epoch(2026, 12, 22), "amount": "-20.00"}
    for name in ("America/Denver", "America/Los_Angeles", "UTC", "Europe/Berlin"):
        assert sf.transaction_date(posted, tz=sf.ZoneInfo(name), today=date(2026, 12, 23)) == date(2026, 12, 22), name


def test_app_timezone_resolution_order(monkeypatch):
    from app.core.config import get_settings

    monkeypatch.delenv("APP_TIMEZONE", raising=False)
    monkeypatch.delenv("TZ", raising=False)
    monkeypatch.setattr(get_settings(), "app_timezone", "", raising=False)
    monkeypatch.setenv("TZ", "America/Denver")
    assert str(sf.app_timezone()) == "America/Denver"
    monkeypatch.setenv("APP_TIMEZONE", "Europe/Berlin")
    assert str(sf.app_timezone()) == "Europe/Berlin"
    monkeypatch.setenv("APP_TIMEZONE", "Not/AZone")
    assert str(sf.app_timezone()) == "America/Denver"


def test_transaction_rows_use_app_timezone(monkeypatch):
    monkeypatch.setenv("APP_TIMEZONE", "America/Denver")
    account = {"id": "CHK1", "transactions": [
        {"id": "H1", "posted": 0, "transacted_at": _epoch(2026, 12, 24), "pending": True,
         "amount": "-21.99", "description": "Hold"},
    ]}
    rows = sf.transaction_rows(uuid.uuid4(), account, include_pending=True)
    assert rows[0]["occurred_on"] <= sf.local_today()
