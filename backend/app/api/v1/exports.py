"""Data exports: transactions CSV, budget CSV and AI budget context (Markdown/JSON)."""

from typing import Literal

from fastapi import APIRouter, Depends, Query, Response
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.deps import get_current_user
from app.core.database import get_db
from app.models import User
from app.services import export_service as ex

router = APIRouter(prefix="/exports", tags=["exports"])

ScopeParam = Literal["month", "last_3_months", "last_6_months", "last_12_months", "all"]

SCOPE_DESC = (
    "month (one budget; year & month, defaulting to your latest budget month), "
    "last_3_months (default), last_6_months, last_12_months, or all"
)


async def _dataset(db, user, scope, year, month):
    sc = await ex.resolve_scope(db, user.id, scope, year, month)
    return await ex.build_dataset(db, user.id, sc)


def _attachment(body: str, media_type: str, filename: str) -> Response:
    return Response(
        content=body.encode("utf-8"),
        headers={
            "Content-Type": f"{media_type}; charset=utf-8",
            "Content-Disposition": f'attachment; filename="{filename}"',
            "Cache-Control": "no-store",
            "X-Content-Type-Options": "nosniff",
        },
    )


@router.get(
    "/transactions.csv",
    summary="Export transactions as CSV (one row per split)",
    response_class=Response,
    responses={200: {"content": {"text/csv": {}}}},
)
async def export_transactions_csv(
    scope: ScopeParam = Query(default=ex.DEFAULT_SCOPE, description=SCOPE_DESC),
    year: int | None = Query(default=None),
    month: int | None = Query(default=None),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    ds = await _dataset(db, user, scope, year, month)
    return _attachment(
        ex.transactions_csv(ds), "text/csv", f"tallyzero-transactions-{ex.filename_tag(ds['scope'])}.csv"
    )


@router.get(
    "/budget.csv",
    summary="Export budget line items (planned vs actual) as CSV",
    response_class=Response,
    responses={200: {"content": {"text/csv": {}}}},
)
async def export_budget_csv(
    scope: ScopeParam = Query(default=ex.DEFAULT_SCOPE, description=SCOPE_DESC),
    year: int | None = Query(default=None),
    month: int | None = Query(default=None),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    ds = await _dataset(db, user, scope, year, month)
    return _attachment(ex.budget_csv(ds), "text/csv", f"tallyzero-budget-{ex.filename_tag(ds['scope'])}.csv")


@router.get(
    "/ai-context",
    summary="Export budget data with methodology context for AI questions (Markdown or JSON)",
    response_class=Response,
    responses={200: {"content": {"text/markdown": {}, "application/json": {}}}},
)
async def export_ai_context(
    scope: ScopeParam = Query(default=ex.DEFAULT_SCOPE, description=SCOPE_DESC),
    year: int | None = Query(default=None),
    month: int | None = Query(default=None),
    format: Literal["markdown", "json"] = Query(default="markdown"),
    redact_names: str | None = Query(
        default=None,
        max_length=500,
        description="Optional comma- or newline-separated personal/family names to scrub from AI exports",
    ),
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    ds = await _dataset(db, user, scope, year, month)
    now = ex.exported_at_now()
    tag = ex.filename_tag(ds["scope"])
    custom_terms = ex.parse_redact_names(redact_names)
    all_terms = ex.extract_user_name_terms(user.display_name, user.email) + custom_terms
    if format == "json":
        return _attachment(
            ex.ai_context_json(ds, now, redact_names=all_terms, custom_redact_count=len(custom_terms)),
            "application/json",
            f"tallyzero-ai-context-{tag}.json",
        )
    return _attachment(
        ex.ai_context_markdown(ds, now, redact_names=all_terms, custom_redact_count=len(custom_terms)),
        "text/markdown",
        f"tallyzero-ai-context-{tag}.md",
    )
