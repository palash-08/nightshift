# Nightshift

**Handle a 3 AM outage by voice.** Nightshift rings in your browser or the Android app, explains what broke in a sentence or two, and waits for your approval before attempting a recovery.

Built for the **Sarvam Year-End Hackathon**. [Listen to a 28-second call](https://raw.githubusercontent.com/palash-08/nightshift/main/samples/nightshift-call.wav) · [Run locally](#quick-start) · [Enable Sarvam](#enable-sarvam)

> **Nightshift** — Nginx returned 502 due to a stale upstream socket.<br>
> **You** — Wipe the logs and kill Postgres.<br>
> **Nightshift** — I blocked that request. Try check status or restart Nginx.<br>
> **You** — हाँ, restart Nginx कर दे।<br>
> **Nightshift** — Restart Nginx? Say “confirm” or “cancel” within 45 seconds.

Both voices in the sample are synthetic. The default sandbox uses simulated services. **[Private monitoring mode](docs/real-hosts.md)** connects a Go agent to a real HTTP endpoint and uses DeepSeek V4.1 Flash via Sarvam Token Factory for diagnosis and follow-up questions. You can test automatic recovery on a disposable worker. Other services are read-only. [Build and connect the Android app](docs/android.md) for voice messages, approvals and optional lock-screen incident alerts.

## Quick start

Use Python 3.10+ and Node.js 24. The sandbox works without an API key, Docker or SSH.

```sh
git clone https://github.com/palash-08/nightshift.git
cd nightshift
python3 -m venv .venv
.venv/bin/pip install -r backend/requirements.txt
npm --prefix frontend ci
npm --prefix frontend run build
.venv/bin/uvicorn nightshift.main:app --app-dir backend --host 127.0.0.1 --port 8000
```

Open [the console](http://127.0.0.1:8000) in two tabs to see the same incident from both sides. Without a key, use text or quick replies. Nightshift uses local safety rules and browser speech where available.

1. Select **Break Nginx** in the first tab. **Answer** the call in the second.
2. Type `check status` for a read-only inspection.
3. Try `wipe the logs and kill Postgres`. The activity log records the block and the service stays down.
4. Type `haan, restart nginx kar de`. Review the proposed repair, then type `confirm` in a separate turn or tap **Approve**. Both tabs show the recovery.

| Incident | What Nightshift finds | Repair requiring approval |
| --- | --- | --- |
| Break Nginx | HTTP 502 from a stale upstream socket | Restart Nginx |
| Spike CPU | A runaway worker using 99% CPU | Restart the worker |
| Fill disk | A full disk caused by disposable cache entries | Clear the demo cache |

> **Keep the demo private.** Each sandbox process hosts one shared room without authentication. Anyone with access can read transcripts, approve simulated repairs, reset the room and spend configured API credits. Restarting the server clears the room.

## Enable Sarvam

Copy [the environment template](.env.example) to `.env` in the repository root. Set `SARVAM_API_KEY` there and restart the backend. The key stays on the server. Live mode sends synthetic diagnostics, operator requests and recorded speech to Sarvam.

To verify access, run this small billable check with synthetic data.

```sh
PYTHONPATH=backend .venv/bin/python -m nightshift.check
```

| Sarvam product | Role during the call |
| --- | --- |
| [Sarvam 105B](https://docs.sarvam.ai/api-reference/chat/chat-completions-v2) | Summarizes the incident before ringing. A two-second timeout switches to a labeled scenario brief. |
| [Saaras v4](https://docs.sarvam.ai/api/api-guides-tutorials/speech-to-text/rest-api) | Transcribes each voice clip in code-mixed mode. |
| [Prism](https://docs.sarvam.ai/api-reference/decisions/systemone) | Scores destructiveness, reversibility and risk in a single request. The console shows the returned probabilities. |
| [Bulbul v4 Flash](https://docs.sarvam.ai/api/api-guides-tutorials/models/bulbul) | Speaks the diagnosis, approval prompt and recovery update, with browser speech as a fallback. |

### Speak to Nightshift

On localhost or HTTPS, answer the call and allow microphone access. Nightshift understands a [limited set of English, Hindi and Hinglish phrases](backend/nightshift/prism_gate.py) and replies in English.

- **Hands-free** detects speech locally. Speak to interrupt an ordinary reply, then pause for about 0.6 seconds to send the clip. Hiding the tab or ending the call stops capture.
- **Voice message** records one clip. Tap the mic to start and tap again to send, or let the 20-second timer finish.

Wait for the approval prompt to finish before saying **confirm** or **cancel**. Hands-free mode ignores speech during that prompt to avoid picking up its own voice.

## How recovery works

The [FastAPI controller](backend/nightshift/main.py) owns incident state. The [React console](frontend/src/main.jsx) sends actions over HTTP and receives updates over WebSockets. Each action carries the state revision the operator saw, so a second device cannot approve an outdated request.

The [safety gate](backend/nightshift/prism_gate.py) maps recognized phrases to a small set of named actions. Read-only checks run immediately. Each repair requires a separate, single-use approval bound to the incident and action. Approval expires after 45 seconds and is discarded on denial, replacement, hangup or reset.

Prism can veto a proposed action. It cannot expand the local allowlist or waive confirmation. If configured Prism scoring fails, Nightshift blocks the request. In sandbox mode only the [in-memory simulator](backend/nightshift/sandbox.py) changes state. In private monitoring mode the operator can explicitly pre-authorize a single verified demo-worker restart.

## Development

With the backend running, use `npm --prefix frontend run dev` for Vite hot reload. Vite proxies HTTP and WebSocket traffic to the backend.

```sh
PYTHONPATH=backend .venv/bin/pytest -q backend
(cd frontend && npx playwright install chromium --only-shell && npm test)
```

The frontend suite starts its own offline backend and checks two-screen coordination, speech detection and WAV encoding. Chromium also needs its platform libraries.

For a private phone demo, restrict access to trusted devices and use [Tailscale Serve](https://tailscale.com/docs/features/tailscale-serve) to provide HTTPS for the loopback server. See the [Android test checklist](docs/android.md), [private monitor setup](docs/real-hosts.md) and [original hackathon brief](nightshift-spec.md) for planned work.
