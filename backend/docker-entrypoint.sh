#!/bin/sh
# Apply database migrations (and optionally demo data) before starting the API.
set -eu

echo "[entrypoint] applying database migrations..."
attempt=1
until alembic upgrade head; do
  if [ "$attempt" -ge 10 ]; then
    echo "[entrypoint] migrations failed after $attempt attempts" >&2
    exit 1
  fi
  attempt=$((attempt + 1))
  echo "[entrypoint] migration attempt failed, retrying in 3s..."
  sleep 3
done

if [ "${SEED_DEMO_DATA:-false}" = "true" ]; then
  echo "[entrypoint] loading demo data..."
  python -m app.seed
fi

exec "$@"
