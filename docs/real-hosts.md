# Private HTTP monitoring

Use a separate controller process for one Go agent. Existing services are always read-only; only a managed child worker started with `-demo` can be restarted.

## Setup

From the repo root, follow the [Python and frontend setup](../README.md#quick-start), then install Go 1.22+ on Linux. To enable diagnosis, Prism gating, and natural-language monitor management, set `SARVAM_API_KEY` in the controller's private `.env`. Without a key, basic regex parsing and local rules still work.

Run these commands in one Bash shell. Keep the generated operator password private.

```sh
umask 077
(cd agent && go build -o nightshift-agent .)
export NIGHTSHIFT_AGENT_TOKEN="$(openssl rand -hex 24)"
operator_password="$(openssl rand -hex 24)"
printf 'Local operator password: %s\n' "$operator_password"

NIGHTSHIFT_MONITOR=1 NIGHTSHIFT_POLICY=assisted \
NIGHTSHIFT_OPERATOR_PASSWORD="$operator_password" \
.venv/bin/uvicorn nightshift.main:app --app-dir backend --host 127.0.0.1 --port 8100 &
controller_pid=$!
./agent/nightshift-agent -dynamic -controller http://127.0.0.1:8100 &
agent_pid=$!
```

Open [the private console](http://127.0.0.1:8100) with username `nightshift` and the printed password. Select **Enable ringtone** and keep the tab open.

Use the monitor prompt bar (even while on standby) to manage checks dynamically:

- `watch disk usage and alert if it hits 90 percent`
- `alert me if memory hits 95 percent` or `alert me if cpu hits 95 percent`
- `monitor nginx service`
- `watch https://example.com/health every 10s` or `watch tcp 127.0.0.1:5432`
- `what are you watching right now?`
- `pause the disk monitor`, `resume the disk monitor`, or `remove the memory monitor`

When finished, stop these two processes:

```sh
kill "$agent_pid" "$controller_pid"
unset NIGHTSHIFT_AGENT_TOKEN operator_password
```

Keep the controller outside the monitored host's failure domain. Use a private HTTPS endpoint for remote clients and agents. Basic auth and bearer tokens require protected transport. Use distinct secrets of at least 16 ASCII characters and keep the Sarvam key and operator password off the agent.

## Dynamic monitor API & safety

| Endpoint | Behavior |
| --- | --- |
| `GET /api/monitors` | Lists configured monitors, live states, and `config_version`. |
| `POST /api/monitors` | Validates a structured monitor spec and adds it after Prism approval. |
| `POST /api/monitors/prompt` | Parses natural-language intent via DeepSeek V4.1 Flash (or offline fallback), answers live multi-host VM Q&A, runs briefings, validates specs, and gates edits with Prism. |
| `POST /api/briefing` | Generates a spoken summary in English (`en-IN`), Hinglish (`hinglish`), Hindi (`hi-IN`), Marathi (`mr-IN`), or Tamil (`ta-IN`) across connected hosts, monitors, incidents, and durable tasks. |
| `POST /api/monitors/{id}/pause` | Creates a 45-second pending approval to pause or timed-snooze (`duration_sec`) the monitor. |
| `POST /api/monitors/{id}/resume` | Resumes a paused monitor immediately. |
| `DELETE /api/monitors/{id}` | Creates a 45-second pending approval to remove the monitor. |

Add another private Linux host (for example over Tailscale) by running the Go agent with a distinct `-host` name and the same `NIGHTSHIFT_AGENT_TOKEN`:

```sh
NIGHTSHIFT_AGENT_TOKEN="$token" ./nightshift-agent -dynamic -host aws -controller https://your-controller.ts.net:8443 -interval 3s
```

For an unattended `systemd` install, build release artifacts with `./deploy/build-release.sh`, copy `deploy/` and `dist-release/` to the host, and from the repository root on that host run `sudo NIGHTSHIFT_AGENT_TOKEN="$token" ./deploy/install-agent.sh ./dist-release/nightshift-agent-linux-amd64 <host-id> <controller-url>` (use the `arm64` binary on ARM64 hosts). To add a base HTTP probe alongside dynamic monitors, use the `systemd` drop-in [deploy/base-probe.conf](../deploy/base-probe.conf) with `-url http://127.0.0.1:8100/readyz` instead of `-dynamic`. See [deploy/README.md](../deploy/README.md) for the hardened units and `deploy/run-sandbox.sh` for the [recording walkthrough](demo-script.md).

Each host streams lightweight `/proc` and `syscall.Statfs` metrics into `snapshot().hosts`, powering fleet cards and cross-host questions like *"What's using CPU right now?"*.

Guardrails: max `25` monitors per host, minimum interval `5s`, no arbitrary shell commands, no redirects/userinfo in URLs, and cloud metadata endpoints blocked. Adding or resuming a read-only monitor applies immediately after validation and Prism approval; pausing or removing always requires a single-use 45-second operator approval.

## Response policy

The agent reports every three seconds and syncs monitor config only when `config_version` changes. Two consecutive failures (three for CPU) open an incident; three healthy samples close it. A 15-second heartbeat gap after connection raises an unknown-health alert and cancels pending actions. Running a single controller process is required. Do not share its database across different targets.

| NIGHTSHIFT_POLICY | Stopped managed worker |
| --- | --- |
| `observe` | Diagnose and escalate only. |
| `assisted` (default) | Require a Prism check and a separate operator approval. |
| `autonomous` | Permit one restart without ringing if the evidence and model checks below pass. Escalate otherwise. |

Autonomous mode pre-authorizes only an exited, unreachable managed child. DeepSeek V4.1 Flash 1214 must recommend that repair with confidence of at least 0.8. Prism must pass the local safety gate and assign at least 0.7 to the confirm tier. These are prototype thresholds. The controller checks a fresh matching report before sending a restart. No model can supply a shell command.

There is one restart attempt per incident and a 15-minute cooldown on automatic restarts. If the service stays down after the attempt, Nightshift rings for manual investigation. Read-only questions can use up to 12 recent messages for context. The controller sends sanitized health facts, including up to `2 KB` of `journalctl` output captured while a failing systemd check has not yet produced a non-empty log (`systemctl` and `journalctl` share a `2.5s` deadline), and conversational input to Sarvam. Probe response bodies stay off the controller.

The SQLite file (`NIGHTSHIFT_DB`, default `nightshift.sqlite3`, mode `0600` with WAL + `synchronous=FULL`) stores monitors, incidents, redacted transcripts/briefings/investigations, an outbox, deduplication records, and activity (capped at `500` rows, with periodic retention pruning). Protect it as private data. Unauthenticated `GET`/`HEAD` probes at `/healthz` and `/readyz` expose minimal liveness and readiness JSON only. See [deploy/README.md](../deploy/README.md) for hardened `systemd` units and online SQLite backups. A controller restart drops repair approvals and escalates unfinished incidents instead of replaying queued actions.
