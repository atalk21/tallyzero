"""SimpleFIN Bridge connection, manual import and automatic sync endpoints."""

import uuid
from datetime import date, timedelta

from fastapi import APIRouter, Depends, Query, Response, status
from sqlalchemy import delete, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.deps import get_current_user
from app.api.v1.transactions import _existing_hashes
from app.core.database import get_db
from app.core.problems import ProblemException
from app.core.security import decrypt_totp_secret, encrypt_totp_secret
from app.models import SimplefinConnection, Transaction, TransactionSplit, User
from app.schemas.simplefin import (
    SimplefinAccountSelect,
    SimplefinAccountsResponse,
    SimplefinCommitRequest,
    SimplefinConnectRequest,
    SimplefinConnectResponse,
    SimplefinPreviewRequest,
    SimplefinPreviewResponse,
    SimplefinReclassifyResponse,
    SimplefinSettingsUpdate,
    SimplefinStatus,
    SimplefinSyncResponse,
)
from app.schemas.transaction import CsvCommitResponse
from app.services import budgets as bsvc
from app.services import simplefin as sf
from app.services import simplefin_pending as pend
from app.services import merchant_rules as msvc
from app.services import transactions as tsvc
from app.services.simplefin_sync import get_connection, run_auto_sync_for_user, sync_window_start, utcnow

router = APIRouter(prefix="/simplefin", tags=["simplefin"])


def _status(conn: SimplefinConnection | None) -> dict:
    if conn is None:
        return {"connected": False}
    return {
        "connected": True,
        "selected_account_id": conn.selected_account_id,
        "selected_account_name": conn.selected_account_name,
        "last_synced_at": conn.last_synced_at,
        "last_balance_cents": conn.last_balance_cents,
        "last_available_balance_cents": conn.last_available_balance_cents,
        "pending_difference_cents": sf.pending_difference_cents(
            conn.last_balance_cents, conn.last_available_balance_cents
        ),
        "last_balance_date": conn.last_balance_date,
        "auto_sync_enabled": conn.auto_sync_enabled,
        "sync_interval_hours": conn.sync_interval_hours,
        "default_expense_line_name": conn.default_expense_line_name,
        "default_income_line_name": conn.default_income_line_name,
        "last_sync_error": conn.last_sync_error,
        "last_imported_count": conn.last_imported_count,
    }


async def _require_connection(db: AsyncSession, user_id: uuid.UUID) -> SimplefinConnection:
    conn = await get_connection(db, user_id)
    if conn is None:
        raise ProblemException(404, "SimpleFIN is not connected")
    return conn


def _public_accounts(accounts: list[dict]) -> list[dict]:
    return [{k: v for k, v in a.items() if k != "_raw"} for a in accounts]


@router.get("/status", response_model=SimplefinStatus)
async def simplefin_status(user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)) -> dict:
    return _status(await get_connection(db, user.id))


@router.post("/connect", response_model=SimplefinConnectResponse)
async def simplefin_connect(
    body: SimplefinConnectRequest, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    access_url = await sf.claim_setup_token(body.setup_token)
    data = await sf.fetch_accounts(access_url, balances_only=True)
    accounts = sf.normalize_accounts(data)
    conn = await get_connection(db, user.id)
    if conn is None:
        conn = SimplefinConnection(user_id=user.id, access_url_enc=encrypt_totp_secret(access_url))
        db.add(conn)
    else:
        conn.access_url_enc = encrypt_totp_secret(access_url)
        conn.selected_account_id = None
        conn.selected_account_name = None
    if len(accounts) == 1:
        conn.selected_account_id = accounts[0]["id"]
        conn.selected_account_name = accounts[0]["name"]
    if accounts and conn.selected_account_id:
        conn.last_balance_cents = accounts[0]["balance_cents"]
        conn.last_available_balance_cents = accounts[0]["available_balance_cents"]
        conn.last_balance_date = accounts[0]["balance_date"]
    await db.commit()
    await db.refresh(conn)
    return {"status": _status(conn), "accounts": _public_accounts(accounts), "errors": sf.collect_errors(data)}


@router.delete("/connection", status_code=status.HTTP_204_NO_CONTENT)
async def simplefin_disconnect(user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)) -> Response:
    await db.execute(delete(SimplefinConnection).where(SimplefinConnection.user_id == user.id))
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.get("/accounts", response_model=SimplefinAccountsResponse)
async def simplefin_accounts(user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)) -> dict:
    conn = await _require_connection(db, user.id)
    data = await sf.fetch_accounts(decrypt_totp_secret(conn.access_url_enc), balances_only=True)
    accounts = sf.normalize_accounts(data)
    # Listing accounts is read-only: stored bank balances are only refreshed by a real
        # sync (or connect), so Bank Available never moves without the ledger being reconciled.
    return {"accounts": _public_accounts(accounts), "errors": sf.collect_errors(data)}


@router.put("/account", response_model=SimplefinStatus)
async def simplefin_select_account(
    body: SimplefinAccountSelect, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    conn = await _require_connection(db, user.id)
    if conn.selected_account_id is None:
        # First time an account is chosen: make sure automatic sync is on by default.
        conn.auto_sync_enabled = True
    conn.selected_account_id = body.account_id
    conn.selected_account_name = body.account_name
    await db.commit()
    await db.refresh(conn)
    return _status(conn)


@router.put("/settings", response_model=SimplefinStatus)
async def simplefin_settings(
    body: SimplefinSettingsUpdate, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    conn = await _require_connection(db, user.id)
    fields = body.model_fields_set
    if "auto_sync_enabled" in fields and body.auto_sync_enabled is not None:
        conn.auto_sync_enabled = body.auto_sync_enabled
    if "sync_interval_hours" in fields and body.sync_interval_hours is not None:
        conn.sync_interval_hours = body.sync_interval_hours
    for f in ("default_expense_line_name", "default_income_line_name"):
        if f in fields:
            v = getattr(body, f)
            setattr(conn, f, v.strip() if v and v.strip() else None)
    await db.commit()
    await db.refresh(conn)
    return _status(conn)


@router.post("/preview", response_model=SimplefinPreviewResponse)
async def simplefin_preview(
    body: SimplefinPreviewRequest, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    conn = await _require_connection(db, user.id)
    budget = await tsvc.budget_for_user(db, user.id, body.budget_id)
    account_id = body.account_id or conn.selected_account_id
    if not account_id:
        raise ProblemException(422, "Choose a checking account first")
    if body.start_date or body.end_date:
        start = sf.date_start_epoch(body.start_date) if body.start_date else None
        end = sf.date_start_epoch(body.end_date) + 86400 if body.end_date else None
    else:
        start, end = sf.month_bounds_epoch(budget.year, budget.month)
    data = await sf.fetch_accounts(
        decrypt_totp_secret(conn.access_url_enc),
        start_date=start,
        end_date=end,
        account_id=account_id,
        include_pending=True,
    )
    accounts = sf.normalize_accounts(data)
    account = next((a for a in accounts if a["id"] == account_id), None)
    if account is None:
        raise ProblemException(404, "Account not found in SimpleFIN response")
    rows = sf.transaction_rows(user.id, account["_raw"], include_pending=True)
    hashes = {r["import_hash"] for r in rows if r["import_hash"]}
    stored: dict[str, Transaction] = {}
    if hashes:
        stored = {
            t.import_hash: t
            for t in (
                await db.execute(
                    select(Transaction).where(
                        Transaction.user_id == user.id,
                        Transaction.import_hash.in_(hashes),
                        Transaction.deleted_at.is_(None),
                    )
                )
            ).scalars()
        }
    claimed: set = set()
    for r in sorted(rows, key=lambda x: (bool(x.get("is_pending")), x["occurred_on"] or date.min)):
        h = r["import_hash"]
        r["is_pending"] = bool(r.get("is_pending"))
        if r["error"] or not h:
            r["status"] = "error"
            continue
        ex = stored.get(h)
        if ex is not None:
            changed = ex.is_pending and (
                not r["is_pending"]
                or ex.total_cents != r["total_cents"]
                or ex.occurred_on != r["occurred_on"]
            )
            if changed:
                r["status"] = "update"
            else:
                r["is_duplicate"] = True
                r["status"] = "duplicate"
            continue
        if not r["is_pending"]:
            match = await pend.find_pending_match(
                db,
                user.id,
                account_id=account_id,
                kind=r["kind"],
                total_cents=r["total_cents"],
                occurred_on=r["occurred_on"],
                merchant=r["merchant"],
                exclude_ids=claimed,
                present_hashes=hashes,
            )
            if match is not None:
                claimed.add(match.id)
                r["status"] = "update"
                continue
        r["status"] = "pending" if r["is_pending"] else "new"
    # A preview imports and reconciles nothing, so it must not advance last_synced_at (which
    # would postpone the next automatic sync) or refresh the stored bank balances.
    valid = [r for r in rows if not r["error"]]
    return {
        "account_id": account_id,
        "account_name": account["name"],
        "balance_cents": account["balance_cents"],
        "available_balance_cents": account["available_balance_cents"],
        "pending_difference_cents": sf.pending_difference_cents(
            account["balance_cents"], account["available_balance_cents"]
        ),
        "balance_date": account["balance_date"],
        "errors": sf.collect_errors(data),
        "rows": rows,
        "valid_count": sum(1 for r in valid if not r["is_duplicate"]),
        "duplicate_count": sum(1 for r in valid if r["is_duplicate"]),
        "error_count": sum(1 for r in rows if r["error"]),
    }


@router.post("/commit", response_model=CsvCommitResponse, status_code=status.HTTP_201_CREATED)
async def simplefin_commit(
    body: SimplefinCommitRequest, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    await bsvc.lock_account_writes(db, user.id)
    await tsvc.budget_for_user(db, user.id, body.budget_id)

    rules_cache = await msvc.list_rules(db, user.id)
    resolved_lines: list[uuid.UUID] = []
    for i, r in enumerate(body.rows):
        tsvc.check_refund_not_transfer(r.kind, r.is_transfer)
        lid: uuid.UUID | None = r.line_item_id
        if lid is None and not r.is_transfer and r.merchant:
            matched = await msvc.resolve_merchant_rule_item(
                db, user.id, r.merchant, body.budget_id, kind=r.kind, rules_cache=rules_cache
            )
            if matched is not None:
                lid = matched.id
        if lid is None:
            if r.kind == "income" and body.default_income_line_item_id is not None:
                lid = body.default_income_line_item_id
            else:
                lid = body.default_line_item_id
        if lid is None:
            raise ProblemException(422, f"Row {i + 1}: no line item given (set line_item_id or a default for {r.kind} rows)")
        try:
            await tsvc.validate_splits(db, user.id, body.budget_id, r.kind, r.total_cents, [(lid, r.total_cents)])
        except ProblemException as exc:
            raise ProblemException(422, f"Row {i + 1}: {exc.detail}", extra=exc.extra) from exc
        resolved_lines.append(lid)
    snaps = await tsvc.line_item_snapshots(db, user.id, set(resolved_lines))

    conn = await get_connection(db, user.id)
    account_id = conn.selected_account_id if conn is not None else None
    seen: set[str] = set()
    created: list[Transaction] = []
    touched: list[Transaction] = []
    claimed: set = set()
    skipped = 0
    updated_pending = 0
    body_hashes = {r.import_hash for r in body.rows if r.import_hash}
    for i, r in enumerate(body.rows):
        if r.import_hash and r.import_hash in seen:
            if body.skip_duplicates:
                skipped += 1
                continue
            raise ProblemException(409, f"Row {i + 1} duplicates an existing imported transaction")
        if r.import_hash:
            seen.add(r.import_hash)
        outcome = await pend.reconcile_exact(
            db,
            user.id,
            import_hash=r.import_hash,
            is_pending=r.is_pending,
            occurred_on=r.occurred_on,
            total_cents=r.total_cents,
            account_id=account_id,
        )
        if outcome.handled:
            if outcome.updated:
                updated_pending += 1
                if outcome.transaction is not None:
                    touched.append(outcome.transaction)
                continue
            if body.skip_duplicates:
                skipped += 1
                continue
            raise ProblemException(409, f"Row {i + 1} duplicates an existing imported transaction")
        if r.import_hash and not r.is_pending and account_id:
            match = await pend.find_pending_match(
                db,
                user.id,
                account_id=account_id,
                kind=r.kind,
                total_cents=r.total_cents,
                occurred_on=r.occurred_on,
                merchant=r.merchant,
                exclude_ids=claimed,
                present_hashes=body_hashes,
            )
            if match is not None:
                await pend.upgrade_changed_id(db, match, import_hash=r.import_hash, occurred_on=r.occurred_on, total_cents=r.total_cents)
                claimed.add(match.id)
                touched.append(match)
                updated_pending += 1
                continue
        tx = Transaction(
            user_id=user.id,
            budget_id=body.budget_id,
            kind=r.kind,
            occurred_on=r.occurred_on,
            merchant=r.merchant,
            memo=r.memo,
            total_cents=r.total_cents,
            is_transfer=r.is_transfer,
            is_pending=r.is_pending,
            simplefin_account_id=account_id if r.import_hash else None,
            import_hash=r.import_hash,
        )
        db.add(tx)
        await db.flush()
        lid = resolved_lines[i]
        li_name, g_name = snaps.get(lid, (None, None))
        db.add(
            TransactionSplit(
                transaction_id=tx.id,
                user_id=user.id,
                line_item_id=lid,
                amount_cents=r.total_cents,
                line_item_name_snapshot=li_name,
                category_group_name_snapshot=g_name,
            )
        )
        await db.flush()
        created.append(tx)
    removed_pending = 0
    if conn is not None and account_id:
        removed_pending = await _cleanup_vanished_after_commit(db, user.id, conn, account_id)

    for tx in created + touched:
        await db.refresh(tx)
    out = await tsvc.load_outputs(db, user.id, created)
    await db.commit()
    return {
        "imported_count": len(created),
        "skipped_duplicate_count": skipped,
        "updated_pending_count": updated_pending,
        "removed_pending_count": removed_pending,
        "transactions": out,
    }


async def _cleanup_vanished_after_commit(
    db: AsyncSession, user_id: uuid.UUID, conn: SimplefinConnection, account_id: str
) -> int:
    """Drop stored pending holds of the selected account that SimpleFIN no longer returns.

    The commit body only carries the rows the user chose to import, so it cannot say which
    holds vanished. A fresh full-window read of the selected account is used instead, and
    cleanup only runs when that account came back cleanly. Any failure here is ignored so
    the import itself still succeeds.
    """
    from app.services.simplefin_sync import utcnow as _now

    now = _now()
    start = sync_window_start(now)
    try:
        data = await sf.fetch_accounts(
            decrypt_totp_secret(conn.access_url_enc),
            start_date=int(start.timestamp()),
            end_date=int((now + timedelta(days=1)).timestamp()),
            account_id=account_id,
            include_pending=True,
        )
    except Exception:  # provider unreachable: leave pending rows as they are
        return 0
    account = next((a for a in sf.normalize_accounts(data) if a["id"] == account_id), None)
    if account is None or not sf.selected_account_returned_cleanly(data, account_id, account["_raw"]):
        return 0
    tracker = pend.SyncTracker()
    for r in sf.transaction_rows(user_id, account["_raw"], include_pending=True):
        if r["import_hash"]:
            tracker.seen_hashes.add(r["import_hash"])
    return await pend.remove_vanished_pending(
        db, user_id, account_id=account_id, window_start=start.date(), tracker=tracker
    )


@router.post("/sync", response_model=SimplefinSyncResponse)
async def simplefin_sync(
    if_stale: bool = Query(default=False),
    mode: str | None = Query(default=None, pattern="^(manual|session)$"),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    """Sync the selected SimpleFIN account.

    Default (manual, e.g. Sync Now) always contacts SimpleFIN. `mode=session` or the older
    `if_stale=true` respects the automatic-sync setting and the session cooldown, so apps can
    call it on open or on a timer without hammering the provider.
    """
    session_mode = mode == "session" or (mode is None and if_stale)
    return await run_auto_sync_for_user(db, user.id, mode="session" if session_mode else "manual")


@router.post("/reclassify-transfers", response_model=SimplefinReclassifyResponse)
async def simplefin_reclassify_transfers(
    budget_id: uuid.UUID | None = Query(default=None),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    """Idempotently tag existing share/savings liquidity transfers (never loan payments)."""
    await bsvc.lock_account_writes(db, user.id)
    stmt = select(Transaction).where(
        Transaction.user_id == user.id,
        Transaction.deleted_at.is_(None),
    )
    if budget_id is not None:
        await tsvc.budget_for_user(db, user.id, budget_id)
        stmt = stmt.where(Transaction.budget_id == budget_id)
    txs = list((await db.execute(stmt)).scalars())
    updated = 0
    already = 0
    for tx in txs:
        # Refunds offset spending and are never liquidity transfers.
        if tx.kind != "refund" and sf.is_liquidity_transfer(tx.merchant, tx.memo):
            if tx.is_transfer:
                already += 1
            else:
                tx.is_transfer = True
                tx.version += 1
                updated += 1
    if updated:
        await db.commit()
    return {
        "updated_count": updated,
        "already_tagged_count": already,
        "scanned_count": len(txs),
    }
