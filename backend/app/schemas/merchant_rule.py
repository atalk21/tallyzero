"""Request/response schemas for merchant auto-categorization rules."""

import uuid
from datetime import datetime
from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field

MatchType = Literal["contains", "exact"]
PatternStr = Annotated[str, Field(min_length=1, max_length=200)]
NameStr = Annotated[str, Field(min_length=1, max_length=120)]


class _Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)


class MerchantRuleCreate(_Strict):
    merchant_pattern: PatternStr
    match_type: MatchType = "contains"
    category_group_name: NameStr
    line_item_name: NameStr
    apply_to_existing_uncategorized: bool = False


class MerchantRuleOut(BaseModel):
    id: uuid.UUID
    merchant_pattern: str
    match_type: MatchType
    category_group_name: str
    line_item_name: str
    created_at: datetime
    updated_at: datetime
    applied_count: int = 0
