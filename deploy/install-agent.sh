#!/usr/bin/env bash
set -euo pipefail

# Installs the hardened read-only Nightshift Go agent as a systemd service.
# Usage:
#   sudo NIGHTSHIFT_AGENT_TOKEN=... ./deploy/install-agent.sh <binary-path> <host-id> <controller-url>

BIN_SRC="${1:-}"
HOST_ID="${2:-}"
CONTROLLER_URL="${3:-}"
TOKEN="${NIGHTSHIFT_AGENT_TOKEN:-}"

if [[ -z "$BIN_SRC" || -z "$HOST_ID" || -z "$CONTROLLER_URL" || -z "$TOKEN" ]]; then
  echo "Usage: sudo NIGHTSHIFT_AGENT_TOKEN=... $0 <binary-path> <host-id> <controller-url>" >&2
  exit 2
fi
if [[ ! -f "$BIN_SRC" ]]; then
  echo "Binary not found: $BIN_SRC" >&2
  exit 1
fi
if ! (
  LC_ALL=C
  [[ "$TOKEN" =~ ^[!-~]{16,}$ ]] &&
    [[ "$TOKEN" != *$'\n'* && "$TOKEN" != *$'\r'* ]] &&
    [[ "$TOKEN" != *"'"* && "$TOKEN" != *'"'* && "$TOKEN" != *'`'* && "$TOKEN" != *'\'* ]]
); then
  echo "NIGHTSHIFT_AGENT_TOKEN must be 16+ printable ASCII characters without whitespace, quotes, or backslashes." >&2
  exit 2
fi
if ! [[ "$HOST_ID" =~ ^[a-z0-9._-]{1,48}$ ]]; then
  echo "Invalid host-id '$HOST_ID' (use lowercase [a-z0-9._-], max 48 chars)." >&2
  exit 2
fi
if ! (
  LC_ALL=C
  [[ "$CONTROLLER_URL" != *$'\n'* && "$CONTROLLER_URL" != *$'\r'* ]] && {
    [[ "$CONTROLLER_URL" =~ ^https://[^/@[:space:][:cntrl:]?#]+([/?#][^[:space:][:cntrl:]]*)?$ ]] ||
      [[ "$CONTROLLER_URL" =~ ^http://(127\.0\.0\.1|localhost|\[::1\])(:[0-9]{1,5})?([/?#][^[:space:][:cntrl:]]*)?$ ]]
  }
); then
  echo "Controller URL must use HTTPS for non-loopback hosts (allowed HTTP loopback: 127.0.0.1, localhost, [::1]): $CONTROLLER_URL" >&2
  exit 2
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

if ! id -u nightshift-agent >/dev/null 2>&1; then
  useradd --system --user-group --no-create-home --shell /usr/sbin/nologin nightshift-agent
fi
if ! getent group nightshift-agent >/dev/null 2>&1; then
  groupadd --system nightshift-agent
fi

install -o root -g root -m 0755 "$BIN_SRC" /usr/local/bin/nightshift-agent
install -d -o root -g root -m 0755 /etc/nightshift
umask 077
ENV_TMP="$(mktemp /etc/nightshift/.agent.env.XXXXXX)"
trap 'rm -f "$ENV_TMP"' EXIT
cat > "$ENV_TMP" <<EOF
NIGHTSHIFT_HOST_ID=${HOST_ID}
NIGHTSHIFT_CONTROLLER=${CONTROLLER_URL}
NIGHTSHIFT_AGENT_TOKEN=${TOKEN}
EOF
chown root:root "$ENV_TMP"
chmod 0600 "$ENV_TMP"
mv -f "$ENV_TMP" /etc/nightshift/agent.env
trap - EXIT

install -o root -g root -m 0644 "${SCRIPT_DIR}/nightshift-agent.service" /etc/systemd/system/nightshift-agent.service
systemctl daemon-reload
systemctl enable --now nightshift-agent.service
systemctl status -n 10 --no-pager -l nightshift-agent.service
