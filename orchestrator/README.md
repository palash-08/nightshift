# Nightshift Durable Sidecar (`pi-durable`)

Optional Node.js worker built on pinned `@earendil-works/pi-durable@1.12.0` and SQLite. It consumes committed outbox events from FastAPI and persists waiting workflows across process crashes and restarts:

- **Missed-call escalation** (`nightshift.escalation`): sleeps for `NIGHTSHIFT_ESCALATION_MS` (default `60000`) when an incident rings. Cancels immediately if the operator answers, declines, or the monitor recovers. Otherwise sends one idempotent reminder to FastAPI.
- **Timed monitor snoozes** (`nightshift.snooze`): sleeps until `unpause_at` when a monitor is paused with a duration (e.g. `pause disk for 30 minutes`, or `15m`/`1h`/`4h` from the Snooze picker). Cancels if resumed, replaced, or removed early. Otherwise sends one idempotent resume request to FastAPI.
- **Read-only Detective** (`nightshift.detective`): spawned alongside escalation when an incident rings. Fetches sanitized facts from `GET /api/orchestrator/facts/{incident_id}`, runs a strict read-only DeepSeek V4.1 Flash diagnosis (or deterministic fallback if `SARVAM_API_KEY` is unset), checkpoints the completed diagnosis before posting so a crash during reporting avoids re-running the model (a crash during the model request itself still retries), and reports idempotently to `POST /api/orchestrator/investigation`. Answering the call or closing the incident aborts an in-flight Detective request.
- **Live task graph**: pushes active/sleeping task summaries to `POST /api/orchestrator/graph` so both the web console and Android app show durable workflows and the latest Detective brief in real time.

FastAPI remains the sole authority for authentication, Prism scoring, approvals, and monitor execution.

## Requirements

- Node.js `>= 22.19.0` (tested on `v24.22.0`)

## Usage

```sh
cd orchestrator
npm ci
export NIGHTSHIFT_ORCHESTRATOR_TOKEN="$(openssl rand -hex 24)"
# Pass the same NIGHTSHIFT_ORCHESTRATOR_TOKEN to the FastAPI controller.
NIGHTSHIFT_CONTROLLER=http://127.0.0.1:8100 \
NIGHTSHIFT_DURABLE_DB=nightshift-durable.sqlite3 \
npm start
```

Optional environment variables:

- `SARVAM_API_KEY` — enables DeepSeek V4.1 Flash inside `nightshift.detective` (falls back to a deterministic summary when omitted).
- `NIGHTSHIFT_ESCALATION_MS` — reminder wait in milliseconds (default `60000`, minimum `1000`).
- `NIGHTSHIFT_OUTBOX_POLL_MS` — outbox polling interval in milliseconds (default `1000`, clamped `250..5000`).
- `NIGHTSHIFT_ALLOW_INSECURE_HTTP` — set to `1` only if connecting to a non-loopback `http://` controller (default enforces HTTPS).

Storage files (`DB_PATH`, `-wal`, `-shm`, and single-writer `.lock`) are enforced `0600` under `umask(0o077)`. See [deploy/README.md](../deploy/README.md) for the hardened `systemd` unit.
