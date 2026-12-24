"""Automatic SimpleFIN sync: background loop, session-start sync and manual Sync Now."""

import asyncio
import logging
import uuid
from datetime import datetime, timedelta, timezone

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.config import get_settings
from app.core.database import get_sessionmaker
from app.core.problems import ProblemException
from app.core.security import decrypt_totp_secret
from app.models import Budget, CategoryGroup, LineItem, SimplefinConnection, Transaction, TransactionSplit
from app.services import budgets as bsvc
from app.services import merchant_rules as msvc
from app.services import transactions as tsvc
from app.services import simplefin as sf
from app.services import simplefin_pending as pend

logger = logging.getLogger("tallyzero.simplefin")

# Automatic sync always looks back at least this many days so holds placed late in the
# previous month can still be matched when they post in the new month.
MIN_LOOKBACK_DAYS = 14
BACKGROUND_FIRST_CHECK_SECONDS = 30

UNCATEGORIZED = "Uncategorized"
UNASSIGNED_INCOME = "Unassigned Income"
TRANSFERS_GROUP = "Transfers"
TRANSFERS_IN_GROUP = "Transfers (In)"


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def sync_window_start(now: datetime) -> datetime:
    """Start of the automatic-sync window: the first of the month or 14 days ago, whichever is earlier."""
    today = now.date()
    first = datetime(today.year, today.month, 1, tzinfo=timezone.utc)
    lookback = datetime(today.year, today.month, today.day, tzinfo=timezone.utc) - timedelta(days=MIN_LOOKBACK_DAYS)
    return min(first, lookback)


async def get_connection(db: AsyncSession, user_id: uuid.UUID) -> SimplefinConnection | None:
    return await db.scalar(select(SimplefinConnection).where(SimplefinConnection.user_id == user_id))


def _find_line(groups: list[tuple[CategoryGroup, list[LineItem]]], kinds: tuple[str, ...], name: str | None):
    if not name:
        return None
    wanted = name.strip().lower()
    for g, lines in groups:
        if g.kind in kinds:
            for li in lines:
                if li.name.strip().lower() == wanted:
                    return li
    return None


async def _load_groups(db: AsyncSession, budget: Budget) -> list[tuple[CategoryGroup, list[LineItem]]]:
    groups = (
        await db.execute(
            select(CategoryGroup)
            .where(CategoryGroup.budget_id == budget.id, CategoryGroup.deleted_at.is_(None))
            .order_by(CategoryGroup.sort_order, CategoryGroup.created_at)
        )
    ).scalars().all()
    out = []
    for g in groups:
        lines = (
            await db.execute(
                select(LineItem)
                .where(LineItem.group_id == g.id, LineItem.deleted_at.is_(None), LineItem.archived_at.is_(None))
                .order_by(LineItem.sort_order, LineItem.created_at)
            )
        ).scalars().all()
        out.append((g, list(lines)))
    return out


async def _ensure_line(
    db: AsyncSession,
    budget: Budget,
    kind: str,
    line_name: str,
    group_name: str,
    *,
    dedicated_group: bool = False,
) -> LineItem:
    groups = await _load_groups(db, budget)
    found = _find_line(groups, (kind,), line_name)
    if found is not None:
        return found
    wanted_group = group_name.strip().lower()
    if dedicated_group:
        target = next(
            (g for g, _ in groups if g.kind == kind and g.name.strip().lower() == wanted_group),
            None,
        )
    else:
        target = next(
            (g for g, _ in groups if g.kind == kind and g.name.strip().lower() == wanted_group),
            None,
        ) or next((g for g, _ in groups if g.kind == kind), None)
    if target is None:
        target = CategoryGroup(
            budget_id=budget.id,
            user_id=budget.user_id,
            name=group_name,
            kind=kind,
            sort_order=max((g.sort_order for g, _ in groups), default=-1) + 1,
        )
        db.add(target)
        await db.flush()
        existing: list[LineItem] = []
    else:
        existing = next(lines for g, lines in groups if g.id == target.id)
    li = LineItem(
        group_id=target.id,
        budget_id=budget.id,
        user_id=budget.user_id,
        name=line_name,
        planned_cents=0,
        sort_order=max((x.sort_order for x in existing), default=-1) + 1,
    )
    db.add(li)
    await db.flush()
    return li


async def default_lines_for_budget(
    db: AsyncSession, budget: Budget, conn: SimplefinConnection
) -> tuple[LineItem, LineItem]:
    groups = await _load_groups(db, budget)
    expense = _find_line(groups, ("expense", "savings"), conn.default_expense_line_name)
    if expense is None:
        expense = await _ensure_line(
            db, budget, "expense", UNCATEGORIZED, UNCATEGORIZED, dedicated_group=True
        )
    income = _find_line(groups, ("income",), conn.default_income_line_name)
    if income is None:
        groups = await _load_groups(db, budget)
        income_lines = [li for g, lines in groups if g.kind == "income" for li in lines]
        if income_lines:
            income = income_lines[0]
        else:
            income = await _ensure_line(db, budget, "income", UNASSIGNED_INCOME, "Income")
    return expense, income


async def transfer_line_for_budget(db: AsyncSession, budget: Budget, kind: str) -> LineItem:
    """Resolve or create a dedicated Transfers line item for liquidity transfers."""
    if kind == "income":
        return await _ensure_line(
            db, budget, "income", "Transfers In", TRANSFERS_IN_GROUP, dedicated_group=True
        )
    return await _ensure_line(
        db, budget, "expense", TRANSFERS_GROUP, TRANSFERS_GROUP, dedicated_group=True
    )


def _with_status(result: dict, conn: SimplefinConnection | None) -> dict:
    """Attach connection status so clients can show auto-sync state after any sync call."""
    result.setdefault("skipped_reason", None)
    result.setdefault("errors", [])
    if conn is None:
        result.update(
            {
                "connected": False,
                "auto_sync_enabled": None,
                "last_synced_at": None,
                "last_sync_error": None,
                "last_balance_date": None,
            }
        )
        return result
    result.update(
        {
            "connected": True,
            "auto_sync_enabled": conn.auto_sync_enabled,
            "last_synced_at": conn.last_synced_at,
            "last_sync_error": conn.last_sync_error,
            "last_balance_date": conn.last_balance_date,
        }
    )
    return result


async def run_auto_sync_for_user(
    db: AsyncSession,
    user_id: uuid.UUID,
    *,
    mode: str = "manual",
) -> dict:
    conn_holder: dict = {}
    result = await _run_auto_sync_for_user(db, user_id, mode=mode, conn_holder=conn_holder)
    return _with_status(result, conn_holder.get("conn"))


async def _run_auto_sync_for_user(
    db: AsyncSession,
    user_id: uuid.UUID,
    *,
    mode: str = "manual",
    conn_holder: dict,
) -> dict:
    """Run an automatic sync.

    mode: "manual" (force), "session" (respect session cooldown), "background" (respect interval).
    """
    settings = get_settings()
    await bsvc.lock_account_writes(db, user_id)
    conn = await get_connection(db, user_id)
    conn_holder["conn"] = conn
    if conn is None:
        return {"synced": False, "skipped_reason": "not_connected", "errors": []}
    if not conn.selected_account_id:
        return {"synced": False, "skipped_reason": "no_account_selected", "errors": [],
                "last_synced_at": conn.last_synced_at, "balance_cents": conn.last_balance_cents}
    now = utcnow()
    if mode in ("session", "background"):
        if not conn.auto_sync_enabled:
            return {"synced": False, "skipped_reason": "auto_sync_disabled", "errors": [],
                    "last_synced_at": conn.last_synced_at, "balance_cents": conn.last_balance_cents}
        if conn.last_synced_at is not None:
            if mode == "session":
                window = timedelta(minutes=settings.simplefin_session_sync_cooldown_minutes)
            else:
                window = timedelta(hours=conn.sync_interval_hours)
            if conn.last_synced_at > now - window:
                return {"synced": False, "skipped_reason": "cooldown", "errors": [],
                        "last_synced_at": conn.last_synced_at, "balance_cents": conn.last_balance_cents}

    start = sync_window_start(now)

    try:
        access_url = decrypt_totp_secret(conn.access_url_enc)
        data = await sf.fetch_accounts(
            access_url,
            start_date=int(start.timestamp()),
            end_date=int((now + timedelta(days=1)).timestamp()),
            account_id=conn.selected_account_id,
            include_pending=True,
        )
    except ProblemException as exc:
        conn.last_sync_error = exc.detail[:1000]
        conn.last_synced_at = now  # avoid hammering the provider on repeated failures
        await db.commit()
        return {"synced": False, "skipped_reason": "error", "errors": [exc.detail],
                "last_synced_at": conn.last_synced_at, "balance_cents": conn.last_balance_cents}

    errors = sf.collect_errors(data)
    accounts = sf.normalize_accounts(data)
    account = next((a for a in accounts if a["id"] == conn.selected_account_id), None)
    if account is None:
        conn.last_sync_error = "Selected account was not returned by SimpleFIN"
        conn.last_synced_at = now
        await db.commit()
        return {"synced": False, "skipped_reason": "account_missing", "errors": errors + [conn.last_sync_error],
                "last_synced_at": conn.last_synced_at, "balance_cents": conn.last_balance_cents}

    rows = [r for r in sf.transaction_rows(user_id, account["_raw"], include_pending=True) if not r["error"]]
    account_id = conn.selected_account_id
    tracker = pend.SyncTracker()
    budgets: dict[tuple[int, int], Budget | None] = {}
    defaults: dict[uuid.UUID, tuple[LineItem, LineItem]] = {}
    transfer_lines: dict[tuple[uuid.UUID, str], LineItem] = {}
    rules_cache = await msvc.list_rules(db, user_id)
    imported = skipped_dup = skipped_nobudget = updated_pending = 0
    missing_months: set[str] = set()
    seen: set[str] = set()
    # Posted rows first so a posted transaction can claim its stored pending counterpart
    # before any new pending rows are considered.
    ordered = sorted(rows, key=lambda x: (bool(x["is_pending"]), x["occurred_on"]))
    incoming_hashes = {r["import_hash"] for r in rows}
    for r in ordered:
        h = r["import_hash"]
        tracker.seen_hashes.add(h)
        if h in seen:
            skipped_dup += 1
            continue
        seen.add(h)
        incoming_pending = bool(r["is_pending"])
        outcome = await pend.reconcile_exact(
            db,
            user_id,
            import_hash=h,
            is_pending=incoming_pending,
            occurred_on=r["occurred_on"],
            total_cents=r["total_cents"],
            account_id=account_id,
            tracker=tracker,
        )
        if outcome.handled:
            if outcome.updated:
                updated_pending += 1
            else:
                skipped_dup += 1
            if incoming_pending and outcome.transaction is not None:
                tracker.kept_pending_ids.add(outcome.transaction.id)
            continue
        if not incoming_pending:
            match = await pend.find_pending_match(
                db,
                user_id,
                account_id=account_id,
                kind=r["kind"],
                total_cents=r["total_cents"],
                occurred_on=r["occurred_on"],
                merchant=r["merchant"],
                exclude_ids=tracker.claimed_pending_ids | tracker.kept_pending_ids,
                present_hashes=incoming_hashes,
            )
            if match is not None:
                await pend.upgrade_changed_id(db, match, import_hash=h, occurred_on=r["occurred_on"], total_cents=r["total_cents"])
                tracker.claimed_pending_ids.add(match.id)
                updated_pending += 1
                continue
        key = (r["occurred_on"].year, r["occurred_on"].month)
        if key not in budgets:
            budgets[key] = await db.scalar(
                select(Budget).where(
                    Budget.user_id == user_id, Budget.year == key[0], Budget.month == key[1],
                    Budget.deleted_at.is_(None),
                )
            )
        budget = budgets[key]
        if budget is None:
            skipped_nobudget += 1
            missing_months.add(f"{key[0]}-{key[1]:02d}")
            continue
        is_transfer = bool(r.get("is_transfer", False))
        if is_transfer:
            tkey = (budget.id, r["kind"])
            if tkey not in transfer_lines:
                transfer_lines[tkey] = await transfer_line_for_budget(db, budget, r["kind"])
            line = transfer_lines[tkey]
        else:
            matched_line = await msvc.resolve_merchant_rule_item(
                db, user_id, r["merchant"], budget.id, kind=r["kind"], rules_cache=rules_cache
            )
            if matched_line is not None:
                line = matched_line
            else:
                if budget.id not in defaults:
                    defaults[budget.id] = await default_lines_for_budget(db, budget, conn)
                expense_line, income_line = defaults[budget.id]
                line = income_line if r["kind"] == "income" else expense_line
        tx = Transaction(
            user_id=user_id,
            budget_id=budget.id,
            kind=r["kind"],
            occurred_on=r["occurred_on"],
            merchant=r["merchant"],
            memo=r["memo"],
            total_cents=r["total_cents"],
            is_transfer=is_transfer,
            is_pending=incoming_pending,
            simplefin_account_id=account_id,
            import_hash=h,
        )
        db.add(tx)
        await db.flush()
        snaps = await tsvc.line_item_snapshots(db, user_id, {line.id})
        li_name, g_name = snaps.get(line.id, (line.name, None))
        db.add(
            TransactionSplit(
                transaction_id=tx.id,
                user_id=user_id,
                line_item_id=line.id,
                amount_cents=r["total_cents"],
                line_item_name_snapshot=li_name,
                category_group_name_snapshot=g_name,
            )
        )
        await db.flush()
        if incoming_pending:
            tracker.kept_pending_ids.add(tx.id)
        imported += 1

    removed_pending = 0
    provider_errors = list(errors)
    if sf.selected_account_returned_cleanly(data, account_id, account["_raw"]):
        removed_pending = await pend.remove_vanished_pending(
            db, user_id, account_id=account_id, window_start=start.date(), tracker=tracker
        )

    if missing_months:
        errors.append("No budget exists yet for " + ", ".join(sorted(missing_months)) + "; those transactions were skipped")
    conn.last_synced_at = now
    if account["balance_cents"] is not None:
        conn.last_balance_cents = account["balance_cents"]
        conn.last_balance_date = account["balance_date"]
    if account["available_balance_cents"] is not None:
        conn.last_available_balance_cents = account["available_balance_cents"]
    conn.last_imported_count = imported
    conn.last_sync_error = "; ".join(errors)[:1000] if errors else None
    await db.commit()
    return {
        "synced": True,
        "skipped_reason": None,
        "imported_count": imported,
        "skipped_duplicate_count": skipped_dup,
        "skipped_no_budget_count": skipped_nobudget,
        "updated_pending_count": updated_pending,
        "removed_pending_count": removed_pending,
        "balance_cents": conn.last_balance_cents,
        "available_balance_cents": conn.last_available_balance_cents,
        "pending_difference_cents": sf.pending_difference_cents(
            conn.last_balance_cents, conn.last_available_balance_cents
        ),
        "last_synced_at": conn.last_synced_at,
        "errors": errors,
    }


async def background_loop() -> None:
    settings = get_settings()
    interval = max(1, settings.simplefin_auto_sync_check_minutes) * 60
    delay = min(BACKGROUND_FIRST_CHECK_SECONDS, interval)
    while True:
        try:
            await asyncio.sleep(delay)
            delay = interval
            await run_due_syncs()
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("SimpleFIN background sync check failed")


async def run_due_syncs() -> int:
    now = utcnow()
    async with get_sessionmaker()() as db:
        conns = (
            await db.execute(
                select(SimplefinConnection.user_id, SimplefinConnection.last_synced_at, SimplefinConnection.sync_interval_hours)
                .where(
                    SimplefinConnection.auto_sync_enabled.is_(True),
                    SimplefinConnection.selected_account_id.is_not(None),
                )
            )
        ).all()
    due = [uid for uid, last, hours in conns if last is None or last < now - timedelta(hours=hours)]
    for uid in due:
        try:
            async with get_sessionmaker()() as db:
                await run_auto_sync_for_user(db, uid, mode="background")
        except Exception:
            logger.exception("SimpleFIN background sync failed for one account")
    return len(due)
