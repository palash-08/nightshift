#!/usr/bin/env bash
set -euo pipefail

# Runs the unauthenticated in-memory sandbox controller for local demos.
# Loads SARVAM_API_KEY privately (never prints it) from the current environment,
# repo .env, or /etc/nightshift/controller.env (using sudo -n when needed).

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

trim_ws() {
  local value="$1"
  value="${value#"${value%%[![:space:]]*}"}"
  value="${value%"${value##*[![:space:]]}"}"
  printf '%s' "$value"
}

extract_sarvam_key() {
  local line value
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    if [[ "$line" =~ ^[[:space:]]*(export[[:space:]]+)?SARVAM_API_KEY[[:space:]]*=(.*)$ ]]; then
      value="$(trim_ws "${BASH_REMATCH[2]}")"
      if [[ ${#value} -ge 2 && "$value" == \"*\" ]]; then
        value="${value:1:${#value}-2}"
      elif [[ ${#value} -ge 2 && "$value" == \'*\' ]]; then
        value="${value:1:${#value}-2}"
      fi
      if [[ -n "$value" ]]; then
        printf '%s\n' "$value"
        return 0
      fi
    fi
  done
  return 1
}

load_key_from_file() {
  local file="$1"
  if [[ -r "$file" ]]; then
    extract_sarvam_key < "$file" || true
  elif [[ -f "$file" ]] && command -v sudo >/dev/null 2>&1; then
    sudo -n cat "$file" 2>/dev/null | extract_sarvam_key || true
  fi
}

SARVAM_KEY="${SARVAM_API_KEY:-}"
if [[ -z "$SARVAM_KEY" && -f "${ROOT}/.env" ]]; then
  SARVAM_KEY="$(load_key_from_file "${ROOT}/.env")"
fi
if [[ -z "$SARVAM_KEY" && -f /etc/nightshift/controller.env ]]; then
  SARVAM_KEY="$(load_key_from_file /etc/nightshift/controller.env)"
fi
if [[ -n "$SARVAM_KEY" ]]; then
  export SARVAM_API_KEY="$SARVAM_KEY"
else
  echo "Note: SARVAM_API_KEY not found; continuing without Sarvam voice/diagnosis." >&2
fi

HOST="${HOST:-127.0.0.1}"
PORT="${PORT:-8200}"

if ! [[ "$PORT" =~ ^[0-9]+$ ]] || (( 10#$PORT < 1 || 10#$PORT > 65535 )); then
  echo "PORT must be an integer from 1 to 65535: $PORT" >&2
  exit 2
fi

is_loopback_host() {
  case "$1" in
    localhost|::1|\[::1\]) return 0 ;;
  esac
  [[ "$1" =~ ^127\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}$ ]]
}

if ! is_loopback_host "$HOST"; then
  if [[ "${ALLOW_NON_LOOPBACK:-0}" != "1" ]]; then
    echo "Refusing non-loopback HOST=$HOST: the sandbox has no authentication. Set ALLOW_NON_LOOPBACK=1 to override." >&2
    exit 2
  fi
  echo "Warning: binding the unauthenticated sandbox controller to non-loopback HOST=$HOST; restrict access to a trusted network." >&2
fi

if [[ ! -x "${ROOT}/.venv/bin/uvicorn" ]]; then
  echo "Missing ${ROOT}/.venv/bin/uvicorn; create .venv and install backend/requirements.txt first (see README.md Quick start)." >&2
  exit 1
fi
if [[ ! -r "${ROOT}/frontend/dist/index.html" ]]; then
  echo "Warning: starting API only. To serve the console, run npm --prefix frontend ci && npm --prefix frontend run build from the repo root, then relaunch the sandbox." >&2
fi

cd "$ROOT"
echo "Starting Nightshift sandbox controller at http://${HOST}:${PORT} (NIGHTSHIFT_MONITOR=0, in-memory room)" >&2
exec env NIGHTSHIFT_MONITOR=0 "${ROOT}/.venv/bin/uvicorn" nightshift.main:app --app-dir backend --host "$HOST" --port "$PORT"
