"""Transactions, splits, search and CSV import."""

import uuid
from datetime import date, datetime

from fastapi import APIRouter, Depends, Query, Response, status
from sqlalchemy import String, cast, exists, func, or_, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.deps import get_current_user
from app.api.v1.budgets import _check_version
from app.core.database import get_db
from app.core.problems import ProblemException
from app.models import Budget, CategoryGroup, LineItem, Transaction, TransactionSplit, User
from app.schemas.transaction import (
    CsvCommitRequest,
    CsvCommitResponse,
    CsvMapping,
    CsvPreviewRequest,
    CsvPreviewResponse,
    TransactionCreate,
    TransactionList,
    TransactionOut,
    TransactionUpdate,
)
from app.services import budgets as bsvc
from app.services import csv_import as csvsvc
from app.services import merchant_rules as msvc
from app.services import transactions as tsvc

router = APIRouter(prefix="/transactions", tags=["transactions"])


def _escape_like(s: str) -> str:
    return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")


# ====================================================================== list / search
@router.get("", response_model=TransactionList)
async def list_transactions(
    budget_id: uuid.UUID | None = None,
    year: int | None = Query(default=None, ge=1970, le=2200),
    month: int | None = Query(default=None, ge=1, le=12),
    line_item_id: uuid.UUID | None = None,
    kind: str | None = Query(default=None, pattern="^(income|expense|refund)$"),
    is_transfer: bool | None = Query(default=None),
    is_pending: bool | None = Query(default=None),
    q: str | None = Query(default=None, max_length=200),
    from_date: date | None = None,
    to_date: date | None = None,
    min_cents: int | None = Query(default=None, ge=0),
    max_cents: int | None = Query(default=None, ge=0),
    updated_since: datetime | None = None,
    limit: int = Query(default=50, ge=1, le=200),
    offset: int = Query(default=0, ge=0),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    stmt = select(Transaction).where(Transaction.user_id == user.id, Transaction.deleted_at.is_(None))
    if budget_id is not None:
        stmt = stmt.where(Transaction.budget_id == budget_id)
    if year is not None or month is not None:
        stmt = stmt.join(Budget, Budget.id == Transaction.budget_id)
        if year is not None:
            stmt = stmt.where(Budget.year == year)
        if month is not None:
            stmt = stmt.where(Budget.month == month)
    if kind is not None:
        stmt = stmt.where(Transaction.kind == kind)
    if is_transfer is not None:
        stmt = stmt.where(Transaction.is_transfer.is_(is_transfer))
    if is_pending is not None:
        stmt = stmt.where(Transaction.is_pending.is_(is_pending))
    if line_item_id is not None:
        stmt = stmt.where(
            exists().where(
                TransactionSplit.transaction_id == Transaction.id, TransactionSplit.line_item_id == line_item_id
            )
        )
    if q:
        pattern = f"%{_escape_like(q.strip())}%"
        split_match = exists().where(
            TransactionSplit.transaction_id == Transaction.id,
            TransactionSplit.memo.ilike(pattern, escape="\\"),
        )
        stmt = stmt.where(
            or_(
                Transaction.merchant.ilike(pattern, escape="\\"),
                Transaction.memo.ilike(pattern, escape="\\"),
                split_match,
            )
        )
    if from_date is not None:
        stmt = stmt.where(Transaction.occurred_on >= from_date)
    if to_date is not None:
        stmt = stmt.where(Transaction.occurred_on <= to_date)
    if min_cents is not None:
        stmt = stmt.where(Transaction.total_cents >= min_cents)
    if max_cents is not None:
        stmt = stmt.where(Transaction.total_cents <= max_cents)
    if updated_since is not None:
        stmt = stmt.where(Transaction.updated_at >= updated_since)

    total = await db.scalar(select(func.count()).select_from(stmt.order_by(None).subquery()))
    rows = list(
        (
            await db.execute(
                stmt.order_by(Transaction.occurred_on.desc(), Transaction.created_at.desc(), Transaction.id)
                .limit(limit)
                .offset(offset)
            )
        ).scalars()
    )
    items = await tsvc.load_outputs(db, user.id, rows)
    return {"items": items, "total": int(total or 0), "limit": limit, "offset": offset}


# ====================================================================== CSV import
async def _existing_hashes(db: AsyncSession, user_id: uuid.UUID, hashes: set[str]) -> set[str]:
    if not hashes:
        return set()
    rows = await db.execute(
        select(Transaction.import_hash).where(
            Transaction.user_id == user_id,
            Transaction.import_hash.in_(hashes),
            Transaction.deleted_at.is_(None),
        )
    )
    return set(rows.scalars())


@router.post("/import-csv/preview", response_model=CsvPreviewResponse)
async def import_csv_preview(
    body: CsvPreviewRequest, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    if body.budget_id is not None:
        await tsvc.budget_for_user(db, user.id, body.budget_id)
    elif not body.auto_route_by_date:
        raise ProblemException(422, "budget_id is required unless auto_route_by_date is true")

    try:
        headers, data = csvsvc.read_csv(body.csv_text)
    except csvsvc.CsvError as exc:
        raise ProblemException(422, str(exc)) from exc

    suggested = csvsvc.suggest_mapping(headers)
    mapping = dict(suggested)
    if body.mapping is not None:
        for field, col in body.mapping.model_dump().items():
            if col is not None:
                mapping[field] = col
    index = {h: i for i, h in enumerate(headers)}
    for field, col in mapping.items():
        if col is not None and col not in index:
            raise ProblemException(422, f"Mapped column {col!r} for {field!r} is not in the CSV headers")
    if mapping.get("date") is None:
        raise ProblemException(422, "Could not find a date column; provide mapping.date")
    if mapping.get("amount") is None and mapping.get("debit") is None and mapping.get("credit") is None:
        raise ProblemException(422, "Could not find an amount column; provide mapping.amount")

    def cell(row: list[str], field: str) -> str:
        col = mapping.get(field)
        if col is None:
            return ""
        i = index[col]
        return row[i] if i < len(row) else ""

    rows: list[dict] = []
    occurrences: dict[tuple, int] = {}
    for n, raw in enumerate(data, start=2):  # header is row 1
        out = {
            "row_number": n,
            "occurred_on": None,
            "merchant": None,
            "memo": None,
            "kind": None,
            "total_cents": None,
            "import_hash": None,
            "is_duplicate": False,
            "error": None,
        }
        errors: list[str] = []
        try:
            out["occurred_on"] = csvsvc.parse_date(cell(raw, "date"), body.date_format)
        except csvsvc.CsvError as exc:
            errors.append(str(exc))

        signed: int | None = None
        forced_kind: str | None = None
        try:
            if mapping.get("amount") is not None:
                signed = csvsvc.parse_amount_cents(cell(raw, "amount"))
            else:
                debit = cell(raw, "debit").strip()
                credit = cell(raw, "credit").strip()
                if debit and credit:
                    raise csvsvc.CsvError("row has both debit and credit amounts")
                if debit:
                    signed = -abs(csvsvc.parse_amount_cents(debit))
                elif credit:
                    signed = abs(csvsvc.parse_amount_cents(credit))
                else:
                    raise csvsvc.CsvError("amount is empty")
        except csvsvc.CsvError as exc:
            errors.append(str(exc))

        kind_raw = cell(raw, "kind").strip().lower()
        if kind_raw:
            if kind_raw in ("income", "credit", "deposit", "cr"):
                forced_kind = "income"
            elif kind_raw in ("expense", "debit", "withdrawal", "dr", "sale"):
                forced_kind = "expense"
            elif kind_raw in ("refund", "return", "reimbursement"):
                forced_kind = "refund"

        if signed is not None:
            if body.invert_sign:
                signed = -signed
            if signed == 0:
                errors.append("amount is zero")
            kind = forced_kind or ("expense" if signed < 0 else "income")
            out["kind"] = kind
            out["total_cents"] = abs(signed)

        merchant = cell(raw, "merchant").strip()
        out["merchant"] = merchant[:200] or None
        memo = cell(raw, "memo").strip()
        out["memo"] = memo[:500] or None

        if errors:
            out["error"] = "; ".join(errors)
        else:
            key = (out["occurred_on"], csvsvc.normalize_merchant(merchant), out["kind"], out["total_cents"])
            occ = occurrences.get(key, 0)
            occurrences[key] = occ + 1
            out["import_hash"] = csvsvc.compute_import_hash(
                user.id, out["occurred_on"], merchant, out["kind"], out["total_cents"], occ
            )
        rows.append(out)

    existing = await _existing_hashes(db, user.id, {r["import_hash"] for r in rows if r["import_hash"]})
    for r in rows:
        if r["import_hash"] and r["import_hash"] in existing:
            r["is_duplicate"] = True

    valid = [r for r in rows if r["error"] is None]

    # Build per-month summary across valid rows
    month_buckets: dict[tuple[int, int], list[dict]] = {}
    for r in valid:
        occ_date: date | None = r["occurred_on"]
        if occ_date is not None:
            month_buckets.setdefault((occ_date.year, occ_date.month), []).append(r)

    existing_budgets: dict[tuple[int, int], uuid.UUID] = {}
    if month_buckets:
        b_rows = (
            await db.execute(
                select(Budget.year, Budget.month, Budget.id).where(
                    Budget.user_id == user.id,
                    Budget.deleted_at.is_(None),
                )
            )
        ).all()
        for b_year, b_month, b_id in b_rows:
            existing_budgets[(b_year, b_month)] = b_id

    months_summary = [
        {
            "year": y,
            "month": m,
            "row_count": len(m_rows),
            "valid_count": sum(1 for r in m_rows if not r["is_duplicate"]),
            "duplicate_count": sum(1 for r in m_rows if r["is_duplicate"]),
            "budget_exists": (y, m) in existing_budgets,
            "budget_id": existing_budgets.get((y, m)),
        }
        for (y, m), m_rows in sorted(month_buckets.items())
    ]

    return {
        "detected_headers": headers,
        "suggested_mapping": CsvMapping(**{k: v for k, v in suggested.items()}),
        "rows": rows,
        "valid_count": sum(1 for r in valid if not r["is_duplicate"]),
        "duplicate_count": sum(1 for r in valid if r["is_duplicate"]),
        "error_count": len(rows) - len(valid),
        "months": months_summary,
    }


async def _load_budget_line_cache(
    db: AsyncSession, user_id: uuid.UUID, budget_id: uuid.UUID
) -> dict:
    groups = list(
        (
            await db.execute(
                select(CategoryGroup)
                .where(
                    CategoryGroup.budget_id == budget_id,
                    CategoryGroup.user_id == user_id,
                    CategoryGroup.deleted_at.is_(None),
                )
                .order_by(CategoryGroup.sort_order, CategoryGroup.created_at)
            )
        ).scalars()
    )
    items_rows = (
        await db.execute(
            select(LineItem, CategoryGroup)
            .join(CategoryGroup, CategoryGroup.id == LineItem.group_id)
            .where(
                LineItem.budget_id == budget_id,
                LineItem.user_id == user_id,
                LineItem.deleted_at.is_(None),
                LineItem.archived_at.is_(None),
                CategoryGroup.deleted_at.is_(None),
            )
            .order_by(CategoryGroup.sort_order, LineItem.sort_order, LineItem.created_at)
        )
    ).all()
    by_id: dict[uuid.UUID, tuple[LineItem, CategoryGroup]] = {}
    by_name_income: dict[str, tuple[LineItem, CategoryGroup]] = {}
    by_name_outflow: dict[str, tuple[LineItem, CategoryGroup]] = {}
    for li, grp in items_rows:
        by_id[li.id] = (li, grp)
        key = li.name.strip().lower()
        if grp.kind == "income":
            by_name_income.setdefault(key, (li, grp))
        else:
            by_name_outflow.setdefault(key, (li, grp))
    return {
        "groups": groups,
        "by_id": by_id,
        "by_name_income": by_name_income,
        "by_name_outflow": by_name_outflow,
        "rule_cache": {},
    }


async def _ensure_fallback_line_item(
    db: AsyncSession, user_id: uuid.UUID, budget: Budget, cache: dict, kind: str
) -> tuple[LineItem, CategoryGroup]:
    groups: list[CategoryGroup] = cache["groups"]
    if kind == "income":
        by_name: dict[str, tuple[LineItem, CategoryGroup]] = cache["by_name_income"]
        for preferred in ("other income", "paycheck"):
            if preferred in by_name:
                return by_name[preferred]
        if by_name:
            return next(iter(by_name.values()))
        grp = next((g for g in groups if g.kind == "income"), None)
        if grp is None:
            next_ord = max((g.sort_order for g in groups), default=-1) + 1
            grp = CategoryGroup(
                budget_id=budget.id, user_id=user_id, name="Income", kind="income", sort_order=next_ord
            )
            db.add(grp)
            await db.flush()
            groups.append(grp)
        li = LineItem(
            group_id=grp.id,
            budget_id=budget.id,
            user_id=user_id,
            name="Other Income",
            planned_cents=0,
            sort_order=999,
        )
        db.add(li)
        await db.flush()
        cache["by_id"][li.id] = (li, grp)
        by_name["other income"] = (li, grp)
        return li, grp

    # expense or refund
    by_out: dict[str, tuple[LineItem, CategoryGroup]] = cache["by_name_outflow"]
    if "uncategorized" in by_out:
        return by_out["uncategorized"]
    expense_groups = [g for g in groups if g.kind == "expense"]
    grp = next((g for g in expense_groups if g.name.strip().lower() in ("personal", "misc")), None)
    if grp is None and expense_groups:
        grp = expense_groups[0]
    if grp is None:
        next_ord = max((g.sort_order for g in groups), default=-1) + 1
        grp = CategoryGroup(
            budget_id=budget.id, user_id=user_id, name="Uncategorized", kind="expense", sort_order=next_ord
        )
        db.add(grp)
        await db.flush()
        groups.append(grp)
    li = LineItem(
        group_id=grp.id,
        budget_id=budget.id,
        user_id=user_id,
        name="Uncategorized",
        planned_cents=0,
        sort_order=999,
    )
    db.add(li)
    await db.flush()
    cache["by_id"][li.id] = (li, grp)
    by_out["uncategorized"] = (li, grp)
    return li, grp


@router.post("/import-csv/commit", response_model=CsvCommitResponse, status_code=status.HTTP_201_CREATED)
async def import_csv_commit(
    body: CsvCommitRequest, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    await bsvc.lock_account_writes(db, user.id)
    rules_cache = await msvc.list_rules(db, user.id)

    if not body.auto_route_by_date:
        if body.budget_id is None:
            raise ProblemException(422, "budget_id is required unless auto_route_by_date is true")
        budget = await tsvc.budget_for_user(db, user.id, body.budget_id)

        # Resolve target line item per row: explicit > merchant rule (for non-transfers) > default.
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
                raise ProblemException(
                    422, f"Row {i + 1}: no line item given (set line_item_id or a default for {r.kind} rows)"
                )
            try:
                await tsvc.validate_splits(db, user.id, body.budget_id, r.kind, r.total_cents, [(lid, r.total_cents)])
            except ProblemException as exc:
                raise ProblemException(422, f"Row {i + 1}: {exc.detail}", extra=exc.extra) from exc
            resolved_lines.append(lid)
        snaps = await tsvc.line_item_snapshots(db, user.id, set(resolved_lines))

        hashes = {r.import_hash for r in body.rows if r.import_hash}
        existing = await _existing_hashes(db, user.id, hashes)
        seen: set[str] = set()
        created: list[Transaction] = []
        skipped = 0
        for i, r in enumerate(body.rows):
            dup = bool(r.import_hash) and (r.import_hash in existing or r.import_hash in seen)
            if dup:
                if body.skip_duplicates:
                    skipped += 1
                    continue
                raise ProblemException(409, f"Row {i + 1} duplicates an existing imported transaction")
            if r.import_hash:
                seen.add(r.import_hash)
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
        if created:
            await bsvc.recalculate_auto_remainder(db, user.id, budget.id)
        for tx in created:
            await db.refresh(tx)
        out = await tsvc.load_outputs(db, user.id, created)
        await db.commit()
        month_tag = f"{budget.year:04d}-{budget.month:02d}"
        return {
            "imported_count": len(created),
            "skipped_duplicate_count": skipped,
            "transactions": out,
            "transaction_ids": [tx.id for tx in created],
            "budgets_created": [],
            "months_touched": [month_tag] if created else [],
        }

    # ------------------------------------------------------------------ Multi-month mode (auto_route_by_date=True)
    for r in body.rows:
        tsvc.check_refund_not_transfer(r.kind, r.is_transfer)

    hashes = {r.import_hash for r in body.rows if r.import_hash}
    existing_hashes = await _existing_hashes(db, user.id, hashes)
    seen_hashes: set[str] = set()

    existing_budgets_list = list(
        (
            await db.execute(
                select(Budget).where(Budget.user_id == user.id, Budget.deleted_at.is_(None))
            )
        ).scalars()
    )
    budgets_by_ym: dict[tuple[int, int], Budget] = {(b.year, b.month): b for b in existing_budgets_list}

    rows_by_ym: dict[tuple[int, int], list[tuple[int, object]]] = {}
    for idx, r in enumerate(body.rows):
        matched_b = bsvc.resolve_budget_for_date(existing_budgets_list, r.occurred_on)
        ym_key = (matched_b.year, matched_b.month) if matched_b is not None else (r.occurred_on.year, r.occurred_on.month)
        rows_by_ym.setdefault(ym_key, []).append((idx, r))

    created = []
    skipped = 0
    budgets_created: list[str] = []
    months_touched_set: set[str] = set()

    def_exp_name = (body.default_expense_line_item_name or "").strip().lower() or None
    def_inc_name = (body.default_income_line_item_name or "").strip().lower() or None

    for ym in sorted(rows_by_ym.keys()):
        year, month = ym
        month_tag = f"{year:04d}-{month:02d}"
        month_rows = rows_by_ym[ym]

        # Filter duplicates for this month first so we don't auto-create empty budgets for all-duplicate months
        to_insert = []
        for idx, r in month_rows:
            dup = bool(r.import_hash) and (r.import_hash in existing_hashes or r.import_hash in seen_hashes)
            if dup:
                if body.skip_duplicates:
                    skipped += 1
                    continue
                raise ProblemException(409, f"Row {idx + 1} duplicates an existing imported transaction")
            if r.import_hash:
                seen_hashes.add(r.import_hash)
            to_insert.append(r)

        if not to_insert:
            continue

        budget = budgets_by_ym.get(ym)
        if budget is None:
            budget = await bsvc.create_budget(db, user.id, year=year, month=month, seed_default_groups=True)
            budgets_by_ym[ym] = budget
            budgets_created.append(month_tag)

        cache = await _load_budget_line_cache(db, user.id, budget.id)
        by_id: dict[uuid.UUID, tuple[LineItem, CategoryGroup]] = cache["by_id"]
        by_name_income: dict[str, tuple[LineItem, CategoryGroup]] = cache["by_name_income"]
        by_name_outflow: dict[str, tuple[LineItem, CategoryGroup]] = cache["by_name_outflow"]
        rule_match_cache: dict[tuple[str, str], tuple[LineItem, CategoryGroup] | None] = cache["rule_cache"]

        for r in to_insert:
            compat_kinds = {"income"} if r.kind == "income" else {"expense", "savings"}
            name_map = by_name_income if r.kind == "income" else by_name_outflow
            resolved: tuple[LineItem, CategoryGroup] | None = None

            # 1. Explicit line_item_id if it belongs to this month's budget & compatible kind
            if r.line_item_id is not None and r.line_item_id in by_id:
                cand_li, cand_grp = by_id[r.line_item_id]
                if cand_grp.kind in compat_kinds:
                    resolved = (cand_li, cand_grp)

            # 2. Explicit line_item_name matched case-insensitively in this month's budget
            if resolved is None and r.line_item_name:
                resolved = name_map.get(r.line_item_name.strip().lower())

            # 3. Saved merchant rule (cached per normalized merchant + kind in this month)
            if resolved is None and not r.is_transfer and r.merchant:
                rk = (r.merchant.strip().lower(), r.kind)
                if rk not in rule_match_cache:
                    matched_li = await msvc.resolve_merchant_rule_item(
                        db, user.id, r.merchant, budget.id, kind=r.kind, rules_cache=rules_cache
                    )
                    rule_match_cache[rk] = by_id.get(matched_li.id) if matched_li is not None else None
                resolved = rule_match_cache[rk]

            # 4. Default line item name
            if resolved is None:
                want_default = def_inc_name if r.kind == "income" else def_exp_name
                if want_default:
                    resolved = name_map.get(want_default)

            # 5. Safe automatic fallback (Uncategorized / Other Income)
            if resolved is None:
                resolved = await _ensure_fallback_line_item(db, user.id, budget, cache, r.kind)

            li, grp = resolved
            tx = Transaction(
                user_id=user.id,
                budget_id=budget.id,
                kind=r.kind,
                occurred_on=r.occurred_on,
                merchant=r.merchant,
                memo=r.memo,
                total_cents=r.total_cents,
                is_transfer=r.is_transfer,
                is_pending=r.is_pending,
                import_hash=r.import_hash,
            )
            db.add(tx)
            await db.flush()
            db.add(
                TransactionSplit(
                    transaction_id=tx.id,
                    user_id=user.id,
                    line_item_id=li.id,
                    amount_cents=r.total_cents,
                    line_item_name_snapshot=li.name,
                    category_group_name_snapshot=grp.name,
                )
            )
            created.append(tx)
            months_touched_set.add(month_tag)

        await db.flush()
        await bsvc.recalculate_auto_remainder(db, user.id, budget.id)

    for tx in created:
        await db.refresh(tx)
    out = await tsvc.load_outputs(db, user.id, created)
    await db.commit()
    return {
        "imported_count": len(created),
        "skipped_duplicate_count": skipped,
        "transactions": out,
        "transaction_ids": [tx.id for tx in created],
        "budgets_created": sorted(budgets_created),
        "months_touched": sorted(months_touched_set),
    }


# ====================================================================== CRUD
@router.post("", response_model=TransactionOut, status_code=status.HTTP_201_CREATED)
async def create_transaction(
    body: TransactionCreate, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    await tsvc.budget_for_user(db, user.id, body.budget_id)
    await bsvc.ensure_id_available(db, Transaction, body.id)
    tsvc.check_refund_not_transfer(body.kind, body.is_transfer)
    splits_to_save: list[tuple[uuid.UUID, int, str | None]] = [
        (s.line_item_id, s.amount_cents, s.memo) for s in body.splits
    ]
    if not splits_to_save and not body.is_transfer and body.merchant:
        matched = await msvc.resolve_merchant_rule_item(
            db, user.id, body.merchant, body.budget_id, kind=body.kind
        )
        if matched is not None:
            splits_to_save = [(matched.id, body.total_cents, None)]
    await tsvc.validate_splits(
        db, user.id, body.budget_id, body.kind, body.total_cents, [(lid, amt) for lid, amt, _ in splits_to_save]
    )
    snaps = await tsvc.line_item_snapshots(db, user.id, {lid for lid, _, _ in splits_to_save})
    tx = Transaction(
        user_id=user.id,
        budget_id=body.budget_id,
        kind=body.kind,
        occurred_on=body.occurred_on,
        merchant=body.merchant,
        memo=body.memo,
        total_cents=body.total_cents,
        is_transfer=body.is_transfer,
        is_pending=body.is_pending,
    )
    if body.id is not None:
        tx.id = body.id
    db.add(tx)
    await db.flush()
    for lid, amt, memo in splits_to_save:
        li_name, g_name = snaps.get(lid, (None, None))
        db.add(
            TransactionSplit(
                transaction_id=tx.id,
                user_id=user.id,
                line_item_id=lid,
                amount_cents=amt,
                memo=memo,
                line_item_name_snapshot=li_name,
                category_group_name_snapshot=g_name,
            )
        )
    await db.flush()
    await db.refresh(tx)
    out = await tsvc.load_output(db, user.id, tx)
    await db.commit()
    return out


@router.get("/{tx_id}", response_model=TransactionOut)
async def get_transaction(
    tx_id: uuid.UUID, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> dict:
    tx = await tsvc.get_transaction(db, user.id, tx_id)
    return await tsvc.load_output(db, user.id, tx)


@router.patch("/{tx_id}", response_model=TransactionOut)
async def update_transaction(
    tx_id: uuid.UUID,
    body: TransactionUpdate,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    tx = await tsvc.get_transaction(db, user.id, tx_id)
    _check_version(body.version, tx.version, await tsvc.load_output(db, user.id, tx))
    fields = body.model_fields_set

    kind = body.kind if ("kind" in fields and body.kind is not None) else tx.kind
    total = body.total_cents if ("total_cents" in fields and body.total_cents is not None) else tx.total_cents
    transfer = body.is_transfer if ("is_transfer" in fields and body.is_transfer is not None) else bool(tx.is_transfer)
    tsvc.check_refund_not_transfer(kind, transfer)

    target_budget_id = body.budget_id if ("budget_id" in fields and body.budget_id is not None) else tx.budget_id
    moving_budget = target_budget_id != tx.budget_id
    target_budget = await tsvc.budget_for_user(db, user.id, target_budget_id) if moving_budget else None

    if "splits" in fields and body.splits is not None:
        new_splits = [(s.line_item_id, s.amount_cents, s.memo) for s in body.splits]
    else:
        current = list(
            (
                await db.execute(
                    select(TransactionSplit)
                    .where(TransactionSplit.transaction_id == tx.id)
                    .order_by(TransactionSplit.created_at, TransactionSplit.id)
                )
            ).scalars()
        )
        if moving_budget and target_budget is not None:
            new_splits = await tsvc.remap_splits_to_budget(db, user.id, current, target_budget, kind, transfer)
        else:
            new_splits = [(s.line_item_id, s.amount_cents, s.memo) for s in current]

    existing_split_lids = (
        set()
        if moving_budget
        else set(
            (
                await db.execute(
                    select(TransactionSplit.line_item_id).where(TransactionSplit.transaction_id == tx.id)
                )
            ).scalars()
        )
    )
    await tsvc.validate_splits(
        db,
        user.id,
        target_budget_id,
        kind,
        total,
        [(lid, amt) for lid, amt, _ in new_splits],
        allow_archived_ids=existing_split_lids,
    )

    if moving_budget:
        tx.budget_id = target_budget_id
    tx.kind = kind
    tx.total_cents = total
    if "occurred_on" in fields and body.occurred_on is not None:
        tx.occurred_on = body.occurred_on
    if "is_transfer" in fields and body.is_transfer is not None:
        tx.is_transfer = body.is_transfer
    if "is_pending" in fields and body.is_pending is not None:
        tx.is_pending = body.is_pending
    for f in ("merchant", "memo"):
        if f in fields:
            setattr(tx, f, getattr(body, f))
    if ("splits" in fields and body.splits is not None) or moving_budget:
        await tsvc.replace_splits(db, tx, new_splits)
    tx.version += 1
    await db.flush()
    await db.refresh(tx)
    out = await tsvc.load_output(db, user.id, tx)
    await db.commit()
    return out


@router.delete("/{tx_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_transaction(
    tx_id: uuid.UUID,
    version: int | None = Query(default=None, ge=1),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    tx = await tsvc.get_transaction(db, user.id, tx_id)
    if version is not None:
        _check_version(version, tx.version, await tsvc.load_output(db, user.id, tx))
    tx.deleted_at = tsvc.utcnow()
    tx.version += 1
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)
