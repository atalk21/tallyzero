"""Milestone 2: authentication, multi-device shared-account sessions, 2FA, reset, rate limits, isolation."""

import logging
import re
import uuid
from datetime import datetime, timedelta, timezone

import jwt
import pyotp
import pytest
from sqlalchemy import select, text

from app.core.config import get_settings
from app.core.ratelimit import limiter
from app.core.security import decrypt_totp_secret
from app.models import UserTotpDevice, RefreshToken, User

pytestmark = pytest.mark.asyncio

PW = "CorrectHorse9!"
A = "/api/v1/auth"


def email() -> str:
    return f"user-{uuid.uuid4().hex[:10]}@example.com"


async def register(client, addr: str | None = None, password: str = PW, label: str | None = None):
    addr = addr or email()
    body = {"email": addr, "password": password}
    if label:
        body["device_label"] = label
    r = await client.post(f"{A}/register", json=body)
    return addr, r


async def login(client, addr: str, password: str = PW, label: str | None = None):
    body = {"email": addr, "password": password}
    if label:
        body["device_label"] = label
    return await client.post(f"{A}/login", json=body)


def problem(resp, status: int) -> dict:
    assert resp.status_code == status, (resp.status_code, resp.body)
    assert resp.headers.get("content-type", "").startswith("application/problem+json"), resp.headers
    data = resp.json()
    assert data["status"] == status
    return data


# ================================================================ register
async def test_register_returns_user_and_tokens(client, clean_tables):
    addr, r = await register(client, "  MiXeD@Example.COM ", label="Desktop Web")
    assert r.status_code == 201, r.body
    data = r.json()
    assert data["user"]["email"] == "mixed@example.com"
    assert data["token_type"] == "bearer"
    assert data["expires_in"] == get_settings().access_token_minutes * 60
    assert data["access_token"] and data["refresh_token"] and data["session_id"]
    claims = jwt.decode(data["access_token"], get_settings().secret_key, algorithms=["HS256"])
    assert claims["type"] == "access" and claims["sid"] == data["session_id"]
    assert {"sub", "jti", "iat", "exp"} <= set(claims)


async def test_register_duplicate_email_conflict(client, clean_tables):
    addr, r = await register(client)
    assert r.status_code == 201
    _, dup = await register(client, addr.upper())
    problem(dup, 409)


async def test_register_weak_password_rejected(client, clean_tables):
    _, r = await register(client, password="short")
    problem(r, 422)


async def test_register_invalid_email_rejected(client, clean_tables):
    r = await client.post(f"{A}/register", json={"email": "not-an-email", "password": PW})
    problem(r, 422)


async def test_password_stored_as_argon2id_and_refresh_token_hashed(client, session, clean_tables):
    _, r = await register(client)
    data = r.json()
    user = (await session.execute(select(User))).scalar_one()
    assert user.password_hash.startswith("$argon2id$")
    tokens = (await session.execute(select(RefreshToken))).scalars().all()
    assert len(tokens) == 1
    assert tokens[0].token_hash != data["refresh_token"]
    assert re.fullmatch(r"[0-9a-f]{64}", tokens[0].token_hash)


# ================================================================ login & /me
async def test_login_success_and_me(client, clean_tables):
    addr, _ = await register(client)
    r = await login(client, addr.upper(), label="Alex's Phone")
    assert r.status_code == 200, r.body
    data = r.json()
    me = await client.get(f"{A}/me", token=data["access_token"])
    assert me.status_code == 200
    assert me.json()["email"] == addr
    assert me.json()["totp_enabled"] is False
    sessions = (await client.get(f"{A}/sessions", token=data["access_token"])).json()
    assert any(s["device_label"] == "Alex's Phone" for s in sessions)


async def test_login_falls_back_to_user_agent_label(client, clean_tables):
    addr, _ = await register(client)
    r = await login(client, addr)
    sessions = (await client.get(f"{A}/sessions", token=r.json()["access_token"])).json()
    assert all(s["device_label"] == "tallyzero-tests" for s in sessions)


async def test_login_invalid_password_and_unknown_email(client, clean_tables):
    addr, _ = await register(client)
    problem(await login(client, addr, "wrong-password"), 401)
    problem(await login(client, "nobody@example.com"), 401)


async def test_me_requires_valid_access_token(client, clean_tables):
    _, r = await register(client)
    access = r.json()["access_token"]
    problem(await client.get(f"{A}/me"), 401)
    problem(await client.get(f"{A}/me", token="garbage.token.value"), 401)

    s = get_settings()
    now = datetime.now(timezone.utc)
    sub = r.json()["user"]["id"]
    expired = jwt.encode(
        {"sub": sub, "jti": "x", "iat": int((now - timedelta(hours=2)).timestamp()),
         "exp": int((now - timedelta(hours=1)).timestamp()), "type": "access", "sid": r.json()["session_id"]},
        s.secret_key, algorithm="HS256")
    problem(await client.get(f"{A}/me", token=expired), 401)

    wrong_key = jwt.encode(
        {"sub": sub, "jti": "x", "iat": int(now.timestamp()), "exp": int((now + timedelta(minutes=5)).timestamp()),
         "type": "access", "sid": r.json()["session_id"]},
        "some-other-secret", algorithm="HS256")
    problem(await client.get(f"{A}/me", token=wrong_key), 401)

    mfa_like = jwt.encode(
        {"sub": sub, "jti": "x", "iat": int(now.timestamp()), "exp": int((now + timedelta(minutes=5)).timestamp()),
         "type": "mfa_challenge"},
        s.secret_key, algorithm="HS256")
    problem(await client.get(f"{A}/me", token=mfa_like), 401)

    assert (await client.get(f"{A}/me", token=access)).status_code == 200


# ================================================================ multi-device shared account
async def three_devices(client):
    addr, reg = await register(client, label="Desktop Web")
    desktop = reg.json()
    alex = (await login(client, addr, label="Alex's Phone")).json()
    wife = (await login(client, addr, label="Wife's Phone")).json()
    return addr, {"Desktop Web": desktop, "Alex's Phone": alex, "Wife's Phone": wife}


async def active_labels(client, token) -> set[str]:
    r = await client.get(f"{A}/sessions", token=token)
    assert r.status_code == 200, r.body
    return {s["device_label"] for s in r.json()}


async def test_shared_account_three_devices_listed(client, clean_tables):
    _, d = await three_devices(client)
    sessions = (await client.get(f"{A}/sessions", token=d["Wife's Phone"]["access_token"])).json()
    assert {s["device_label"] for s in sessions} == {"Alex's Phone", "Wife's Phone", "Desktop Web"}
    assert len({s["family_id"] for s in sessions}) == 3
    current = [s for s in sessions if s["current"]]
    assert len(current) == 1 and current[0]["device_label"] == "Wife's Phone"
    assert all(s["user_agent"] == "tallyzero-tests" for s in sessions)


async def test_refresh_rotates_within_family_and_old_token_dies(client, session, clean_tables):
    _, d = await three_devices(client)
    a = d["Alex's Phone"]
    r = await client.post(f"{A}/refresh", json={"refresh_token": a["refresh_token"]})
    assert r.status_code == 200, r.body
    new = r.json()
    assert new["refresh_token"] != a["refresh_token"]
    assert new["session_id"] == a["session_id"]
    assert (await client.get(f"{A}/me", token=new["access_token"])).status_code == 200
    # Other devices unaffected by Alex's rotation.
    assert await active_labels(client, d["Wife's Phone"]["access_token"]) == {
        "Alex's Phone", "Wife's Phone", "Desktop Web"}
    rows = (await session.execute(select(RefreshToken).where(
        RefreshToken.family_id == uuid.UUID(a["session_id"])).order_by(RefreshToken.created_at))).scalars().all()
    assert len(rows) == 2
    assert rows[0].revoked_at is not None and rows[0].replaced_by_id == rows[1].id
    assert rows[1].revoked_at is None


async def test_refresh_reuse_revokes_only_that_device_family(client, clean_tables):
    _, d = await three_devices(client)
    a, w, desk = d["Alex's Phone"], d["Wife's Phone"], d["Desktop Web"]
    rotated = (await client.post(f"{A}/refresh", json={"refresh_token": a["refresh_token"]})).json()

    replay = await client.post(f"{A}/refresh", json={"refresh_token": a["refresh_token"]})
    problem(replay, 401)

    # Alex's whole family is revoked: even the successor token and his access token stop working.
    problem(await client.post(f"{A}/refresh", json={"refresh_token": rotated["refresh_token"]}), 401)
    problem(await client.get(f"{A}/me", token=rotated["access_token"]), 401)

    # Wife's phone and desktop keep working, including refresh.
    assert (await client.post(f"{A}/refresh", json={"refresh_token": w["refresh_token"]})).status_code == 200
    assert (await client.post(f"{A}/refresh", json={"refresh_token": desk["refresh_token"]})).status_code == 200
    assert await active_labels(client, w["access_token"]) == {"Wife's Phone", "Desktop Web"}


async def test_refresh_unknown_token_rejected(client, clean_tables):
    problem(await client.post(f"{A}/refresh", json={"refresh_token": "nope"}), 401)


async def test_logout_revokes_only_current_device(client, clean_tables):
    _, d = await three_devices(client)
    a, w = d["Alex's Phone"], d["Wife's Phone"]
    r = await client.post(f"{A}/logout", json={"refresh_token": a["refresh_token"]})
    assert r.status_code == 204
    problem(await client.post(f"{A}/refresh", json={"refresh_token": a["refresh_token"]}), 401)
    problem(await client.get(f"{A}/me", token=a["access_token"]), 401)
    assert await active_labels(client, w["access_token"]) == {"Wife's Phone", "Desktop Web"}
    assert (await client.post(f"{A}/refresh", json={"refresh_token": w["refresh_token"]})).status_code == 200
    # Logging out with an already-revoked token does not trigger reuse detection on others.
    assert (await client.post(f"{A}/logout", json={"refresh_token": a["refresh_token"]})).status_code == 204
    assert await active_labels(client, w["access_token"]) == {"Wife's Phone", "Desktop Web"}


async def test_logout_with_bearer_token_only(client, clean_tables):
    _, d = await three_devices(client)
    r = await client.post(f"{A}/logout", token=d["Desktop Web"]["access_token"])
    assert r.status_code == 204
    assert await active_labels(client, d["Wife's Phone"]["access_token"]) == {"Alex's Phone", "Wife's Phone"}
    problem(await client.post(f"{A}/logout"), 401)


async def test_delete_session_revokes_only_that_device(client, clean_tables):
    _, d = await three_devices(client)
    w = d["Wife's Phone"]
    r = await client.delete(f"{A}/sessions/{d['Desktop Web']['session_id']}", token=w["access_token"])
    assert r.status_code == 204
    assert await active_labels(client, w["access_token"]) == {"Alex's Phone", "Wife's Phone"}
    problem(await client.get(f"{A}/me", token=d["Desktop Web"]["access_token"]), 401)
    problem(await client.delete(f"{A}/sessions/{uuid.uuid4()}", token=w["access_token"]), 404)


async def test_logout_all_revokes_every_device(client, clean_tables):
    _, d = await three_devices(client)
    r = await client.post(f"{A}/logout-all", token=d["Alex's Phone"]["access_token"])
    assert r.status_code == 204
    for dev in d.values():
        problem(await client.post(f"{A}/refresh", json={"refresh_token": dev["refresh_token"]}), 401)
        problem(await client.get(f"{A}/me", token=dev["access_token"]), 401)
    problem(await client.post(f"{A}/logout-all"), 401)


# ================================================================ isolation between accounts
async def test_other_account_cannot_see_or_revoke_sessions(client, clean_tables):
    _, d = await three_devices(client)
    _, rb = await register(client, label="B laptop")
    b = rb.json()

    b_sessions = (await client.get(f"{A}/sessions", token=b["access_token"])).json()
    assert [s["device_label"] for s in b_sessions] == ["B laptop"]

    for dev in d.values():
        problem(await client.delete(f"{A}/sessions/{dev['session_id']}", token=b["access_token"]), 404)

    # User A's sessions are untouched.
    assert await active_labels(client, d["Wife's Phone"]["access_token"]) == {
        "Alex's Phone", "Wife's Phone", "Desktop Web"}
    for dev in d.values():
        assert (await client.get(f"{A}/me", token=dev["access_token"])).status_code == 200

    # B logging out everywhere does not affect A.
    assert (await client.post(f"{A}/logout-all", token=b["access_token"])).status_code == 204
    assert len(await active_labels(client, d["Wife's Phone"]["access_token"])) == 3


async def test_session_endpoints_require_auth(client, clean_tables):
    problem(await client.get(f"{A}/sessions"), 401)
    problem(await client.delete(f"{A}/sessions/{uuid.uuid4()}"), 401)
    problem(await client.post(f"{A}/2fa/setup"), 401)


# ================================================================ TOTP two-factor
async def enable_2fa(client, access: str) -> tuple[str, list[str]]:
    setup = await client.post(f"{A}/2fa/setup", token=access)
    assert setup.status_code == 200, setup.body
    secret = setup.json()["secret"]
    assert setup.json()["otpauth_uri"].startswith("otpauth://totp/TallyZero:")
    enabled = await client.post(f"{A}/2fa/enable", json={"code": pyotp.TOTP(secret).now()}, token=access)
    assert enabled.status_code == 200, enabled.body
    return secret, enabled.json()["recovery_codes"]


async def test_2fa_full_lifecycle(client, session, clean_tables):
    addr, reg = await register(client)
    access = reg.json()["access_token"]

    secret, codes = await enable_2fa(client, access)
    assert len(codes) == 10 and len(set(codes)) == 10

    # Secret is encrypted at rest.
    session.expire_all()
    user = (await session.execute(select(User).where(User.email == addr))).scalar_one()
    assert user.totp_enabled is True
    dev = (await session.execute(select(UserTotpDevice).where(UserTotpDevice.user_id == user.id))).scalar_one()
    assert dev.is_verified is True and secret not in dev.secret_enc
    assert decrypt_totp_secret(dev.secret_enc) == secret
    stored = (await session.execute(text("SELECT code_hash FROM totp_recovery_codes"))).scalars().all()
    assert len(stored) == 10 and not set(stored) & set(codes)

    # Setup again while enabled is allowed so a spouse can enroll a second authenticator.

    # Login now requires the second factor and issues no session tokens.
    lr = await login(client, addr, label="Wife's Phone")
    assert lr.status_code == 200
    chal = lr.json()
    assert chal["mfa_required"] is True and "access_token" not in chal and "refresh_token" not in chal
    assert chal["expires_in"] == get_settings().mfa_challenge_minutes * 60

    # The MFA challenge token cannot be used as an access token.
    problem(await client.get(f"{A}/me", token=chal["mfa_token"]), 401)

    # Wrong code fails.
    problem(await client.post(f"{A}/2fa/verify", json={"mfa_token": chal["mfa_token"], "code": "000000"}), 401)
    # An access token is not a valid MFA token.
    problem(await client.post(f"{A}/2fa/verify", json={"mfa_token": access, "code": pyotp.TOTP(secret).now()}), 401)

    # Valid TOTP code (as produced by either spouse's authenticator holding the same secret).
    ok = await client.post(
        f"{A}/2fa/verify",
        json={"mfa_token": chal["mfa_token"], "code": pyotp.TOTP(secret).now(), "device_label": "Wife's Phone"},
    )
    assert ok.status_code == 200, ok.body
    assert (await client.get(f"{A}/me", token=ok.json()["access_token"])).json()["totp_enabled"] is True

    # Recovery code works once.
    rc = codes[0].lower()  # case-insensitive entry
    ok2 = await client.post(f"{A}/2fa/verify", json={"mfa_token": chal["mfa_token"], "code": rc})
    assert ok2.status_code == 200, ok2.body
    problem(await client.post(f"{A}/2fa/verify", json={"mfa_token": chal["mfa_token"], "code": rc}), 401)

    # Disable requires password + valid code.
    tok = ok2.json()["access_token"]
    problem(await client.post(f"{A}/2fa/disable", json={"password": "wrong-password", "code": codes[1]}, token=tok), 401)
    problem(await client.post(f"{A}/2fa/disable", json={"password": PW, "code": "000000"}, token=tok), 401)
    dis = await client.post(f"{A}/2fa/disable", json={"password": PW, "code": codes[1]}, token=tok)
    assert dis.status_code == 200, dis.body
    after = await login(client, addr)
    assert "access_token" in after.json()
    session.expire_all()
    user = (await session.execute(select(User).where(User.email == addr))).scalar_one()
    assert user.totp_enabled is False and user.totp_secret_enc is None
    unused = (await session.execute(text(
        "SELECT COUNT(*) FROM totp_recovery_codes WHERE used_at IS NULL"))).scalar_one()
    assert unused == 0


async def test_2fa_enable_rejects_bad_code_and_missing_setup(client, clean_tables):
    _, reg = await register(client)
    access = reg.json()["access_token"]
    problem(await client.post(f"{A}/2fa/enable", json={"code": "123456"}, token=access), 400)
    await client.post(f"{A}/2fa/setup", token=access)
    problem(await client.post(f"{A}/2fa/enable", json={"code": "000000"}, token=access), 400)


# ================================================================ password reset
async def test_password_reset_flow(client, session, clean_tables, caplog):
    addr, reg = await register(client)
    other = (await login(client, addr, label="Wife's Phone")).json()

    unknown = await client.post(f"{A}/password-reset/request", json={"email": "ghost@example.com"})
    assert unknown.status_code == 202

    caplog.set_level(logging.WARNING, logger="tallyzero.mailer")
    req = await client.post(f"{A}/password-reset/request", json={"email": addr.upper()})
    assert req.status_code == 202
    assert req.json() == unknown.json()
    m = re.search(r"token=(\S+)", caplog.text)
    assert m, caplog.text
    token = m.group(1)
    assert token not in req.body.decode()

    problem(await client.post(f"{A}/password-reset/confirm", json={"token": token, "new_password": "short"}), 422)
    ok = await client.post(f"{A}/password-reset/confirm", json={"token": token, "new_password": "BrandNewPass77"})
    assert ok.status_code == 200, ok.body

    # Token is single-use.
    problem(await client.post(
        f"{A}/password-reset/confirm", json={"token": token, "new_password": "AnotherPass88"}), 400)
    problem(await client.post(
        f"{A}/password-reset/confirm", json={"token": "bogus", "new_password": "AnotherPass88"}), 400)

    # Old password invalid, new one works.
    problem(await login(client, addr, PW), 401)
    assert (await login(client, addr, "BrandNewPass77")).status_code == 200

    # Existing sessions revoked.
    problem(await client.post(f"{A}/refresh", json={"refresh_token": reg.json()["refresh_token"]}), 401)
    problem(await client.post(f"{A}/refresh", json={"refresh_token": other["refresh_token"]}), 401)
    problem(await client.get(f"{A}/me", token=other["access_token"]), 401)


async def test_password_reset_expired_token_rejected(client, session, clean_tables, caplog):
    addr, _ = await register(client)
    caplog.set_level(logging.WARNING, logger="tallyzero.mailer")
    await client.post(f"{A}/password-reset/request", json={"email": addr})
    token = re.search(r"token=(\S+)", caplog.text).group(1)
    await session.execute(text("UPDATE password_reset_tokens SET expires_at = now() - interval '1 minute'"))
    await session.commit()
    problem(await client.post(
        f"{A}/password-reset/confirm", json={"token": token, "new_password": "BrandNewPass77"}), 400)


# ================================================================ rate limiting
async def test_login_rate_limit_returns_429_problem(client, clean_tables, monkeypatch):
    addr, _ = await register(client)
    settings = get_settings()
    monkeypatch.setattr(settings, "auth_rate_limit_login", "3/minute")
    limiter.reset()
    limiter.enabled = True
    try:
        statuses = []
        for _ in range(4):
            statuses.append((await login(client, addr, "wrong-password")).status_code)
        assert statuses == [401, 401, 401, 429], statuses
        r = await login(client, addr, "wrong-password")
        data = problem(r, 429)
        assert "Rate limit" in data["detail"]
    finally:
        limiter.enabled = False
        limiter.reset()
