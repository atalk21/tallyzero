# TallyZero

TallyZero is an original, clean-room **zero-based budgeting** suite. Each month you give every cent of
planned income a job by assigning it to expense and savings line items, until
**planned income − planned spending and savings = $0.00**.

It ships in two parts from this one repository:

- **Phase 1: self-hostable web app.** PostgreSQL, a FastAPI REST API (`/api/v1`, with OpenAPI docs) and a
  React web frontend, all started with `docker compose up`.
- **Phase 2: offline-first Android app** (`android/`). Kotlin + Jetpack Compose, Room cache and background
  sync, talking only to the Phase 1 API.

It is built for a household that **shares one account across several devices** (for example two phones and a
web browser). Every device stays signed in independently, changes show up on the other devices within seconds,
and each person can enroll their own two-factor authenticator.

> **Built with AI.** TallyZero was designed and built with AI using **Grok Bot (Budget App Builder)**,
> directed by the repository owner.

> **Personal project — shared as-is.** TallyZero was built for my own household and is shared publicly
> in the hope that it is useful to others. I do not plan to provide support, handle feature requests,
> or maintain it as a general-purpose community project. It is MIT-licensed, so if you want to adapt,
> extend, or build on it—even to launch your own public project or take it much further—you are warmly
> encouraged to fork it and make it your own.

## Contents

- [Screenshots](#screenshots)
- [Features](#features)
- [Repository layout](#repository-layout)
- [Quick start (Docker Compose)](#quick-start-docker-compose)
- [Configuration](#configuration)
- [Security and deployment posture](#security-and-deployment-posture)
- [HTTPS and reverse proxy](#https-and-reverse-proxy)
- [Updating an existing installation](#updating-an-existing-installation)
- [Secret and key rotation runbook](#secret-and-key-rotation-runbook)
- [Backup and restore](#backup-and-restore)
- [Architecture](#architecture)
- [Local development and testing](#local-development-and-testing)
- [Android app](#android-app)
- [Dependencies and licenses](#dependencies-and-licenses)
- [SimpleFIN Bridge bank import](#simplefin-bridge-bank-import)
- [Multi-month CSV import](#multi-month-csv-import)
- [Budget month actions](#budget-month-actions)
- [Exports and AI budget context](#exports-and-ai-budget-context)
- [Organizing the Budget page](#organizing-the-budget-page)
- [License](#license)

## Screenshots

All screenshots below are rendered from synthetic demo household data. TallyZero supports system-aware dark and light themes across both the web and Android apps.

### Web App

**Monthly Budget (Dark & Light Mode)** — live *Left to Budget* indicator, Checking Balance reconciliation, category groups, and Planned / Actual / Remaining views:

![Web Budget — Dark Mode](docs/screenshots/web-budget-dark.png)

<details>
<summary>Light mode & additional web screens (Transactions, Recurring Bills, Reports)</summary>

**Monthly Budget (Light Mode)**

![Web Budget — Light Mode](docs/screenshots/web-budget-light.png)

**Transactions Ledger** — pending holds, splits, refunds, transfers, search, and auto-categorization rules:

![Web Transactions Ledger — Dark Mode](docs/screenshots/web-transactions-dark.png)

**Recurring Bills** — monthly, 6-month, and annual cadences with automatic budget line-item designation:

![Web Recurring Bills — Dark Mode](docs/screenshots/web-recurring-dark.png)

**Reports & Trends** — spending by category, month-over-month cash flow, and PII-scrubbed CSV / AI context exports:

![Web Reports — Category Spending](docs/screenshots/web-reports-dark.png)

![Web Reports — Month-over-Month Trend & Exports](docs/screenshots/web-reports-trend-dark.png)

</details>

### Android App

Offline-first Kotlin + Jetpack Compose client with encrypted token storage, Room sync, and dark/light themes:

<p align="center">
  <img src="docs/screenshots/android-budget-dark.png" alt="Android Budget — Dark Mode" width="230" />
  <img src="docs/screenshots/android-transactions-dark.png" alt="Android Transactions — Dark Mode" width="230" />
  <img src="docs/screenshots/android-recurring-dark.png" alt="Android Recurring Bills — Dark Mode" width="230" />
</p>
<p align="center">
  <img src="docs/screenshots/android-reports-dark.png" alt="Android Reports — Dark Mode" width="230" />
  <img src="docs/screenshots/android-budget-light.png" alt="Android Budget — Light Mode" width="230" />
</p>

## Repository layout

```
backend/                  FastAPI app (/api/v1), Alembic migrations (alembic/versions), seed data, pytest suite
frontend/                 React + TypeScript + Vite SPA, Nginx configs, Vitest tests
android/                  Offline-first Kotlin/Jetpack Compose app (see android/README.md)
  app/src/main/           App source, resources, manifest
  app/src/test/           JVM unit tests (JUnit, Robolectric, MockWebServer)
  fastlane/, fdroid/      Store/F-Droid metadata templates
  signing.properties.example  Template for release signing (copy to signing.properties, never commit it)
scripts/                  init-env.sh, backup.sh, restore.sh
docker-compose.yml        Default stack: db + api + web on isolated app and internal backend networks
docker-compose.host.yml   Alternative stack for hosts where Docker bridge networking is unavailable
.env.example              Configuration template (copy to .env and fill in secrets)
docs/screenshots/         Synthetic demo screenshots for the web and Android apps
CHANGELOG.md              Version history across web, server, and Android releases
SPEC.md                   Clean-room product spec, data model and sync design
LICENSE                   MIT License
```

## Features

- **Zero-based monthly budgets:** income, expense and savings groups with planned line items, plus a live
  "Left to Budget" indicator that turns green when the month is balanced at $0.00.
- **Shared account, multi-device sync:** each sign-in is its own device session (refresh-token family). Signing
  out or a token-reuse event on one device never signs out the others. Optimistic concurrency (`version`,
  `409 Conflict` on stale writes) stops simultaneous edits from silently overwriting each other. An ordered
  change feed (`GET /api/v1/sync/changes?since_seq=`) lets every client catch up, including on deletions.
- **Authentication:** registration and login, Argon2id password hashing, short-lived JWT access tokens with
  rotating refresh tokens, logout / logout all / per-device sign-out, password reset.
- **Multi-authenticator TOTP 2FA:** any number of named authenticators per account (for example
  "Alex's Phone" and "Wife's Phone"). Add one at any time, remove one without affecting the others, and
  use 10 single-use recovery codes. A code from any enrolled authenticator signs you in.
- **Integer-cent money:** every amount is stored and sent as integer cents (`BIGINT`). Dollars appear only
  in the display layer, and dollar inputs are parsed without floating-point arithmetic.
- **Transactions:** add, edit, delete, split across several line items, and search or filter by text, month,
  line item, kind, date range and amount. Planned vs. actual vs. remaining is shown per line item.
- **Expense, Income and Refund kinds:** a refund is money returned against an expense or savings line item.
  It lowers that line item's spent amount, raises Remaining and sinking-fund balances, and adds back to
  Checking Balance without counting as income. See [SPEC.md](SPEC.md#refunds-migration-0009).
- **Checking Balance reconciliation:** each month tracks a starting checking balance and shows a live
  Checking Balance (starting + received − paid ± transfers) that can be compared with the bank balance.
- **Merchant auto-categorization rules:** remember which line item a merchant belongs to, so later manual,
  CSV and bank-imported transactions are categorized automatically.
- **Copy the previous month**, carrying sinking-fund balances forward.
- **Recurring bills fill in automatically:** every new month, whether created fresh or copied from another month, gets the active recurring bills that are due in it. Monthly bills are added every month, and 6-month and annual bills are added in the months they are due, planned at the full bill amount. A bill is never duplicated when a line item with the same name (ignoring case and surrounding spaces) or linked to that bill already exists. When copying, a regular (non sinking-fund) line item for a 6-month or annual bill is not carried into a month where that bill is not due; sinking-fund set-asides still carry over with their balances. Creating or editing a bill does not change months that already exist; use **Apply** on the Recurring Bills page to backfill one. Passing `apply_recurring_bills: true` when creating a month keeps the older behaviour of also adding 6-month and annual bills as monthly sinking-fund set-asides.
- **Budget Actions** menu on the Budget page: **Zero out planned amounts** (sets every line item's planned amount to $0.00 and keeps groups, line items, sinking-fund carryovers and transactions), **Overwrite from another month…** (replaces the selected month with a copy of any other existing month), and **Reset / delete this month…** (removes the month so it returns to the empty setup screen). Overwrite and reset confirmations show the exact number of tracked transactions that will be deleted. An empty month can also be filled with **Copy from another month…**.
- **Sinking funds** with carryover, available balance and optional target, and **recurring bill** templates
  that can be applied to any month.
- **CSV import:** preview with automatic column detection, exact decimal parsing, per-row errors and
  duplicate detection, then an atomic commit. A file covering many months can be imported in one upload;
  by default each row is routed to the budget for its own date, and missing months are created
  automatically. See [Multi-month CSV import](#multi-month-csv-import).
- **SimpleFIN Bridge bank import:** connect a checking account with a one-time Setup Token, then preview
  and import posted and pending transactions with duplicate detection. Optional automatic
  sync runs in the background (default every 6 hours, configurable 1 to 24) and when the app is opened
  (at most once per hour by default), staying well under the Bridge limit of 24 requests per day.
- **Reports:** spending by category group and line item, and a month-over-month trend.
- **Exports:** an **Export & AI Context** card on the Reports page downloads a transactions CSV (one row per split) and a budget CSV (planned, actual, remaining and sinking-fund carryover per line item), plus an **AI budget context** file in Markdown or JSON. The AI file explains the zero-based method and includes monthly summaries, cross-month comparisons, spending highlights, recurring bills, sinking funds and the full transaction ledger, so you can attach it to an AI assistant and ask questions about your budget. Exports cover This Month, the last 3, 6 or 12 months, or all budgets, contain only your own data, and never include passwords, 2FA secrets, recovery codes, sessions or bank-sync credentials. The AI context file also labels each month as Complete, In progress (month-to-date) or Future budget, shows month-over-month spending change only between two complete months with actuals (otherwise Month-to-date or Not yet available), lists each recurring bill's frequency, next due date, full bill amount and monthly contribution, and scrubs ACH trace numbers, bank reference IDs, long numeric identifiers, email addresses, phone numbers and personal names from transaction payees and memos. Names come from your account display name and email, bank name labels (such as `INDIVIDUAL NAME:`), and an optional **Extra names to redact** list (for example a spouse, family member or employer). The CSV exports and stored data keep the original text. **Copy for AI** puts the Markdown straight on the clipboard.
- **Appearance:** System, Light or Dark mode. System (the default) follows your device's `prefers-color-scheme` setting and updates live when it changes. The choice is saved in the browser, and a small script in `index.html` applies it before the first paint so reloads never flash the wrong theme. Switch quickly with the header control, or use the Appearance card under Settings & Security. Dark mode uses a warm-charcoal editorial-slate palette built on the same ledger design.
- **Security hardening:** proxy-aware rate limiting on auth routes, strict startup checks for production
  secrets, and zero-downtime rotation of the JWT signing key and the TOTP encryption keys.
- **Mobile-ready API:** a versioned `/api/v1` REST API with OpenAPI 3.1 docs, designed for reuse by the
  Phase 2 Android client.
- **Offline-first Android app:** Room cache, an offline mutation outbox, incremental sync with explicit
  conflict resolution, and tokens encrypted with a key held in the Android Keystore.

## Quick start (Docker Compose)

Requirements: Docker Engine with the Compose plugin.

```bash
cd tallyzero
cp .env.example .env

# Generate strong secrets and paste each value into .env:
openssl rand -hex 24                                                        # POSTGRES_PASSWORD
python3 -c 'import secrets; print(secrets.token_urlsafe(48))'                # SECRET_KEY
python3 -c 'from cryptography.fernet import Fernet; print(Fernet.generate_key().decode())'   # TOTP_ENCRYPTION_KEY
# (No Python on the host? Use: openssl rand -base64 32 | tr '+/' '-_')

docker compose up -d --build
docker compose ps        # db, api and web should all show "healthy"
```

`TOTP_ENCRYPTION_KEY` is required: Compose refuses to start if it is missing. With `ENVIRONMENT=production`
(the Compose default), the API also refuses to start if `SECRET_KEY` or `TOTP_ENCRYPTION_KEY` is empty or a
`CHANGE_ME` placeholder. The API container applies database migrations on every start.

| What | URL |
|---|---|
| Web app | http://127.0.0.1:8080 (change the port with `WEB_PORT`) |
| API health | http://127.0.0.1:8080/api/v1/health |
| API docs (Swagger UI) | http://127.0.0.1:8080/api/v1/docs |
| OpenAPI schema | http://127.0.0.1:8080/api/v1/openapi.json |

### Demo data

Set `SEED_DEMO_DATA=true` in `.env` and restart, or load it manually:

```bash
docker compose exec api python -m app.seed
```

Demo login: `demo@tallyzero.local` / `DemoPass123!`. The seed is idempotent. Never load demo data on an
internet-exposed instance.

Stop with `docker compose down`. This keeps the `tallyzero_pgdata` volume. `docker compose down -v` **deletes all data**.

## Configuration

All settings come from environment variables (`.env`, read by Compose). The main ones:

| Variable | Purpose |
|---|---|
| `POSTGRES_USER`, `POSTGRES_PASSWORD`, `POSTGRES_DB` | Database credentials (password required) |
| `SECRET_KEY` | JWT signing key (required) |
| `PREVIOUS_SECRET_KEY` | Optional previous JWT key accepted during rotation |
| `TOTP_ENCRYPTION_KEY` | Required Fernet key(s) for encrypting TOTP secrets; comma-separated during rotation |
| `ENVIRONMENT` | `production` (default in Compose) enforces strong secrets |
| `PUBLIC_BASE_URL` | Public URL of the web app, used in password-reset links |
| `CORS_ORIGINS` | Comma-separated allowed browser origins, only if the web app is served from another origin |
| `TRUSTED_PROXY_IPS` | Proxies whose `X-Forwarded-For` / `X-Real-IP` headers are trusted for rate limiting |
| `ALLOW_REGISTRATION` | `true` (default) allows new sign-ups; set `false` once your household account exists to refuse registration with `403` |
| `ACCESS_TOKEN_MINUTES`, `REFRESH_TOKEN_DAYS` | Token lifetimes (defaults 15 and 30) |
| `AUTH_RATE_LIMIT_*` | Per-IP limits for auth endpoints |
| `SMTP_*` | Optional email delivery for password resets; without SMTP the token is written to the API log |
| `WEB_PORT` | Host port for the web UI (bound to `127.0.0.1`) |
| `SEED_DEMO_DATA` | Load demo data on API start |
| SIMPLEFIN_AUTO_SYNC_ENABLED | Master switch for the background SimpleFIN sync loop (default true) |
| SIMPLEFIN_SESSION_SYNC_COOLDOWN_MINUTES | Minimum minutes between automatic syncs triggered by opening the app (default 60) |
| SIMPLEFIN_AUTO_SYNC_CHECK_MINUTES | How often the background loop looks for connections due for a sync (default 15) |
| APP_TIMEZONE (or TZ) | IANA timezone for SimpleFIN transaction dates, e.g. America/New_York (default: container local timezone, else UTC) |

Retrieve a password-reset token from the logs when SMTP is not configured:

```bash
docker compose logs api | grep "PASSWORD RESET"
```

## Security and deployment posture

TallyZero was originally designed for **self-hosted homelab use**, ideally reached only over a VPN such as
WireGuard or Tailscale, rather than for direct exposure to the public internet. It includes a solid set of
built-in security controls, but it has **not undergone an independent third-party security audit**, so
treat any internet-facing deployment as your own risk decision. Keeping it behind a VPN is the
recommended setup.

### Built-in security controls

- **Password hashing:** passwords are hashed with Argon2id; plaintext passwords are never stored.
- **Sessions:** short-lived JWT access tokens with rotating refresh tokens (one token family per device),
  reuse detection, and logout / logout all / per-device sign-out.
- **Two-factor authentication:** optional TOTP 2FA with any number of named authenticators per account
  and single-use recovery codes. TOTP secrets are encrypted at rest with `TOTP_ENCRYPTION_KEY`.
- **Rate limiting:** authentication endpoints (registration, login, 2FA, refresh, password reset) are rate
  limited per client IP. Forwarding headers are trusted only from proxies listed in `TRUSTED_PROXY_IPS`.
  Uvicorn runs with `--no-proxy-headers`, so it never rewrites the peer address from forwarding headers;
  the API's own `TRUSTED_PROXY_IPS` check is the only place those headers are trusted.
- **Per-account isolation:** every query is scoped to the signed-in account, and automated tests verify
  that one account cannot read or change another account's data. Database access uses parameterized
  queries through the ORM.
- **Bank-sync credentials:** SimpleFIN access URLs are stored encrypted, and exports never include them.
- **Least privilege:** the API container runs as a non-root user, and the web container is published on
  `127.0.0.1` only by default.
- **Secrets via environment variables:** database password, `SECRET_KEY`, `TOTP_ENCRYPTION_KEY` and SMTP
  credentials come from `.env` (git-ignored). In production mode the API refuses to start with missing or
  placeholder secrets.

### If you expose it behind an HTTPS reverse proxy

1. **Terminate TLS** at the reverse proxy and serve the app only over HTTPS (see
   [HTTPS and reverse proxy](#https-and-reverse-proxy)). Set `PUBLIC_BASE_URL` to your `https://` address.
2. **Configure `TRUSTED_PROXY_IPS`** so it lists exactly the proxies in front of the API. Otherwise every
   client can appear as the proxy's IP and share one rate-limit bucket, or a misconfigured trust list can
   weaken IP-based limiting.
3. **Lock down registration.** Registration is open by default so a fresh install can create its first
   account. Once your household account exists, set `ALLOW_REGISTRATION=false` in `.env` and restart the
   API; `POST /api/v1/auth/register` then returns `403 Registration is disabled on this server.` and
   existing accounts can still sign in. You can also block the registration page at the reverse proxy,
   add proxy-level authentication, or keep the instance reachable only over your VPN.
4. **Enable 2FA** on every account and use strong, unique passwords.
5. **Keep `SEED_DEMO_DATA=false`** on any reachable instance.
6. **Keep backups encrypted** and stored somewhere other than the server; dumps contain financial data.
7. **Keep the host, Docker images and dependencies updated.**

## HTTPS and reverse proxy

The web container serves plain HTTP and is published on `127.0.0.1` only. On any network-reachable server,
put a TLS reverse proxy on the host in front of it. Set `PUBLIC_BASE_URL=https://budget.example.com` so
password-reset links use HTTPS. Leave `CORS_ORIGINS` empty when the browser talks to the same origin that
serves the app.

### How client IPs reach the rate limiter

Auth endpoints are rate limited per client IP. The chain is:

```
browser -> host reverse proxy (TLS) -> web container (Nginx) -> api container
```

- The bundled Nginx forwards `X-Real-IP $remote_addr` and `X-Forwarded-For $proxy_add_x_forwarded_for` to the API.
- The API trusts forwarding headers **only** when the direct peer is in `TRUSTED_PROXY_IPS`
  (default `127.0.0.1/32,::1/128,172.16.0.0/12,10.0.0.0/8,192.168.0.0/16`, which covers loopback, Docker
  networks and private LAN proxies). It then walks `X-Forwarded-For` from right to left and uses the
  rightmost address that is not a trusted proxy. Headers from untrusted peers are ignored, so clients
  cannot spoof their IP to dodge limits.
- If the host proxy or a LAN proxy uses an address outside those ranges, add it to `TRUSTED_PROXY_IPS`.

### Caddy (automatic Let's Encrypt certificates)

```caddyfile
budget.example.com {
    encode gzip
    reverse_proxy 127.0.0.1:8080 {
        header_up X-Forwarded-For {remote_host}
        header_up X-Real-IP {remote_host}
    }
}
```

Caddy obtains and renews certificates automatically when ports 80 and 443 are reachable and DNS points at
the server.

### Traefik (Docker labels)

If Traefik already runs on the host, attach the `web` service to Traefik's external network with an
override file (for example `docker-compose.override.yml`, which Compose merges automatically) instead of
editing `docker-compose.yml`:

```yaml
services:
  web:
    networks: [app, proxy]
    labels:
      - traefik.enable=true
      - traefik.http.routers.tallyzero.rule=Host(`budget.example.com`)
      - traefik.http.routers.tallyzero.entrypoints=websecure
      - traefik.http.routers.tallyzero.tls.certresolver=letsencrypt
      - traefik.http.services.tallyzero.loadbalancer.server.port=80
      - traefik.docker.network=proxy

networks:
  proxy:
    external: true
```

Traefik talks to the container directly, so you can also remove the host port mapping if you prefer.
Because Traefik reaches the `web` container from the proxy network, make sure that network's subnet is in
`TRUSTED_PROXY_IPS`.

### Nginx (TLS termination)

```nginx
server {
    listen 80;
    server_name budget.example.com;
    return 301 https://$host$request_uri;
}

server {
    listen 443 ssl;
    http2 on;
    server_name budget.example.com;

    ssl_certificate     /etc/letsencrypt/live/budget.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/budget.example.com/privkey.pem;

    client_max_body_size 10m;

    location / {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

If the reverse proxy runs in its own container on another host or network, make sure its address is in
`TRUSTED_PROXY_IPS`.

## Updating an existing installation

Updates are non-destructive: the PostgreSQL data lives in the named volume `tallyzero_pgdata`, and `.env`
is never part of the repository or release archives.

1. Back up first: `./scripts/backup.sh` (and keep a copy of `.env`).
2. Get the new code, keeping your server's own `docker-compose.yml` and `.env` if you customized them:
   ```bash
   git pull                      # if the server deployment is a clone of this repository
   # or unpack a release archive, excluding your compose file:
   # tar --strip-components=1 --exclude='tallyzero/docker-compose.yml' -xzf tallyzero-phase1.tar.gz -C /path/to/tallyzero
   ```
3. Rebuild and restart:
   ```bash
   docker compose --env-file .env up -d --build
   # If your Docker has no BuildKit/buildx plugin: COMPOSE_BAKE=false docker compose --env-file .env up -d --build
   docker compose ps
   ```
4. The API container applies any new Alembic migrations automatically on start. Check
   `docker compose logs api` if a container does not become healthy.

Never run `docker compose down -v` during an update: `-v` deletes the database volume.

## Secret and key rotation runbook

Back up the database and `.env` first (see below).

### JWT signing key (`SECRET_KEY`), zero downtime

1. Generate a new key: `python3 -c 'import secrets; print(secrets.token_urlsafe(48))'`.
2. In `.env`, set `PREVIOUS_SECRET_KEY` to the **current** `SECRET_KEY`, then set `SECRET_KEY` to the new key.
3. Apply: `docker compose up -d api`. New tokens are signed with the new key. Existing access and 2FA
   challenge tokens signed with the old key are still accepted.
4. After at least `ACCESS_TOKEN_MINUTES` (and the 5-minute 2FA challenge lifetime), remove
   `PREVIOUS_SECRET_KEY` and run `docker compose up -d api` again. Refresh tokens are opaque and stored
   hashed, so they are unaffected by signing-key rotation.

### TOTP encryption keys (`TOTP_ENCRYPTION_KEY`), zero downtime

1. Generate a new Fernet key:
   `python3 -c 'from cryptography.fernet import Fernet; print(Fernet.generate_key().decode())'`.
2. In `.env`, put the new key **first**: `TOTP_ENCRYPTION_KEY="NEW_KEY,OLD_KEY"`.
3. Apply: `docker compose up -d api`. New secrets are encrypted with `NEW_KEY`; existing rows decrypt with
   either key, so 2FA logins keep working.
4. Re-encrypt all stored TOTP secrets under the new key:
   ```bash
   docker compose exec api python -m app.rotate_keys
   ```
5. Remove `OLD_KEY` so only `TOTP_ENCRYPTION_KEY=NEW_KEY` remains, then run `docker compose up -d api`.
   Keep the old key somewhere safe until you have confirmed that 2FA logins work.

### Database password

Change the password inside PostgreSQL (`ALTER ROLE`), update `POSTGRES_PASSWORD` in `.env`, then run
`docker compose up -d`.

## Backup and restore

```bash
./scripts/backup.sh                                   # -> backups/tallyzero-YYYYmmdd-HHMMSS.dump
./scripts/backup.sh /path/to/file.dump

docker compose stop api web                           # stop writers before restoring
./scripts/restore.sh backups/tallyzero-YYYYmmdd-HHMMSS.dump
docker compose start api web
```

- Backups are compressed PostgreSQL custom-format dumps. Restore **replaces** the current database and asks
  you to type `restore` (or pass `--yes` for scripts).
- By default both scripts use `docker compose exec db`. Set `DATABASE_URL` to use a local
  `pg_dump` / `pg_restore` instead:
  `DATABASE_URL=postgresql://user:pass@host:5432/tallyzero ./scripts/backup.sh`.
- **Nightly backups with cron:**
  ```cron
  15 2 * * * cd /opt/tallyzero && ./scripts/backup.sh >> backups/backup.log 2>&1 && find backups -name '*.dump' -mtime +30 -delete
  ```
  A systemd timer works the same way: a service that runs `./scripts/backup.sh` plus a timer with
  `OnCalendar=*-*-* 02:15`.
- Copy backups off the server. **Back up `.env` separately** (for example in a password manager). A database
  dump does not contain `SECRET_KEY` or `TOTP_ENCRYPTION_KEY`, and without `TOTP_ENCRYPTION_KEY` the stored
  authenticator secrets in a restored database cannot be decrypted, which would force users to reset 2FA.

## Architecture

```
browser ──> web (Nginx: static React build, proxies /api/) ──> api (FastAPI, /api/v1) ──> db (PostgreSQL 16)
```

| Service | Role |
|---|---|
| `db` | PostgreSQL 16 with the persistent `tallyzero_pgdata` volume and a `pg_isready` health check |
| `api` | FastAPI + SQLAlchemy 2 (async) + Alembic; runs migrations on start; `/api/v1/health` health check |
| `web` | React 19 + TypeScript + Vite + Tailwind build, served by Nginx with SPA fallback and `/api/` proxy |

**Data model.** `users`, `user_totp_devices` (named authenticators), `refresh_tokens` (one token family per
device session), `password_reset_tokens`, `totp_recovery_codes`, `budgets`, `category_groups`, `line_items`,
`recurring_bills`, `transactions`, `transaction_splits`, and the `sync_changes` log. All money columns are
`BIGINT` cents. Mutable records carry `updated_at`, `version` and `deleted_at` (soft delete).

**Account isolation.** Every query is scoped to the signed-in account, and another account's IDs return
`404`. As a database-level backstop, composite foreign keys such as `(budget_id, user_id)` and
`(line_item_id, user_id)` make it impossible for a row to reference another account's parent row. Deferred
constraint triggers check at commit that each transaction's splits add up exactly to its total.

**Sync feed.** Database triggers append every change to `sync_changes`. Inserts into the log are serialized
with a transaction-scoped advisory lock (migration `0002`), so `seq` order matches commit order. The feed
also returns only rows whose 64-bit transaction id (`xid8`) is below the snapshot xmin watermark, so a slow
transaction can never make a client skip a change.

### API summary (`/api/v1`)

All endpoints except registration, login, 2FA verification, refresh and password reset require
`Authorization: Bearer <access_token>`. Errors are RFC 7807 Problem Details (`application/problem+json`).

| Area | Endpoints |
|---|---|
| Auth | `POST /auth/register`, `POST /auth/login`, `POST /auth/2fa/verify`, `POST /auth/refresh`, `POST /auth/logout`, `POST /auth/logout-all`, `GET /auth/me`, `GET /auth/sessions`, `DELETE /auth/sessions/{family_id}`, `POST /auth/password-reset/request`, `POST /auth/password-reset/confirm` |
| 2FA management | `GET /auth/2fa/devices`, `POST /auth/2fa/setup`, `POST /auth/2fa/enable`, `POST /auth/2fa/devices/{device_id}/remove`, `POST /auth/2fa/recovery-codes/regenerate`, `POST /auth/2fa/disable` |
| Budgets | `GET/POST /budgets`, `GET /budgets/{year}/{month}`, `PATCH/DELETE /budgets/{budget_id}`, `POST /budgets/{year}/{month}/copy-from/{src_year}/{src_month}?overwrite=false`, `POST /budgets/{budget_id}/zero-planned` |
| Groups & line items | `POST /budgets/{budget_id}/groups`, `PATCH/DELETE /groups/{group_id}`, `POST /groups/{group_id}/line-items`, `PATCH/DELETE /line-items/{item_id}` (`PATCH` accepts `group_id` to move an item), `POST /budgets/{budget_id}/groups/reorder`, `POST /groups/{group_id}/line-items/reorder` |
| Recurring bills | `GET/POST /recurring-bills`, `PATCH/DELETE /recurring-bills/{bill_id}`, `POST /budgets/{budget_id}/apply-recurring` |
| Transactions | `GET/POST /transactions`, `GET/PATCH/DELETE /transactions/{tx_id}`, `POST /transactions/import-csv/preview`, `POST /transactions/import-csv/commit` |
| Reports | `GET /reports/spending?year=&month=`, `GET /reports/monthly-trend?months=6&end_year=&end_month=` |
| Exports | `GET /exports/transactions.csv`, `GET /exports/budget.csv`, `GET /exports/ai-context?format=markdown\|json`; all accept `scope=month\|last_3_months\|last_6_months\|last_12_months\|all` (default `last_3_months`) and optional `year` & `month` (anchor month; `scope=month` defaults to your latest budget month) |
| Sync | `GET /sync/changes?since_seq=&limit=` |

## Local development and testing

Requirements: Python 3.12+, Node 22+, PostgreSQL 16+.

```bash
# API
cd backend
python -m venv .venv && . .venv/bin/activate
pip install -r requirements.txt
export DATABASE_URL=postgresql+asyncpg://USER:PASSWORD@localhost:5432/tallyzero
alembic upgrade head
uvicorn app.main:app --reload --port 8000

# Web (another terminal); Vite proxies /api to localhost:8000
cd frontend
npm install
npm run dev
```

Tests:

```bash
# Backend: needs a throwaway database (default tallyzero_test)
cd backend
createdb tallyzero_test
TEST_DATABASE_URL=postgresql+asyncpg://USER:PASSWORD@localhost:5432/tallyzero_test .venv/bin/python -m pytest -v
DATABASE_URL=postgresql+asyncpg://USER:PASSWORD@localhost:5432/tallyzero_test .venv/bin/python -m alembic check

# Frontend
cd frontend
npm test          # vitest
npm run build     # TypeScript type check + production bundle
```

The backend tests call the app through a small in-process ASGI client instead of `httpx`, because `httpx`
depends on `certifi` (MPL-2.0).

## Android app

The Android client lives in [`android/`](android/). Full build, signing, emulator and F-Droid notes are in
[`android/README.md`](android/README.md); the design notes are in [`android/ANDROID_SPEC.md`](android/ANDROID_SPEC.md).

Requirements: OpenJDK 17 and the Android SDK (Platform 35, Build Tools 35.0.0).

```bash
cd android
echo "sdk.dir=/path/to/android-sdk" > local.properties   # git-ignored
./gradlew testDebugUnitTest    # unit tests
./gradlew assembleDebug        # debug APK
./gradlew assembleRelease      # release APK (signed if signing.properties is present)
```

**Persistent release signing.** Updates install in place only if every release is signed with the same
key, so keep one release keystore and reuse it:

```bash
keytool -genkeypair -v -keystore tallyzero-release.jks -storetype PKCS12 \
  -alias tallyzero-release -keyalg RSA -keysize 4096 -validity 10000
cp signing.properties.example signing.properties   # then fill in the keystore path and passwords
```

If the signing file should live outside the repository, point the `TALLYZERO_SIGNING_PROPERTIES`
environment variable at it (for example `export TALLYZERO_SIGNING_PROPERTIES=/secure/path/signing.properties`);
when that file exists, Gradle uses it instead of `android/signing.properties`.

Store the keystore and its passwords outside the repository (for example in a password manager or a
secure backup). `.gitignore` excludes `*.jks`, `*.keystore` and `signing.properties`. If the key is lost,
future APKs cannot upgrade an installed copy in place.

## Dependencies and licenses

Direct dependencies, with licenses checked from installed package metadata:

| Component | Package | License |
|---|---|---|
| Backend | fastapi | MIT |
| Backend | uvicorn | BSD-3-Clause |
| Backend | starlette | BSD-3-Clause |
| Backend | sqlalchemy | MIT |
| Backend | alembic | MIT |
| Backend | asyncpg | Apache-2.0 |
| Backend | pydantic, pydantic-settings | MIT |
| Backend | argon2-cffi | MIT |
| Backend | pyjwt | MIT |
| Backend | pyotp | MIT |
| Backend | cryptography | Apache-2.0 OR BSD-3-Clause |
| Backend | slowapi | MIT |
| Backend | email-validator | Unlicense (public domain) |
| Backend (tests) | pytest | MIT |
| Backend (tests) | pytest-asyncio | Apache-2.0 |
| Frontend | react, react-dom | MIT |
| Frontend | react-router-dom | MIT |
| Frontend | @tanstack/react-query | MIT |
| Frontend | recharts | MIT |
| Frontend | lucide-react | ISC |
| Frontend | qrcode, @types/qrcode | MIT |
| Frontend | tailwindcss, @tailwindcss/vite | MIT |
| Frontend (build) | vite, @vitejs/plugin-react, vitest | MIT |
| Frontend (build) | typescript | Apache-2.0 |
| Frontend (tests) | jsdom | MIT |
| Images | postgres:16-alpine | PostgreSQL License |
| Images | nginx:1.27-alpine | BSD-2-Clause |
| Images | python:3.12-slim, node:22-alpine | PSF-2.0 / MIT (base images) |

**License note:** all direct dependencies are permissive. One transitive, **dev-only build tool** is not on
the permissive list: `lightningcss` 1.30.2 (and its platform binaries), pulled in by `@tailwindcss/node`,
is **MPL-2.0**. It runs only during the CSS build, is not modified, and is not shipped as application code
in the served bundle. MPL-2.0 is file-level copyleft, so this is low risk, but it is flagged here for your
decision. The alternative would be moving to a Tailwind version or CSS pipeline that does not use it.
Two more build-only transitive packages use permissive-style licenses outside the named list:
`caniuse-lite` (CC-BY-4.0, browser data) and `graceful-fs` (BlueOak-1.0.0).

## SimpleFIN Bridge bank import

1. In SimpleFIN Bridge, create a Setup Token and paste it on **Import → SimpleFIN Bank Sync**. The server
   exchanges it once for an Access URL, which is encrypted with the same Fernet keys as TOTP secrets
   (TOTP_ENCRYPTION_KEY) before it is stored. The Access URL is never returned by the API or written to logs.
2. Pick the checking account. Use **Fetch Transactions** to review a month before importing.
   **Automatic sync** is on by default once an account is selected (turn it off under Auto-Sync Settings
   if you prefer manual imports). Upgrading runs migration 0010, which turns it on for existing
   connections that already have an account selected. Previewing (**Fetch Transactions**) and listing
   accounts never change the last-sync time or the stored bank balances.
3. Automatic sync imports from the first of the current month or 14 days ago, whichever is earlier, so
   holds from the end of the previous month still clear when they post. The server checks for due
   syncs 30 seconds after startup and every 15 minutes after that. The web app and the Android app
   (on open and in its 15-minute background sync) ask for a session sync, which runs at most once per
   cooldown period (60 minutes by default).
   Each transaction goes to the budget for its own month. Months that have no budget are skipped and
   reported rather than created. Expenses go to the default expense line you name, or to an
   "Uncategorized" line inside a dedicated **Uncategorized** expense group (created automatically so
   uncategorized imports never pollute Housing or other categories). Income goes to the default income
   line you name, or to the month's first income line.
4. **Checking balance reconciliation & liquidity transfers:**
   - Each budget month has a `starting_checking_balance_cents` (editable inline in the Checking Balance
     card, or auto-populated by copying from the previous month, or set in one click via **Match Bank Available**, which targets the bank's Available balance, or its Actual balance if the bank does not report Available).
   - SimpleFIN stores both **Actual** (`balance`) and **Available** (`available-balance`) balances. The
     Checking Balance card shows `Bank Avail: ... · Actual: ... (pending)` and compares Checking Balance
     with Available.
   - **Pending transactions:** every SimpleFIN fetch (preview, Sync Now, session-start and background
     sync) requests `pending=1`. Pending transactions are imported with `is_pending = true`, shown with a
     **Pending** badge, and counted in Checking Balance. When a pending transaction posts it is updated in
     place (same SimpleFIN id, or a matching pending row of the same kind and amount within 5 days if the
     bank assigns a new id), keeping the line item you chose. A pending amount or date change (for example
     a tip) is applied in place. Pending holds that the bank drops are soft-deleted on the next full sync
     unless the bank reported an error. The sync result reports `updated_pending_count` and
     `removed_pending_count`.
   - Internal savings/share liquidity moves (`Transfer to/from Share`, `Savings Transfer`) are
     auto-detected as `is_transfer=true`: they adjust `Checking Balance` (`Starting + Received − Paid +
     Transfers In − Transfers Out`) without counting as budget income, budget spending, line-item actuals,
     or reports. Loan payments (`Transfer to Loan`) are never treated as liquidity transfers and remain
     regular budget expenses. Use **Auto-tag Share Transfers** (`POST /api/v1/simplefin/reclassify-transfers`)
     to idempotently tag already-imported share transfers.
5. Duplicates are prevented by a stable hash of the SimpleFIN account and transaction id, so repeated
   syncs never import the same transaction twice. A per-account database lock keeps two devices, or a
   device and the background loop, from fetching at the same time.

Security: only https URLs are accepted, and the server refuses hosts that resolve to private,
loopback, link-local or otherwise non-public addresses. Redirects are not followed. Key rotation with
python -m app.rotate_keys re-encrypts stored SimpleFIN credentials as well as TOTP secrets. The API
server needs outbound HTTPS access to your Bridge host.

## Multi-month CSV import

The **Import CSV** page can take one file that spans any number of months (up to 10,000 rows and 5,000,000
characters per request).

- **Auto-route by transaction date (all months)** is on by default. The preview lists every month detected
  in the file and which monthly budgets will be created automatically. On commit, each row goes to the
  budget for its own `(year, month)`; missing months are created, and a month whose rows are all duplicates
  is not created.
- Each row keeps an explicit line item from the file when it matches one in that month. Otherwise your
  merchant rules are applied, then any default line item you chose on the import page, and finally an
  `Uncategorized` expense line or `Other Income` line for that month.
- Duplicate detection works across the whole file and against transactions already stored.
- Switch to single-month mode to send every row into one chosen budget, as before.
- Endpoints: `POST /api/v1/transactions/import-csv/preview` and `POST /api/v1/transactions/import-csv/commit`
  with `"auto_route_by_date": true` (no `budget_id` needed).

## Budget month actions

| Action | Endpoint | Effect |
|---|---|---|
| Zero out planned amounts | `POST /api/v1/budgets/{budget_id}/zero-planned` | Sets `planned_cents` on every live line item of the month to 0. Groups, line items, sinking-fund carryovers and transactions are unchanged. Each changed line item gets a version bump and a sync-feed entry. Returns the updated budget. |
| Reset / delete this month | `DELETE /api/v1/budgets/{budget_id}` (optional `?version=`) | Soft-deletes the budget together with its groups, line items and tracked transactions, and writes sync tombstones for all of them. The month can be created again, or filled by copying, right away. |
| Copy from another month | `POST /api/v1/budgets/{year}/{month}/copy-from/{src_year}/{src_month}` | Copies groups, line items and planned amounts, and carries sinking-fund balances forward. Transactions are not copied. If the target month already has a budget, the request returns `409`. |
| Overwrite from another month | same, with `?overwrite=true` | If the target month has a budget, it is soft-deleted (with its groups, line items and transactions) and replaced by the copy, all in one transaction. If the target is empty, this behaves like a normal copy. |

Budget summaries and details include `transaction_count`, the number of live tracked transactions in the month, so clients can warn before a reset or overwrite. All of these actions are limited to the signed-in account's own budgets.

## Exports and AI budget context

All export endpoints require a bearer token and only ever read the signed-in account's budget data.

| Endpoint | Output |
|---|---|
| `GET /api/v1/exports/transactions.csv` | Columns `date,budget_month,payee,kind,amount,category_group,line_item,is_split,transaction_total,memo`. One row per split, newest first. Amounts are decimal dollars. Free-text cells that start with `=`, `+`, `@`, a tab or a non-numeric `-` are prefixed with an apostrophe to prevent spreadsheet formula injection. |
| `GET /api/v1/exports/budget.csv` | Columns `budget_month,group_name,group_kind,line_item,is_sinking_fund,carryover,planned,actual,remaining,percent_used`, ordered by month, then group and line-item order. |
| `GET /api/v1/exports/ai-context?format=markdown` (default) | A Markdown briefing: methodology (Left to Budget, Checking Balance, sinking-fund carryover), a cross-month overview with spending change, top spending groups, over-budget line items, largest expenses, recurring bills, sinking funds, each month's line items, the transaction ledger with split breakdowns, and suggested questions. |
| `GET /api/v1/exports/ai-context?format=json` | The same information as structured JSON (`schema_version`, `exported_at`, `methodology_context`, `scope`, `overview`, `highlights`, `recurring_bills`, `sinking_funds`, `months`), with exact integer `*_cents` values alongside formatted amounts. |

Scope: `month`, `last_3_months` (default), `last_6_months`, `last_12_months`, `all`. Optional `year` and `month` set the anchor month (the single month for `scope=month`, or the last month of a multi-month range). Without them the anchor is your latest budget month. Months without a budget are skipped. Responses are sent as attachments with `Cache-Control: no-store`.

## Organizing the Budget page

- **Collapse groups:** tap the chevron on the left of any category group header to fold or unfold it. A collapsed group shows a short summary on its header (item count, planned and actual). Collapsed groups are remembered by name in this browser (`localStorage` key `tallyzero_collapsed_groups`), so they stay collapsed across reloads and months. **Budget Actions** also has **Collapse all groups** and **Expand all groups**.
- **Organize mode:** tap **Organize** in the Budget page header. Each group header gets up/down buttons, and each line item gets up/down buttons plus a **Move to…** picker listing compatible groups. While organizing, tapping a line item does not open its transactions screen. **Done** (in the header or on the banner) leaves Organize mode. Changes save immediately.
- **Edit Line Item:** the edit dialog also has a **Category Group** selector for moving an item.

| Action | Endpoint | Notes |
|---|---|---|
| Reorder category groups | `POST /api/v1/budgets/{budget_id}/groups/reorder` with `{ "group_ids": [...] }` | The list must contain exactly the active group ids of that budget, with no duplicates; otherwise `422`. Sets `sort_order` to 0, 1, 2, … Returns the updated budget. |
| Reorder line items in a group | `POST /api/v1/groups/{group_id}/line-items/reorder` with `{ "line_item_ids": [...] }` | Same exact-set rule. Returns the updated budget. |
| Move a line item to another group | `PATCH /api/v1/line-items/{item_id}` with `{ "version": n, "group_id": "..." }` | The target must be an active group in the same budget month. Income items can only move between income groups; expense and savings items can move between expense and savings groups. Otherwise `422`. The item is placed at the end of the target group. Its planned amount and tracked transactions move with it. |

Reorders run under the per-account write lock, and every row whose order changed gets a version bump and a sync-feed entry so other devices pick it up. Copying a month keeps the group and line-item order. Other accounts' budgets return `404`.

## License

TallyZero is released under the [MIT License](LICENSE).
