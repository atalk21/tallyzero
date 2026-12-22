"""Shared FastAPI dependencies."""

import uuid
from dataclasses import dataclass
from datetime import datetime, timezone

from fastapi import Depends
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.database import get_db
from app.core.problems import unauthorized
from app.core.security import TOKEN_TYPE_ACCESS, TokenError, decode_jwt
from app.models import RefreshToken, User

bearer_scheme = HTTPBearer(auto_error=False, description="JWT access token")


@dataclass
class AuthContext:
    user: User
    family_id: uuid.UUID | None


async def family_is_active(db: AsyncSession, user_id: uuid.UUID, family_id: uuid.UUID) -> bool:
    count = await db.scalar(
        select(func.count())
        .select_from(RefreshToken)
        .where(
            RefreshToken.user_id == user_id,
            RefreshToken.family_id == family_id,
            RefreshToken.revoked_at.is_(None),
            RefreshToken.expires_at > datetime.now(timezone.utc),
        )
    )
    return bool(count)


async def get_auth_context(
    credentials: HTTPAuthorizationCredentials | None = Depends(bearer_scheme),
    db: AsyncSession = Depends(get_db),
) -> AuthContext:
    if credentials is None or credentials.scheme.lower() != "bearer":
        raise unauthorized("Missing bearer token")
    try:
        payload = decode_jwt(credentials.credentials, TOKEN_TYPE_ACCESS)
        user_id = uuid.UUID(payload["sub"])
        family_id = uuid.UUID(payload["sid"]) if payload.get("sid") else None
    except (TokenError, ValueError, KeyError) as exc:
        raise unauthorized(str(exc) if isinstance(exc, TokenError) else "Invalid token") from exc

    user = await db.get(User, user_id)
    if user is None:
        raise unauthorized("Invalid token")
    # Access tokens stop working as soon as their device session is revoked
    # (logout, remote revoke, reuse detection, password reset).
    if family_id is not None and not await family_is_active(db, user.id, family_id):
        raise unauthorized("Session has been revoked")
    return AuthContext(user=user, family_id=family_id)


async def get_current_user(ctx: AuthContext = Depends(get_auth_context)) -> User:
    return ctx.user
