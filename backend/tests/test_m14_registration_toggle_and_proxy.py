"""ALLOW_REGISTRATION toggle and Uvicorn proxy-header hardening tests."""

import json
import uuid
from pathlib import Path

from app.core.config import Settings, get_settings

A = "/api/v1/auth"
PW = "StrongPass123!"
REPO_ROOT = Path(__file__).resolve().parents[2]


async def test_register_succeeds_when_registration_allowed(client, clean_tables, monkeypatch):
    monkeypatch.setattr(get_settings(), "allow_registration", True)
    r = await client.post(
        f"{A}/register",
        json={"email": f"open-{uuid.uuid4().hex[:8]}@example.com", "password": PW, "device_label": "Web"},
    )
    assert r.status_code == 201, r.body


async def test_register_returns_403_when_registration_disabled(client, clean_tables, monkeypatch):
    monkeypatch.setattr(get_settings(), "allow_registration", False)
    email = f"closed-{uuid.uuid4().hex[:8]}@example.com"
    r = await client.post(
        f"{A}/register",
        json={"email": email, "password": PW, "device_label": "Web"},
    )
    assert r.status_code == 403, r.body
    assert r.json()["detail"] == "Registration is disabled on this server."

    # Existing accounts can still sign in while registration is disabled.
    monkeypatch.setattr(get_settings(), "allow_registration", True)
    ok = await client.post(
        f"{A}/register",
        json={"email": email, "password": PW, "device_label": "Web"},
    )
    assert ok.status_code == 201, ok.body
    monkeypatch.setattr(get_settings(), "allow_registration", False)
    login = await client.post(f"{A}/login", json={"email": email, "password": PW})
    assert login.status_code == 200, login.body


def test_allow_registration_defaults_true_and_reads_env(monkeypatch):
    monkeypatch.delenv("ALLOW_REGISTRATION", raising=False)
    assert Settings().allow_registration is True
    monkeypatch.setenv("ALLOW_REGISTRATION", "false")
    assert Settings().allow_registration is False
    monkeypatch.setenv("ALLOW_REGISTRATION", "true")
    assert Settings().allow_registration is True


def test_uvicorn_does_not_trust_forwarded_headers():
    """Uvicorn must keep the real TCP peer in request.client.host so ratelimit.py decides trust."""
    dockerfile = (REPO_ROOT / "backend" / "Dockerfile").read_text()
    host_compose = (REPO_ROOT / "docker-compose.host.yml").read_text()
    for text in (dockerfile, host_compose):
        assert "--no-proxy-headers" in text
        assert "--forwarded-allow-ips" not in text
        assert "--proxy-headers" not in text.replace("--no-proxy-headers", "")

    for name in ("docker-compose.yml", "docker-compose.host.yml"):
        compose = (REPO_ROOT / name).read_text()
        assert "ALLOW_REGISTRATION: ${ALLOW_REGISTRATION:-true}" in compose, name
    for line in host_compose.splitlines():
        if "command:" in line and "uvicorn" in line:
            json.loads(line.split("command:", 1)[1].strip())
