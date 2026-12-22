"""Security hardening & multi-authenticator 2FA tests."""

import uuid

import pyotp
import pytest
from cryptography.fernet import Fernet
from sqlalchemy import select

from app.core.config import Settings, get_settings
from app.core.ratelimit import limiter
from app.core.security import (
    TOKEN_TYPE_ACCESS,
    create_access_token,
    decode_jwt,
    decrypt_totp_secret,
    encrypt_totp_secret,
)
from app.models import UserTotpDevice
from app.rotate_keys import rotate_all_totp_secrets

A = "/api/v1/auth"
PW = "StrongPass123!"


def problem(resp, status: int) -> dict:
    assert resp.status_code == status, (resp.status_code, resp.body)
    assert resp.headers.get("content-type", "").startswith("application/problem+json"), resp.headers
    return resp.json()


async def register_user(client, email: str | None = None):
    addr = email or f"u-{uuid.uuid4().hex[:8]}@example.com"
    r = await client.post(f"{A}/register", json={"email": addr, "password": PW, "device_label": "Web"})
    assert r.status_code == 201, r.body
    return addr, r.json()


# ================================================================ proxy-aware rate limiting
async def test_rate_limit_blocks_untrusted_xff_spoofing(client, clean_tables, monkeypatch):
    addr, _ = await register_user(client)
    settings = get_settings()
    monkeypatch.setattr(settings, "auth_rate_limit_login", "2/minute")
    limiter.reset()
    limiter.enabled = True
    try:
        # 203.0.113.5 is NOT in TRUSTED_PROXY_IPS, so X-Forwarded-For must be ignored.
        r1 = await client.post(
            f"{A}/login",
            json={"email": addr, "password": "wrong"},
            headers={"X-Forwarded-For": "198.51.100.1"},
            client_ip="203.0.113.5",
        )
        r2 = await client.post(
            f"{A}/login",
            json={"email": addr, "password": "wrong"},
            headers={"X-Forwarded-For": "198.51.100.2"},
            client_ip="203.0.113.5",
        )
        r3 = await client.post(
            f"{A}/login",
            json={"email": addr, "password": "wrong"},
            headers={"X-Forwarded-For": "198.51.100.3"},
            client_ip="203.0.113.5",
        )
        assert r1.status_code == 401
        assert r2.status_code == 401
        problem(r3, 429)
    finally:
        limiter.enabled = False
        limiter.reset()


async def test_rate_limit_isolates_clients_behind_trusted_proxy(client, clean_tables, monkeypatch):
    addr, _ = await register_user(client)
    settings = get_settings()
    monkeypatch.setattr(settings, "auth_rate_limit_login", "2/minute")
    limiter.reset()
    limiter.enabled = True
    try:
        # 172.18.0.5 IS a trusted Docker proxy IP. Two different end-user IPs behind it
        # should get independent rate-limit buckets, even with extra trusted hops on the right.
        for _ in range(2):
            r = await client.post(
                f"{A}/login",
                json={"email": addr, "password": "wrong"},
                headers={"X-Forwarded-For": "198.51.100.10, 10.0.0.2"},
                client_ip="172.18.0.5",
            )
            assert r.status_code == 401

        # 3rd request from 198.51.100.10 hits 429.
        blocked = await client.post(
            f"{A}/login",
            json={"email": addr, "password": "wrong"},
            headers={"X-Forwarded-For": "198.51.100.10, 10.0.0.2"},
            client_ip="172.18.0.5",
        )
        problem(blocked, 429)

        # Meanwhile, a different client 198.51.100.20 behind the SAME proxy is NOT blocked.
        other = await client.post(
            f"{A}/login",
            json={"email": addr, "password": "wrong"},
            headers={"X-Forwarded-For": "198.51.100.20, 10.0.0.2"},
            client_ip="172.18.0.5",
        )
        assert other.status_code == 401
    finally:
        limiter.enabled = False
        limiter.reset()


# ================================================================ startup secret validation
def test_production_startup_rejects_weak_or_missing_secrets():
    with pytest.raises(RuntimeError, match="SECRET_KEY"):
        Settings(environment="production", secret_key="dev-only-insecure", totp_encryption_key=Fernet.generate_key().decode()).validate_startup_secrets()

    with pytest.raises(RuntimeError, match="SECRET_KEY"):
        Settings(environment="production", secret_key="CHANGE_ME_SECRET", totp_encryption_key=Fernet.generate_key().decode()).validate_startup_secrets()

    with pytest.raises(RuntimeError, match="TOTP_ENCRYPTION_KEY"):
        Settings(environment="production", secret_key="super-strong-real-secret-key", totp_encryption_key="").validate_startup_secrets()

    # Valid production settings pass cleanly.
    Settings(
        environment="production",
        secret_key="super-strong-real-secret-key",
        totp_encryption_key=Fernet.generate_key().decode(),
    ).validate_startup_secrets()


# ================================================================ JWT & TOTP key rotation
async def test_jwt_rotation_with_previous_secret_key(client, clean_tables, monkeypatch):
    settings = get_settings()
    old_key = "old-jwt-signing-key-before-rotation"
    new_key = "new-jwt-signing-key-after-rotation"

    monkeypatch.setattr(settings, "secret_key", old_key)
    monkeypatch.setattr(settings, "previous_secret_key", "")
    _, reg = await register_user(client)
    old_token = reg["access_token"]

    # Rotate to new_key while keeping old_key in previous_secret_key.
    monkeypatch.setattr(settings, "secret_key", new_key)
    monkeypatch.setattr(settings, "previous_secret_key", old_key)

    # Old token is still accepted!
    me = await client.get(f"{A}/me", token=old_token)
    assert me.status_code == 200, me.body

    # Newly created tokens are signed with new_key (so they still decode after removing previous_secret_key).
    new_token, _ = create_access_token(uuid.UUID(reg["user"]["id"]), uuid.UUID(reg["session_id"]))
    monkeypatch.setattr(settings, "previous_secret_key", "")
    assert decode_jwt(new_token, TOKEN_TYPE_ACCESS)["sub"] == reg["user"]["id"]

    # Once previous_secret_key is cleared, old_token is rejected.
    problem(await client.get(f"{A}/me", token=old_token), 401)


async def test_multifernet_and_rotate_keys_script(client, session, clean_tables, monkeypatch):
    settings = get_settings()
    key1 = Fernet.generate_key().decode()
    key2 = Fernet.generate_key().decode()

    monkeypatch.setattr(settings, "totp_encryption_key", key1)
    addr, reg = await register_user(client)
    access = reg["access_token"]

    # Enroll an authenticator under key1.
    setup = (await client.post(f"{A}/2fa/setup", json={"label": "Primary Phone"}, token=access)).json()
    secret = setup["secret"]
    en = await client.post(
        f"{A}/2fa/enable",
        json={"code": pyotp.TOTP(secret).now(), "device_id": setup["device_id"]},
        token=access,
    )
    assert en.status_code == 200

    # Switch to MultiFernet "key2,key1" (key2 primary, key1 legacy).
    monkeypatch.setattr(settings, "totp_encryption_key", f"{key2},{key1}")
    session.expire_all()
    dev = (await session.execute(select(UserTotpDevice))).scalar_one()
    old_ct = dev.secret_enc
    assert decrypt_totp_secret(old_ct) == secret

    # Rotate all stored TOTP secrets to key2.
    rotated = await rotate_all_totp_secrets(session)
    assert rotated == 1

    # Retire key1 completely: only key2 remains.
    monkeypatch.setattr(settings, "totp_encryption_key", key2)
    session.expire_all()
    dev2 = (await session.execute(select(UserTotpDevice))).scalar_one()
    assert dev2.secret_enc != old_ct
    assert decrypt_totp_secret(dev2.secret_enc) == secret

    # Full 2FA login still works with key2 alone!
    lr = (await client.post(f"{A}/login", json={"email": addr, "password": PW})).json()
    assert lr["mfa_required"] is True
    v = await client.post(
        f"{A}/2fa/verify",
        json={"mfa_token": lr["mfa_token"], "code": pyotp.TOTP(secret).now()},
    )
    assert v.status_code == 200, v.body


# ================================================================ multi-authenticator 2FA
async def test_multi_authenticator_household_flow(client, clean_tables):
    addr, reg = await register_user(client)
    access = reg["access_token"]

    # Initially 0 devices.
    d0 = (await client.get(f"{A}/2fa/devices", token=access)).json()
    assert d0["totp_enabled"] is False and d0["devices"] == [] and d0["recovery_codes_remaining"] == 0

    # 1. Enroll "Alex's Phone" -> generates 10 recovery codes.
    s1 = (await client.post(f"{A}/2fa/setup", json={"label": "Alex's Phone"}, token=access)).json()
    assert "Alex" in s1["otpauth_uri"]
    e1 = (
        await client.post(
            f"{A}/2fa/enable",
            json={"code": pyotp.TOTP(s1["secret"]).now(), "device_id": s1["device_id"]},
            token=access,
        )
    ).json()
    assert e1["totp_enabled"] is True
    assert len(e1["recovery_codes"]) == 10
    assert e1["recovery_codes_remaining"] == 10
    first_recovery_codes = e1["recovery_codes"]

    # 2. Enroll "Wife's Phone" while 2FA is ALREADY enabled -> no new recovery codes generated.
    s2 = (await client.post(f"{A}/2fa/setup", json={"label": "Wife's Phone"}, token=access)).json()
    assert s2["label"] == "Wife's Phone"
    e2 = (
        await client.post(
            f"{A}/2fa/enable",
            json={"code": pyotp.TOTP(s2["secret"]).now(), "device_id": s2["device_id"]},
            token=access,
        )
    ).json()
    assert e2["recovery_codes"] == []
    assert e2["recovery_codes_remaining"] == 10

    # List devices shows both.
    devs = (await client.get(f"{A}/2fa/devices", token=access)).json()
    assert devs["totp_enabled"] is True
    assert [d["label"] for d in devs["devices"]] == ["Alex's Phone", "Wife's Phone"]

    # 3. Login succeeds with Wife's Phone TOTP code.
    chal = (await client.post(f"{A}/login", json={"email": addr, "password": PW})).json()
    assert chal["mfa_required"] is True
    v = await client.post(
        f"{A}/2fa/verify",
        json={"mfa_token": chal["mfa_token"], "code": pyotp.TOTP(s2["secret"]).now(), "device_label": "Wife Phone"},
    )
    assert v.status_code == 200, v.body

    # 4. Cross-user isolation: User B cannot remove User A's authenticator.
    _, reg_b = await register_user(client)
    problem(
        await client.post(
            f"{A}/2fa/devices/{s1['device_id']}/remove",
            json={"password": PW},
            token=reg_b["access_token"],
        ),
        404,
    )

    # 5. Remove "Alex's Phone" (wrong password -> 401; right password -> 200).
    problem(
        await client.post(f"{A}/2fa/devices/{s1['device_id']}/remove", json={"password": "wrong"}, token=access),
        401,
    )
    rm = await client.post(f"{A}/2fa/devices/{s1['device_id']}/remove", json={"password": PW}, token=access)
    assert rm.status_code == 200, rm.body

    # Alex's code no longer works; Wife's code still works!
    chal2 = (await client.post(f"{A}/login", json={"email": addr, "password": PW})).json()
    problem(
        await client.post(
            f"{A}/2fa/verify",
            json={"mfa_token": chal2["mfa_token"], "code": pyotp.TOTP(s1["secret"]).now()},
        ),
        401,
    )
    v2 = await client.post(
        f"{A}/2fa/verify",
        json={"mfa_token": chal2["mfa_token"], "code": pyotp.TOTP(s2["secret"]).now()},
    )
    assert v2.status_code == 200, v2.body

    # 6. Cannot remove the last remaining authenticator without disabling 2FA -> 409.
    problem(
        await client.post(f"{A}/2fa/devices/{s2['device_id']}/remove", json={"password": PW}, token=access),
        409,
    )

    # 7. Regenerate recovery codes replaces old unused ones.
    regen = await client.post(
        f"{A}/2fa/recovery-codes/regenerate",
        json={"password": PW, "code": pyotp.TOTP(s2["secret"]).now()},
        token=access,
    )
    assert regen.status_code == 200, regen.body
    new_codes = regen.json()["recovery_codes"]
    assert len(new_codes) == 10 and not (set(new_codes) & set(first_recovery_codes))

    # Old recovery code is rejected; new recovery code works.
    chal3 = (await client.post(f"{A}/login", json={"email": addr, "password": PW})).json()
    problem(
        await client.post(f"{A}/2fa/verify", json={"mfa_token": chal3["mfa_token"], "code": first_recovery_codes[0]}),
        401,
    )
    ok_rc = await client.post(f"{A}/2fa/verify", json={"mfa_token": chal3["mfa_token"], "code": new_codes[0]})
    assert ok_rc.status_code == 200, ok_rc.body
