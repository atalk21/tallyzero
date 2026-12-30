"""CSV and AI-context exports.

Every query is filtered by the requesting user's id. Only budget data (budgets, groups,
line items, transactions, splits, recurring bills) is read, so account secrets such as
password hashes, 2FA secrets, recovery codes, sessions and bank-sync credentials can
never reach an export.

All arithmetic is integer cents; conversion to decimal dollars or "$1,234.56" text
happens only while serialising.
"""

from __future__ import annotations

import csv
import io
from collections.abc import Sequence
import re
import json
import uuid
from datetime import date, datetime, timezone

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.core.problems import ProblemException
from app.models import Budget, RecurringBill, Transaction, TransactionSplit, LineItem, CategoryGroup
from app.services import budgets as bsvc

SCOPES = ("month", "last_3_months", "last_6_months", "last_12_months", "all")
DEFAULT_SCOPE = "last_3_months"
SCOPE_MONTHS = {"last_3_months": 3, "last_6_months": 6, "last_12_months": 12}
MONTH_NAMES = [
    "January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December",
]

METHODOLOGY = [
    "TallyZero is a zero-based budgeting app: every dollar of monthly planned income is given a job "
    "(an expense, savings or sinking-fund line item) until nothing is left unassigned.",
    "Left to Budget = Planned Income - Planned Expenses & Savings. The target is $0.00; a positive "
    "value means income is still unassigned, a negative value means more is planned than income.",
    "Checking Balance (reconciliation) = Starting Checking Balance + Actual Income Received "
    "- Actual Expenses Paid + Transfers In - Transfers Out.",
    "Pending bank transactions (is_pending=true) imported from SimpleFIN are tracked and updated "
    "in place when they post, so Checking Balance reconciles to the bank's Available Balance "
    "rather than only its posted Actual balance.",
    "Refunds (kind=refund) are money returned against an expense or savings line item. They are "
    "stored as positive amounts but subtract from that line item's Actual, from Actual Expenses "
    "Paid and from spending reports, and they add back to Checking Balance. They never count as income.",
    "Liquidity / savings transfers (is_transfer=true, such as moving money to or from a savings "
    "share for timing) adjust Checking Balance without counting as budget income, budget spending, "
    "or line-item actuals. Loan payments are regular expenses (is_transfer=false).",
    "Line item Remaining = Planned - Actual. A negative Remaining means the line is over budget.",
    "Sinking funds set money aside for irregular expenses. Their unused balance carries forward: "
    "next month's carryover = this month's carryover + planned - actual, so a sinking fund's "
    "available balance = carryover + planned - spent.",
    "A transaction may be split across several line items; split amounts always add up to the "
    "transaction total.",
    "All amounts are exact, computed from integer cents (no floating-point rounding).",
]


# ------------------------------------------------------------------ reporting period
PERIOD_COMPLETE = "complete"
PERIOD_IN_PROGRESS = "in_progress"
PERIOD_FUTURE = "future"
PERIOD_LABELS = {
    PERIOD_COMPLETE: "Complete",
    PERIOD_IN_PROGRESS: "In progress (month-to-date)",
    PERIOD_FUTURE: "Future budget",
}
CHANGE_CALCULATED = "calculated"
CHANGE_MTD = "month_to_date"
CHANGE_NA = "not_yet_available"


def today_utc() -> date:
    return datetime.now(timezone.utc).date()


def period_status(year: int, month: int, as_of: date) -> str:
    if (year, month) < (as_of.year, as_of.month):
        return PERIOD_COMPLETE
    if (year, month) == (as_of.year, as_of.month):
        return PERIOD_IN_PROGRESS
    return PERIOD_FUTURE


def reporting_period_note(months: list[dict], as_of: date) -> str:
    """Plain-English statement of which included months are in progress or still in the future."""
    parts: list[str] = []
    in_prog = [month_label(m["year"], m["month"]) for m in months
               if period_status(m["year"], m["month"], as_of) == PERIOD_IN_PROGRESS]
    future = [month_label(m["year"], m["month"]) for m in months
              if period_status(m["year"], m["month"], as_of) == PERIOD_FUTURE]
    complete = [m for m in months if period_status(m["year"], m["month"], as_of) == PERIOD_COMPLETE]
    if in_prog:
        parts.append(f"{_join_names(in_prog)} {'is an' if len(in_prog) == 1 else 'are'} in-progress "
                     f"month{'' if len(in_prog) == 1 else 's'} (month-to-date through {as_of.isoformat()})")
    if future:
        parts.append(f"{_join_names(future)} {'is a' if len(future) == 1 else 'are'} future "
                     f"budget{'' if len(future) == 1 else 's'} with planned amounts only")
    if not parts:
        if complete:
            return (f"Reporting period note: all included months are complete as of {as_of.isoformat()}; "
                    "actuals reflect full months.")
        return f"Reporting period note: no budget months are included (as of {as_of.isoformat()})."
    note = "Reporting period note: " + "; ".join(parts) + "."
    if complete:
        note += " Earlier included months are complete."
    note += (" Month-over-month spending change is only calculated between two complete months that both "
             "have actual transactions; otherwise it is shown as Month-to-date or Not yet available.")
    return note


def _join_names(names: list[str]) -> str:
    if len(names) <= 1:
        return "".join(names)
    return ", ".join(names[:-1]) + " and " + names[-1]


# ------------------------------------------------------------------ AI-export text sanitising
_TAG_STOP = r"(?:CO\s*ID|IND\s*ID|ID|TRACE|TRN|SEC|CONF|REF|AUTH|ACCT|CARD|PPD|CCD|WEB|TEL|CTX|ARC|BOC|POP|POS|RCK|IAT)"
_AI_REDACT_PATTERNS = [
    re.compile(r"\bINDN\s*[:#]?\s*.*?(?=\s+" + _TAG_STOP + r"\b|$)", re.I),
    re.compile(r"\bINDIVIDUAL\s+NAME\s*[:#]?\s*.*?(?=\s+" + _TAG_STOP + r"\b|$)", re.I),
    re.compile(r"\bMEMBER\s+NAME\s*[:#]?\s*.*?(?=\s+" + _TAG_STOP + r"\b|$)", re.I),
    re.compile(r"\bACCT\s+HOLDER\s*[:#]?\s*.*?(?=\s+" + _TAG_STOP + r"\b|$)", re.I),
    re.compile(r"\bPAYEE\s+NAME\s*[:#]?\s*.*?(?=\s+" + _TAG_STOP + r"\b|$)", re.I),
    re.compile(r"\bNAME\s*:\s*.*?(?=\s+" + _TAG_STOP + r"\b|$)", re.I),
    re.compile(r"\bTRACE\b\s*#?\s*[:=]?\s*(?=[A-Z0-9-]*\d)[A-Z0-9-]+", re.I),
    re.compile(r"\bTRN\s*[:#]\s*[A-Z0-9-]+", re.I),
    re.compile(r"\bCO\s*ID\s*[:#]?\s*[A-Z0-9-]+", re.I),
    re.compile(r"\bIND\s*ID\s*[:#]?\s*[A-Z0-9-]+", re.I),
    re.compile(r"\bSEC\b\s*[:#]?\s*[A-Z]+\b", re.I),
    re.compile(r"\bCONF(?:IRMATION)?\b\s*#?\s*[:=]?\s*(?=[A-Z0-9-]*\d)[A-Z0-9-]+", re.I),
    re.compile(r"\bREF(?:ERENCE)?\b\s*#?\s*[:=]?\s*(?=[A-Z0-9-]*\d)[A-Z0-9-]+", re.I),
    re.compile(r"\bAUTH(?:ORIZATION)?\b\s*#?\s*[:=]?\s*(?=[A-Z0-9-]*\d)[A-Z0-9-]+", re.I),
    re.compile(r"\bCHECK\b\s*#?\s*\d{3,}", re.I),
    re.compile(r"\bACCT\s*#?\s*[:=]?\s*[X*\d-]+", re.I),
    re.compile(r"\bCARD\s*#?\s*[:=]?\s*[X*\d-]+", re.I),
    # masked account/card tails, only when introduced by account/card/ending-in wording
    re.compile(
        r"\b(?:ACCOUNT|ACCT|CARD|ENDING(?:\s+IN)?)\s*(?:NO\.?|NUMBER|#|:)?\s*(?:[X*]+\s*)?\d{2,6}\b", re.I
    ),
    re.compile(r"[X*]{2,}\d{2,6}\b"),
    re.compile(r"\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b", re.I),
    re.compile(r"(?<!\d)(?:\+?1[\s.-]?)?\(?\d{3}\)?[\s.-]?\d{3}[\s.-]?\d{4}(?!\d)"),
    re.compile(r"\d{8,}"),
]
_NAME_TOKEN_STOPWORDS = frozenset(
    {
        "the", "and", "for", "inc", "llc", "ltd", "org", "com", "net", "pay", "pos", "ach",
        "usa", "bank", "card", "auto", "bill", "home", "rent", "gas", "tax", "fee", "due",
        "user", "mail", "info", "admin", "acct", "from", "with", "this", "that",
        "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
    }
)
_AI_PRIVACY_SCRUB_NOTE = (
    "Before sharing, transaction payees/descriptions, transaction memos and split memos are automatically "
    "scrubbed: ACH trace numbers, bank reference/company/individual IDs (INDN, CO ID, IND ID, TRACE, TRN, "
    "SEC, CONF#, REF#, AUTH#), bank personal-name labels (INDIVIDUAL NAME, MEMBER NAME, ACCT HOLDER, "
    "PAYEE NAME, NAME:), account-owner personal names, check/account/card numbers, masked account tails, "
    "long numeric account/reference identifiers (8+ digits), email addresses and phone numbers are removed "
    "or replaced with [Name]. Your stored data and the CSV backup exports are not changed."
)


def _privacy_scrub_note(custom_redact_count: int = 0) -> str:
    if custom_redact_count > 0:
        suffix = (
            f" Additionally, {custom_redact_count} custom redaction "
            f"{'term was' if custom_redact_count == 1 else 'terms were'} applied via redact_names."
        )
        return _AI_PRIVACY_SCRUB_NOTE + suffix
    return _AI_PRIVACY_SCRUB_NOTE


def parse_redact_names(raw: str | None) -> list[str]:
    """Split comma- or newline-separated extra names/terms into clean strings."""
    if not raw:
        return []
    out: list[str] = []
    seen: set[str] = set()
    for chunk in re.split(r"[,\r\n]+", raw):
        term = re.sub(r"\s+", " ", chunk).strip()
        if term and term.lower() not in seen:
            seen.add(term.lower())
            out.append(term)
    return out


def extract_user_name_terms(display_name: str | None, email: str | None) -> list[str]:
    """Extract candidate personal-name phrases/tokens from a user's display name and email."""
    terms: list[str] = []
    seen: set[str] = set()

    def _add(val: str) -> None:
        v = re.sub(r"\s+", " ", val).strip()
        if len(v) >= 3 and v.lower() not in seen:
            seen.add(v.lower())
            terms.append(v)

    if display_name and display_name.strip():
        _add(display_name)

    if email and "@" in email:
        local = email.split("@", 1)[0].strip()
        if any(sep in local for sep in (".", "_", "-")):
            raw_parts = [p for p in re.split(r"[._-]+", local) if p]
            alpha_parts: list[str] = []
            for p in raw_parts:
                m = re.match(r"^[A-Za-z]+", p)
                if m and len(m.group(0)) >= 3 and m.group(0).lower() not in _NAME_TOKEN_STOPWORDS:
                    alpha_parts.append(m.group(0))
            if len(alpha_parts) >= 2:
                _add(" ".join(alpha_parts))
            for part in alpha_parts:
                _add(part)

    return terms


def build_name_patterns(extra_names: Sequence[str] | None) -> list[re.Pattern[str]]:
    """Compile case-insensitive word-boundary regexes for personal names (full, reversed, parts)."""
    if not extra_names:
        return []
    raw_regexes: list[tuple[int, str]] = []
    seen_expr: set[str] = set()

    def _push(expr: str, weight: int) -> None:
        if expr not in seen_expr:
            seen_expr.add(expr)
            raw_regexes.append((weight, expr))

    for entry in extra_names:
        cleaned = re.sub(r"\s+", " ", str(entry)).strip()
        if len(cleaned) < 3:
            continue
        # Full phrase (flexible whitespace)
        words = [w for w in cleaned.split(" ") if w]
        if len(words) >= 2:
            phrase_expr = r"\b" + r"\s+".join(re.escape(w) for w in words) + r"\b"
            _push(phrase_expr, len(cleaned) + 20)
            # Reversed LAST, FIRST and LAST FIRST
            first, last = words[0], words[-1]
            rev_comma = r"\b" + re.escape(last) + r"\s*,\s*" + re.escape(first) + r"\b"
            rev_space = r"\b" + re.escape(last) + r"\s+" + re.escape(first) + r"\b"
            _push(rev_comma, len(last) + len(first) + 15)
            _push(rev_space, len(last) + len(first) + 14)
            if len(words) > 2:
                first_last = r"\b" + re.escape(first) + r"\s+" + re.escape(last) + r"\b"
                _push(first_last, len(first) + len(last) + 14)
                rev_full = (
                    r"\b" + re.escape(last) + r"\s*,\s*" + r"\s+".join(re.escape(w) for w in words[:-1]) + r"\b"
                )
                _push(rev_full, len(cleaned) + 18)
        else:
            single = words[0]
            if single.lower() not in _NAME_TOKEN_STOPWORDS:
                _push(r"\b" + re.escape(single) + r"\b", len(single))

        # Individual alpha name parts (length >= 3)
        for token in re.findall(r"[A-Za-z][A-Za-z'-]{2,}", cleaned):
            t_low = token.lower()
            if len(token) >= 3 and t_low not in _NAME_TOKEN_STOPWORDS:
                _push(r"\b" + re.escape(token) + r"\b", len(token))

    # Longest patterns first so full names become a single [Name]
    raw_regexes.sort(key=lambda item: (-item[0], item[1]))
    return [re.compile(expr, re.I) for _, expr in raw_regexes]


# Uppercase words that can legitimately follow a comma/colon/slash in bank memos and that
# could also be a truncated personal name; these are left alone unless they directly follow
# an already-scrubbed [Name] token.
_TRUNCATED_NAME_SAFE_WORDS = frozenset(
    {
        "will", "mark", "bill", "rose", "grace", "hope", "jack", "jean", "dean", "drew", "earl",
        "gene", "glen", "rick", "ross", "wade", "carl", "dale", "paul", "troy", "chase",
        "robin", "frank", "penny", "holly", "april", "june", "august", "mason", "taylor",
        "chris", "rich", "lane", "page", "reed", "park", "ford", "wood", "stone", "cash",
        "card", "bank", "loan", "payment", "transfer", "deposit", "check", "checking",
        "savings", "share", "draft", "credit", "debit", "purchase", "online", "mobile",
        "store", "market", "shop", "from", "with", "paid", "sent", "memo", "ref", "date",
    }
)


def truncated_name_prefixes(extra_names: Sequence[str] | None) -> list[str]:
    """Uppercase-able truncated prefixes (length >= 4, shorter than the part) of each name part."""
    out: set[str] = set()
    for entry in extra_names or []:
        for token in re.findall(r"[A-Za-z]{5,}", str(entry)):
            if token.lower() in _NAME_TOKEN_STOPWORDS:
                continue
            for n in range(4, len(token)):
                out.add(token[:n].upper())
    return sorted(out, key=lambda p: (-len(p), p))


def scrub_truncated_name_fragments(text: str, prefixes: Sequence[str]) -> str:
    """Remove bank-truncated uppercase name fragments that follow a comma, colon or slash.

    ACH memos often write the account holder as "LAST,FIRST" cut to a few letters, e.g.
    "BROKERAGE MORGAN,ALEXA". Only ALL-CAPS fragments directly after ",", ":" or "/" are
    considered, and a fragment that is also a common word is only removed when it follows an
    already scrubbed [Name] (e.g. "[Name],WILL").
    """
    if not prefixes or not text:
        return text
    s = text
    for pref in prefixes:
        safe = pref.lower() in _TRUNCATED_NAME_SAFE_WORDS
        lead = r"(\[Name\]\s*[,:/]\s*)" if safe else r"((?:\[Name\]|[A-Za-z]+)?\s*[,:/]\s*|(?<=\[Name\]))"
        pat = re.compile(lead + re.escape(pref) + r"(?![A-Za-z])")

        def _repl(m: re.Match[str]) -> str:
            before = m.group(1)
            return "[Name]" if "[Name]" in before else before + "[Name]"

        s = pat.sub(_repl, s)
    return s


def sanitize_text_for_ai(
    text: str | None,
    extra_names: Sequence[str] | None = None,
    *,
    _compiled_names: Sequence[re.Pattern[str]] | None = None,
) -> str | None:
    """Remove ACH metadata, long identifiers, contact details and personal names for AI exports.

    Pure function: never touches stored data. Returns None for None, and "[Redacted]" when
    scrubbing would leave nothing readable.
    """
    if text is None:
        return None
    original = str(text)
    if not original.strip():
        return original
    s = original
    for pat in _AI_REDACT_PATTERNS:
        s = pat.sub(" ", s)
    name_pats = _compiled_names if _compiled_names is not None else build_name_patterns(extra_names)
    for pat in name_pats:
        s = pat.sub("[Name]", s)
    if name_pats:
        s = scrub_truncated_name_fragments(s, truncated_name_prefixes(extra_names))
        # Collapse adjacent [Name] tokens (e.g. "[Name], [Name]" or "[Name] [Name]")
        s = re.sub(r"\[Name\](?:\s*[,/-]?\s*\[Name\])+", "[Name]", s)
    s = re.sub(r"\s+", " ", s).strip()
    # drop separators left dangling between or at the ends of the text
    s = re.sub(r"^[\s:;,#|/-]+", "", s)
    s = re.sub(r"[\s:;,#|/-]+$", "", s)
    s = re.sub(r"\s+", " ", s).strip()
    if not re.search(r"[A-Za-z0-9]", s):
        return "[Redacted]"
    return s


# ------------------------------------------------------------------ formatting
def money(cents: int, currency: str = "USD") -> str:
    """Integer cents -> '$1,234.56' / '-$42.10' (integer arithmetic only)."""
    neg = cents < 0
    a = abs(cents)
    sym = "$" if currency == "USD" else f"{currency} "
    return f"{'-' if neg else ''}{sym}{a // 100:,}.{a % 100:02d}"


def signed_money(cents: int, currency: str = "USD") -> str:
    return ("+" if cents > 0 else "") + money(cents, currency)


def dollars(cents: int) -> str:
    """Integer cents -> plain decimal for CSV, e.g. -4210 -> '-42.10'."""
    neg = cents < 0
    a = abs(cents)
    return f"{'-' if neg else ''}{a // 100}.{a % 100:02d}"


def percent_tenths(part: int, whole: int) -> int | None:
    """part/whole as percent in tenths (rounded half away from zero), or None if whole <= 0."""
    if whole <= 0:
        return None
    num = part * 1000
    q, r = divmod(abs(num), whole)
    if r * 2 >= whole:
        q += 1
    return -q if num < 0 else q


def fmt_tenths(t: int | None) -> str:
    if t is None:
        return ""
    neg = t < 0
    a = abs(t)
    return f"{'-' if neg else ''}{a // 10}.{a % 10}"


def fmt_percent(t: int | None) -> str:
    return "n/a" if t is None else f"{fmt_tenths(t)}%"


def month_key(year: int, month: int) -> str:
    return f"{year:04d}-{month:02d}"


def month_label(year: int, month: int) -> str:
    return f"{MONTH_NAMES[month - 1]} {year}"


def shift(year: int, month: int, delta: int) -> tuple[int, int]:
    idx = year * 12 + (month - 1) + delta
    return idx // 12, idx % 12 + 1


_PLAIN_NUMBER = re.compile(r"^-\s?\$?\d[\d,]*(\.\d+)?$")
_FORMULA_PREFIXES = ("=", "+", "@", "\t", "\r", "\n")


def csv_safe(value: str | None) -> str:
    """Neutralise spreadsheet formula injection in free-text cells.

    Prefixes an apostrophe when the text starts with =, +, @, tab, CR or LF, or with '-'
    that is not simply the start of a negative number. Numeric columns are never passed here.
    """
    if value is None:
        return ""
    s = str(value)
    if not s:
        return s
    stripped = s.lstrip(" ")
    probe = stripped or s
    if probe.startswith(_FORMULA_PREFIXES):
        return "'" + s
    if probe.startswith("-") and not _PLAIN_NUMBER.match(probe):
        return "'" + s
    return s


def md_cell(value: str | None) -> str:
    if value is None:
        return ""
    return str(value).replace("\\", "\\\\").replace("|", "\\|").replace("\r", " ").replace("\n", " ")


# ------------------------------------------------------------------ scope
class ExportScope:
    def __init__(self, scope: str, anchor: tuple[int, int] | None, start: tuple[int, int] | None,
                 end: tuple[int, int] | None, budgets: list[Budget], label: str):
        self.scope = scope
        self.anchor = anchor
        self.start = start
        self.end = end
        self.budgets = budgets
        self.label = label


def _validate_period(year: int | None, month: int | None) -> None:
    if (year is None) != (month is None):
        raise ProblemException(422, "Provide both year and month, or neither")
    if year is not None and not (1970 <= year <= 2200):
        raise ProblemException(422, "year must be between 1970 and 2200")
    if month is not None and not (1 <= month <= 12):
        raise ProblemException(422, "month must be between 1 and 12")


async def resolve_scope(
    db: AsyncSession, user_id: uuid.UUID, scope: str | None, year: int | None, month: int | None
) -> ExportScope:
    scope = scope or DEFAULT_SCOPE
    if scope not in SCOPES:
        raise ProblemException(422, f"scope must be one of: {', '.join(SCOPES)}")
    _validate_period(year, month)

    live = list(
        (
            await db.execute(
                select(Budget)
                .where(Budget.user_id == user_id, Budget.deleted_at.is_(None))
                .order_by(Budget.year, Budget.month)
            )
        ).scalars()
    )

    if scope == "all":
        label = "all"
        if live:
            label = f"all ({month_key(live[0].year, live[0].month)} to {month_key(live[-1].year, live[-1].month)})"
        return ExportScope(
            scope, None,
            (live[0].year, live[0].month) if live else None,
            (live[-1].year, live[-1].month) if live else None,
            live, label,
        )

    if year is not None:
        anchor = (year, month)  # type: ignore[assignment]
    elif live:
        anchor = (live[-1].year, live[-1].month)
    else:
        today = date.today()
        anchor = (today.year, today.month)

    if scope == "month":
        start = end = anchor
    else:
        end = anchor
        start = shift(anchor[0], anchor[1], -(SCOPE_MONTHS[scope] - 1))

    s_idx = start[0] * 12 + start[1]
    e_idx = end[0] * 12 + end[1]
    chosen = [b for b in live if s_idx <= b.year * 12 + b.month <= e_idx]
    if scope == "month":
        label = month_key(*anchor)
    else:
        label = f"{scope}-ending-{month_key(*anchor)}"
    return ExportScope(scope, anchor, start, end, chosen, label)


def filename_tag(sc: ExportScope) -> str:
    if sc.scope == "month" and sc.anchor:
        return f"month-{month_key(*sc.anchor)}"
    if sc.scope == "all":
        return "all"
    return f"{sc.scope}-ending-{month_key(*sc.anchor)}" if sc.anchor else sc.scope


# ------------------------------------------------------------------ data loading
async def load_transactions(db: AsyncSession, user_id: uuid.UUID, budget_ids: list[uuid.UUID]) -> list[dict]:
    if not budget_ids:
        return []
    txs = list(
        (
            await db.execute(
                select(Transaction)
                .where(
                    Transaction.user_id == user_id,
                    Transaction.budget_id.in_(budget_ids),
                    Transaction.deleted_at.is_(None),
                )
                .order_by(Transaction.occurred_on.desc(), Transaction.id.desc())
            )
        ).scalars()
    )
    if not txs:
        return []
    rows = (
        await db.execute(
            select(TransactionSplit, LineItem, CategoryGroup)
            .join(LineItem, LineItem.id == TransactionSplit.line_item_id)
            .join(CategoryGroup, CategoryGroup.id == LineItem.group_id)
            .where(
                TransactionSplit.user_id == user_id,
                TransactionSplit.transaction_id.in_([t.id for t in txs]),
                LineItem.user_id == user_id,
                CategoryGroup.user_id == user_id,
            )
            .order_by(CategoryGroup.sort_order, LineItem.sort_order, TransactionSplit.created_at, TransactionSplit.id)
        )
    ).all()
    splits_by_tx: dict[uuid.UUID, list[dict]] = {}
    for sp, li, g in rows:
        splits_by_tx.setdefault(sp.transaction_id, []).append(
            {
                "line_item": li.name,
                "group": g.name,
                "group_kind": g.kind,
                "amount_cents": sp.amount_cents,
                "memo": sp.memo,
            }
        )
    out = []
    for t in txs:
        sps = splits_by_tx.get(t.id, [])
        out.append(
            {
                "id": t.id,
                "budget_id": t.budget_id,
                "date": t.occurred_on,
                "payee": t.merchant or "",
                "kind": t.kind,
                "total_cents": t.total_cents,
                "is_transfer": bool(t.is_transfer),
                "is_pending": bool(t.is_pending),
                "memo": t.memo or "",
                "splits": sps,
                "is_split": len(sps) > 1,
            }
        )
    return out


async def load_recurring(db: AsyncSession, user_id: uuid.UUID) -> list[RecurringBill]:
    return list(
        (
            await db.execute(
                select(RecurringBill)
                .where(RecurringBill.user_id == user_id, RecurringBill.deleted_at.is_(None))
                .order_by(RecurringBill.due_day, RecurringBill.name)
            )
        ).scalars()
    )


async def build_dataset(db: AsyncSession, user_id: uuid.UUID, sc: ExportScope) -> dict:
    details = await bsvc.build_details(db, user_id, sc.budgets)
    details.sort(key=lambda d: (d["year"], d["month"]))
    txs = await load_transactions(db, user_id, [b.id for b in sc.budgets])
    bills = await load_recurring(db, user_id)
    currency = sc.budgets[-1].currency_code if sc.budgets else "USD"
    return {"scope": sc, "months": details, "transactions": txs, "bills": bills, "currency": currency}


# ------------------------------------------------------------------ CSV
TX_COLUMNS = [
    "date", "budget_month", "payee", "kind", "is_transfer", "is_pending", "amount", "category_group", "line_item",
    "is_split", "transaction_total", "memo",
]
BUDGET_COLUMNS = [
    "budget_month", "group_name", "group_kind", "line_item", "is_sinking_fund", "carryover",
    "planned", "actual", "remaining", "percent_used",
]


def _csv(rows: list[list[str]], header: list[str]) -> str:
    buf = io.StringIO()
    w = csv.writer(buf, lineterminator="\r\n")
    w.writerow(header)
    w.writerows(rows)
    return buf.getvalue()


def transactions_csv(ds: dict) -> str:
    month_by_budget = {m["id"]: month_key(m["year"], m["month"]) for m in ds["months"]}
    rows: list[list[str]] = []
    for t in ds["transactions"]:
        memo = t["memo"]
        for sp in t["splits"] or [{"group": "", "line_item": "", "amount_cents": t["total_cents"], "memo": None}]:
            row_memo = memo
            if sp.get("memo"):
                row_memo = f"{memo} | {sp['memo']}" if memo else sp["memo"]
            rows.append(
                [
                    t["date"].isoformat(),
                    month_by_budget.get(t["budget_id"], ""),
                    csv_safe(t["payee"]),
                    t["kind"],
                    "true" if t["is_transfer"] else "false",
                    "true" if t["is_pending"] else "false",
                    dollars(sp["amount_cents"]),
                    csv_safe(sp["group"]),
                    csv_safe(sp["line_item"]),
                    "true" if t["is_split"] else "false",
                    dollars(t["total_cents"]),
                    csv_safe(row_memo),
                ]
            )
    return _csv(rows, TX_COLUMNS)


def budget_csv(ds: dict) -> str:
    rows: list[list[str]] = []
    for m in ds["months"]:
        for g in m["groups"]:
            for li in g["line_items"]:
                rows.append(
                    [
                        month_key(m["year"], m["month"]),
                        csv_safe(g["name"]),
                        g["kind"],
                        csv_safe(li["name"]),
                        "true" if li["is_sinking_fund"] else "false",
                        dollars(li["sinking_carryover_cents"] if li["is_sinking_fund"] else 0),
                        dollars(li["planned_cents"]),
                        dollars(li["actual_cents"]),
                        dollars(li["remaining_cents"]),
                        fmt_tenths(percent_tenths(li["actual_cents"], li["planned_cents"])),
                    ]
                )
    return _csv(rows, BUDGET_COLUMNS)


# ------------------------------------------------------------------ analysis
def _months_with_actuals(ds: dict) -> set:
    """Budget ids that have at least one live transaction, or a non-zero actual amount."""
    ids = {t["budget_id"] for t in ds["transactions"]}
    for m in ds["months"]:
        if m["actual_spent_cents"] != 0 or m["actual_income_cents"] != 0:
            ids.add(m["id"])
    return ids


def _month_summaries(ds: dict, as_of: date | None = None) -> list[dict]:
    """Per-month overview rows with period status and a non-misleading spending change.

    Spending change vs the previous included month is "calculated" only when both months are
    complete and both have actuals; "month_to_date" when this month is in progress and has
    actuals; otherwise "not_yet_available". The numeric change is only filled when calculated.
    """
    ref = as_of or today_utc()
    with_actuals = _months_with_actuals(ds)
    out = []
    prev: dict | None = None
    for m in ds["months"]:
        spent = m["actual_spent_cents"]
        status = period_status(m["year"], m["month"], ref)
        has_actuals = m["id"] in with_actuals
        change = change_pct = None
        if prev is None:
            ch_status = CHANGE_NA
        elif not has_actuals or status == PERIOD_FUTURE:
            ch_status = CHANGE_NA
        elif status == PERIOD_IN_PROGRESS:
            ch_status = CHANGE_MTD if prev["has_actuals"] else CHANGE_NA
        elif not prev["has_actuals"] or prev["period_status"] != PERIOD_COMPLETE:
            ch_status = CHANGE_NA
        else:
            ch_status = CHANGE_CALCULATED
            change = spent - prev["spent"]
            change_pct = percent_tenths(change, prev["spent"])
        out.append(
            {
                "month": month_key(m["year"], m["month"]),
                "label": month_label(m["year"], m["month"]),
                "period_start_date": m["period_start_date"].isoformat() if m.get("period_start_date") else None,
                "planned_income_cents": m["planned_income_cents"],
                "actual_income_cents": m["actual_income_cents"],
                "planned_expense_cents": m["planned_expense_cents"],
                "planned_savings_cents": m["planned_savings_cents"],
                "planned_outflow_cents": m["planned_outflow_cents"],
                "actual_spent_cents": spent,
                "left_to_budget_cents": m["left_to_budget_cents"],
                "status": m["status"],
                "starting_checking_balance_cents": m["starting_checking_balance_cents"],
                "transfer_in_cents": m["transfer_in_cents"],
                "transfer_out_cents": m["transfer_out_cents"],
                "net_transfers_cents": m["net_transfers_cents"],
                "checking_balance_cents": m["checking_balance_cents"],
                "spending_change_cents": change,
                "spending_change_percent_tenths": change_pct,
                "spending_change_pct": None if change_pct is None else fmt_tenths(change_pct),
                "spending_change_status": ch_status,
                "spending_change_display": _change_display(ch_status, change, change_pct, ds["currency"]),
                "period_status": status,
                "period_status_label": PERIOD_LABELS[status],
                "has_actual_transactions": has_actuals,
            }
        )
        prev = {"spent": spent, "has_actuals": has_actuals, "period_status": status}
    return out


def _change_display(ch_status: str, change: int | None, pct: int | None, cur: str) -> str:
    if ch_status == CHANGE_MTD:
        return "Month-to-date"
    if ch_status != CHANGE_CALCULATED or change is None:
        return "Not yet available"
    return signed_money(change, cur) + (f" ({'+' if pct > 0 else ''}{fmt_tenths(pct)}%)" if pct is not None else "")


FREQUENCY_LABELS = {"monthly": "Monthly", "semi_annual": "Semi-annual", "annual": "Annual"}
AMOUNT_BASIS = "Actual bill amount (paid per frequency); monthly budget contribution shown separately"


def _recurring_rows(ds: dict, as_of: date) -> list[dict]:
    rows = []
    for b in ds["bills"]:
        rows.append(
            {
                "name": b.name,
                "group": b.category_group_name,
                "due_day": b.due_day,
                "amount_cents": b.amount_cents,
                "is_active": b.is_active,
                "cadence": b.cadence,
                "frequency": FREQUENCY_LABELS.get(b.cadence, b.cadence),
                "due_month": b.due_month,
                "due_months": bsvc.due_months_for_bill(b.cadence, b.due_month),
                "next_due_date": bsvc.next_due_date_for_bill(
                    b.cadence, b.due_day, b.due_month, today=as_of
                ).isoformat(),
                "bill_amount_cents": b.amount_cents,
                "monthly_contribution_cents": bsvc.monthly_set_aside_cents(b.amount_cents, b.cadence),
                "budget_line_item": (
                    f"{(b.category_group_name or '').strip() or 'Bills'} / {b.line_item_name.strip()}"
                    if (getattr(b, "line_item_name", None) or "").strip()
                    else None
                ),
                "amount_basis": AMOUNT_BASIS,
            }
        )
    return rows


def _sanitized_highlights(
    ds: dict,
    *,
    compiled_names: Sequence[re.Pattern[str]] | None = None,
    redact_names: Sequence[str] | None = None,
) -> dict:
    h = _highlights(ds)
    for e in h["largest_expenses"]:
        e["payee"] = sanitize_text_for_ai(e["payee"], _compiled_names=compiled_names, extra_names=redact_names)
    return h


def _highlights(ds: dict) -> dict:
    cur = ds["currency"]
    by_group: dict[str, int] = {}
    over: list[dict] = []
    for m in ds["months"]:
        for g in m["groups"]:
            if g["kind"] in ("expense", "savings"):
                by_group[g["name"]] = by_group.get(g["name"], 0) + g["actual_cents"]
            for li in g["line_items"]:
                if g["kind"] != "income" and li["actual_cents"] > li["planned_cents"]:
                    over.append(
                        {
                            "month": month_key(m["year"], m["month"]),
                            "group": g["name"],
                            "line_item": li["name"],
                            "planned_cents": li["planned_cents"],
                            "actual_cents": li["actual_cents"],
                            "over_by_cents": li["actual_cents"] - li["planned_cents"],
                        }
                    )
    total = sum(by_group.values())
    top = sorted(by_group.items(), key=lambda kv: (-kv[1], kv[0]))[:10]
    top_groups = [
        {"group": name, "actual_cents": amt, "share_percent_tenths": percent_tenths(amt, total)}
        for name, amt in top
        if amt > 0
    ]
    over.sort(key=lambda o: (-o["over_by_cents"], o["month"]))
    largest = sorted(
        (t for t in ds["transactions"] if t["kind"] == "expense" and not t["is_transfer"]),
        key=lambda t: (-t["total_cents"], -t["date"].toordinal()),
    )[:10]
    month_by_budget = {m["id"]: month_key(m["year"], m["month"]) for m in ds["months"]}
    largest_out = [
        {
            "date": t["date"].isoformat(),
            "month": month_by_budget.get(t["budget_id"], ""),
            "payee": t["payee"],
            "amount_cents": t["total_cents"],
            "line_items": [sp["line_item"] for sp in t["splits"]],
        }
        for t in largest
    ]
    _ = cur
    return {"top_spending_groups": top_groups, "over_budget_line_items": over[:25], "largest_expenses": largest_out}


def _sinking_funds(ds: dict) -> list[dict]:
    out = []
    for m in ds["months"]:
        for g in m["groups"]:
            for li in g["line_items"]:
                if li["is_sinking_fund"]:
                    out.append(
                        {
                            "month": month_key(m["year"], m["month"]),
                            "group": g["name"],
                            "name": li["name"],
                            "carryover_cents": li["sinking_carryover_cents"],
                            "planned_cents": li["planned_cents"],
                            "spent_cents": li["actual_cents"],
                            "balance_cents": li["sinking_carryover_cents"] + li["planned_cents"] - li["actual_cents"],
                            "target_cents": li["sinking_target_cents"],
                        }
                    )
    return out


def _with_formatted(obj, currency: str):
    """Recursively add '<key without _cents>' formatted strings beside every '*_cents' integer."""
    if isinstance(obj, dict):
        out = {}
        for k, v in obj.items():
            out[k] = _with_formatted(v, currency)
            if k.endswith("_cents") and (isinstance(v, int) or v is None):
                out[k[: -len("_cents")]] = None if v is None else money(v, currency)
        return out
    if isinstance(obj, list):
        return [_with_formatted(x, currency) for x in obj]
    return obj


def _scope_info(sc: ExportScope) -> dict:
    return {
        "scope": sc.scope,
        "label": sc.label,
        "anchor_month": month_key(*sc.anchor) if sc.anchor else None,
        "start_month": month_key(*sc.start) if sc.start else None,
        "end_month": month_key(*sc.end) if sc.end else None,
        "months_included": [month_key(b.year, b.month) for b in sc.budgets],
    }


def exported_at_now() -> datetime:
    return datetime.now(timezone.utc).replace(microsecond=0)


# ------------------------------------------------------------------ JSON
def ai_context_json(
    ds: dict,
    exported_at: datetime,
    as_of: date | None = None,
    *,
    redact_names: Sequence[str] | None = None,
    custom_redact_count: int = 0,
) -> str:
    ref = as_of or today_utc()
    compiled_names = build_name_patterns(redact_names)
    cur = ds["currency"]
    sc: ExportScope = ds["scope"]
    txs_by_budget: dict[uuid.UUID, list[dict]] = {}
    for t in ds["transactions"]:
        txs_by_budget.setdefault(t["budget_id"], []).append(t)
    summaries = {s["month"]: s for s in _month_summaries(ds, ref)}

    months = []
    for m in ds["months"]:
        key = month_key(m["year"], m["month"])
        groups = []
        for g in m["groups"]:
            groups.append(
                {
                    "name": g["name"],
                    "kind": g["kind"],
                    "planned_cents": g["planned_cents"],
                    "actual_cents": g["actual_cents"],
                    "line_items": [
                        {
                            "name": li["name"],
                            "planned_cents": li["planned_cents"],
                            "actual_cents": li["actual_cents"],
                            "remaining_cents": li["remaining_cents"],
                            "percent_used": fmt_percent(percent_tenths(li["actual_cents"], li["planned_cents"]))
                            if li["planned_cents"] > 0 else None,
                            "is_sinking_fund": li["is_sinking_fund"],
                            "sinking_carryover_cents": li["sinking_carryover_cents"] if li["is_sinking_fund"] else 0,
                            "sinking_balance_cents": li["sinking_available_cents"],
                            "sinking_target_cents": li["sinking_target_cents"],
                            "due_day": li["due_day"],
                        }
                        for li in g["line_items"]
                    ],
                }
            )
        months.append(
            {
                "month": key,
                "label": month_label(m["year"], m["month"]),
                "period_status": summaries[key]["period_status"],
                "period_status_label": summaries[key]["period_status_label"],
                "summary": summaries[key],
                "groups": groups,
                "transactions": [
                    {
                        "date": t["date"].isoformat(),
                        "payee": sanitize_text_for_ai(t["payee"], _compiled_names=compiled_names, extra_names=redact_names),
                        "kind": t["kind"],
                        "is_transfer": t["is_transfer"],
                        "is_pending": t["is_pending"],
                        "amount_cents": t["total_cents"],
                        "is_split": t["is_split"],
                        "memo": sanitize_text_for_ai(t["memo"], _compiled_names=compiled_names, extra_names=redact_names),
                        "splits": [
                            {
                                "group": sp["group"],
                                "line_item": sp["line_item"],
                                "amount_cents": sp["amount_cents"],
                                "memo": sanitize_text_for_ai(sp["memo"], _compiled_names=compiled_names, extra_names=redact_names),
                            }
                            for sp in t["splits"]
                        ],
                    }
                    for t in txs_by_budget.get(m["id"], [])
                ],
            }
        )

    doc = {
        "schema_version": "tallyzero-ai-context/1",
        "exported_at": exported_at.isoformat().replace("+00:00", "Z"),
        "currency": cur,
        "methodology_context": {
            "summary": "Zero-based budgeting data exported from TallyZero for analysis by an AI assistant.",
            "rules": METHODOLOGY,
            "units": "Fields ending in _cents are integer cents; the matching field without _cents is the formatted amount.",
            "privacy": "Contains budget data only. No passwords, 2FA secrets, recovery codes, sessions or bank-sync credentials are included. "
            + _privacy_scrub_note(custom_redact_count),
            "recurring_bill_amounts": (
                "For each recurring bill, bill_amount is the full actual bill paid each time it is due "
                "(per its frequency); monthly_contribution is the monthly budget set-aside "
                "(bill amount for monthly bills, bill / 6 for semi-annual, bill / 12 for annual, rounded half up)."
            ),
        },
        "reporting_period": {
            "as_of_date": ref.isoformat(),
            "note": reporting_period_note(ds["months"], ref),
            "in_progress_months": [
                month_key(m["year"], m["month"]) for m in ds["months"]
                if period_status(m["year"], m["month"], ref) == PERIOD_IN_PROGRESS
            ],
            "future_months": [
                month_key(m["year"], m["month"]) for m in ds["months"]
                if period_status(m["year"], m["month"], ref) == PERIOD_FUTURE
            ],
            "period_status_values": dict(PERIOD_LABELS),
            "spending_change_status_values": {
                CHANGE_CALCULATED: "Both months are complete and have actuals; spending_change_pct is the calculated change.",
                CHANGE_MTD: "This month is in progress; its spending is month-to-date and not comparable to a full month.",
                CHANGE_NA: "This month (or the previous month) has no actual transactions yet, or this month is a future budget.",
            },
        },
        "scope": _scope_info(sc),
        "overview": _month_summaries(ds, ref),
        "highlights": _sanitized_highlights(ds, compiled_names=compiled_names, redact_names=redact_names),
        "recurring_bills": _recurring_rows(ds, ref),
        "sinking_funds": _sinking_funds(ds),
        "months": months,
    }
    return json.dumps(_with_formatted(doc, cur), indent=2, ensure_ascii=False) + "\n"


# ------------------------------------------------------------------ Markdown
def ai_context_markdown(
    ds: dict,
    exported_at: datetime,
    as_of: date | None = None,
    *,
    redact_names: Sequence[str] | None = None,
    custom_redact_count: int = 0,
) -> str:
    ref = as_of or today_utc()
    compiled_names = build_name_patterns(redact_names)
    cur = ds["currency"]
    sc: ExportScope = ds["scope"]
    M = lambda c: money(c, cur)  # noqa: E731
    L: list[str] = []
    info = _scope_info(sc)
    months = ds["months"]

    L.append("# TallyZero Budget Context for AI Assistants")
    L.append("")
    L.append("## 1. AI Context & Methodology")
    L.append("")
    L.append(f"- **Exported at (UTC):** {exported_at.isoformat().replace('+00:00', 'Z')}")
    covered = ", ".join(month_label(m["year"], m["month"]) for m in months) or "none (no budgets in this range)"
    rng = ""
    if info["start_month"] and info["end_month"]:
        rng = f" (range {info['start_month']} to {info['end_month']})"
    L.append(f"- **Scope:** {sc.scope}{rng}")
    L.append(f"- **Months covered:** {covered}")
    L.append(f"- **Currency:** {cur}")
    L.append(f"- **As of:** {ref.isoformat()}")
    L.append(f"- **{reporting_period_note(months, ref).replace(': ', ':** ', 1)}")
    L.append(
        "- **Privacy:** budget data only; no passwords, 2FA secrets, recovery codes, sessions or bank-sync credentials. "
        + _privacy_scrub_note(custom_redact_count)
    )
    L.append("")
    L.append("How TallyZero's zero-based budgeting works:")
    L.append("")
    for rule in METHODOLOGY:
        L.append(f"- {rule}")
    L.append("")

    summaries = _month_summaries(ds, ref)
    L.append("## 2. Cross-Month Overview")
    L.append("")
    if summaries:
        L.append("| Month | Period Status | Starting Balance | Planned Income | Actual Income | Planned Outflow | Actual Spending | Net Transfers | Left to Budget | Checking Balance | Spending Change |")
        L.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
        for s in summaries:
            ch = s["spending_change_display"]
            L.append(
                f"| {s['label']} | {s['period_status_label']} | {M(s['starting_checking_balance_cents'])} | {M(s['planned_income_cents'])} | {M(s['actual_income_cents'])} | "
                f"{M(s['planned_outflow_cents'])} | {M(s['actual_spent_cents'])} | {signed_money(s['net_transfers_cents'], cur)} | {M(s['left_to_budget_cents'])} | "
                f"{M(s['checking_balance_cents'])} | {ch} |"
            )
    else:
        L.append("_No budgets exist in the selected range._")
    L.append("")

    h = _sanitized_highlights(ds, compiled_names=compiled_names, redact_names=redact_names)
    L.append("## 3. Category & Spending Highlights")
    L.append("")
    L.append("### Top spending category groups")
    L.append("")
    if h["top_spending_groups"]:
        L.append("| Group | Actual | Share of spending |")
        L.append("|---|---:|---:|")
        for g in h["top_spending_groups"]:
            L.append(f"| {md_cell(g['group'])} | {M(g['actual_cents'])} | {fmt_percent(g['share_percent_tenths'])} |")
    else:
        L.append("_No spending recorded in this range._")
    L.append("")
    L.append("### Over-budget line items (actual greater than planned)")
    L.append("")
    if h["over_budget_line_items"]:
        L.append("| Month | Group | Line Item | Planned | Actual | Over By |")
        L.append("|---|---|---|---:|---:|---:|")
        for o in h["over_budget_line_items"]:
            L.append(
                f"| {o['month']} | {md_cell(o['group'])} | {md_cell(o['line_item'])} | {M(o['planned_cents'])} | "
                f"{M(o['actual_cents'])} | {M(o['over_by_cents'])} |"
            )
    else:
        L.append("_No line items went over budget in this range._")
    L.append("")
    L.append("### Largest individual expenses")
    L.append("")
    if h["largest_expenses"]:
        L.append("| Date | Payee | Amount | Line Item(s) |")
        L.append("|---|---|---:|---|")
        for e in h["largest_expenses"]:
            L.append(f"| {e['date']} | {md_cell(e['payee']) or '(no payee)'} | {M(e['amount_cents'])} | {md_cell(', '.join(e['line_items']))} |")
    else:
        L.append("_No expenses recorded in this range._")
    L.append("")

    L.append("## 4. Recurring Bills & Sinking Funds")
    L.append("")
    L.append("### Recurring bills")
    L.append("")
    L.append(
        "Bill Amount is the full actual bill paid each time it is due (per its Frequency). Monthly Contribution "
        "is the monthly budget set-aside (the full bill for monthly bills, 1/6 for semi-annual, 1/12 for annual). "
        "Next Due Date is the next occurrence on or after the as-of date."
    )
    L.append("")
    if ds["bills"]:
        L.append(
            "| Bill | Group | Frequency | Due Day | Due Month(s) | Next Due Date | Bill Amount | Monthly Contribution | Active | Budget Line Item |"
        )
        L.append("|---|---|---|---:|---|---|---:|---:|---|---|")
        for b in _recurring_rows(ds, ref):
            due_m = "Every month" if b["cadence"] == "monthly" else ", ".join(MONTH_NAMES[x - 1] for x in b["due_months"])
            L.append(
                f"| {md_cell(b['name'])} | {md_cell(b['group']) or '-'} | {b['frequency']} | {b['due_day']} | {due_m} | "
                f"{b['next_due_date']} | {M(b['bill_amount_cents'])} | {M(b['monthly_contribution_cents'])} | "
                f"{'yes' if b['is_active'] else 'no'} | {md_cell(b['budget_line_item']) or '-'} |"
            )
    else:
        L.append("_No recurring bills are set up._")
    L.append("")
    L.append("### Sinking funds")
    L.append("")
    funds = _sinking_funds(ds)
    if funds:
        L.append("| Month | Fund | Carryover | Planned | Spent | Current Balance | Target |")
        L.append("|---|---|---:|---:|---:|---:|---:|")
        for f in funds:
            L.append(
                f"| {f['month']} | {md_cell(f['name'])} | {M(f['carryover_cents'])} | {M(f['planned_cents'])} | "
                f"{M(f['spent_cents'])} | {M(f['balance_cents'])} | {M(f['target_cents']) if f['target_cents'] is not None else '-'} |"
            )
    else:
        L.append("_No sinking funds in this range._")
    L.append("")

    txs_by_budget: dict[uuid.UUID, list[dict]] = {}
    for t in ds["transactions"]:
        txs_by_budget.setdefault(t["budget_id"], []).append(t)

    L.append("## 5. Detailed Monthly Budgets")
    L.append("")
    if not months:
        L.append("_No budgets exist in the selected range._")
        L.append("")
    for m in months:
        s = next(x for x in summaries if x["month"] == month_key(m["year"], m["month"]))
        L.append(f"### {s['label']}")
        L.append("")
        L.append(f"- Planned income: {M(s['planned_income_cents'])}; planned outflow (expenses & savings): {M(s['planned_outflow_cents'])}")
        if s.get("period_start_date"):
            L.append(f"- Budget period starts: {s['period_start_date']}")
        L.append(f"- Period status: {s['period_status_label']}")
        L.append(f"- Left to Budget: {M(s['left_to_budget_cents'])} ({s['status'].replace('_', ' ')})")
        L.append(f"- Starting Checking Balance: {M(s['starting_checking_balance_cents'])}")
        L.append(f"- Actual income received: {M(s['actual_income_cents'])}; actual expenses paid: {M(s['actual_spent_cents'])}")
        L.append(
            f"- Net Liquidity Transfers: {signed_money(s['net_transfers_cents'], cur)} "
            f"(in {M(s['transfer_in_cents'])}, out {M(s['transfer_out_cents'])})"
        )
        L.append(f"- Checking Balance (starting + received - paid + net transfers): {M(s['checking_balance_cents'])}")
        L.append("")
        L.append("| Group | Kind | Line Item | Planned | Actual | Remaining | % Used | Notes |")
        L.append("|---|---|---|---:|---:|---:|---:|---|")
        for g in m["groups"]:
            if not g["line_items"]:
                L.append(f"| {md_cell(g['name'])} | {g['kind']} | _(no line items)_ | {M(g['planned_cents'])} | {M(g['actual_cents'])} | | | |")
            for li in g["line_items"]:
                notes = []
                if li["is_sinking_fund"]:
                    notes.append(f"[Sinking Fund, carryover {M(li['sinking_carryover_cents'])}, balance {M(li['sinking_available_cents'])}]")
                if li["due_day"]:
                    notes.append(f"[Due day {li['due_day']}]")
                if g["kind"] != "income" and li["actual_cents"] > li["planned_cents"]:
                    notes.append("[Over budget]")
                L.append(
                    f"| {md_cell(g['name'])} | {g['kind']} | {md_cell(li['name'])} | {M(li['planned_cents'])} | "
                    f"{M(li['actual_cents'])} | {M(li['remaining_cents'])} | "
                    f"{fmt_percent(percent_tenths(li['actual_cents'], li['planned_cents']))} | {' '.join(notes)} |"
                )
            if g["line_items"]:
                L.append(
                    f"| **{md_cell(g['name'])} total** | {g['kind']} | | **{M(g['planned_cents'])}** | **{M(g['actual_cents'])}** | "
                    f"**{M(g['planned_cents'] - g['actual_cents'])}** | | |"
                )
        L.append("")

    L.append("## 6. Full Transaction Ledger")
    L.append("")
    L.append("Transactions are listed newest first. Split transactions show each line-item allocation.")
    L.append("")
    for m in months:
        L.append(f"### {month_label(m['year'], m['month'])}")
        L.append("")
        txs = txs_by_budget.get(m["id"], [])
        if not txs:
            L.append("_No transactions recorded._")
            L.append("")
            continue
        L.append("| Date | Payee | Kind | Amount | Category / Line Item | Memo |")
        L.append("|---|---|---|---:|---|---|")
        for t in txs:
            if t["is_split"]:
                cat = "Split: " + "; ".join(
                    f"{sp['group']} / {sp['line_item']} {M(sp['amount_cents'])}" for sp in t["splits"]
                )
            elif t["splits"]:
                sp = t["splits"][0]
                cat = f"{sp['group']} / {sp['line_item']}"
            else:
                cat = "(unassigned)"
            kind_label = f"{t['kind']} [Transfer]" if t["is_transfer"] else t["kind"]
            if t["is_pending"]:
                kind_label += " [Pending]"
            L.append(
                f"| {t['date'].isoformat()} | {md_cell(sanitize_text_for_ai(t['payee'], _compiled_names=compiled_names, extra_names=redact_names)) or '(no payee)'} | {kind_label} | {M(t['total_cents'])} | "
                f"{md_cell(cat)} | {md_cell(sanitize_text_for_ai(t['memo'], _compiled_names=compiled_names, extra_names=redact_names))} |"
            )
        L.append("")

    L.append("## 7. Suggested Questions")
    L.append("")
    L.append("You can attach or paste this file into an AI assistant and ask, for example:")
    L.append("")
    for q in [
        "Which line items or categories are trending over budget, and by how much?",
        "Where could I cut recurring costs without affecting essentials?",
        "Are my sinking funds on pace for their targets?",
        "Does my checking balance reconcile with income received minus expenses paid each month?",
        "How did my spending change month over month, and what drove the change?",
        "Which months were not fully zero-based (Left to Budget not $0.00), and why?",
    ]:
        L.append(f"- {q}")
    L.append("")
    return "\n".join(L)
