"""SimpleFIN Bridge client: setup-token claim, account/transaction fetch, SSRF guards.

Protocol (https://www.simplefin.org/protocol.html):
* A Setup Token is a base64-encoded HTTPS claim URL. POST to it (empty body) returns the
  persistent Access URL `https://user:pass@host/simplefin`.
* `GET <access_url>/accounts` uses HTTP Basic Auth from the URL userinfo and supports
  `start-date`, `end-date`, `pending=1`, `account` and `balances-only=1`.

Uses only the Python standard library. The Access URL and Setup Token are never logged.
"""

import asyncio
import base64
import logging
import os
import binascii
import hashlib
import http.cookiejar
import ipaddress
import json
import socket
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import date, datetime, timezone, tzinfo
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from typing import Any

from app.core.problems import ProblemException

MAX_RESPONSE_BYTES = 10 * 1024 * 1024
USER_AGENT = "TallyZero/0.1 (SimpleFIN client)"


# ------------------------------------------------------------------ SSRF protection
def _resolve(host: str) -> list[str]:
    infos = socket.getaddrinfo(host, 443, proto=socket.IPPROTO_TCP)
    return sorted({info[4][0] for info in infos})


def _check_ip(ip_text: str) -> None:
    try:
        ip = ipaddress.ip_address(ip_text.split("%", 1)[0])
    except ValueError as exc:
        raise ProblemException(422, "SimpleFIN URL resolved to an invalid address") from exc
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    if not ip.is_global or ip.is_multicast:
        raise ProblemException(422, "SimpleFIN URL points to a private, loopback or reserved address")


async def validate_external_https_url(url: str, *, what: str = "SimpleFIN URL") -> urllib.parse.SplitResult:
    """Require https, a hostname, and DNS results that are all public addresses."""
    try:
        parts = urllib.parse.urlsplit(url.strip())
        host = parts.hostname
        _ = parts.port
    except ValueError as exc:
        raise ProblemException(422, f"{what} is not a valid URL") from exc
    if parts.scheme.lower() != "https":
        raise ProblemException(422, f"{what} must use https://")
    if not host:
        raise ProblemException(422, f"{what} has no hostname")
    try:
        literal = ipaddress.ip_address(host)
    except ValueError:
        literal = None
    if literal is not None:
        _check_ip(str(literal))
        return parts
    try:
        ips = await asyncio.to_thread(_resolve, host)
    except (socket.gaierror, UnicodeError, OSError) as exc:
        raise ProblemException(422, f"{what} hostname could not be resolved") from exc
    if not ips:
        raise ProblemException(422, f"{what} hostname could not be resolved")
    for ip in ips:
        _check_ip(ip)
    return parts


# ------------------------------------------------------------------ HTTP transport (monkeypatchable in tests)
class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


# Kept for compatibility; each request now builds its own opener with a private cookie jar.
_opener = urllib.request.build_opener(_NoRedirect)

MAX_REDIRECTS = 5
# Polite waits before re-requesting after a 307 "Response not ready yet" bounce (hop 1..5).
NOT_READY_DELAYS = (3.0, 4.0, 5.0, 5.0, 5.0)
RETRY_AFTER_MIN_SECONDS = 1.0
RETRY_AFTER_MAX_SECONDS = 15.0
_sleep = time.sleep  # monkeypatchable in tests
_REDIRECT_STATUSES = (301, 302, 303, 307, 308)


def _redirect_delay(status: int, body: bytes, headers: Any, hop_index: int) -> float:
    """Seconds to wait before following a same-origin redirect (0 = no wait).

    A numeric Retry-After wins (clamped to 1..15 s). Otherwise a 307, or any redirect whose
    body says "Response not ready yet", waits a progressive 3/4/5/5/5 s so polling SimpleFIN
    while it refreshes bank data does not burn the daily request quota.
    """
    retry_after = headers.get("Retry-After") if headers is not None else None
    if retry_after is not None:
        try:
            seconds = float(str(retry_after).strip())
        except ValueError:
            seconds = None
        if seconds is not None and seconds == seconds and seconds not in (float("inf"), float("-inf")):
            return min(max(seconds, RETRY_AFTER_MIN_SECONDS), RETRY_AFTER_MAX_SECONDS)
    text = body.decode("utf-8", errors="replace").lower() if body else ""
    if status == 307 or "response not ready yet" in text:
        return NOT_READY_DELAYS[min(max(hop_index, 0), len(NOT_READY_DELAYS) - 1)]
    return 0.0


def _body_messages(body: bytes) -> list[str]:
    """Short messages from a SimpleFIN error body (JSON errors/errlist/x-api-message, or plain text)."""
    text = body.decode("utf-8", errors="replace").strip() if body else ""
    if not text:
        return []
    try:
        data = json.loads(text)
    except ValueError:
        return [text]
    if not isinstance(data, dict):
        return [text] if isinstance(data, str) else []
    out: list[str] = []
    for key in ("x-api-message", "errors", "errlist"):
        value = data.get(key)
        items = value if isinstance(value, list) else [value] if value else []
        for item in items:
            msg = item.get("msg") or item.get("code") if isinstance(item, dict) else item
            if msg is not None and str(msg).strip():
                out.append(str(msg).strip())
    return out


def _body_snippet(body: bytes, limit: int = 160) -> str:
    snippet = " ".join(" ".join(_body_messages(body)).split())
    return snippet[:limit].strip()


def _says_not_ready(body: bytes) -> bool:
    return any("response not ready" in m.lower() for m in _body_messages(body)) or (
        b"response not ready" in (body or b"").lower()
    )


def _is_same_origin_https(original_url: str, target_url: str) -> bool:
    """True only if target is https and has the same host and effective port as original."""
    try:
        origin = urllib.parse.urlsplit(original_url)
        target = urllib.parse.urlsplit(target_url)
        if target.scheme.lower() != "https" or origin.scheme.lower() != "https":
            return False
        if target.username is not None or target.password is not None:
            return False
        if not origin.hostname or not target.hostname:
            return False
        if target.hostname.lower() != origin.hostname.lower():
            return False
        return (target.port or 443) == (origin.port or 443)
    except ValueError:
        return False


def _http_request(url: str, *, method: str, headers: dict[str, str], timeout: float) -> tuple[int, bytes]:
    """Perform the request, following up to MAX_REDIRECTS same-origin https redirects.

    Redirects to another scheme, host or port are never followed, so the Authorization
    header and cookies are never sent anywhere except the original https origin. Cookies
    live in a per-request jar and are discarded when the request finishes.
    """
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(_NoRedirect, urllib.request.HTTPCookieProcessor(jar))
    original_url = url
    current_url = url
    current_method = method
    data = b"" if method == "POST" else None
    current_headers = dict(headers)
    redirects = 0
    while True:
        req = urllib.request.Request(
            current_url, data=data, method=current_method, headers={"User-Agent": USER_AGENT, **current_headers}
        )
        try:
            with opener.open(req, timeout=timeout) as resp:
                status, body, resp_headers = resp.status, resp.read(MAX_RESPONSE_BYTES + 1), resp.headers
        except urllib.error.HTTPError as exc:
            try:
                body = exc.read(MAX_RESPONSE_BYTES + 1)
            except Exception:
                body = b""
            status, resp_headers = exc.code, exc.headers
            exc.close()
        if status not in _REDIRECT_STATUSES:
            return status, body
        location = resp_headers.get("Location") if resp_headers is not None else None
        if not location or redirects >= MAX_REDIRECTS:
            return status, body
        next_url = urllib.parse.urljoin(current_url, location.strip())
        if not _is_same_origin_https(original_url, next_url):
            return status, body
        redirects += 1
        delay = _redirect_delay(status, body, resp_headers, redirects - 1)
        if delay > 0:
            _sleep(delay)
        if status in (301, 302, 303) and current_method not in ("GET", "HEAD"):
            current_method = "GET"
            data = None
            current_headers = {
                k: v for k, v in current_headers.items() if k.lower() not in ("content-length", "content-type")
            }
        current_url = next_url


async def http_request(
    url: str, *, method: str, headers: dict[str, str] | None = None, timeout: float
) -> tuple[int, bytes]:
    try:
        status, body = await asyncio.to_thread(
            _http_request, url, method=method, headers=headers or {}, timeout=timeout
        )
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise ProblemException(502, "Could not reach the SimpleFIN server") from exc
    if len(body) > MAX_RESPONSE_BYTES:
        raise ProblemException(502, "SimpleFIN response was too large")
    return status, body


# ------------------------------------------------------------------ claim
def decode_setup_token(setup_token: str) -> str:
    token = "".join(setup_token.split())
    if not token:
        raise ProblemException(422, "Setup token is empty")
    try:
        raw = base64.b64decode(token + "=" * (-len(token) % 4), validate=True)
        return raw.decode("utf-8").strip()
    except (binascii.Error, ValueError, UnicodeDecodeError) as exc:
        raise ProblemException(422, "Setup token is not valid base64") from exc


async def claim_setup_token(setup_token: str) -> str:
    claim_url = decode_setup_token(setup_token)
    await validate_external_https_url(claim_url, what="Setup token claim URL")
    status, body = await http_request(claim_url, method="POST", headers={"Content-Length": "0"}, timeout=20)
    if status == 403:
        raise ProblemException(
            422,
            "SimpleFIN rejected the setup token (it may already have been used). "
            "If you did not use it yourself, disable it in SimpleFIN Bridge and create a new one.",
        )
    if status != 200:
        raise ProblemException(502, f"SimpleFIN claim failed (HTTP {status})")
    access_url = body.decode("utf-8", errors="replace").strip()
    parts = await validate_external_https_url(access_url, what="SimpleFIN Access URL")
    if not parts.username:
        raise ProblemException(502, "SimpleFIN Access URL did not include credentials")
    return access_url


# ------------------------------------------------------------------ accounts
def _split_access_url(access_url: str) -> tuple[str, str]:
    parts = urllib.parse.urlsplit(access_url)
    user = urllib.parse.unquote(parts.username or "")
    password = urllib.parse.unquote(parts.password or "")
    host = parts.hostname or ""
    if ":" in host:
        host = f"[{host}]"
    if parts.port:
        host = f"{host}:{parts.port}"
    base = urllib.parse.urlunsplit(("https", host, parts.path.rstrip("/"), "", ""))
    auth = base64.b64encode(f"{user}:{password}".encode()).decode()
    return base, auth


async def fetch_accounts(
    access_url: str,
    *,
    start_date: int | None = None,
    end_date: int | None = None,
    account_id: str | None = None,
    include_pending: bool = False,
    balances_only: bool = False,
) -> dict[str, Any]:
    await validate_external_https_url(access_url, what="Stored SimpleFIN Access URL")
    base, auth = _split_access_url(access_url)
    params: list[tuple[str, str]] = []
    if start_date is not None:
        params.append(("start-date", str(int(start_date))))
    if end_date is not None:
        params.append(("end-date", str(int(end_date))))
    if account_id:
        params.append(("account", account_id))
    if include_pending:
        params.append(("pending", "1"))
    if balances_only:
        params.append(("balances-only", "1"))
    url = f"{base}/accounts"
    if params:
        url += "?" + urllib.parse.urlencode(params)
    status, body = await http_request(url, method="GET", headers={"Authorization": f"Basic {auth}"}, timeout=30)
    if status == 403:
        raise ProblemException(
            409, "SimpleFIN access was revoked or is invalid. Disconnect and reconnect with a new setup token."
        )
    if status == 402:
        snippet = _body_snippet(body)
        if snippet:
            raise ProblemException(402, f"SimpleFIN Bridge returned HTTP 402: {snippet}")
        raise ProblemException(402, "SimpleFIN Bridge reports payment required or rate limit reached (HTTP 402)")
    if status == 307 and _says_not_ready(body):
        raise ProblemException(502, "SimpleFIN is still refreshing your bank data — try again in a minute")
    if status != 200:
        raise ProblemException(502, f"SimpleFIN request failed (HTTP {status})")
    try:
        data = json.loads(body.decode("utf-8"))
    except (ValueError, UnicodeDecodeError) as exc:
        raise ProblemException(502, "SimpleFIN returned invalid JSON") from exc
    if not isinstance(data, dict):
        raise ProblemException(502, "SimpleFIN returned an unexpected response")
    return data


# ------------------------------------------------------------------ parsing helpers
def collect_errors(data: dict[str, Any]) -> list[str]:
    """Normalize v2 `errlist` (objects) and deprecated v1 `errors` (strings) into messages."""
    out: list[str] = []
    for e in data.get("errlist") or []:
        msg = str((e.get("msg") or e.get("code") or "") if isinstance(e, dict) else e).strip()
        if msg:
            out.append(msg[:500])
    for e in data.get("errors") or []:
        msg = str(e).strip()
        if msg and msg not in out:
            out.append(msg[:500])
    return out


def _error_entries(data: dict[str, Any]) -> list[Any]:
    return list(data.get("errlist") or []) + list(data.get("errors") or [])


def selected_account_returned_cleanly(
    data: dict[str, Any], account_id: str, raw_account: dict[str, Any] | None
) -> bool:
    """Whether dropped pending holds of the selected account can safely be cleaned up.

    SimpleFIN can attach warnings about other institutions or accounts to a response that
    still contains the selected account in full. Those must not block cleanup. Cleanup is
    skipped when the selected account is missing, when an error names the selected account
    or its connection, or when an unstructured/top-level error is present (it may mean the
    institution's data is incomplete).
    """
    if raw_account is None:
        return False
    conn_id = raw_account.get("conn_id")
    conn_id = str(conn_id) if conn_id is not None else None
    for e in _error_entries(data):
        if not isinstance(e, dict):
            return False
        e_acct = e.get("account_id")
        e_conn = e.get("conn_id")
        if e_acct is not None:
            if str(e_acct) == str(account_id):
                return False
            continue  # an error about a different account
        if e_conn is not None:
            if conn_id is None or str(e_conn) == conn_id:
                return False
            continue  # an error about a different institution connection
        return False  # top-level error
    return True


def parse_amount_cents(value: Any) -> int | None:
    """Parse a SimpleFIN numeric string to integer cents (ROUND_HALF_UP to 0.01)."""
    if value is None:
        return None
    try:
        d = Decimal(str(value).strip().replace(",", ""))
    except (InvalidOperation, ValueError):
        return None
    if not d.is_finite():
        return None
    try:
        q = d.quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
    except InvalidOperation:
        return None
    return int(q.scaleb(2))


def epoch_to_datetime(value: Any) -> datetime | None:
    try:
        ts = int(value)
    except (TypeError, ValueError):
        return None
    if ts <= 0:
        return None
    try:
        return datetime.fromtimestamp(ts, tz=timezone.utc)
    except (OverflowError, OSError, ValueError):
        return None


LIQUIDITY_TRANSFER_PATTERNS: tuple[str, ...] = (
    "transfer to share",
    "transfer from share",
    "share transfer",
    "savings transfer",
    "transfer to savings",
    "transfer from savings",
)


def is_liquidity_transfer(payee: str | None, memo: str | None) -> bool:
    """Detect internal checking <-> savings/share liquidity moves while never matching loan payments."""
    combined = " ".join(f"{payee or ''} {memo or ''}".lower().split())
    if not combined:
        return False
    if "loan" in combined:
        return False
    return any(pat in combined for pat in LIQUIDITY_TRANSFER_PATTERNS)


def pending_difference_cents(
    balance_cents: int | None, available_balance_cents: int | None
) -> int | None:
    if balance_cents is None or available_balance_cents is None:
        return None
    return balance_cents - available_balance_cents


def compute_import_hash(user_id: Any, sf_account_id: str, sf_txn_id: str) -> str:
    return hashlib.sha256(f"simplefin:{user_id}:{sf_account_id}:{sf_txn_id}".encode()).hexdigest()


def month_bounds_epoch(year: int, month: int) -> tuple[int, int]:
    start = datetime(year, month, 1, tzinfo=timezone.utc)
    end = datetime(year + (month == 12), 1 if month == 12 else month + 1, 1, tzinfo=timezone.utc)
    return int(start.timestamp()), int(end.timestamp())


def date_start_epoch(d: date) -> int:
    return int(datetime(d.year, d.month, d.day, tzinfo=timezone.utc).timestamp())


def normalize_accounts(data: dict[str, Any]) -> list[dict[str, Any]]:
    conns = {str(c.get("conn_id")): c for c in (data.get("connections") or []) if isinstance(c, dict)}
    out = []
    for a in data.get("accounts") or []:
        if not isinstance(a, dict) or a.get("id") is None:
            continue
        org = a.get("org") if isinstance(a.get("org"), dict) else {}
        conn = conns.get(str(a.get("conn_id")), {})
        out.append(
            {
                "id": str(a["id"]),
                "name": str(a.get("name") or a["id"])[:255],
                "org_name": org.get("name") or conn.get("org_name") or conn.get("name") or a.get("conn_name"),
                "currency": str(a.get("currency") or ""),
                "balance_cents": parse_amount_cents(a.get("balance")),
                "available_balance_cents": parse_amount_cents(a.get("available-balance")),
                "balance_date": epoch_to_datetime(a.get("balance-date")),
                "_raw": a,
            }
        )
    return out


def _is_zero_epoch(value: Any) -> bool:
    try:
        return int(value) == 0
    except (TypeError, ValueError):
        return False


def is_pending_transaction(t: dict[str, Any]) -> bool:
    """A SimpleFIN transaction is pending when flagged pending or when posted is 0."""
    return bool(t.get("pending")) or _is_zero_epoch(t.get("posted"))


logger = logging.getLogger(__name__)

_SECONDS_PER_DAY = 86_400


def _zone(name: str | None) -> tzinfo | None:
    name = (name or "").strip().lstrip(":")
    if not name:
        return None
    try:
        return ZoneInfo(name)
    except (ZoneInfoNotFoundError, ValueError, OSError):
        logger.warning("Unknown timezone %r; falling back to the next timezone source.", name)
        return None


def app_timezone() -> tzinfo:
    """Timezone for bank calendar dates: APP_TIMEZONE, then TZ, then the local timezone, then UTC."""
    configured = None
    try:
        from app.core.config import get_settings

        configured = get_settings().app_timezone
    except Exception:  # settings unavailable (e.g. bare script use)
        configured = None
    for candidate in (configured, os.environ.get("APP_TIMEZONE"), os.environ.get("TZ")):
        zone = _zone(candidate)
        if zone is not None:
            return zone
    return datetime.now().astimezone().tzinfo or timezone.utc


def local_today(tz: tzinfo | None = None, now: datetime | None = None) -> date:
    tz = tz or app_timezone()
    now = now or datetime.now(timezone.utc)
    return now.astimezone(tz).date()


def _epoch_int(value: Any) -> int | None:
    try:
        ts = int(value)
    except (TypeError, ValueError):
        return None
    return ts if ts > 0 else None


def transaction_date(
    t: dict[str, Any], *, tz: tzinfo | None = None, today: date | None = None
) -> date:
    """Calendar date of a SimpleFIN transaction in the app timezone.

    * Pending holds: SimpleFIN often stamps them at midnight UTC of the *next* day (or with the
      real authorization time, which after early evening in US timezones is already the next UTC
      day). Convert to the app timezone, then clamp to today so a hold never shows a future date.
    * Posted rows stamped exactly at midnight UTC are treated as date-only values and keep their
      UTC calendar date, so they are not moved to the previous day in western timezones.
    * Other posted rows (e.g. noon UTC date-only stamps or real posting times) use the app
      timezone's calendar date.
    """
    tz = tz or app_timezone()
    pending = is_pending_transaction(t)
    ts = _epoch_int(t.get("posted")) or _epoch_int(t.get("transacted_at"))
    today = today or local_today(tz)
    if ts is None:
        return today
    when = datetime.fromtimestamp(ts, tz=timezone.utc)
    if not pending and ts % _SECONDS_PER_DAY == 0:
        result = when.date()
    else:
        result = when.astimezone(tz).date()
    if pending and result > today:
        result = today
    return result


def transaction_rows(user_id: Any, account: dict[str, Any], *, include_pending: bool) -> list[dict[str, Any]]:
    """Convert SimpleFIN transactions of one account into preview rows."""
    rows: list[dict[str, Any]] = []
    acct_id = str(account.get("id"))
    for t in account.get("transactions") or []:
        if not isinstance(t, dict):
            continue
        pending = is_pending_transaction(t)
        if pending and not include_pending:
            continue
        txn_id = t.get("id")
        occurred = transaction_date(t)
        cents = parse_amount_cents(t.get("amount"))
        payee = t.get("payee") or t.get("description")
        memo = t.get("memo")
        if memo is None and t.get("payee") and t.get("description") and t.get("payee") != t.get("description"):
            memo = t.get("description")
        row: dict[str, Any] = {
            "simplefin_id": str(txn_id) if txn_id is not None else None,
            "occurred_on": occurred,
            "merchant": (str(payee).strip()[:200] or None) if payee is not None else None,
            "memo": (str(memo).strip()[:500] or None) if memo is not None else None,
            "kind": None,
            "total_cents": None,
            "amount_cents": cents,
            "pending": pending,
            "is_pending": pending,
            "is_transfer": is_liquidity_transfer(
                (str(payee).strip()[:200] or None) if payee is not None else None,
                (str(memo).strip()[:500] or None) if memo is not None else None,
            ),
            "import_hash": None,
            "is_duplicate": False,
            "error": None,
        }
        if txn_id is None:
            row["error"] = "Transaction has no id"
        elif cents is None:
            row["error"] = "Could not parse amount"
        elif cents == 0:
            row["error"] = "Zero-amount transaction skipped"
        else:
            row["kind"] = "income" if cents > 0 else "expense"
            row["total_cents"] = abs(cents)
            row["import_hash"] = compute_import_hash(user_id, acct_id, str(txn_id))
        rows.append(row)
    rows.sort(key=lambda r: (r["occurred_on"] or date.min), reverse=True)
    return rows
