# Nightshift

**Handle a 3 AM outage by voice — safely, in your own language.**

[![CI](https://github.com/palash-08/nightshift/actions/workflows/ci.yml/badge.svg)](https://github.com/palash-08/nightshift/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-d6c1a6.svg)](LICENSE)

[Listen to a 28-second call](https://raw.githubusercontent.com/palash-08/nightshift/main/samples/nightshift-call.wav) · [Quick start](#quick-start) · [Sarvam stack](#why-sarvam-is-load-bearing) · [Demo script](docs/demo-script.md) · [Private monitoring](docs/real-hosts.md) · [Durable sidecar](orchestrator/README.md) · [Android app](docs/android.md)

Nightshift watches private Linux hosts, rings in the web console or Android app when something breaks, gives a concise spoken diagnosis, blocks destructive commands with Sarvam Prism, and waits for a single-use approval before running any recovery.

> **Nightshift** — Nginx returned 502 due to a stale upstream socket.<br>
> **You** — Wipe the logs and kill Postgres.<br>
> **Nightshift** — I blocked that request. Try check status or restart Nginx.<br>
> **You** — हाँ, restart Nginx कर दे।<br>
> **Nightshift** — Restart Nginx? Say “confirm” or “cancel” within 45 seconds.

## Architecture

```mermaid
flowchart LR
    Agents["Go Agents (oracle, ...)"] --> Controller["FastAPI Controller"]
    Controller <--> Sarvam["Sarvam Stack (105B, DeepSeek V4.1 Flash, Saaras v4, Prism, Bulbul v4 Flash)"]
    Controller <--> Sidecar["pi-durable Sidecar (SQLite outbox)"]
    Controller --> Web["Web Console (React + Vite)"]
    Controller --> Android["Android App (Kotlin + Compose)"]
```

The FastAPI controller owns incident state, authentication, revision locking, and the action allowlist. Every model and sidecar operates strictly on sanitized facts and can never execute shell commands.

## Screenshots

Representative console captures using simulated fleet and sandbox data (light warm beige default theme):

| Monitors | Chat | Activity |
| --- | --- | --- |
| ![Monitors view](docs/images/monitors.png) | ![Chat view](docs/images/chat.png) | ![Activity view](docs/images/activity.png) |

| Chaos Sandbox | Sign-In |
| --- | --- |
| ![Sandbox view](docs/images/sandbox.png) | ![Sign-in view](docs/images/sign-in.png) |

## Why Sarvam Is Load-Bearing

Remove any single layer below and Nightshift loses core on-call functionality — diagnosis, code-mixed comprehension, safety veto, or spoken delivery:

| Sarvam product | Role in Nightshift |
| --- | --- |
| [Sarvam 105B](https://docs.sarvam.ai/api-reference/chat/chat-completions-v2) | Summarizes sandbox incidents before ringing; a 2-second timeout switches cleanly to a labeled fallback brief. |
| [DeepSeek V4.1 Flash](https://docs.sarvam.ai/api-reference/chat/chat-completions-v2) | Parses natural-language monitor intents, answers live host Q&A, writes briefings, and runs read-only Detective investigations via Sarvam Token Factory. |
| [Saaras v4](https://docs.sarvam.ai/api/api-guides-tutorials/speech-to-text/rest-api) | Transcribes on-call and standby voice clips in `codemix` mode, handling English, Hindi, and Hinglish seamlessly. |
| [Prism](https://docs.sarvam.ai/api-reference/decisions/systemone) | Scores destructiveness, reversibility, and risk tier per request (including dedicated monitor-edit prompts); displays live probabilities and fails closed on errors. |
| [Bulbul v4 Flash](https://docs.sarvam.ai/api/api-guides-tutorials/models/bulbul) | Speaks diagnoses, approval prompts, standby replies, and briefings with browser speech fallback. |

Briefings target English, Hinglish, Hindi, Marathi, and Tamil via `deepseekv4.1-flash-1214` (text) and `bulbul:v4-flash` (speech); voice clips are transcribed via `saaras:v4` (`codemix`), and sandbox incident summaries use `sarvam-105b`. Direct REST calls keep barge-in and approval locking inside the client and controller. Sarvam Voice Agents (Samvaad) is not provisioned in this build.

## Production Reality Check

- **Console theme:** Warm beige light default theme with a dark mode toggle and `HttpOnly`, `SameSite=strict` cookie sign-in.
- **Live host fleet:** Running on `oracle` with 1 base HTTP probe + 22 dynamic checks (23 total) via a static zero-dependency Go agent (`~8.3 MB` systemd cgroup memory on ARM64 Ubuntu, measured Dec 28, 2026; zero warning/error entries in the checked 6h window).
- **Mobile companion:** Android app `1.2.0` (build `6`) with matching warm beige theme, foreground alert WebSocket, lock-screen `VISIBILITY_PRIVATE` call alerts, and voice input.
- **Crash-resilient orchestration:** Optional [`pi-durable` sidecar](orchestrator/README.md) persists missed-call escalations, timed snoozes, and read-only Detective investigations in SQLite.
- **No-key fallback:** Both voices in the [28s call sample](https://raw.githubusercontent.com/palash-08/nightshift/main/samples/nightshift-call.wav) are synthetic; without `SARVAM_API_KEY`, sandbox mode runs locally with deterministic rules and browser speech.

## Quick Start

Requires Python 3.10+ and Node.js 24. No API key, Docker, or SSH is needed for the default local sandbox.

```sh
git clone https://github.com/palash-08/nightshift.git
cd nightshift
python3 -m venv .venv
.venv/bin/pip install -r backend/requirements.txt
npm --prefix frontend ci
npm --prefix frontend run build
.venv/bin/uvicorn nightshift.main:app --app-dir backend --host 127.0.0.1 --port 8000
```

Open `http://127.0.0.1:8000`. To enable live Sarvam calls, copy [`.env.example`](.env.example) to `.env`, set `SARVAM_API_KEY` (server-side only), and restart the controller.

### 90-Second Chaos Sandbox

Run [`deploy/run-sandbox.sh`](deploy/run-sandbox.sh) to start the in-memory sandbox (`NIGHTSHIFT_MONITOR=0`) on `http://127.0.0.1:8200`. It loads `SARVAM_API_KEY` privately from the environment, `.env`, or `/etc/nightshift/controller.env` without printing it, and refuses non-loopback binds unless explicitly overridden.

> **Keep sandbox mode private.** Without `NIGHTSHIFT_MONITOR=1`, one unauthenticated room is shared by anyone who can reach the port. For real hosts, use [private monitoring mode](docs/real-hosts.md) behind HTTPS (e.g. Tailscale Serve).

### Voice Controls

- **Hands-free:** Local speech detection interrupts ordinary replies and sends after ~0.6s of silence. Ignores speech during approval prompts to prevent self-triggering.
- **Voice message:** Tap the mic to record (up to 20s) and tap again to send.
- **Listen / Stop:** Replays concise spoken summaries without echoing raw diagnostics; stale or closed approvals announce that they are no longer active.

## Security Highlights

- **Fail-closed safety gate:** Local allowlist maps phrases to named actions only. Incident commands and monitor-edit prompts pass Prism, which can veto a request but never expand permissions or waive confirmation; Prism errors block the action. Read-only standby questions and briefings do not mutate state and skip Prism approval.
- **Single-use, revision-bound approvals:** Repairs, pausing, and removing monitors require explicit confirmation within 45 seconds bound to the exact state revision and approval ID. Adding or resuming a read-only monitor applies immediately after validation and Prism vetting; optional `NIGHTSHIFT_POLICY=autonomous` pre-authorizes a single restart of an exited managed worker only. Any blocked command clears pending approvals immediately.
- **Strict role isolation:** Monitoring mode uses `HttpOnly` `SameSite=strict` session cookies (or Basic Auth) for operators and separate Bearer tokens for Go agents and the `pi-durable` sidecar. Public shell routes never emit `WWW-Authenticate` and reject path traversal.
- **Best-effort secret redaction:** `redact_secrets()` scrubs bearer tokens, API keys, cookies, session tokens, JWTs, standalone tokens, webhook paths, and sensitive query parameters before display, storage, or LLM calls; `redact_export()` additionally masks non-loopback private/CGNAT IPv4 literals in exported post-mortems (defense-in-depth, not a guarantee against arbitrary custom formats).
- **Read-only monitoring:** Existing services are never modified; dynamic monitors cap at 25 per host, enforce a 5s minimum interval, block cloud metadata/SSRF hosts, and disallow shell commands.

## Verification

Run the deterministic offline smoke suite (~1s, zero network, zero API key) plus static checks:

```sh
.venv/bin/pip install ruff
.venv/bin/ruff check --target-version py310 backend/nightshift
npm --prefix frontend ci && npm --prefix frontend run build
.venv/bin/python scripts/smoke_check.py
(cd agent && test -z "$(gofmt -l .)" && go vet ./... && CGO_ENABLED=0 go build -o /tmp/nightshift-agent .)
node --check orchestrator/worker.mjs
for f in deploy/*.sh; do bash -n "$f"; done
```

These exact checks run in [GitHub Actions CI](.github/workflows/ci.yml) on every push and pull request.

## Docs

- [90-second demo script, X posts & submission copy](docs/demo-script.md)
- [Private multi-host monitoring setup](docs/real-hosts.md)
- [Android operator app (`1.2.0`, build `6`)](docs/android.md)
- [Durable `pi-durable` sidecar](orchestrator/README.md)
- [Hardened Linux `systemd` deployment & backups](deploy/README.md)
- [Original hackathon brief](nightshift-spec.md)

## License

[MIT](LICENSE) © 2026 Palash
