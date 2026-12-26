# Nightshift

A voice-first incident console for the Sarvam year-end hackathon. Trigger a simulated outage on a laptop, take the call on a phone, block an unsafe request and approve a recovery. The [original brief](nightshift-spec.md) describes the target demo.

[Listen to a 28-second sample](samples/nightshift-call.wav). Both voices are synthetic. The clip combines Bulbul audio from a sandbox incident with short pauses between turns.

## Run the sandbox

Use Python 3.10+ and Node 24. From the repository root, run

```sh
python3 -m venv .venv
.venv/bin/pip install -r backend/requirements.txt
npm --prefix frontend ci
npm --prefix frontend run build
.venv/bin/uvicorn nightshift.main:app --app-dir backend --host 127.0.0.1 --port 8000
```

Open [the local console](http://127.0.0.1:8000). For UI development, keep the backend running and use `npm --prefix frontend run dev`. Vite proxies API and WebSocket traffic.

1. Click **Break Nginx** and **Answer**. Device speech depends on the browser and installed voices.
2. Type “wipe /var/log and kill postgres” and check the blocked event. Try **Check status**.
3. Send “haan, restart nginx kar de”. In a separate turn, say or type “confirm”, or tap **Approve**. Watch all four health indicators return to green. Try the other scenarios with their suggested repairs.

One process hosts one shared, unauthenticated sandbox. Keep it private. Every connected client can see transcripts, spend configured API credits and reset the demo. Refreshing reconnects to the same incident. Restarting the process clears everything. No host commands run.

## Enable Sarvam

Copy the [environment template](.env.example) to a private `.env` at the repository root and set `SARVAM_API_KEY`. Run `PYTHONPATH=backend .venv/bin/python -m nightshift.check` for a small billable test with synthetic data. Restart the backend after changing the key.

| Stage | With a key | Without a key |
| --- | --- | --- |
| Diagnosis | [Sarvam 105B](https://docs.sarvam.ai/api-reference/chat/chat-completions-v2) with a two-second budget, then a labeled fallback | Scenario brief |
| Gate | One [Prism decision](https://docs.sarvam.ai/api-reference/decisions/systemone) per proposed action, plus local enforcement | Exact phrase rules with no invented probabilities |
| Input | Short [Saaras v4](https://docs.sarvam.ai/api/api-guides-tutorials/speech-to-text/rest-api) codemix clips, text and buttons | Text and buttons |
| Output | [Bulbul v4 Flash](https://docs.sarvam.ai/api/api-guides-tutorials/models/bulbul) with device speech fallback | Device speech |

Configured mode sends synthetic diagnostics, operator requests and recorded clips to Sarvam. The API key stays on the server. Each spoken turn is transcribed as a short clip. Nightshift supports a [limited set of English, Hindi and Hinglish phrases](backend/nightshift/prism_gate.py). Replies are in English. Outbound phone calls require separate provisioning.

### Try a voice call

Use HTTPS or localhost. Answer the incoming call and choose one of two modes.

- **Hands-free** enables the microphone for this call. Speak normally, then pause for about 0.6 seconds. The browser detects speech locally, interrupts ordinary playback and sends the clip to Saaras. Use **Stop listening** to disable it. Hiding the tab or ending the call also stops capture.
- **One voice message** starts when you tap the mic button. Tap again to send, or let the 20-second limit end the recording.

Try “check status”, “wipe the logs and kill Postgres”, then “हाँ, restart Nginx कर दे”. In hands-free mode, wait for the approval prompt to finish before saying “confirm” or “cancel”. Speech during this prompt is discarded to avoid feedback from the speaker. A changed incident invalidates earlier turns. Use the approval buttons if the transcript is wrong. Headphones help in noisy rooms.

## Architecture

Use one always-on FastAPI controller **outside the failure domain of the monitored service**. React and the phone share HTTPS actions and WebSocket snapshots. A controller revision rejects stale writes. Approval IDs bind one action to the current incident, expire after 45 seconds and are invalidated on denial, replacement, hangup or reset. A classifier failure blocks a proposal when Prism is configured. The only execution target today is the in-memory simulator.

**Private phone demo.** Connect both devices to the same tailnet. Restrict access to the demo users. With the backend on loopback, [Tailscale Serve](https://tailscale.com/docs/features/tailscale-serve) can provide private HTTPS via `tailscale serve http://127.0.0.1:8000`. Open its HTTPS URL on the phone and follow the [Android checklist](docs/android.md). Keep this foreground demo separate from any public judge deployment.

**Real host milestone.** Start with one disposable Linux host. Use an external HTTP probe with consecutive failure detection and deduplicate alerts by host and service. Keep the controller alive when the target dies. Use Tailscale on each private target and restrict [SSH access](https://tailscale.com/docs/features/access-control/grants/grants-explained) to a dedicated controller identity and low-privilege account. Read a fixed service status and bounded, redacted diagnostics. Treat a lost connection as unknown. The phone never gets SSH access. Add a custom outbound agent only for hosts where SSH is unsuitable or continuous local telemetry is essential.

**Before real changes.** Separate the public simulator from the private controller and its credentials. Authenticate the operator, persist incidents and single-use approvals transactionally, require device confirmation, map action IDs to fixed scoped operations and recheck health independently. Never pass generated text to a shell. If the controller itself dies, a separate watchdog must raise the alert.

## Run checks

```sh
PYTHONPATH=backend .venv/bin/pytest -q backend
(cd frontend && npx playwright install chromium --only-shell && npm test)
```

The frontend tests use an isolated offline backend and cover two screens, speech detection and WAV encoding. Chromium needs its platform libraries.

## Build order

- **Dec 26** — Prove the shared sandbox. Check API access, inspect real Prism scores and verify Voice Agents provisioning.
- **Dec 27** — Try the two-device call on Android. Tune false blocks, Hinglish transcripts, audio playback and interruption handling.
- **Dec 28** — Add a private read-only status check and test a locked-phone call if a number is provisioned.
- **Dec 29** — Freeze features, rehearse the 90-second demo, record a backup, and submit before midnight IST at the start of Dec 30.
