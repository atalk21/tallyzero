"""Transaction loading, validation and split handling."""

import uuid
from datetime import datetime, timezone

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.problems import ProblemException
from app.models import Budget, CategoryGroup, LineItem, Transaction, TransactionSplit


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


async def get_transaction(db: AsyncSession, user_id: uuid.UUID, tx_id: uuid.UUID) -> Transaction:
    tx = await db.scalar(
        select(Transaction).where(
            Transaction.id == tx_id, Transaction.user_id == user_id, Transaction.deleted_at.is_(None)
        )
    )
    if tx is None:
        raise ProblemException(404, "Transaction not found")
    return tx


async def line_item_snapshots(
    db: AsyncSession, user_id: uuid.UUID, line_item_ids: set[uuid.UUID]
) -> dict[uuid.UUID, tuple[str, str]]:
    """Return {line_item_id: (line_item_name, category_group_name)} for snapshotting onto splits."""
    if not line_item_ids:
        return {}
    rows = (
        await db.execute(
            select(LineItem.id, LineItem.name, CategoryGroup.name)
            .join(CategoryGroup, CategoryGroup.id == LineItem.group_id)
            .where(LineItem.id.in_(line_item_ids), LineItem.user_id == user_id)
        )
    ).all()
    return {lid: (li_name, g_name) for lid, li_name, g_name in rows}


def check_refund_not_transfer(kind: str, is_transfer: bool) -> None:
    """A refund is an expense offset, never a liquidity transfer between accounts."""
    if kind == "refund" and is_transfer:
        raise ProblemException(422, "A refund cannot be marked as a liquidity transfer")


async def validate_splits(
    db: AsyncSession,
    user_id: uuid.UUID,
    budget_id: uuid.UUID,
    kind: str,
    total_cents: int,
    splits: list[tuple[uuid.UUID, int]],
    *,
    allow_archived_ids: set[uuid.UUID] | None = None,
) -> None:
    """Check split sum and that every line item is live, owned, in this budget and kind-compatible."""
    if not splits:
        raise ProblemException(422, "At least one split is required")
    split_sum = sum(amount for _, amount in splits)
    if split_sum != total_cents:
        raise ProblemException(
            422,
            f"Split amounts sum to {split_sum} cents but total is {total_cents} cents",
            extra={"split_sum_cents": split_sum, "total_cents": total_cents},
        )
    ids = {lid for lid, _ in splits}
    rows = (
        await db.execute(
            select(
                LineItem.id,
                LineItem.budget_id,
                LineItem.deleted_at,
                LineItem.archived_at,
                CategoryGroup.kind,
                CategoryGroup.deleted_at,
            )
            .join(CategoryGroup, CategoryGroup.id == LineItem.group_id)
            .where(LineItem.id.in_(ids), LineItem.user_id == user_id)
        )
    ).all()
    found = {r[0]: r for r in rows}
    # Refunds offset spending, so they are assigned to expense or savings line items.
    allowed = {"income"} if kind == "income" else {"expense", "savings"}
    keep_archived = allow_archived_ids or set()
    for lid in ids:
        r = found.get(lid)
        if r is None:
            raise ProblemException(422, f"Line item {lid} does not exist", extra={"line_item_id": str(lid)})
        _, li_budget, li_deleted, li_archived, group_kind, group_deleted = r
        if li_budget != budget_id:
            raise ProblemException(
                422, f"Line item {lid} belongs to a different budget", extra={"line_item_id": str(lid)}
            )
        if li_deleted is not None or group_deleted is not None:
            raise ProblemException(422, f"Line item {lid} has been deleted", extra={"line_item_id": str(lid)})
        if li_archived is not None and lid not in keep_archived:
            raise ProblemException(422, f"Line item {lid} has been archived", extra={"line_item_id": str(lid)})
        if group_kind not in allowed:
            raise ProblemException(
                422,
                f"A {kind} transaction cannot be assigned to a line item in a {group_kind} group",
                extra={"line_item_id": str(lid)},
            )


async def load_outputs(db: AsyncSession, user_id: uuid.UUID, txs: list[Transaction]) -> list[dict]:
    if not txs:
        return []
    ids = [t.id for t in txs]
    rows = (
        await db.execute(
            select(TransactionSplit, LineItem.name, CategoryGroup.id, CategoryGroup.name)
            .outerjoin(LineItem, LineItem.id == TransactionSplit.line_item_id)
            .outerjoin(CategoryGroup, CategoryGroup.id == LineItem.group_id)
            .where(TransactionSplit.transaction_id.in_(ids), TransactionSplit.user_id == user_id)
            .order_by(TransactionSplit.created_at, TransactionSplit.id)
        )
    ).all()
    by_tx: dict[uuid.UUID, list[dict]] = {}
    for s, li_name, g_id, g_name in rows:
        by_tx.setdefault(s.transaction_id, []).append(
            {
                "id": s.id,
                "line_item_id": s.line_item_id,
                "line_item_name": li_name or s.line_item_name_snapshot,
                "group_id": g_id,
                "group_name": g_name or s.category_group_name_snapshot,
                "amount_cents": s.amount_cents,
                "memo": s.memo,
            }
        )
    return [
        {
            "id": t.id,
            "budget_id": t.budget_id,
            "kind": t.kind,
            "occurred_on": t.occurred_on,
            "merchant": t.merchant,
            "memo": t.memo,
            "total_cents": t.total_cents,
            "is_transfer": bool(t.is_transfer),
            "is_pending": bool(t.is_pending),
            "import_hash": t.import_hash,
            "version": t.version,
            "created_at": t.created_at,
            "updated_at": t.updated_at,
            "splits": by_tx.get(t.id, []),
        }
        for t in txs
    ]


async def load_output(db: AsyncSession, user_id: uuid.UUID, tx: Transaction) -> dict:
    return (await load_outputs(db, user_id, [tx]))[0]


async def replace_splits(
    db: AsyncSession, tx: Transaction, splits: list[tuple[uuid.UUID, int, str | None]]
) -> None:
    existing = (
        await db.execute(select(TransactionSplit).where(TransactionSplit.transaction_id == tx.id))
    ).scalars()
    for s in existing:
        await db.delete(s)
    await db.flush()
    snaps = await line_item_snapshots(db, tx.user_id, {lid for lid, _, _ in splits})
    for lid, amount, memo in splits:
        li_name, g_name = snaps.get(lid, (None, None))
        db.add(
            TransactionSplit(
                transaction_id=tx.id,
                user_id=tx.user_id,
                line_item_id=lid,
                amount_cents=amount,
                memo=memo,
                line_item_name_snapshot=li_name,
                category_group_name_snapshot=g_name,
            )
        )
    await db.flush()


async def budget_for_user(db: AsyncSession, user_id: uuid.UUID, budget_id: uuid.UUID) -> Budget:
    b = await db.scalar(
        select(Budget).where(Budget.id == budget_id, Budget.user_id == user_id, Budget.deleted_at.is_(None))
    )
    if b is None:
        raise ProblemException(404, "Budget not found")
    return b


async def _ensure_fallback_line_item(
    db: AsyncSession,
    budget: Budget,
    kind: str,
    is_transfer: bool,
) -> LineItem:
    """Resolve or create a fallback line item in budget when moving a transaction without a name match."""
    groups = list(
        (
            await db.execute(
                select(CategoryGroup)
                .where(CategoryGroup.budget_id == budget.id, CategoryGroup.deleted_at.is_(None))
                .order_by(CategoryGroup.sort_order, CategoryGroup.created_at)
            )
        ).scalars()
    )
    items = list(
        (
            await db.execute(
                select(LineItem)
                .where(
                    LineItem.budget_id == budget.id,
                    LineItem.deleted_at.is_(None),
                    LineItem.archived_at.is_(None),
                )
                .order_by(LineItem.sort_order, LineItem.created_at)
            )
        ).scalars()
    )
    group_by_id = {g.id: g for g in groups}

    def find_by_name(allowed_kinds: tuple[str, ...], wanted: str) -> LineItem | None:
        w = wanted.strip().lower()
        for li in items:
            g = group_by_id.get(li.group_id)
            if g is not None and g.kind in allowed_kinds and li.name.strip().lower() == w:
                return li
        return None

    async def ensure(group_kind: str, line_name: str, group_name: str, *, dedicated_group: bool = False) -> LineItem:
        found = find_by_name((group_kind,), line_name)
        if found is not None:
            return found
        wg = group_name.strip().lower()
        target_group = next((g for g in groups if g.kind == group_kind and g.name.strip().lower() == wg), None)
        if target_group is None and not dedicated_group:
            target_group = next((g for g in groups if g.kind == group_kind), None)
        if target_group is None:
            target_group = CategoryGroup(
                budget_id=budget.id,
                user_id=budget.user_id,
                name=group_name,
                kind=group_kind,
                sort_order=max((g.sort_order for g in groups), default=-1) + 1,
            )
            db.add(target_group)
            await db.flush()
            groups.append(target_group)
            group_by_id[target_group.id] = target_group
        existing_in_group = [li for li in items if li.group_id == target_group.id]
        li = LineItem(
            group_id=target_group.id,
            budget_id=budget.id,
            user_id=budget.user_id,
            name=line_name,
            planned_cents=0,
            sort_order=max((x.sort_order for x in existing_in_group), default=-1) + 1,
        )
        db.add(li)
        await db.flush()
        items.append(li)
        return li

    if is_transfer:
        if kind == "income":
            return await ensure("income", "Transfers In", "Transfers (In)", dedicated_group=True)
        return await ensure("expense", "Transfers", "Transfers", dedicated_group=True)
    if kind == "income":
        for preferred in ("Unassigned Income", "Other Income"):
            hit = find_by_name(("income",), preferred)
            if hit is not None:
                return hit
        first_income = next(
            (li for li in items if group_by_id.get(li.group_id) and group_by_id[li.group_id].kind == "income"),
            None,
        )
        if first_income is not None:
            return first_income
        return await ensure("income", "Unassigned Income", "Income")
    return await ensure("expense", "Uncategorized", "Uncategorized", dedicated_group=True)


async def remap_splits_to_budget(
    db: AsyncSession,
    user_id: uuid.UUID,
    current_splits: list[TransactionSplit],
    target_budget: Budget,
    kind: str,
    is_transfer: bool,
) -> list[tuple[uuid.UUID, int, str | None]]:
    """Map existing splits to matching active line items in target_budget, falling back to Uncategorized/Unassigned Income."""
    allowed_kinds = {"income"} if kind == "income" else {"expense", "savings"}
    src_ids = {s.line_item_id for s in current_splits}
    src_snaps = await line_item_snapshots(db, user_id, src_ids)

    target_rows = (
        await db.execute(
            select(LineItem.id, LineItem.name, CategoryGroup.name, CategoryGroup.kind)
            .join(CategoryGroup, CategoryGroup.id == LineItem.group_id)
            .where(
                LineItem.budget_id == target_budget.id,
                LineItem.user_id == user_id,
                LineItem.deleted_at.is_(None),
                LineItem.archived_at.is_(None),
                CategoryGroup.deleted_at.is_(None),
            )
            .order_by(CategoryGroup.sort_order, LineItem.sort_order, LineItem.created_at)
        )
    ).all()

    by_group_and_name: dict[tuple[str, str], uuid.UUID] = {}
    by_name: dict[str, uuid.UUID] = {}
    for lid, li_name, g_name, g_kind in target_rows:
        if g_kind not in allowed_kinds:
            continue
        lk = li_name.strip().lower()
        gk = g_name.strip().lower()
        by_group_and_name.setdefault((gk, lk), lid)
        by_name.setdefault(lk, lid)

    fallback_id: uuid.UUID | None = None
    remapped: list[tuple[uuid.UUID, int, str | None]] = []
    for s in current_splits:
        li_name, g_name = src_snaps.get(
            s.line_item_id, (s.line_item_name_snapshot, s.category_group_name_snapshot)
        )
        lk = (li_name or "").strip().lower()
        gk = (g_name or "").strip().lower()
        target_lid: uuid.UUID | None = None
        if gk and lk:
            target_lid = by_group_and_name.get((gk, lk))
        if target_lid is None and lk:
            target_lid = by_name.get(lk)
        if target_lid is None:
            if fallback_id is None:
                fallback_id = (await _ensure_fallback_line_item(db, target_budget, kind, is_transfer)).id
            target_lid = fallback_id
        remapped.append((target_lid, s.amount_cents, s.memo))
    return remapped
