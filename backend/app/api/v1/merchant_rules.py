"""REST API for per-user merchant auto-categorization rules."""

import uuid

from fastapi import APIRouter, Depends, Response, status
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.deps import get_current_user
from app.core.database import get_db
from app.models import MerchantRule, User
from app.schemas.merchant_rule import MerchantRuleCreate, MerchantRuleOut
from app.services import merchant_rules as msvc

router = APIRouter(prefix="/merchant-rules", tags=["merchant-rules"])


def _out(rule: MerchantRule, applied_count: int = 0) -> dict:
    return {
        "id": rule.id,
        "merchant_pattern": rule.merchant_pattern,
        "match_type": rule.match_type,
        "category_group_name": rule.category_group_name,
        "line_item_name": rule.line_item_name,
        "created_at": rule.created_at,
        "updated_at": rule.updated_at,
        "applied_count": applied_count,
    }


@router.get("", response_model=list[MerchantRuleOut])
async def list_merchant_rules(
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> list[dict]:
    rules = await msvc.list_rules(db, user.id)
    return [_out(r) for r in rules]


@router.post("", response_model=MerchantRuleOut, status_code=status.HTTP_201_CREATED)
async def upsert_merchant_rule(
    body: MerchantRuleCreate,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> dict:
    rule, applied_count = await msvc.upsert_rule(
        db,
        user.id,
        merchant_pattern=body.merchant_pattern,
        match_type=body.match_type,
        category_group_name=body.category_group_name,
        line_item_name=body.line_item_name,
        apply_to_existing_uncategorized=body.apply_to_existing_uncategorized,
    )
    out = _out(rule, applied_count=applied_count)
    await db.commit()
    return out


@router.delete("/{rule_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_merchant_rule(
    rule_id: uuid.UUID,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    await msvc.delete_rule(db, user.id, rule_id)
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)
