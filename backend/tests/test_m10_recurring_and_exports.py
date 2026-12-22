"""Auto-populated recurring bills on budget create/copy, and AI-context export upgrades."""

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
    addr = f"m10-{uuid.uuid4().hex[:10]}@example.com"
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


def lines(d):
    return {li["name"]: (g["name"], li) for g in d["groups"] for li in g["line_items"]}


def count_named(d, name):
    return sum(1 for g in d["groups"] for li in g["line_items"] if li["name"].strip().lower() == name.strip().lower())


async def setup_bills(client, tok):
    return {
        "rent": await bill(client, tok, name="Rent", category_group_name="housing", amount_cents=150_000, due_day=1),
        "mobile": await bill(client, tok, name="US Mobile", amount_cents=54_000, due_day=20,
                             cadence="semi_annual", due_month=3),
        "ins": await bill(client, tok, name="Car Insurance", category_group_name="Auto", amount_cents=181_000,
                          due_day=12, cadence="annual", due_month=12),
        "reg": await bill(client, tok, name="Car Registration", amount_cents=30_000, due_day=5,
                          cadence="annual", due_month=11),
        "old": await bill(client, tok, name="Old Gym", amount_cents=3_000, due_day=3, is_active=False),
    }


# ================================================================ recurring bills
async def test_create_budget_auto_populates_due_recurring_bills(client, clean_tables):
    tok = await account(client)
    await setup_bills(client, tok)

    dec = lines(await create(client, tok, 2026, 12))
    assert "Rent" in dec and dec["Rent"][0] == "Housing"  # matched default group case-insensitively
    assert dec["Rent"][1]["planned_cents"] == 150_000
    assert "Car Insurance" in dec and dec["Car Insurance"][0] == "Auto"
    assert dec["Car Insurance"][1]["planned_cents"] == 181_000  # full bill in its due month
    assert dec["Car Insurance"][1]["due_day"] == 12
    assert "Car Registration" not in dec and "US Mobile" not in dec and "Old Gym" not in dec

    nov = lines(await create(client, tok, 2026, 11))
    assert {"Rent", "Car Registration"} <= set(nov) and "Car Insurance" not in nov
    mar = lines(await create(client, tok, 2027, 3))
    sep = lines(await create(client, tok, 2027, 9))
    apr = lines(await create(client, tok, 2027, 4))
    assert "US Mobile" in mar and "US Mobile" in sep  # both semi-annual due months
    assert mar["US Mobile"][0] == "Bills"  # blank group name defaults to Bills
    assert "US Mobile" not in apr
    assert set(apr) == {"Rent"}


async def test_create_without_default_groups_and_apply_idempotent(client, clean_tables):
    tok = await account(client)
    await setup_bills(client, tok)
    r = await client.post(f"{API}/budgets", json={"year": 2026, "month": 12}, token=tok)
    assert r.status_code == 201
    d = r.json()
    got = lines(d)
    assert {"Rent", "Car Insurance"} <= set(got)
    res = (await client.post(f"{API}/budgets/{d['id']}/apply-recurring", token=tok)).json()
    assert count_named(res["budget"], "Rent") == 1 and count_named(res["budget"], "Car Insurance") == 1
    again = (await client.post(f"{API}/budgets/{d['id']}/apply-recurring", token=tok)).json()
    assert again["added_count"] == 0


async def test_copy_month_adds_due_bills_without_duplicates(client, clean_tables):
    tok = await account(client)
    b = await setup_bills(client, tok)
    nov = await create(client, tok, 2026, 11)
    assert {"Rent", "Car Registration"} <= set(lines(nov))

    dec = await copy(client, tok, 2026, 12, 2026, 11)
    dl = lines(dec)
    assert "Car Insurance" in dl and dl["Car Insurance"][1]["planned_cents"] == 181_000
    assert dl["Car Insurance"][1]["recurring_bill_id"] == b["ins"]["id"]
    assert count_named(dec, "Rent") == 1
    # November's annual registration (non-sinking) is not carried into December where it is not due
    assert "Car Registration" not in dl

    jan = await copy(client, tok, 2027, 1, 2026, 12)
    jl = lines(jan)
    assert "Rent" in jl and count_named(jan, "Rent") == 1
    assert "Car Insurance" not in jl  # December's annual bill not carried into January
    mar = await copy(client, tok, 2027, 3, 2027, 1)
    assert "US Mobile" in lines(mar)


async def test_copy_keeps_periodic_sinking_funds(client, clean_tables):
    tok = await account(client)
    await setup_bills(client, tok)
    # October created with explicit apply -> periodic bills become sinking-fund set-asides
    octo = await create(client, tok, 2026, 10, apply_recurring_bills=True)
    ol = lines(octo)
    assert ol["Car Insurance"][1]["is_sinking_fund"] is True
    assert ol["Car Insurance"][1]["planned_cents"] == (181_000 + 6) // 12
    nov = await copy(client, tok, 2026, 11, 2026, 10)
    nl = lines(nov)
    # sinking funds carry over as usual, and the due "Car Registration" is not duplicated
    assert nl["Car Insurance"][1]["is_sinking_fund"] is True
    assert count_named(nov, "Car Registration") == 1
    dec = await copy(client, tok, 2026, 12, 2026, 11)
    assert count_named(dec, "Car Insurance") == 1
    assert lines(dec)["Car Insurance"][1]["is_sinking_fund"] is True


async def test_copy_dedups_existing_name_variants(client, clean_tables):
    tok = await account(client)
    await bill(client, tok, name="Internet", amount_cents=7_000, due_day=8)
    src = await create(client, tok, 2026, 5)
    g = next(g for g in src["groups"] if g["name"] == "Living")
    li = lines(src)["Internet"][1]
    assert (await client.delete(f"{API}/line-items/{li['id']}", token=tok)).status_code == 204
    r = await client.post(
        f"{API}/groups/{g['id']}/line-items", json={"name": " internet", "planned_cents": 6_500}, token=tok
    )
    assert r.status_code == 201
    nxt = await copy(client, tok, 2026, 6, 2026, 5)
    assert count_named(nxt, "internet") == 1
    kept = [li for g in nxt["groups"] for li in g["line_items"] if li["name"].strip().lower() == "internet"]
    assert kept[0]["planned_cents"] == 6_500 and kept[0]["recurring_bill_id"] is None


async def test_new_bill_does_not_mutate_existing_budgets_until_applied(client, clean_tables):
    tok = await account(client)
    dec = await create(client, tok, 2026, 12)
    await bill(client, tok, name="Water", amount_cents=4_000, due_day=9)
    cur = (await client.get(f"{API}/budgets/2026/12", token=tok)).json()
    assert "Water" not in lines(cur)
    res = (await client.post(f"{API}/budgets/{dec['id']}/apply-recurring", token=tok)).json()
    assert res["added_count"] == 1 and "Water" in lines(res["budget"])


async def test_recurring_auto_population_is_user_isolated(client, clean_tables):
    a = await account(client)
    b = await account(client)
    await bill(client, a, name="A only bill", amount_cents=1_000, due_day=1)
    assert "A only bill" not in lines(await create(client, b, 2026, 12))
    assert "A only bill" in lines(await create(client, a, 2026, 12))


# ================================================================ AI export: sanitizer
def test_sanitize_text_for_ai_cases():
    f = ex.sanitize_text_for_ai
    assert f("ACH DEBIT GEICO AUTO INDN:ALEX MORGAN CO ID:1234567890 TRACE#987654321012345") == "ACH DEBIT GEICO AUTO"
    assert f("TRN: 998877XY PAYROLL") == "PAYROLL"
    assert f("CITY WATER IND ID: 4455AA") == "CITY WATER"
    assert f("Payment CONF# A1B2C3 REF# 445566") == "Payment"
    assert f("POS DEBIT 12345678 TARGET 00012345") == "POS DEBIT TARGET"
    assert f("Email user@example.com call 555-123-4567") == "Email call"
    assert f("ACCT XXXX1234 POWER") == "POWER"
    assert f("Card ending in 1234 STORE") == "Card STORE"
    assert f("Walmart Supercenter") == "Walmart Supercenter"
    assert f("Coffee - Shop #12") == "Coffee - Shop #12"
    assert f("SECURITY ALARM CO") == "SECURITY ALARM CO"
    assert f("Store 1234") == "Store 1234"
    assert f("TRACE#123") == "[Redacted]"
    assert f(None) is None
    assert f("") == ""


# ================================================================ AI export: periods, frequency
async def tx(client, tok, budget_id, kind, lid, amount, day, merchant, memo=None, split_memo=None):
    sp = {"line_item_id": lid, "amount_cents": amount}
    if split_memo:
        sp["memo"] = split_memo
    body = {"budget_id": budget_id, "kind": kind, "occurred_on": day, "merchant": merchant,
            "total_cents": amount, "splits": [sp]}
    if memo:
        body["memo"] = memo
    r = await client.post(f"{API}/transactions", json=body, token=tok)
    assert r.status_code == 201, r.body
    return r.json()


async def seed_export(client, tok):
    ids = {}
    for (y, m) in [(2026, 10), (2026, 11), (2026, 12), (2027, 1)]:
        d = (await client.post(f"{API}/budgets", json={"year": y, "month": m, "seed_default_groups": True}, token=tok)).json()
        g = next(g for g in d["groups"] if g["name"] == "Living")
        li = (await client.post(
            f"{API}/groups/{g['id']}/line-items", json={"name": "Groceries", "planned_cents": 50_000}, token=tok
        )).json()
        ids[(y, m)] = (d["id"], li["id"])
    b, li = ids[(2026, 10)]
    await tx(client, tok, b, "expense", li, 40_000, "2026-10-05", "Grocer")
    b, li = ids[(2026, 11)]
    await tx(client, tok, b, "expense", li, 44_000, "2026-11-05",
             "ACH DEBIT GEICO AUTO INDN:ALEX MORGAN CO ID:1234567890 TRACE#987654321012345",
             memo="Contact user@example.com or 555-123-4567 CONF# 778899")
    b, li = ids[(2026, 12)]
    await tx(client, tok, b, "expense", li, 20_000, "2026-12-05", "Market REF# 5544332211",
             split_memo="TRN: 123ABC IND ID: 99")
    await bill(client, tok, name="Car Insurance", amount_cents=181_000, due_day=12, cadence="annual", due_month=12)
    await bill(client, tok, name="US Mobile", amount_cents=54_000, due_day=20, cadence="semi_annual", due_month=3)
    await bill(client, tok, name="Rent", amount_cents=150_000, due_day=1)
    return ids


async def build(session):
    uid = (await session.execute(text("select user_id from budgets limit 1"))).scalar()
    sc = await ex.resolve_scope(session, uid, "all", None, None)
    return await ex.build_dataset(session, uid, sc)


async def test_ai_export_period_status_and_spending_change(client, session, clean_tables):
    tok = await account(client)
    await seed_export(client, tok)
    ds = await build(session)
    as_of = date(2026, 12, 21)
    d = json.loads(ex.ai_context_json(ds, ex.exported_at_now(), as_of=as_of))
    ov = {s["month"]: s for s in d["overview"]}
    assert ov["2026-10"]["period_status"] == "complete"
    assert ov["2026-10"]["spending_change_status"] == "not_yet_available"  # first month
    assert ov["2026-11"]["spending_change_status"] == "calculated"
    assert ov["2026-11"]["spending_change_percent_tenths"] == 100
    assert ov["2026-11"]["spending_change_pct"] == "10.0"
    assert ov["2026-12"]["period_status_label"] == "In progress (month-to-date)"
    assert ov["2026-12"]["spending_change_status"] == "month_to_date"
    assert ov["2026-12"]["spending_change_pct"] is None
    assert ov["2027-01"]["period_status_label"] == "Future budget"
    assert ov["2027-01"]["spending_change_status"] == "not_yet_available"
    assert ov["2027-01"]["spending_change_percent_tenths"] is None
    rp = d["reporting_period"]
    assert rp["in_progress_months"] == ["2026-12"] and rp["future_months"] == ["2027-01"]
    assert "December 2026 is an in-progress month (month-to-date through 2026-12-21)" in rp["note"]
    assert "January 2027 is a future budget" in rp["note"]

    md = ex.ai_context_markdown(ds, ex.exported_at_now(), as_of=as_of)
    assert "Reporting period note:** December 2026 is an in-progress month" in md
    assert "January 2027 is a future budget" in md
    assert "| Period Status |" in md
    row_jan = next(ln for ln in md.splitlines() if ln.startswith("| January 2027 |"))
    row_dec = next(ln for ln in md.splitlines() if ln.startswith("| December 2026 |"))
    row_nov = next(ln for ln in md.splitlines() if ln.startswith("| November 2026 |"))
    assert "Not yet available" in row_jan and "-100" not in row_jan
    assert "Month-to-date" in row_dec
    assert "+$40.00 (+10.0%)" in row_nov

    # Later as-of: January 2027 is in progress, everything before complete
    d2 = json.loads(ex.ai_context_json(ds, ex.exported_at_now(), as_of=date(2027, 1, 10)))
    ov2 = {s["month"]: s for s in d2["overview"]}
    assert ov2["2027-01"]["spending_change_status"] == "not_yet_available"  # no actuals yet
    assert ov2["2026-12"]["spending_change_status"] == "calculated"


async def test_ai_export_recurring_frequency_and_amounts(client, session, clean_tables):
    tok = await account(client)
    await seed_export(client, tok)
    ds = await build(session)
    as_of = date(2026, 12, 21)
    d = json.loads(ex.ai_context_json(ds, ex.exported_at_now(), as_of=as_of))
    bills = {b["name"]: b for b in d["recurring_bills"]}
    ins = bills["Car Insurance"]
    assert ins["frequency"] == "Annual" and ins["cadence"] == "annual"
    assert ins["bill_amount_cents"] == 181_000 and ins["bill_amount"] == "$1,810.00"
    assert ins["monthly_contribution_cents"] == (181_000 + 6) // 12
    assert ins["next_due_date"] == "2027-12-12"
    assert ins["amount_basis"].startswith("Actual bill amount")
    mob = bills["US Mobile"]
    assert mob["frequency"] == "Semi-annual" and mob["monthly_contribution_cents"] == 9_000
    assert mob["next_due_date"] == "2027-03-20"
    assert bills["Rent"]["frequency"] == "Monthly" and bills["Rent"]["next_due_date"] == "2027-01-01"
    assert bills["Rent"]["monthly_contribution_cents"] == 150_000

    md = ex.ai_context_markdown(ds, ex.exported_at_now(), as_of=as_of)
    assert ("| Bill | Group | Frequency | Due Day | Due Month(s) | Next Due Date | Bill Amount | "
            "Monthly Contribution | Active |") in md
    assert "Bill Amount is the full actual bill paid each time it is due" in md
    assert "| Annual |" in md and "2027-12-12" in md and "| Semi-annual |" in md


async def test_ai_export_scrubs_identifiers_without_touching_db_or_csv(client, session, clean_tables):
    tok = await account(client)
    await seed_export(client, tok)
    md = (await client.get(f"{API}/exports/ai-context", params={"scope": "all"}, token=tok)).body.decode()
    js = (await client.get(
        f"{API}/exports/ai-context", params={"scope": "all", "format": "json"}, token=tok
    )).body.decode()
    for out in (md, js):
        for bad in ["ALEX MORGAN", "987654321012345", "1234567890", "user@example.com", "555-123-4567",
                    "778899", "5544332211", "123ABC", "INDN:", "TRACE#"]:
            assert bad not in out, bad
        assert "ACH DEBIT GEICO AUTO" in out
        assert "scrubbed" in out
    d = json.loads(js)
    nov = next(m for m in d["months"] if m["month"] == "2026-11")
    assert nov["transactions"][0]["memo"] == "Contact or"
    dec = next(m for m in d["months"] if m["month"] == "2026-12")
    assert dec["transactions"][0]["splits"][0]["memo"] == "[Redacted]"

    csv_text = (await client.get(f"{API}/exports/transactions.csv", params={"scope": "all"}, token=tok)).body.decode()
    assert "987654321012345" in csv_text  # backup CSV keeps raw values
    raw = (await session.execute(text("select merchant, memo from transactions where merchant like 'ACH DEBIT%'"))).all()
    assert raw and "TRACE#987654321012345" in raw[0][0] and "user@example.com" in raw[0][1]
