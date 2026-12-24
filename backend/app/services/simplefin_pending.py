"""Pending-transaction reconciliation for SimpleFIN imports.

SimpleFIN is asked for pending transactions (pending=1) so TallyZero's Checking Balance
can follow the bank's Available balance. Pending rows are later reconciled in place:

1. Same SimpleFIN id: when a stored pending row posts (or a pending row's amount/date
   changes, e.g. a tip is added), update it in place and keep the user's line items.
2. Changed SimpleFIN id: when a posted transaction has no stored row with its id, look for
   a stored pending row from the same account with the same kind and amount dated within
   7 days, and upgrade that row in place (its import hash becomes the posted id's hash).
   If no exact-amount candidate exists, a fuzzy fallback accepts a stored pending row whose
   old id is no longer in the SimpleFIN payload, dated within 7 days, with a matching
   merchant and an amount within max(20%, $25) of the posted amount (tips, adjusted holds).
   The posted amount then replaces the held amount on that row.
3. Dropped holds (full-window sync only): stored pending rows inside the sync window that
   SimpleFIN no longer returns and that were not upgraded are soft-deleted.

Account scoping uses transactions.simplefin_account_id because stored import hashes are
SHA-256 digests and cannot be prefix matched.
"""

from __future__ import annotations

import uuid
from dataclasses import dataclass, field
import re
from datetime import date
from typing import Any

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.models import Transaction, TransactionSplit
from app.services import transactions as tsvc

MATCH_WINDOW_DAYS = 7
FUZZY_AMOUNT_PERCENT = 20
FUZZY_AMOUNT_MIN_TOLERANCE_CENTS = 2500

# Generic words in bank descriptions that say nothing about which merchant a hold belongs to.
_MERCHANT_STOPWORDS = frozenset(
    {
        "pos", "debit", "credit", "card", "purchase", "payment", "pmt", "pending", "auth",
        "visa", "mastercard", "checkcard", "recurring", "online", "web", "ach", "the", "and",
        "inc", "llc", "com", "www", "http", "https", "store", "tst", "sq", "ppd", "des",
    }
)


@dataclass
class ReconcileOutcome:
    handled: bool = False
    updated: bool = False
    transaction: Transaction | None = None


@dataclass
class SyncTracker:
    """Bookkeeping for one full-window sync of one SimpleFIN account."""

    seen_hashes: set[str] = field(default_factory=set)
    kept_pending_ids: set[uuid.UUID] = field(default_factory=set)
    claimed_pending_ids: set[uuid.UUID] = field(default_factory=set)


def _norm(text: str | None) -> str:
    return " ".join((text or "").lower().split())


def payee_prefix_matches(a: str | None, b: str | None) -> bool:
    na, nb = _norm(a), _norm(b)
    if not na or not nb:
        return False
    n = min(len(na), len(nb), 6)
    return na[:n] == nb[:n]


async def find_by_hash(db: AsyncSession, user_id: uuid.UUID, import_hash: str | None) -> Transaction | None:
    if not import_hash:
        return None
    return await db.scalar(
        select(Transaction).where(
            Transaction.user_id == user_id,
            Transaction.import_hash == import_hash,
            Transaction.deleted_at.is_(None),
        )
    )


async def _splits(db: AsyncSession, tx: Transaction) -> list[TransactionSplit]:
    return list(
        (
            await db.execute(
                select(TransactionSplit)
                .where(TransactionSplit.transaction_id == tx.id)
                .order_by(TransactionSplit.created_at, TransactionSplit.id)
            )
        ).scalars()
    )


def _rescale(amounts: list[int], new_total: int) -> list[int] | None:
    """Scale split amounts proportionally to new_total, keeping every split >= 1 cent."""
    n = len(amounts)
    if new_total < n:
        return None
    old_total = sum(amounts)
    if old_total <= 0:
        return None
    scaled = [max(1, (a * new_total) // old_total) for a in amounts]
    diff = new_total - sum(scaled)
    i = 0
    while diff != 0 and i < 10000:
        j = i % n
        if diff > 0:
            scaled[j] += 1
            diff -= 1
        elif scaled[j] > 1:
            scaled[j] -= 1
            diff += 1
        i += 1
    return scaled if diff == 0 else None


async def apply_bank_update(
    db: AsyncSession,
    tx: Transaction,
    *,
    is_pending: bool,
    occurred_on: date,
    total_cents: int,
    import_hash: str | None = None,
) -> None:
    """Update a stored bank transaction in place, preserving its line items."""
    if total_cents != tx.total_cents:
        splits = await _splits(db, tx)
        if len(splits) == 1:
            splits[0].amount_cents = total_cents
            tx.total_cents = total_cents
        else:
            scaled = _rescale([s.amount_cents for s in splits], total_cents)
            if scaled is not None:
                for s, amt in zip(splits, scaled):
                    s.amount_cents = amt
                tx.total_cents = total_cents
            # else: keep the stored amount rather than break the split-sum constraint.
    tx.is_pending = is_pending
    tx.occurred_on = occurred_on
    if import_hash is not None:
        tx.import_hash = import_hash
    tx.version += 1
    await db.flush()


async def reconcile_exact(
    db: AsyncSession,
    user_id: uuid.UUID,
    *,
    import_hash: str | None,
    is_pending: bool,
    occurred_on: date,
    total_cents: int,
    account_id: str | None,
    tracker: SyncTracker | None = None,
) -> ReconcileOutcome:
    """Handle an incoming row whose import hash already exists (step 1)."""
    existing = await find_by_hash(db, user_id, import_hash)
    if existing is None:
        return ReconcileOutcome(handled=False)
    if tracker is not None and import_hash:
        tracker.seen_hashes.add(import_hash)
    if existing.simplefin_account_id is None and account_id:
        existing.simplefin_account_id = account_id
    posted_now = existing.is_pending and not is_pending
    pending_changed = (
        existing.is_pending
        and is_pending
        and (existing.total_cents != total_cents or existing.occurred_on != occurred_on)
    )
    if posted_now or pending_changed:
        await apply_bank_update(
            db, existing, is_pending=is_pending, occurred_on=occurred_on, total_cents=total_cents
        )
        return ReconcileOutcome(handled=True, updated=True, transaction=existing)
    return ReconcileOutcome(handled=True, updated=False, transaction=existing)


def merchant_tokens(text: str | None) -> set[str]:
    return {
        t
        for t in re.findall(r"[a-z0-9]+", (text or "").lower())
        if len(t) >= 3 and not t.isdigit() and t not in _MERCHANT_STOPWORDS
    }


def merchants_match(a: str | None, b: str | None) -> bool:
    """Same merchant when descriptions share a leading prefix or a significant word."""
    if payee_prefix_matches(a, b):
        return True
    return bool(merchant_tokens(a) & merchant_tokens(b))


def fuzzy_amount_tolerance_cents(pending_cents: int, posted_cents: int) -> int:
    larger = max(abs(pending_cents), abs(posted_cents))
    return max((larger * FUZZY_AMOUNT_PERCENT) // 100, FUZZY_AMOUNT_MIN_TOLERANCE_CENTS)


async def _pending_candidates(
    db: AsyncSession,
    user_id: uuid.UUID,
    *,
    account_id: str,
    kind: str,
    occurred_on: date,
    exclude_ids: set[uuid.UUID],
    present_hashes: set[str] | None,
) -> list[Transaction]:
    rows = list(
        (
            await db.execute(
                select(Transaction).where(
                    Transaction.user_id == user_id,
                    Transaction.deleted_at.is_(None),
                    Transaction.is_pending.is_(True),
                    Transaction.simplefin_account_id == account_id,
                    Transaction.kind.in_(("income", "refund")) if kind == "income" else Transaction.kind == kind,
                )
            )
        ).scalars()
    )
    return [
        c
        for c in rows
        if c.id not in exclude_ids
        and not (present_hashes and c.import_hash in present_hashes)
        and abs((c.occurred_on - occurred_on).days) <= MATCH_WINDOW_DAYS
    ]


async def find_pending_match(
    db: AsyncSession,
    user_id: uuid.UUID,
    *,
    account_id: str,
    kind: str,
    total_cents: int,
    occurred_on: date,
    merchant: str | None,
    exclude_ids: set[uuid.UUID] | None = None,
    present_hashes: set[str] | None = None,
) -> Transaction | None:
    """Step 2: find a stored pending row that a posted row with a new id probably replaces.

    Exact amount wins. Otherwise a fuzzy fallback (merchant must match, amount within
    tolerance) catches tips and adjusted holds. Candidates whose own SimpleFIN id is still
    present in the payload are never taken, because that hold is still open.
    """
    exclude_ids = exclude_ids or set()
    candidates = await _pending_candidates(
        db,
        user_id,
        account_id=account_id,
        kind=kind,
        occurred_on=occurred_on,
        exclude_ids=exclude_ids,
        present_hashes=present_hashes,
    )
    if not candidates:
        return None

    def closeness(c: Transaction) -> tuple:
        return (
            0 if payee_prefix_matches(c.merchant, merchant) else 1,
            abs((c.occurred_on - occurred_on).days),
            c.created_at,
        )

    exact = [c for c in candidates if c.total_cents == total_cents]
    if exact:
        exact.sort(key=closeness)
        return exact[0]

    fuzzy = [
        c
        for c in candidates
        if merchants_match(c.merchant, merchant)
        and abs(c.total_cents - total_cents) <= fuzzy_amount_tolerance_cents(c.total_cents, total_cents)
    ]
    if not fuzzy:
        return None
    fuzzy.sort(
        key=lambda c: (
            abs(c.total_cents - total_cents),
            abs((c.occurred_on - occurred_on).days),
            c.created_at,
        )
    )
    return fuzzy[0]


async def upgrade_changed_id(
    db: AsyncSession,
    pending_tx: Transaction,
    *,
    import_hash: str,
    occurred_on: date,
    total_cents: int | None = None,
) -> None:
    """Turn a stored pending row into its posted counterpart, keeping the user's line items."""
    await apply_bank_update(
        db,
        pending_tx,
        is_pending=False,
        occurred_on=occurred_on,
        total_cents=pending_tx.total_cents if total_cents is None else total_cents,
        import_hash=import_hash,
    )


async def remove_vanished_pending(
    db: AsyncSession,
    user_id: uuid.UUID,
    *,
    account_id: str,
    window_start: date,
    tracker: SyncTracker,
) -> int:
    """Step 3: soft-delete stored pending rows in the window that SimpleFIN no longer returns."""
    rows = list(
        (
            await db.execute(
                select(Transaction).where(
                    Transaction.user_id == user_id,
                    Transaction.deleted_at.is_(None),
                    Transaction.is_pending.is_(True),
                    Transaction.simplefin_account_id == account_id,
                    Transaction.occurred_on >= window_start,
                )
            )
        ).scalars()
    )
    removed = 0
    now = tsvc.utcnow()
    for tx in rows:
        if tx.id in tracker.kept_pending_ids or tx.id in tracker.claimed_pending_ids:
            continue
        if tx.import_hash and tx.import_hash in tracker.seen_hashes:
            continue
        tx.deleted_at = now
        tx.version += 1
        removed += 1
    if removed:
        await db.flush()
    return removed


def row_is_pending(r: dict[str, Any]) -> bool:
    return bool(r.get("is_pending", r.get("pending", False)))
