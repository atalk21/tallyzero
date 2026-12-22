#!/usr/bin/env bash
# Generate a local .env file with fresh randomized secrets.
# Usage:
#   ./scripts/init-env.sh            # generates .env with SEED_DEMO_DATA=false
#   ./scripts/init-env.sh --demo     # generates .env with SEED_DEMO_DATA=true (for testing)
#   ./scripts/init-env.sh --force    # overwrite an existing .env
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
TEMPLATE="${ROOT_DIR}/.env.example"
TARGET="${ROOT_DIR}/.env"

DEMO="false"
FORCE="false"
for arg in "$@"; do
  case "$arg" in
    --demo) DEMO="true" ;;
    --force) FORCE="true" ;;
    -h|--help)
      echo "Usage: $0 [--demo] [--force]"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 1
      ;;
  esac
done

if [[ -f "$TARGET" && "$FORCE" != "true" ]]; then
  echo "Refusing to overwrite existing ${TARGET}. Pass --force to replace it." >&2
  exit 1
fi

if command -v python3 >/dev/null 2>&1; then
  PG_PASS="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
  SECRET_KEY="$(python3 -c 'import secrets; print(secrets.token_urlsafe(48))')"
  TOTP_KEY="$(python3 -c 'import base64, secrets; print(base64.urlsafe_b64encode(secrets.token_bytes(32)).decode())')"
elif command -v openssl >/dev/null 2>&1; then
  PG_PASS="$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=')"
  SECRET_KEY="$(openssl rand -base64 48 | tr '+/' '-_' | tr -d '=')"
  TOTP_KEY="$(openssl rand -base64 32 | tr '+/' '-_')"
else
  echo "Error: neither python3 nor openssl is installed." >&2
  exit 1
fi

umask 077
awk \
  -v pg_pass="$PG_PASS" \
  -v secret_key="$SECRET_KEY" \
  -v totp_key="$TOTP_KEY" \
  -v demo="$DEMO" \
  '
  /^POSTGRES_PASSWORD=/ { print "POSTGRES_PASSWORD=" pg_pass; next }
  /^SECRET_KEY=/        { print "SECRET_KEY=" secret_key; next }
  /^TOTP_ENCRYPTION_KEY=/ { print "TOTP_ENCRYPTION_KEY=" totp_key; next }
  /^SEED_DEMO_DATA=/    { print "SEED_DEMO_DATA=" demo; next }
  { print }
  ' "$TEMPLATE" > "$TARGET"

chmod 600 "$TARGET"
echo "Created ${TARGET} (chmod 600) with fresh randomized credentials (SEED_DEMO_DATA=${DEMO})."
echo "Replace these credentials before exposing TallyZero to production traffic."
