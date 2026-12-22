"""Request and response models for the auth API."""

import uuid
from datetime import datetime

from email_validator import EmailNotValidError, validate_email
from pydantic import AfterValidator, BaseModel, Field
from typing import Annotated

from app.core.security import PASSWORD_MAX_LENGTH

SPECIAL_USE_TLDS = {"local", "localhost", "test", "invalid", "internal", "lan", "home", "arpa"}


def _validate_email(value: str) -> str:
    """Validate syntax and normalize. Special-use domains (.local etc.) are allowed for self-hosted use."""
    if not isinstance(value, str):
        raise ValueError("email must be a string")
    try:
        result = validate_email(value.strip(), check_deliverability=False, test_environment=True)
    except EmailNotValidError as exc:
        # Self-hosted installs often use names like *.local; accept them if the syntax is
        # otherwise valid (checked by validating against a normal domain).
        candidate = value.strip().lower()
        local, sep, domain = candidate.rpartition("@")
        if sep and domain.split(".")[-1] in SPECIAL_USE_TLDS:
            try:
                checked = validate_email(f"{local}@example.com", check_deliverability=False)
            except EmailNotValidError:
                raise ValueError(f"value is not a valid email address: {exc}") from exc
            if len(candidate) <= 320 and all(part for part in domain.split(".")):
                return f"{checked.normalized.lower().rpartition('@')[0]}@{domain}"
        raise ValueError(f"value is not a valid email address: {exc}") from exc
    return result.normalized.lower()


EmailAddress = Annotated[str, AfterValidator(_validate_email)]



class _EmailMixin(BaseModel):
    email: EmailAddress


class RegisterRequest(_EmailMixin):
    password: str = Field(min_length=1, max_length=PASSWORD_MAX_LENGTH)
    display_name: str | None = Field(default=None, max_length=120)
    device_label: str | None = Field(default=None, max_length=120)


class LoginRequest(_EmailMixin):
    password: str = Field(min_length=1, max_length=PASSWORD_MAX_LENGTH)
    device_label: str | None = Field(default=None, max_length=120)


class MfaVerifyRequest(BaseModel):
    mfa_token: str
    code: str = Field(min_length=1, max_length=32)
    device_label: str | None = Field(default=None, max_length=120)


class RefreshRequest(BaseModel):
    refresh_token: str = Field(min_length=1, max_length=256)


class LogoutRequest(BaseModel):
    refresh_token: str | None = Field(default=None, max_length=256)


class PasswordResetRequest(_EmailMixin):
    pass


class PasswordResetConfirm(BaseModel):
    token: str = Field(min_length=1, max_length=256)
    new_password: str = Field(min_length=1, max_length=PASSWORD_MAX_LENGTH)


class TotpSetupRequest(BaseModel):
    label: str = Field(default="Authenticator", min_length=1, max_length=100)


class TotpEnableRequest(BaseModel):
    code: str = Field(min_length=6, max_length=8)
    device_id: uuid.UUID | None = None


class TotpRegenerateRecoveryRequest(BaseModel):
    password: str = Field(min_length=1, max_length=PASSWORD_MAX_LENGTH)
    code: str = Field(min_length=6, max_length=8)


class TotpRemoveDeviceRequest(BaseModel):
    password: str = Field(min_length=1, max_length=PASSWORD_MAX_LENGTH)


class TotpDisableRequest(BaseModel):
    password: str = Field(min_length=1, max_length=PASSWORD_MAX_LENGTH)
    code: str = Field(min_length=1, max_length=32)


class UserOut(BaseModel):
    id: uuid.UUID
    email: str
    display_name: str | None = None
    totp_enabled: bool
    created_at: datetime


class TokenResponse(BaseModel):
    access_token: str
    refresh_token: str
    token_type: str = "bearer"
    expires_in: int
    session_id: uuid.UUID
    user: UserOut


class MfaRequiredResponse(BaseModel):
    mfa_required: bool = True
    mfa_token: str
    expires_in: int


class SessionOut(BaseModel):
    family_id: uuid.UUID
    device_label: str | None
    user_agent: str | None
    created_at: datetime
    last_used_at: datetime
    expires_at: datetime
    current: bool = False


class TotpDeviceOut(BaseModel):
    id: uuid.UUID
    label: str
    created_at: datetime
    last_used_at: datetime | None = None


class TotpDevicesResponse(BaseModel):
    totp_enabled: bool
    recovery_codes_remaining: int
    devices: list[TotpDeviceOut]


class TotpSetupResponse(BaseModel):
    device_id: uuid.UUID
    label: str
    secret: str
    otpauth_uri: str


class TotpEnableResponse(BaseModel):
    totp_enabled: bool = True
    device_id: uuid.UUID
    label: str
    recovery_codes: list[str]
    recovery_codes_remaining: int


class TotpRegenerateRecoveryResponse(BaseModel):
    recovery_codes: list[str]
    recovery_codes_remaining: int


class MessageResponse(BaseModel):
    detail: str
