#!/usr/bin/env bash
# TallyZero database backup.
#
# Usage:
#   ./scripts/backup.sh [OUTPUT_FILE]
#
# Creates a compressed PostgreSQL custom-format dump (restorable with scripts/restore.sh).
# If OUTPUT_FILE is omitted, writes backups/tallyzero-YYYYmmdd-HHMMSS.dump.
#
# Two modes:
#   1. Docker Compose (default): runs pg_dump inside the running "db" service.
#        ./scripts/backup.sh
#   2. Direct connection: if DATABASE_URL is set, uses the local pg_dump client instead.
#        DATABASE_URL=postgresql://user:pass@host:5432/tallyzero ./scripts/backup.sh
#
# Schedule nightly backups with cron, e.g.:
#   15 2 * * * cd /opt/tallyzero && ./scripts/backup.sh >> backups/backup.log 2>&1
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${1:-}"
if [ -z "$OUT" ]; then
  mkdir -p "$ROOT_DIR/backups"
  OUT="$ROOT_DIR/backups/tallyzero-$(date +%Y%m%d-%H%M%S).dump"
fi

if [ -n "${DATABASE_URL:-}" ]; then
  # pg_dump wants a plain postgresql:// URL, not the SQLAlchemy +asyncpg form.
  PG_URL="${DATABASE_URL/postgresql+asyncpg:/postgresql:}"
  echo "Backing up via DATABASE_URL to $OUT"
  pg_dump --format=custom --no-owner --dbname="$PG_URL" --file="$OUT"
else
  cd "$ROOT_DIR"
  if docker compose version >/dev/null 2>&1; then COMPOSE=(docker compose); else COMPOSE=(docker-compose); fi
  echo "Backing up via docker compose (service db) to $OUT"
  "${COMPOSE[@]}" exec -T db sh -c 'pg_dump --format=custom --no-owner -U "$POSTGRES_USER" -d "$POSTGRES_DB"' > "$OUT"
fi

if [ ! -s "$OUT" ]; then
  echo "Backup failed: $OUT is empty" >&2
  rm -f "$OUT"
  exit 1
fi
echo "Backup complete: $OUT ($(du -h "$OUT" | cut -f1))"
