"""Password hashing, JWT helpers (with zero-downtime key rotation), opaque tokens, and MultiFernet TOTP encryption."""

import base64
import hashlib
import hmac
import logging
import secrets
import uuid
from datetime import datetime, timedelta, timezone

import jwt
from argon2 import PasswordHasher
from argon2.exceptions import InvalidHashError, VerificationError, VerifyMismatchError
from cryptography.fernet import Fernet, InvalidToken, MultiFernet

from app.core.config import get_settings

logger = logging.getLogger("tallyzero.security")

PASSWORD_MIN_LENGTH = 8
PASSWORD_MAX_LENGTH = 128

_hasher = PasswordHasher()  # argon2-cffi defaults to Argon2id

TOKEN_TYPE_ACCESS = "access"
TOKEN_TYPE_MFA = "mfa_challenge"


# ---------------------------------------------------------------- passwords
def validate_password_strength(password: str) -> list[str]:
    problems: list[str] = []
    if len(password) < PASSWORD_MIN_LENGTH:
        problems.append(f"Password must be at least {PASSWORD_MIN_LENGTH} characters long")
    if len(password) > PASSWORD_MAX_LENGTH:
        problems.append(f"Password must be at most {PASSWORD_MAX_LENGTH} characters long")
    return problems


def hash_password(password: str) -> str:
    return _hasher.hash(password)


def verify_password(password_hash: str, password: str) -> bool:
    try:
        return _hasher.verify(password_hash, password)
    except (VerifyMismatchError, VerificationError, InvalidHashError):
        return False


def password_needs_rehash(password_hash: str) -> bool:
    try:
        return _hasher.check_needs_rehash(password_hash)
    except InvalidHashError:
        return True


# A throwaway hash used to equalize timing when the email is unknown.
_DUMMY_HASH = _hasher.hash(secrets.token_urlsafe(16))


def dummy_verify(password: str) -> None:
    verify_password(_DUMMY_HASH, password)


# ---------------------------------------------------------------- opaque tokens
def generate_opaque_token(nbytes: int = 48) -> str:
    return secrets.token_urlsafe(nbytes)


def hash_token(token: str) -> str:
    """SHA-256 hex digest; only hashes of refresh/reset tokens are stored."""
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def generate_recovery_codes(count: int = 10) -> list[str]:
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # no ambiguous 0/O/1/I
    codes = []
    for _ in range(count):
        raw = "".join(secrets.choice(alphabet) for _ in range(10))
        codes.append(f"{raw[:5]}-{raw[5:]}")
    return codes


def normalize_recovery_code(code: str) -> str:
    return "".join(ch for ch in code.upper() if ch.isalnum())


def hash_recovery_code(code: str) -> str:
    return hash_token(normalize_recovery_code(code))


# ---------------------------------------------------------------- JWT
def _now() -> datetime:
    return datetime.now(timezone.utc)


def create_jwt(subject: uuid.UUID | str, token_type: str, ttl: timedelta, **claims) -> tuple[str, int]:
    now = _now()
    payload = {
        "sub": str(subject),
        "jti": uuid.uuid4().hex,
        "iat": int(now.timestamp()),
        "exp": int((now + ttl).timestamp()),
        "type": token_type,
        **claims,
    }
    token = jwt.encode(payload, get_settings().secret_key, algorithm="HS256")
    return token, int(ttl.total_seconds())


def create_access_token(user_id: uuid.UUID, family_id: uuid.UUID) -> tuple[str, int]:
    ttl = timedelta(minutes=get_settings().access_token_minutes)
    return create_jwt(user_id, TOKEN_TYPE_ACCESS, ttl, sid=str(family_id))


def create_mfa_token(user_id: uuid.UUID) -> tuple[str, int]:
    ttl = timedelta(minutes=get_settings().mfa_challenge_minutes)
    return create_jwt(user_id, TOKEN_TYPE_MFA, ttl)


class TokenError(Exception):
    pass


def decode_jwt(token: str, expected_type: str) -> dict:
    """Decode a JWT signed by SECRET_KEY or (during rotation) PREVIOUS_SECRET_KEY."""
    settings = get_settings()
    keys = [settings.secret_key]
    prev = settings.previous_secret_key.strip()
    if prev and prev != settings.secret_key:
        keys.append(prev)

    last_err: Exception | None = None
    payload: dict | None = None
    for key in keys:
        try:
            payload = jwt.decode(
                token,
                key,
                algorithms=["HS256"],
                options={"require": ["sub", "exp", "iat", "type"]},
            )
            break
        except jwt.ExpiredSignatureError as exc:
            raise TokenError("Token has expired") from exc
        except jwt.InvalidTokenError as exc:
            last_err = exc
            continue

    if payload is None:
        raise TokenError("Invalid token") from last_err
    if payload.get("type") != expected_type:
        raise TokenError("Invalid token type")
    return payload


# ---------------------------------------------------------------- TOTP secret encryption (MultiFernet)
_fernet_cache: tuple[tuple[str, str], MultiFernet] | None = None


def _single_fernet(raw_key: str) -> Fernet:
    try:
        return Fernet(raw_key.encode())
    except (ValueError, TypeError):
        # Not a Fernet key: derive a 32-byte urlsafe key from the provided passphrase.
        return Fernet(base64.urlsafe_b64encode(hashlib.sha256(raw_key.encode()).digest()))


def _build_multi_fernet(settings) -> MultiFernet:
    raw = settings.totp_encryption_key.strip()
    parts = [p.strip() for p in raw.split(",") if p.strip() and not p.strip().startswith("CHANGE_ME")]
    if parts:
        return MultiFernet([_single_fernet(p) for p in parts])
    if settings.is_production:
        raise RuntimeError("TOTP_ENCRYPTION_KEY must be set in production.")
    derived = hmac.new(settings.secret_key.encode(), b"tallyzero-totp-encryption", hashlib.sha256).digest()
    return MultiFernet([Fernet(base64.urlsafe_b64encode(derived))])


def get_fernet() -> MultiFernet:
    global _fernet_cache
    settings = get_settings()
    cache_key = (settings.totp_encryption_key, settings.secret_key)
    if _fernet_cache is None or _fernet_cache[0] != cache_key:
        _fernet_cache = (cache_key, _build_multi_fernet(settings))
    return _fernet_cache[1]


def encrypt_totp_secret(secret: str) -> str:
    return get_fernet().encrypt(secret.encode()).decode()


def decrypt_totp_secret(token: str) -> str:
    try:
        return get_fernet().decrypt(token.encode()).decode()
    except InvalidToken as exc:
        raise TokenError("Stored TOTP secret cannot be decrypted") from exc


def rotate_totp_secret(token: str) -> str:
    """Re-encrypt an existing TOTP secret ciphertext under the primary (first) Fernet key."""
    try:
        return get_fernet().rotate(token.encode()).decode()
    except InvalidToken as exc:
        raise TokenError("Stored TOTP secret cannot be decrypted for rotation") from exc
