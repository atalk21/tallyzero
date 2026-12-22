"""Merchant auto-categorization rules: CRUD, matching, and retroactive application."""

import uuid
from datetime import datetime, timezone

from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.problems import ProblemException
from app.models import CategoryGroup, LineItem, MerchantRule, Transaction, TransactionSplit

UNCATEGORIZED_LINE_NAMES = {"uncategorized", "unassigned income"}


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def _match_rule_list(rules: list[MerchantRule], merchant: str | None) -> MerchantRule | None:
    if not merchant or not merchant.strip():
        return None
    target = merchant.strip().lower()
    # 1. Exact matches first (case-insensitive)
    for r in rules:
        if r.match_type == "exact" and r.merchant_pattern.strip().lower() == target:
            return r
    # 2. Contains matches, longest pattern wins (tie-break by created_at ascending)
    contains_matches = [
        r
        for r in rules
        if r.match_type == "contains" and r.merchant_pattern.strip().lower() in target
    ]
    if not contains_matches:
        return None
    contains_matches.sort(key=lambda r: (-len(r.merchant_pattern.strip()), r.created_at))
    return contains_matches[0]


async def list_rules(db: AsyncSession, user_id: uuid.UUID) -> list[MerchantRule]:
    return list(
        (
            await db.execute(
                select(MerchantRule)
                .where(MerchantRule.user_id == user_id)
                .order_by(func.lower(MerchantRule.merchant_pattern), MerchantRule.created_at)
            )
        ).scalars()
    )


async def _find_line_item_for_rule(
    db: AsyncSession,
    user_id: uuid.UUID,
    budget_id: uuid.UUID,
    category_group_name: str,
    line_item_name: str,
    *,
    kind: str | None = None,
) -> tuple[LineItem, CategoryGroup] | None:
    rows = (
        await db.execute(
            select(LineItem, CategoryGroup)
            .join(CategoryGroup, CategoryGroup.id == LineItem.group_id)
            .where(
                LineItem.user_id == user_id,
                LineItem.budget_id == budget_id,
                LineItem.deleted_at.is_(None),
                LineItem.archived_at.is_(None),
                CategoryGroup.deleted_at.is_(None),
            )
            .order_by(CategoryGroup.sort_order, LineItem.sort_order)
        )
    ).all()

    allowed = None
    if kind == "income":
        allowed = {"income"}
    elif kind in ("expense", "refund"):
        allowed = {"expense", "savings"}

    eligible = [(li, g) for li, g in rows if allowed is None or g.kind in allowed]
    want_group = category_group_name.strip().lower()
    want_line = line_item_name.strip().lower()

    # Exact (group_name, line_item_name) match first
    for li, g in eligible:
        if g.name.strip().lower() == want_group and li.name.strip().lower() == want_line:
            return li, g

    # Fallback: unique line_item_name match in this budget month
    name_matches = [(li, g) for li, g in eligible if li.name.strip().lower() == want_line]
    if len(name_matches) == 1:
        return name_matches[0]
    return None


async def resolve_merchant_rule_item(
    db: AsyncSession,
    user_id: uuid.UUID,
    merchant: str | None,
    budget_id: uuid.UUID,
    *,
    kind: str | None = None,
    rules_cache: list[MerchantRule] | None = None,
) -> LineItem | None:
    """Resolve the active line item matching a user's merchant rules for a budget month."""
    if not merchant or not merchant.strip():
        return None
    rules = rules_cache if rules_cache is not None else await list_rules(db, user_id)
    matched = _match_rule_list(rules, merchant)
    if matched is None:
        return None
    found = await _find_line_item_for_rule(
        db,
        user_id,
        budget_id,
        matched.category_group_name,
        matched.line_item_name,
        kind=kind,
    )
    return found[0] if found is not None else None


async def apply_rule_to_uncategorized(
    db: AsyncSession, user_id: uuid.UUID, rule: MerchantRule
) -> int:
    """Re-categorize existing live non-transfer uncategorized transactions matching this rule."""
    txs = list(
        (
            await db.execute(
                select(Transaction).where(
                    Transaction.user_id == user_id,
                    Transaction.deleted_at.is_(None),
                    Transaction.is_transfer.is_(False),
                    Transaction.merchant.is_not(None),
                )
            )
        ).scalars()
    )
    if not txs:
        return 0

    tx_ids = [t.id for t in txs]
    split_rows = (
        await db.execute(
            select(TransactionSplit, LineItem.name)
            .outerjoin(LineItem, LineItem.id == TransactionSplit.line_item_id)
            .where(TransactionSplit.transaction_id.in_(tx_ids), TransactionSplit.user_id == user_id)
        )
    ).all()
    splits_by_tx: dict[uuid.UUID, list[tuple[TransactionSplit, str | None]]] = {}
    for s, li_name in split_rows:
        splits_by_tx.setdefault(s.transaction_id, []).append((s, li_name))

    applied = 0
    for tx in txs:
        if _match_rule_list([rule], tx.merchant) is None:
            continue
        tx_splits = splits_by_tx.get(tx.id, [])
        is_uncategorized = (
            len(tx_splits) == 0
            or all(
                ((li_name or s.line_item_name_snapshot or "").strip().lower() in UNCATEGORIZED_LINE_NAMES)
                for s, li_name in tx_splits
            )
        )
        if not is_uncategorized:
            continue
        found = await _find_line_item_for_rule(
            db,
            user_id,
            tx.budget_id,
            rule.category_group_name,
            rule.line_item_name,
            kind=tx.kind,
        )
        if found is None:
            continue
        target_li, target_g = found
        for s, _ in tx_splits:
            await db.delete(s)
        await db.flush()
        db.add(
            TransactionSplit(
                transaction_id=tx.id,
                user_id=user_id,
                line_item_id=target_li.id,
                amount_cents=tx.total_cents,
                line_item_name_snapshot=target_li.name,
                category_group_name_snapshot=target_g.name,
            )
        )
        tx.version += 1
        await db.flush()
        applied += 1
    return applied


async def upsert_rule(
    db: AsyncSession,
    user_id: uuid.UUID,
    *,
    merchant_pattern: str,
    match_type: str,
    category_group_name: str,
    line_item_name: str,
    apply_to_existing_uncategorized: bool = False,
) -> tuple[MerchantRule, int]:
    pattern = merchant_pattern.strip()
    existing = await db.scalar(
        select(MerchantRule).where(
            MerchantRule.user_id == user_id,
            func.lower(MerchantRule.merchant_pattern) == pattern.lower(),
        )
    )
    if existing is not None:
        existing.merchant_pattern = pattern
        existing.match_type = match_type
        existing.category_group_name = category_group_name.strip()
        existing.line_item_name = line_item_name.strip()
        existing.updated_at = utcnow()
        rule = existing
    else:
        rule = MerchantRule(
            user_id=user_id,
            merchant_pattern=pattern,
            match_type=match_type,
            category_group_name=category_group_name.strip(),
            line_item_name=line_item_name.strip(),
        )
        db.add(rule)
    await db.flush()
    await db.refresh(rule)
    applied_count = 0
    if apply_to_existing_uncategorized:
        applied_count = await apply_rule_to_uncategorized(db, user_id, rule)
    return rule, applied_count


async def delete_rule(db: AsyncSession, user_id: uuid.UUID, rule_id: uuid.UUID) -> None:
    rule = await db.scalar(
        select(MerchantRule).where(MerchantRule.id == rule_id, MerchantRule.user_id == user_id)
    )
    if rule is None:
        raise ProblemException(404, "Merchant rule not found")
    await db.delete(rule)
    await db.flush()
