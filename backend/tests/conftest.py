"""Shared fixtures: a migrated PostgreSQL test database.

Set TEST_DATABASE_URL to point at a throwaway database; it defaults to the local
`tallyzero_test` database. The schema is dropped and recreated from migrations
once per test session.

HTTP calls go through a tiny in-process ASGI caller instead of `httpx`, because
httpx depends on `certifi` (MPL-2.0), which is outside the permissive-license policy.
"""

import json
from urllib.parse import urlencode
import os
os.environ.setdefault("AUTH_RATE_LIMIT_ENABLED", "false")
os.environ.setdefault("SIMPLEFIN_AUTO_SYNC_ENABLED", "false")
os.environ.setdefault("SECRET_KEY", "test-secret-key-for-tallyzero-tests-only")
import subprocess
import sys
from collections.abc import AsyncIterator
from pathlib import Path

import pytest
import pytest_asyncio
from sqlalchemy import pool, text
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker, create_async_engine

TEST_DATABASE_URL = os.environ.get(
    "TEST_DATABASE_URL", "postgresql+asyncpg://tallyzero:tallyzero_dev@localhost:5432/tallyzero_test"
)
os.environ["DATABASE_URL"] = TEST_DATABASE_URL
BACKEND_DIR = Path(__file__).resolve().parents[1]


class Response:
    def __init__(self, status_code: int, body: bytes):
        self.status_code = status_code
        self.body = body
        self.headers: dict[str, str] = {}

    def json(self):
        return json.loads(self.body)


class AsgiClient:
    """Minimal in-process ASGI caller supporting GET requests."""

    def __init__(self, app):
        self.app = app

    async def request(
        self,
        method: str,
        path: str,
        *,
        json_body=None,
        params: dict | None = None,
        headers: dict[str, str] | None = None,
        token: str | None = None,
        client_ip: str = "127.0.0.1",
    ) -> Response:
        payload = b"" if json_body is None else json.dumps(json_body).encode()
        hdrs = [(b"host", b"test"), (b"user-agent", b"tallyzero-tests")]
        if json_body is not None:
            hdrs.append((b"content-type", b"application/json"))
        if token:
            hdrs.append((b"authorization", f"Bearer {token}".encode()))
        for k, v in (headers or {}).items():
            hdrs.append((k.lower().encode(), v.encode()))
        query = b""
        if params:
            query = urlencode(params).encode()
        elif "?" in path:
            path, q = path.split("?", 1)
            query = q.encode()
        messages: list[dict] = []
        sent = False

        async def receive():
            nonlocal sent
            if not sent:
                sent = True
                return {"type": "http.request", "body": payload, "more_body": False}
            return {"type": "http.disconnect"}

        async def send(message):
            messages.append(message)

        scope = {
            "type": "http",
            "asgi": {"version": "3.0"},
            "http_version": "1.1",
            "method": method.upper(),
            "scheme": "http",
            "path": path,
            "raw_path": path.encode(),
            "query_string": query,
            "root_path": "",
            "headers": hdrs,
            "client": (client_ip, 1234),
            "server": ("test", 80),
        }
        await self.app(scope, receive, send)
        start = next(m for m in messages if m["type"] == "http.response.start")
        body = b"".join(m.get("body", b"") for m in messages if m["type"] == "http.response.body")
        resp = Response(start["status"], body)
        resp.headers = {k.decode().lower(): v.decode() for k, v in start.get("headers", [])}
        return resp

    async def post(self, path: str, json=None, **kw) -> Response:
        return await self.request("POST", path, json_body=json, **kw)

    async def patch(self, path: str, json=None, **kw) -> Response:
        return await self.request("PATCH", path, json_body=json, **kw)

    async def delete(self, path: str, **kw) -> Response:
        return await self.request("DELETE", path, **kw)

    async def get(self, path: str, **kw) -> Response:
        return await self.request("GET", path, **kw)


def run_alembic(*args: str) -> subprocess.CompletedProcess:
    return subprocess.run(
        [sys.executable, "-m", "alembic", *args],
        cwd=BACKEND_DIR,
        env={**os.environ, "DATABASE_URL": TEST_DATABASE_URL},
        capture_output=True,
        text=True,
        check=True,
    )


@pytest.fixture(scope="session", autouse=True)
def migrated_database() -> None:
    run_alembic("downgrade", "base")
    run_alembic("upgrade", "head")


@pytest_asyncio.fixture
async def engine() -> AsyncIterator[AsyncEngine]:
    eng = create_async_engine(TEST_DATABASE_URL, poolclass=pool.NullPool)
    yield eng
    await eng.dispose()


@pytest_asyncio.fixture
async def session(engine: AsyncEngine) -> AsyncIterator[AsyncSession]:
    maker = async_sessionmaker(engine, expire_on_commit=False)
    async with maker() as s:
        yield s
        await s.rollback()


@pytest_asyncio.fixture
async def client() -> AsyncIterator[AsgiClient]:
    from app.core.database import dispose_engine
    from app.main import app

    yield AsgiClient(app)
    await dispose_engine()


@pytest_asyncio.fixture
async def clean_tables(engine: AsyncEngine) -> AsyncIterator[None]:
    async with engine.begin() as conn:
        await conn.execute(text("TRUNCATE users CASCADE"))
    yield
