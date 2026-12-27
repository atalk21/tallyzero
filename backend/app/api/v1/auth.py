"""Authentication, device sessions, password reset and TOTP two-factor routes."""

import uuid
from datetime import datetime, timedelta, timezone

import pyotp
from fastapi import APIRouter, Depends, Request, Response, status
from sqlalchemy import delete, func, select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession

from app.api.deps import AuthContext, bearer_scheme, get_auth_context, get_current_user
from app.core.config import get_settings
from app.core.database import get_db
from app.core.mailer import deliver_password_reset
from app.core.problems import ProblemException, unauthorized
from app.core.ratelimit import (
    limit_2fa,
    limit_default,
    limit_login,
    limit_password_reset,
    limit_refresh,
    limit_register,
    limiter,
)
from app.core.security import (
    TOKEN_TYPE_MFA,
    TokenError,
    create_access_token,
    create_mfa_token,
    decode_jwt,
    decrypt_totp_secret,
    dummy_verify,
    encrypt_totp_secret,
    generate_opaque_token,
    generate_recovery_codes,
    hash_password,
    hash_recovery_code,
    hash_token,
    password_needs_rehash,
    validate_password_strength,
    verify_password,
)
from app.models import PasswordResetToken, RefreshToken, TotpRecoveryCode, User, UserTotpDevice
from app.schemas.auth import (
    LoginRequest,
    LogoutRequest,
    MessageResponse,
    MfaRequiredResponse,
    MfaVerifyRequest,
    PasswordResetConfirm,
    PasswordResetRequest,
    RefreshRequest,
    RegisterRequest,
    SessionOut,
    TokenResponse,
    TotpDeviceOut,
    TotpDevicesResponse,
    TotpDisableRequest,
    TotpEnableRequest,
    TotpEnableResponse,
    TotpRegenerateRecoveryRequest,
    TotpRegenerateRecoveryResponse,
    TotpRemoveDeviceRequest,
    TotpSetupRequest,
    TotpSetupResponse,
    UserOut,
)

router = APIRouter(prefix="/auth", tags=["auth"])

TOTP_ISSUER = "TallyZero"


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def _user_out(user: User) -> UserOut:
    return UserOut(
        id=user.id,
        email=user.email,
        display_name=user.display_name,
        totp_enabled=user.totp_enabled,
        created_at=user.created_at,
    )


def _check_password_strength(password: str) -> None:
    problems = validate_password_strength(password)
    if problems:
        raise ProblemException(422, "; ".join(problems), title="Weak Password")


def _device_label(request: Request, label: str | None) -> str | None:
    if label and label.strip():
        return label.strip()[:120]
    ua = request.headers.get("user-agent")
    return ua[:120] if ua else None


async def _start_session(
    db: AsyncSession, request: Request, user: User, device_label: str | None
) -> TokenResponse:
    """Create a new device session (refresh-token family) and issue tokens."""
    now = utcnow()
    raw = generate_opaque_token()
    family_id = uuid.uuid4()
    db.add(
        RefreshToken(
            user_id=user.id,
            family_id=family_id,
            token_hash=hash_token(raw),
            device_label=_device_label(request, device_label),
            user_agent=(request.headers.get("user-agent") or None) and request.headers["user-agent"][:400],
            created_at=now,
            last_used_at=now,
            expires_at=now + timedelta(days=get_settings().refresh_token_days),
        )
    )
    await db.flush()
    access, expires_in = create_access_token(user.id, family_id)
    return TokenResponse(
        access_token=access,
        refresh_token=raw,
        expires_in=expires_in,
        session_id=family_id,
        user=_user_out(user),
    )


async def _revoke_family(db: AsyncSession, user_id: uuid.UUID, family_id: uuid.UUID) -> int:
    result = await db.execute(
        update(RefreshToken)
        .where(
            RefreshToken.user_id == user_id,
            RefreshToken.family_id == family_id,
            RefreshToken.revoked_at.is_(None),
        )
        .values(revoked_at=utcnow())
    )
    return result.rowcount or 0


async def _revoke_all(db: AsyncSession, user_id: uuid.UUID) -> None:
    await db.execute(
        update(RefreshToken)
        .where(RefreshToken.user_id == user_id, RefreshToken.revoked_at.is_(None))
        .values(revoked_at=utcnow())
    )


# ------------------------------------------------------------------ TOTP helpers
def _totp_ok(secret: str, code: str) -> bool:
    code = code.strip().replace(" ", "")
    if not (code.isdigit() and len(code) == 6):
        return False
    return pyotp.TOTP(secret).verify(code, valid_window=1)


async def _consume_recovery_code(db: AsyncSession, user_id: uuid.UUID, code: str) -> bool:
    row = (
        await db.execute(
            select(TotpRecoveryCode)
            .where(
                TotpRecoveryCode.user_id == user_id,
                TotpRecoveryCode.code_hash == hash_recovery_code(code),
                TotpRecoveryCode.used_at.is_(None),
            )
            .with_for_update()
        )
    ).scalar_one_or_none()
    if row is None:
        return False
    row.used_at = utcnow()
    return True


async def _verify_totp_code_only(db: AsyncSession, user: User, code: str) -> bool:
    """Verify a 6-digit TOTP code against all verified authenticators for this user."""
    devices = (
        await db.execute(
            select(UserTotpDevice)
            .where(UserTotpDevice.user_id == user.id, UserTotpDevice.is_verified.is_(True))
            .order_by(UserTotpDevice.created_at.asc())
        )
    ).scalars().all()
    now = utcnow()
    for dev in devices:
        if _totp_ok(decrypt_totp_secret(dev.secret_enc), code):
            dev.last_used_at = now
            return True
    # Legacy fallback if a pre-migration row somehow still exists on users.totp_secret_enc
    if not devices and user.totp_secret_enc:
        if _totp_ok(decrypt_totp_secret(user.totp_secret_enc), code):
            return True
    return False


async def _verify_second_factor(db: AsyncSession, user: User, code: str) -> bool:
    if await _verify_totp_code_only(db, user, code):
        return True
    return await _consume_recovery_code(db, user.id, code)


async def _count_unused_recovery_codes(db: AsyncSession, user_id: uuid.UUID) -> int:
    return int(
        await db.scalar(
            select(func.count())
            .select_from(TotpRecoveryCode)
            .where(TotpRecoveryCode.user_id == user_id, TotpRecoveryCode.used_at.is_(None))
        )
        or 0
    )


# ------------------------------------------------------------------ registration & login
@router.post("/register", response_model=TokenResponse, status_code=status.HTTP_201_CREATED)
@limiter.limit(limit_register)
async def register(request: Request, body: RegisterRequest, db: AsyncSession = Depends(get_db)) -> TokenResponse:
    if not get_settings().allow_registration:
        raise ProblemException(403, "Registration is disabled on this server.")
    _check_password_strength(body.password)
    existing = await db.scalar(select(User.id).where(User.email == body.email))
    if existing is not None:
        raise ProblemException(409, "An account with this email already exists")
    user = User(email=body.email, password_hash=hash_password(body.password), display_name=body.display_name)
    db.add(user)
    try:
        await db.flush()
    except IntegrityError as exc:
        await db.rollback()
        raise ProblemException(409, "An account with this email already exists") from exc
    await db.refresh(user)
    tokens = await _start_session(db, request, user, body.device_label)
    await db.commit()
    return tokens


@router.post(
    "/login",
    responses={200: {"model": TokenResponse | MfaRequiredResponse}},
)
@limiter.limit(limit_login)
async def login(request: Request, body: LoginRequest, db: AsyncSession = Depends(get_db)):
    user = (await db.execute(select(User).where(User.email == body.email))).scalar_one_or_none()
    if user is None:
        dummy_verify(body.password)
        raise unauthorized("Invalid email or password")
    if not verify_password(user.password_hash, body.password):
        raise unauthorized("Invalid email or password")
    if password_needs_rehash(user.password_hash):
        user.password_hash = hash_password(body.password)

    if user.totp_enabled:
        mfa_token, expires_in = create_mfa_token(user.id)
        await db.commit()
        return MfaRequiredResponse(mfa_token=mfa_token, expires_in=expires_in)

    tokens = await _start_session(db, request, user, body.device_label)
    await db.commit()
    return tokens


@router.post("/2fa/verify", response_model=TokenResponse)
@limiter.limit(limit_2fa)
async def verify_mfa(request: Request, body: MfaVerifyRequest, db: AsyncSession = Depends(get_db)) -> TokenResponse:
    try:
        payload = decode_jwt(body.mfa_token, TOKEN_TYPE_MFA)
        user_id = uuid.UUID(payload["sub"])
    except (TokenError, ValueError) as exc:
        raise unauthorized("Invalid or expired MFA token") from exc
    user = await db.get(User, user_id)
    if user is None or not user.totp_enabled:
        raise unauthorized("Invalid or expired MFA token")
    if not await _verify_second_factor(db, user, body.code):
        await db.commit()  # persist nothing sensitive; keeps lock release simple
        raise unauthorized("Invalid verification code")
    tokens = await _start_session(db, request, user, body.device_label)
    await db.commit()
    return tokens


# ------------------------------------------------------------------ refresh / logout
@router.post("/refresh", response_model=TokenResponse)
@limiter.limit(limit_refresh)
async def refresh(request: Request, body: RefreshRequest, db: AsyncSession = Depends(get_db)) -> TokenResponse:
    now = utcnow()
    row = (
        await db.execute(
            select(RefreshToken).where(RefreshToken.token_hash == hash_token(body.refresh_token)).with_for_update()
        )
    ).scalar_one_or_none()
    if row is None:
        raise unauthorized("Invalid refresh token")

    if row.revoked_at is not None:
        if row.replaced_by_id is not None:
            # A rotated token was replayed: treat this device session as compromised,
            # but leave the account's other device sessions untouched.
            await _revoke_family(db, row.user_id, row.family_id)
            await db.commit()
            raise unauthorized("Refresh token reuse detected; this device session was revoked")
        raise unauthorized("Refresh token has been revoked")

    if row.expires_at <= now:
        raise unauthorized("Refresh token has expired")

    user = await db.get(User, row.user_id)
    if user is None:
        raise unauthorized("Invalid refresh token")

    raw = generate_opaque_token()
    new = RefreshToken(
        user_id=row.user_id,
        family_id=row.family_id,
        token_hash=hash_token(raw),
        device_label=row.device_label,
        user_agent=row.user_agent,
        created_at=now,
        last_used_at=now,
        expires_at=now + timedelta(days=get_settings().refresh_token_days),
    )
    db.add(new)
    await db.flush()
    row.revoked_at = now
    row.replaced_by_id = new.id
    row.last_used_at = now
    access, expires_in = create_access_token(user.id, row.family_id)
    await db.commit()
    return TokenResponse(
        access_token=access,
        refresh_token=raw,
        expires_in=expires_in,
        session_id=row.family_id,
        user=_user_out(user),
    )


async def _optional_auth(request: Request, db: AsyncSession) -> AuthContext | None:
    header = request.headers.get("authorization")
    if not header:
        return None
    creds = await bearer_scheme(request)
    try:
        return await get_auth_context(credentials=creds, db=db)
    except ProblemException:
        return None


@router.post("/logout", status_code=status.HTTP_204_NO_CONTENT)
@limiter.limit(limit_default)
async def logout(
    request: Request,
    body: LogoutRequest | None = None,
    db: AsyncSession = Depends(get_db),
) -> Response:
    """Revoke only the current device's session (token family)."""
    target: tuple[uuid.UUID, uuid.UUID] | None = None
    if body and body.refresh_token:
        row = (
            await db.execute(select(RefreshToken).where(RefreshToken.token_hash == hash_token(body.refresh_token)))
        ).scalar_one_or_none()
        if row is not None:
            target = (row.user_id, row.family_id)
    if target is None:
        ctx = await _optional_auth(request, db)
        if ctx is not None and ctx.family_id is not None:
            target = (ctx.user.id, ctx.family_id)
    if target is None and not (body and body.refresh_token):
        raise unauthorized("Provide a refresh token or a bearer access token")
    if target is not None:
        await _revoke_family(db, *target)
        await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.post("/logout-all", status_code=status.HTTP_204_NO_CONTENT)
@limiter.limit(limit_default)
async def logout_all(
    request: Request, user: User = Depends(get_current_user), db: AsyncSession = Depends(get_db)
) -> Response:
    await _revoke_all(db, user.id)
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)


# ------------------------------------------------------------------ sessions
@router.get("/sessions", response_model=list[SessionOut])
@limiter.limit(limit_default)
async def list_sessions(
    request: Request, ctx: AuthContext = Depends(get_auth_context), db: AsyncSession = Depends(get_db)
) -> list[SessionOut]:
    now = utcnow()
    active = (
        select(RefreshToken.family_id)
        .where(
            RefreshToken.user_id == ctx.user.id,
            RefreshToken.revoked_at.is_(None),
            RefreshToken.expires_at > now,
        )
        .distinct()
        .subquery()
    )
    rows = (
        await db.execute(
            select(
                RefreshToken.family_id,
                func.min(RefreshToken.created_at).label("created_at"),
                func.max(RefreshToken.last_used_at).label("last_used_at"),
                func.max(RefreshToken.expires_at).label("expires_at"),
            )
            .where(RefreshToken.user_id == ctx.user.id, RefreshToken.family_id.in_(select(active.c.family_id)))
            .group_by(RefreshToken.family_id)
            .order_by(func.max(RefreshToken.last_used_at).desc())
        )
    ).all()
    # Device label / UA from the newest token in each family.
    newest = (
        await db.execute(
            select(RefreshToken)
            .where(RefreshToken.user_id == ctx.user.id, RefreshToken.family_id.in_(select(active.c.family_id)))
            .order_by(RefreshToken.created_at.desc())
        )
    ).scalars()
    meta: dict[uuid.UUID, RefreshToken] = {}
    for t in newest:
        meta.setdefault(t.family_id, t)
    return [
        SessionOut(
            family_id=r.family_id,
            device_label=meta[r.family_id].device_label if r.family_id in meta else None,
            user_agent=meta[r.family_id].user_agent if r.family_id in meta else None,
            created_at=r.created_at,
            last_used_at=r.last_used_at,
            expires_at=r.expires_at,
            current=r.family_id == ctx.family_id,
        )
        for r in rows
    ]


@router.delete("/sessions/{family_id}", status_code=status.HTTP_204_NO_CONTENT)
@limiter.limit(limit_default)
async def revoke_session(
    request: Request,
    family_id: uuid.UUID,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> Response:
    exists = await db.scalar(
        select(func.count())
        .select_from(RefreshToken)
        .where(RefreshToken.user_id == user.id, RefreshToken.family_id == family_id)
    )
    if not exists:
        raise ProblemException(404, "Session not found")
    await _revoke_family(db, user.id, family_id)
    await db.commit()
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.get("/me", response_model=UserOut)
@limiter.limit(limit_default)
async def me(request: Request, user: User = Depends(get_current_user)) -> UserOut:
    return _user_out(user)


# ------------------------------------------------------------------ password reset
@router.post("/password-reset/request", response_model=MessageResponse, status_code=status.HTTP_202_ACCEPTED)
@limiter.limit(limit_password_reset)
async def password_reset_request(
    request: Request, body: PasswordResetRequest, db: AsyncSession = Depends(get_db)
) -> MessageResponse:
    user = (await db.execute(select(User).where(User.email == body.email))).scalar_one_or_none()
    if user is not None:
        raw = generate_opaque_token(32)
        db.add(
            PasswordResetToken(
                user_id=user.id,
                token_hash=hash_token(raw),
                expires_at=utcnow() + timedelta(minutes=get_settings().password_reset_minutes),
            )
        )
        await db.commit()
        await deliver_password_reset(user.email, raw)
    return MessageResponse(detail="If an account exists for this email, password reset instructions were sent.")


@router.post("/password-reset/confirm", response_model=MessageResponse)
@limiter.limit(limit_password_reset)
async def password_reset_confirm(
    request: Request, body: PasswordResetConfirm, db: AsyncSession = Depends(get_db)
) -> MessageResponse:
    _check_password_strength(body.new_password)
    row = (
        await db.execute(
            select(PasswordResetToken)
            .where(PasswordResetToken.token_hash == hash_token(body.token))
            .with_for_update()
        )
    ).scalar_one_or_none()
    now = utcnow()
    if row is None or row.used_at is not None or row.expires_at <= now:
        raise ProblemException(400, "Invalid or expired password reset token")
    user = await db.get(User, row.user_id)
    if user is None:
        raise ProblemException(400, "Invalid or expired password reset token")
    user.password_hash = hash_password(body.new_password)
    row.used_at = now
    # Invalidate any other outstanding reset tokens and sign out every device.
    await db.execute(
        update(PasswordResetToken)
        .where(PasswordResetToken.user_id == user.id, PasswordResetToken.used_at.is_(None))
        .values(used_at=now)
    )
    await _revoke_all(db, user.id)
    await db.commit()
    return MessageResponse(detail="Password updated. Please sign in again.")


# ------------------------------------------------------------------ TOTP 2FA management
@router.get("/2fa/devices", response_model=TotpDevicesResponse)
async def list_totp_devices(
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> TotpDevicesResponse:
    devices = (
        await db.execute(
            select(UserTotpDevice)
            .where(UserTotpDevice.user_id == user.id, UserTotpDevice.is_verified.is_(True))
            .order_by(UserTotpDevice.created_at.asc())
        )
    ).scalars().all()
    remaining = await _count_unused_recovery_codes(db, user.id)
    return TotpDevicesResponse(
        totp_enabled=user.totp_enabled,
        recovery_codes_remaining=remaining,
        devices=[
            TotpDeviceOut(
                id=d.id,
                label=d.label,
                created_at=d.created_at,
                last_used_at=d.last_used_at,
            )
            for d in devices
        ],
    )


@router.post("/2fa/setup", response_model=TotpSetupResponse)
@limiter.limit(limit_2fa)
async def totp_setup(
    request: Request,
    body: TotpSetupRequest | None = None,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> TotpSetupResponse:
    label = (body.label.strip() if body and body.label.strip() else "Authenticator")[:100]
    secret = pyotp.random_base32()
    device = UserTotpDevice(
        user_id=user.id,
        label=label,
        secret_enc=encrypt_totp_secret(secret),
        is_verified=False,
    )
    db.add(device)
    await db.flush()
    await db.refresh(device)
    await db.commit()
    account_name = f"{user.email} - {label}" if label != "Authenticator" else user.email
    uri = pyotp.TOTP(secret).provisioning_uri(name=account_name, issuer_name=TOTP_ISSUER)
    return TotpSetupResponse(device_id=device.id, label=device.label, secret=secret, otpauth_uri=uri)


@router.post("/2fa/enable", response_model=TotpEnableResponse)
@limiter.limit(limit_2fa)
async def totp_enable(
    request: Request,
    body: TotpEnableRequest,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> TotpEnableResponse:
    if body.device_id is not None:
        device = (
            await db.execute(
                select(UserTotpDevice).where(
                    UserTotpDevice.id == body.device_id,
                    UserTotpDevice.user_id == user.id,
                    UserTotpDevice.is_verified.is_(False),
                )
            )
        ).scalar_one_or_none()
        if device is None:
            raise ProblemException(404, "Pending authenticator setup not found")
    else:
        device = (
            await db.execute(
                select(UserTotpDevice)
                .where(UserTotpDevice.user_id == user.id, UserTotpDevice.is_verified.is_(False))
                .order_by(UserTotpDevice.created_at.desc())
                .limit(1)
            )
        ).scalar_one_or_none()
        if device is None:
            raise ProblemException(400, "Call 2fa/setup first")

    if not _totp_ok(decrypt_totp_secret(device.secret_enc), body.code):
        raise ProblemException(400, "Invalid verification code")

    now = utcnow()
    device.is_verified = True
    device.last_used_at = now
    user.totp_enabled = True

    existing_unused = await _count_unused_recovery_codes(db, user.id)
    new_codes: list[str] = []
    if existing_unused == 0:
        new_codes = generate_recovery_codes(10)
        for c in new_codes:
            db.add(TotpRecoveryCode(user_id=user.id, code_hash=hash_recovery_code(c)))
        remaining = len(new_codes)
    else:
        remaining = existing_unused

    await db.commit()
    return TotpEnableResponse(
        totp_enabled=True,
        device_id=device.id,
        label=device.label,
        recovery_codes=new_codes,
        recovery_codes_remaining=remaining,
    )


@router.post("/2fa/recovery-codes/regenerate", response_model=TotpRegenerateRecoveryResponse)
@limiter.limit(limit_2fa)
async def regenerate_recovery_codes(
    request: Request,
    body: TotpRegenerateRecoveryRequest,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> TotpRegenerateRecoveryResponse:
    if not user.totp_enabled:
        raise ProblemException(400, "Two-factor authentication is not enabled")
    if not verify_password(user.password_hash, body.password):
        raise unauthorized("Invalid password")
    if not await _verify_totp_code_only(db, user, body.code):
        raise unauthorized("Invalid verification code")

    await db.execute(
        update(TotpRecoveryCode)
        .where(TotpRecoveryCode.user_id == user.id, TotpRecoveryCode.used_at.is_(None))
        .values(used_at=utcnow())
    )
    codes = generate_recovery_codes(10)
    for c in codes:
        db.add(TotpRecoveryCode(user_id=user.id, code_hash=hash_recovery_code(c)))
    await db.commit()
    return TotpRegenerateRecoveryResponse(recovery_codes=codes, recovery_codes_remaining=len(codes))


@router.post("/2fa/devices/{device_id}/remove", response_model=MessageResponse)
@limiter.limit(limit_2fa)
async def remove_totp_device(
    request: Request,
    device_id: uuid.UUID,
    body: TotpRemoveDeviceRequest,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> MessageResponse:
    if not verify_password(user.password_hash, body.password):
        raise unauthorized("Invalid password")

    device = (
        await db.execute(
            select(UserTotpDevice).where(
                UserTotpDevice.id == device_id,
                UserTotpDevice.user_id == user.id,
                UserTotpDevice.is_verified.is_(True),
            )
        )
    ).scalar_one_or_none()
    if device is None:
        raise ProblemException(404, "Authenticator not found")

    verified_count = int(
        await db.scalar(
            select(func.count())
            .select_from(UserTotpDevice)
            .where(UserTotpDevice.user_id == user.id, UserTotpDevice.is_verified.is_(True))
        )
        or 0
    )
    if verified_count <= 1:
        raise ProblemException(
            409,
            "Cannot remove the last authenticator; disable two-factor authentication instead",
        )

    await db.delete(device)
    await db.commit()
    return MessageResponse(detail=f"Removed authenticator '{device.label}'")


@router.post("/2fa/disable", response_model=MessageResponse)
@limiter.limit(limit_2fa)
async def totp_disable(
    request: Request,
    body: TotpDisableRequest,
    user: User = Depends(get_current_user),
    db: AsyncSession = Depends(get_db),
) -> MessageResponse:
    if not user.totp_enabled:
        raise ProblemException(400, "Two-factor authentication is not enabled")
    if not verify_password(user.password_hash, body.password):
        raise unauthorized("Invalid password")
    if not await _verify_second_factor(db, user, body.code):
        await db.commit()
        raise unauthorized("Invalid verification code")

    user.totp_enabled = False
    user.totp_secret_enc = None
    await db.execute(delete(UserTotpDevice).where(UserTotpDevice.user_id == user.id))
    await db.execute(
        update(TotpRecoveryCode)
        .where(TotpRecoveryCode.user_id == user.id, TotpRecoveryCode.used_at.is_(None))
        .values(used_at=utcnow())
    )
    await db.commit()
    return MessageResponse(detail="Two-factor authentication disabled")
