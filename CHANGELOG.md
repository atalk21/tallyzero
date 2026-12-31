# Changelog

All notable changes to TallyZero are documented in this file.

## [1.3.3] - 2026-12-31
### Server (server-only fix)
- Wait politely while SimpleFIN refreshes bank data. When SimpleFIN answers a same-origin `307` (body `x-api-message: ["Response not ready yet."]`), TallyZero now waits before re-requesting: a numeric `Retry-After` header is honored (clamped to 1–15 seconds); otherwise it waits 3, 4, 5, 5, then 5 seconds. The limit stays at 5 redirects (at most 6 requests per sync attempt), so quick retries no longer use up SimpleFIN's daily request quota.
- Clearer errors: if SimpleFIN is still not ready after those retries, the sync reports `SimpleFIN is still refreshing your bank data — try again in a minute` instead of `SimpleFIN request failed (HTTP 307)`. An `HTTP 402` now includes a short single-line snippet of SimpleFIN's own message (plain text or JSON `errors`/`x-api-message`), or says `SimpleFIN Bridge reports payment required or rate limit reached (HTTP 402)` when the body is empty.
- Checked the auto-sync cooldown: a failed automatic sync (including `402`/`307`) already records `last_synced_at`, so session and background auto-syncs wait for their cooldown or interval before contacting SimpleFIN again. No change was needed there.
- Add tests for the progressive delays, `Retry-After` parsing and clamping, refused redirects not waiting, and the `402`/`307` messages.

## [1.3.2] - 2026-12-31
### Server (server-only fix)
- Fix SimpleFIN sync failing with `SimpleFIN request failed (HTTP 307)` when SimpleFIN Bridge answers with a same-origin redirect (for example `307 Location: /simplefin/accounts`). SimpleFIN requests now follow up to 5 same-origin `https://` redirects (`301`/`302`/`303`/`307`/`308`) using a per-request cookie jar, so a session cookie set on the redirect is sent on the follow-up request.
- Redirects to a different host, a different port, or a non-`https` URL are still not followed, so the `Authorization` header and cookies are never sent to another origin. The existing public-IP SSRF checks on SimpleFIN URLs are unchanged. `307`/`308` keep the request method; `301`/`302`/`303` on a `POST` switch to `GET`.
- Add tests for following a same-origin `307` with cookies and auth, refusing cross-origin, downgrade, and different-port redirects, and capping redirect loops.

## [1.3.1] - 2026-12-30
### Web & Android (`versionCode 115`)
- Add an **Actual | Planned** toggle to the **Spending by category** report on the web Reports page and the Android Reports screen (defaults to **Actual**).
- **Planned** shows each category group's and line item's planned amount, planned share of the total planned outflow, bar lengths scaled to planned amounts, and sorts categories and line items by planned amount (largest first). Groups and line items with nothing planned are hidden, including **Uncategorized** when its planned amount is `$0.00`, and a clear empty state appears when nothing is planned.
- **Actual** keeps the existing behavior, including refund styling for net-negative amounts.
- Web: Actual keeps the existing grouped Planned-vs-Actual chart and full breakdown table; Planned shows planned bars and a Planned / Share breakdown with a planned total.
- Android: compact pill toggle in the Spending by Category card header, sized to fit narrow phones without clipping.
- Backend: no API change; `GET /api/v1/reports/spending` already returns `planned_cents` for every category group and line item (plus `total_spent_planned_cents`). Added a test locking that contract.

## [1.3.0] - 2026-12-29
### Server, Web & Android (`versionCode 114`, DB migration `0012`, Room `v3 → v4`)
- Add optional per-month **Budget start date** (`budgets.period_start_date`, defaulting to the 1st of the month) across backend, web, and Android (with a UTC-safe Material 3 calendar date picker on both Budget Start Date and Copy Month dialogs) so budgets starting on an early paycheck (e.g. Dec 30 for January) route new SimpleFIN and multi-month CSV imports automatically while keeping standard calendar-month budgets unchanged.
- Add **Move transaction to another budget month** (`budget_id` on `PATCH /api/v1/transactions/{id}`, plus Budget Month pickers in Web `TransactionModal` and Android `TransactionEditorDialog`), preserving the real transaction date and SimpleFIN sync link (including pending-to-posted matching in place) and automatically mapping splits to matching line items in the target month.
- Note custom budget start dates in AI-context exports, and automatically trigger a sync pull on `409`/`412` transaction update conflicts on Android.

## [1.2.8] - 2026-12-29
### Android (`versionCode 111`)
- Fix the Budget Item detail screen adding refund transactions to a line item's Actual instead of subtracting them (e.g. Christmas showed `$167.44` spent instead of `$121.28`), which also made **Set planned to actual** appear already matched and left the sinking fund balance too low.
- Share one signed line-item actual calculation (`BudgetCalculations.signedSplitActualCents` / `computeLineItem`) between the main Budget screen and the Budget Item detail screen so refund handling cannot drift again.
- Add unit tests covering refunds on regular and sinking-fund line items through `observeComputedLineItem`, including Actual, Remaining, sinking-fund available, and **Set planned to actual** enabling.
- Fix stale record versions (`409` version conflict) on Android: after a line item is created, edited, or deleted online and the budget has an auto-remainder item (whose `version` the server bumps without returning it), the app now pulls the latest server versions right away. A `409`/`412` version conflict on line item, group, or budget edits and deletes now rolls back and pulls the latest versions instead of staying stuck on the stale one.
- Line item edits and deletes now send the newest `version` known in Room when the screen is still holding an older copy.
- Add unit tests for the auto-remainder version refresh, the `409` conflict refresh, and sending the latest Room version.

## [1.2.7] - 2026-12-26
### Android (`versionCode 110`)
- Treat HTTP `401` and `429` sync responses as retryable (`PENDING`) so transient auth or rate-limit errors retry automatically on the next sync.
- Surface `FAILED` offline mutations in a new `FailedMutationsBanner` across Budget, Transactions, Recurring, and Settings with **Retry** and **Discard** actions (Discard verifies server reachability first so offline edits are never lost).
- Show failed mutation counts alongside pending edits and conflicts in Settings.

### Server & Packaging
- Switch Uvicorn in `backend/Dockerfile` and `docker-compose.host.yml` to `--no-proxy-headers` so `TRUSTED_PROXY_IPS` in `ratelimit.py` is the sole proxy-trust check.
- Add `ALLOW_REGISTRATION` environment toggle (defaults to `true`; returns `403` on `/api/v1/auth/register` when `false` while sign-in continues working).
- Exclude `android/` from the Phase 1 server archive (`tallyzero-phase1.tar.gz`).
- Isolate default `docker-compose.yml` networks into `app` (`web` ↔ `api` plus outbound egress for SimpleFIN/SMTP) and internal `backend` (`api` ↔ `db`, unreachable from `web`).

## [1.2.6] - 2026-12-26
### Android (`versionCode 109`)
- Preserve Budget screen scroll position when returning from a budget item screen (switching months still resets to the top).
- Refresh SimpleFIN bank sync status and trigger throttled sync on foreground resume (`ON_RESUME`) and when opening Settings.

### Android & Web
- Add a **Set planned to actual** quick-adjustment button on budget item screens (clamped at `$0.00`, disables when already matched, and disables auto-fill-margin if active on that item).

## [1.2.5] - 2026-12-23
### Android (`versionCode 108`)
- Dynamically scale bottom navigation tab labels (`12sp` down to `9sp`) using actual bar width and system font scale so wider screens keep full `12sp` readability while narrower screens fit `"Transactions"` cleanly without clipping.

## [1.2.4] - 2026-12-23
### Android (`versionCode 107`)
- Shorten Transactions search placeholder to single-line `"Search transactions..."` so the search bar stays compact on narrow screens.
- Tighten bottom navigation label typography so `"Transactions"` stops clipping on narrow screens.

## [1.2.3] - 2026-12-23
### Android (`versionCode 106`)
- Zero the nested `Scaffold` window insets on Reports to eliminate the double bottom/top inset band on 3-button and gesture navigation devices.
- Shorten the Transactions scope toggle from `"Selected Month"` to `"This Month"` and hide the redundant checkmark icon so it fits cleanly beside the month picker.

## [1.2.2] - 2026-12-23
### Server, Web & Android (`versionCode 105`, DB migration `0011`, Room `v2 → v3`)
- Add **Budget Line Item designation** for recurring expenses: starting or copying a month automatically adds due recurring bills on top of their designated line item's planned amount, and copying out of a due month removes the spike.
- Add `APP_TIMEZONE` handling for SimpleFIN pending timestamps so evening holds are dated in local time, plus a Match Bank Available lag heads-up.

## [1.2.1] - 2026-12-23
### Server, Web & Android (`versionCode 104`, DB migration `0010`)
- Enable SimpleFIN automatic background bank sync by default and trigger session bank sync on Android app open and periodic `SyncWorker` runs.
- Improve pending-to-posted transaction matching (7-day exact and fuzzy matching, 14-day lookback, vanished-hold cleanup even when unrelated institutions report warnings).
- Tighten AI-context export personal-name scrubbing.

## [1.2.0] - 2026-12-21
### Server, Web & Android (`versionCode 103`)
- Add native **Refund** (`kind = "refund"`) support with a 3-way Expense / Income / Refund selector (subtracts from line-item actuals and spending reports, adds back to Checking Balance).
- Add recurring bill auto-population, multi-month CSV import, and AI-context export ACH/PII scrubbing.

## [1.1.1] - 2026-12-21
### Android (`versionCode 102`)
- Fix Add/Edit Recurring Bill dialog to expose the full cadence editor (`Monthly`, `Every 6 Months`, `Annual`) and due-month selection.

## [1.1.0] - 2026-12-21
### Server, Web & Android (`versionCode 101`, Room `v1 → v2`)
- Ten UX upgrades: focus-clear/revert Planned input, auto-fill Margin toggle, merchant auto-categorization rules, clickable transaction edit inside budget item view, ATM-style decimal entry, annual and 6-month recurring bills, highlighted uncategorized transactions, searchable line-item dropdown, retired/archived line items preserving past splits, and auto-remainder on the last split.

## [1.0.0] - 2026-12-21
### Initial Release (`versionCode 100`)
- Phase 1 self-hostable Dockerized web app (PostgreSQL, FastAPI REST API `/api/v1` with OpenAPI docs, React web UI, Argon2id auth, JWT refresh rotation, multi-device TOTP 2FA, integer-cent accounting, SimpleFIN checking sync, Checking Balance reconciliation, CSV/AI exports, recurring bills, sinking funds, reports, backup/restore scripts).
- Phase 2 native Android app (Kotlin + Jetpack Compose, MVVM, Room offline cache with sync and conflict resolution, encrypted token storage, self-hosted server URL, dark mode).
