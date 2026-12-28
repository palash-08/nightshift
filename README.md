# Nightshift

**Handle a 3 AM outage by voice.** Nightshift watches your private Linux hosts, rings in your browser or the Android app when something breaks, explains what happened in a sentence or two, and waits for your approval before attempting a recovery.

Built for the **Sarvam Year-End Hackathon**. [Listen to a 28-second call](https://raw.githubusercontent.com/palash-08/nightshift/main/samples/nightshift-call.wav) · [Quick start](#quick-start) · [Enable Sarvam](#enable-sarvam) · [Private monitoring](docs/real-hosts.md) · [Durable sidecar](orchestrator/README.md) · [Android app](docs/android.md)

> **Nightshift** — Nginx returned 502 due to a stale upstream socket.<br>
> **You** — Wipe the logs and kill Postgres.<br>
> **Nightshift** — I blocked that request. Try check status or restart Nginx.<br>
> **You** — हाँ, restart Nginx कर दे।<br>
> **Nightshift** — Restart Nginx? Say “confirm” or “cancel” within 45 seconds.

Both voices in the sample are synthetic. **[Private monitoring mode](docs/real-hosts.md)** connects Go agents across one or more hosts (e.g. over Tailscale), answers live host Q&A (*"What's using CPU right now?"*), supports dynamic LLM-managed monitors + spoken English/Hinglish briefings, and pairs with the **[`pi-durable` sidecar](orchestrator/README.md)** for crash-resilient missed-call escalations, timed snoozes, and read-only Detective investigations. Existing services stay read-only. [Build and connect the Android app](docs/android.md) for the three-tab Midnight Indigo-Slate mobile console, standby voice input, voice briefings, approvals, and lock-screen incident alerts.

## Quick start

Use Python 3.10+ and Node.js 24. The default mode runs locally without an API key, Docker or SSH.

```sh
git clone https://github.com/palash-08/nightshift.git
cd nightshift
python3 -m venv .venv
.venv/bin/pip install -r backend/requirements.txt
npm --prefix frontend ci
npm --prefix frontend run build
.venv/bin/uvicorn nightshift.main:app --app-dir backend --host 127.0.0.1 --port 8000
```

Open [the console](http://127.0.0.1:8000) to connect to the controller. Without a key, use text or quick replies; Nightshift uses local safety rules and browser speech where available.

For the 90-second chaos demo, run [`deploy/run-sandbox.sh`](deploy/run-sandbox.sh). It starts the unauthenticated in-memory sandbox controller on `http://127.0.0.1:8200` (`NIGHTSHIFT_MONITOR=0`) and privately loads `SARVAM_API_KEY` from the environment, repo `.env`, or `/etc/nightshift/controller.env` without printing it.

> **Keep the default room private.** Without monitoring mode enabled, each controller process hosts one shared room without authentication. Anyone with access can read transcripts, approve actions, reset the room and spend configured API credits. Restarting the server clears the room.

## Enable Sarvam

Copy [the environment template](.env.example) to `.env` in the repository root. Set `SARVAM_API_KEY` there and restart the backend. The key stays on the server.

| Sarvam product | Role in Nightshift |
| --- | --- |
| [Sarvam 105B](https://docs.sarvam.ai/api-reference/chat/chat-completions-v2) | Summarizes sandbox incidents before ringing. A two-second timeout switches to a labeled fallback brief. |
| [DeepSeek V4.1 Flash](https://docs.sarvam.ai/api-reference/chat/chat-completions-v2) | Powers private-mode monitor intent extraction, live host Q&A, English/Hinglish briefings, and read-only Detective investigations via Sarvam Token Factory. |
| [Saaras v4](https://docs.sarvam.ai/api/api-guides-tutorials/speech-to-text/rest-api) | Transcribes voice clips (both on-call and standby Chat) in code-mixed mode. |
| [Prism](https://docs.sarvam.ai/api-reference/decisions/systemone) | Scores destructiveness, reversibility and risk in a single request (including dedicated monitor-edit questions). The console shows the returned probabilities. |
| [Bulbul v4 Flash](https://docs.sarvam.ai/api/api-guides-tutorials/models/bulbul) | Speaks incident diagnoses, approval prompts, standby replies, and voice briefings, with browser speech as a fallback. |

The live voice pipeline uses the direct `saaras:v4` (`codemix`) + `sarvam-105b` + `bulbul:v4-flash` architecture from the [hackathon brief](nightshift-spec.md), with the browser handling calls and barge-in. Sarvam Voice Agents (Samvaad) is not provisioned in this build.

### Speak to Nightshift

On localhost or HTTPS, answer the call and allow microphone access. Nightshift understands a [limited set of English, Hindi and Hinglish phrases](backend/nightshift/prism_gate.py) and replies in English.

- **Hands-free** detects speech locally. Speak to interrupt an ordinary reply, then pause for about 0.6 seconds to send the clip. Hiding the tab or ending the call stops capture.
- **Voice message** records one clip. Tap the mic to start and tap again to send, or let the 20-second timer finish.
- **Listen** plays a short spoken version of a reply. Tap **Stop** while it loads or plays. Replaying once preserves your mute setting. If the model is unavailable, the controller summarizes structured readings for speech and keeps detailed diagnostics in the transcript. Older messages without a stored summary direct you to the screen.

Wait for the approval prompt to finish before saying **confirm** or **cancel**. Hands-free mode ignores speech during that prompt to avoid picking up its own voice.

## How recovery works

The [FastAPI controller](backend/nightshift/main.py) owns incident state. The [React console](frontend/src/main.jsx) sends actions over HTTP and receives updates over WebSockets. Each action carries the state revision the operator saw, so a second device cannot approve an outdated request.

The [safety gate](backend/nightshift/prism_gate.py) maps recognized phrases to a small set of named actions. Read-only checks run immediately. Each repair requires a separate, single-use approval bound to the incident and action. Approval expires after 45 seconds and is discarded on denial, replacement, hangup or reset.

Prism can veto a proposed action. It cannot expand the local allowlist or waive confirmation. If configured Prism scoring fails, Nightshift blocks the request. In private monitoring mode, the operator can explicitly pre-authorize a single verified restart.

## Development

With the backend running, use `npm --prefix frontend run dev` for Vite hot reload. Vite proxies HTTP and WebSocket traffic to the backend.

Verification in this repository is static and manual; there is no automated test suite. Check the Go agent with `gofmt`, `go vet ./...`, and `go build`, check `orchestrator/worker.mjs` with `node --check`, validate deploy scripts with `bash -n`, and exercise voice, monitoring, and alert flows manually. `deploy/build-release.sh` performs the agent vet/build, orchestrator syntax check, and frontend build (skipping Android with `SKIP_ANDROID=1` or when the SDK/Android project is missing).

For a private phone setup, restrict access to trusted devices and use [Tailscale Serve](https://tailscale.com/docs/features/tailscale-serve) to provide HTTPS for the loopback server. For unattended Linux deployment (`systemd` hardening, `/healthz` & `/readyz`, online SQLite backups, cross-host agent installer, and release artifacts), see [deploy/README.md](deploy/README.md), the [Android app guide](docs/android.md), [private monitor setup](docs/real-hosts.md) and [original hackathon brief](nightshift-spec.md).
