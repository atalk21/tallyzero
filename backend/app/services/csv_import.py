"""CSV parsing helpers for transaction import (stdlib csv + Decimal only)."""

import csv
import hashlib
import io
import re
from datetime import date, datetime
from decimal import Decimal, InvalidOperation

MAX_ROWS = 10_000

HEADER_CANDIDATES: dict[str, list[str]] = {
    "date": ["date", "posted date", "transaction date", "posting date", "post date", "occurred on"],
    "merchant": ["merchant", "description", "payee", "name", "details", "merchant name"],
    "amount": ["amount", "transaction amount", "value"],
    "debit": ["debit", "withdrawal", "withdrawals", "money out"],
    "credit": ["credit", "deposit", "deposits", "money in"],
    "memo": ["memo", "notes", "note", "comment", "comments"],
    "kind": ["type", "kind", "transaction type", "debit/credit"],
}

DATE_FORMATS = [
    "%Y-%m-%d",
    "%Y/%m/%d",
    "%m/%d/%Y",
    "%m/%d/%y",
    "%m-%d-%Y",
    "%d-%b-%Y",
    "%b %d, %Y",
    "%d %b %Y",
]


class CsvError(ValueError):
    pass


def _norm_header(h: str) -> str:
    return re.sub(r"\s+", " ", h.strip().lower().lstrip("\ufeff"))


def read_csv(text: str) -> tuple[list[str], list[list[str]]]:
    text = text.lstrip("\ufeff")
    sample = text[:4096]
    try:
        dialect = csv.Sniffer().sniff(sample, delimiters=",;\t|")
    except csv.Error:
        dialect = csv.excel
    reader = csv.reader(io.StringIO(text), dialect)
    rows = [r for r in reader if any(cell.strip() for cell in r)]
    if not rows:
        raise CsvError("CSV is empty")
    headers = [h.strip().lstrip("\ufeff") for h in rows[0]]
    data = rows[1:]
    if len(data) > MAX_ROWS:
        raise CsvError(f"CSV has more than {MAX_ROWS} rows")
    return headers, data


def suggest_mapping(headers: list[str]) -> dict[str, str | None]:
    normed = {_norm_header(h): h for h in headers}
    mapping: dict[str, str | None] = {}
    for field, candidates in HEADER_CANDIDATES.items():
        mapping[field] = next((normed[c] for c in candidates if c in normed), None)
    return mapping


def parse_amount_cents(raw: str) -> int:
    """Parse a money string into signed integer cents using Decimal (never floats)."""
    s = (raw or "").strip()
    if not s:
        raise CsvError("amount is empty")
    negative = False
    if s.startswith("(") and s.endswith(")"):
        negative = True
        s = s[1:-1].strip()
    s = s.replace("$", "").replace(",", "").replace(" ", "").replace("USD", "")
    if s.startswith("+"):
        s = s[1:]
    elif s.startswith("-"):
        negative = not negative
        s = s[1:]
    if s.endswith("-"):  # trailing minus, e.g. "15.00-"
        negative = not negative
        s = s[:-1]
    if not re.fullmatch(r"\d*(\.\d*)?", s) or s in ("", "."):
        raise CsvError(f"invalid amount {raw!r}")
    try:
        value = Decimal(s)
    except InvalidOperation as exc:
        raise CsvError(f"invalid amount {raw!r}") from exc
    cents = value * 100
    if cents != cents.to_integral_value():
        raise CsvError(f"amount {raw!r} has fractions of a cent")
    result = int(cents)
    return -result if negative else result


def parse_date(raw: str, fmt: str | None = None) -> date:
    s = (raw or "").strip()
    if not s:
        raise CsvError("date is empty")
    formats = [fmt] if fmt else DATE_FORMATS
    for f in formats:
        try:
            return datetime.strptime(s, f).date()
        except ValueError:
            continue
    if not fmt:
        try:
            return datetime.fromisoformat(s).date()
        except ValueError:
            pass
    raise CsvError(f"unrecognized date {raw!r}")


def normalize_merchant(merchant: str | None) -> str:
    return re.sub(r"\s+", " ", (merchant or "").strip().lower())


def compute_import_hash(
    user_id, occurred_on: date, merchant: str | None, kind: str, total_cents: int, occurrence: int
) -> str:
    key = "|".join(
        [str(user_id), occurred_on.isoformat(), normalize_merchant(merchant), kind, str(total_cents), str(occurrence)]
    )
    return hashlib.sha256(key.encode("utf-8")).hexdigest()
