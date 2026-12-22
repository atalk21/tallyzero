#!/usr/bin/env bash
# TallyZero database restore.
#
# Usage:
#   ./scripts/restore.sh BACKUP_FILE [--yes]
#
# Restores a custom-format dump created by scripts/backup.sh. THIS REPLACES the
# current contents of the TallyZero database. Stop the API first so nothing writes
# during the restore:
#   docker compose stop api web
#   ./scripts/restore.sh backups/tallyzero-20261221-021500.dump
#   docker compose start api web
#
# Modes (same as backup.sh):
#   1. Docker Compose (default): runs pg_restore inside the "db" service.
#   2. Direct connection: set DATABASE_URL to restore with the local pg_restore client.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FILE="${1:-}"
CONFIRM="${2:-}"

if [ -z "$FILE" ] || [ ! -f "$FILE" ]; then
  echo "Usage: $0 BACKUP_FILE [--yes]" >&2
  exit 1
fi

if [ "$CONFIRM" != "--yes" ]; then
  echo "This will REPLACE the current TallyZero database with: $FILE"
  read -r -p "Type 'restore' to continue: " answer
  if [ "$answer" != "restore" ]; then
    echo "Aborted."
    exit 1
  fi
fi

if [ -n "${DATABASE_URL:-}" ]; then
  PG_URL="${DATABASE_URL/postgresql+asyncpg:/postgresql:}"
  echo "Restoring via DATABASE_URL from $FILE"
  pg_restore --clean --if-exists --no-owner --dbname="$PG_URL" "$FILE"
else
  cd "$ROOT_DIR"
  if docker compose version >/dev/null 2>&1; then COMPOSE=(docker compose); else COMPOSE=(docker-compose); fi
  echo "Restoring via docker compose (service db) from $FILE"
  "${COMPOSE[@]}" exec -T db sh -c 'pg_restore --clean --if-exists --no-owner -U "$POSTGRES_USER" -d "$POSTGRES_DB"' < "$FILE"
fi

echo "Restore complete. Start the stack again with: docker compose up -d"
