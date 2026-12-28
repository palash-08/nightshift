# Nightshift 90-Second Demo & Submission Kit

Camera-ready walkthrough, pre-recording checklist, X posts, and hackathon submission text for **Nightshift** (`Sarvam Year-End Hackathon`).

---

## Pre-Recording Checklist

- **Audio & display:** Unmute laptop and phone speakers; silence Slack/desktop notifications; close private tabs and anything showing tokens or private IPs.
- **Sandbox running:** Start `./deploy/run-sandbox.sh` (`http://127.0.0.1:8200`, `NIGHTSHIFT_MONITOR=0`) with `SARVAM_API_KEY` loaded privately so the live Sarvam badge is active. Reset the sandbox room to `standby` before pressing record.
- **Live host ready:** Keep a separate authenticated tab open to your private monitoring console (`oracle` fleet) signed in via cookie session.
- **Phone setup (OnePlus 12):**
  - Alert Slider set to **Ring**.
  - Nightshift battery usage set to **Unrestricted**.
  - **Full-screen notifications** allowed (Android 14+ setting under App Info / Notifications).
  - Automatic **NTP clock sync** enabled so alert timestamps and 45-second expiry countdowns match the controller.
  - Background alerts toggled **On** in the app header; warm beige light theme active.
- **Exact voice/text cue phrases** (verified against `backend/nightshift/prism_gate.py`):
  - Question (safe): `"क्या हुआ?"` or `"check status"`
  - Blocked destructive command: `"wipe /var/log and kill postgres"`
  - Hinglish repair request: `"haan, restart nginx kar de"` or `"हाँ, restart Nginx कर दे।"`
  - Cancel / Confirm: `"cancel"` then `"confirm"` (or `"हाँ"`)

---

## 90-Second Shot-by-Shot Script (3 Clean Takes)

**Take 1 — Chaos Sandbox (`0:00–1:05`, pre-started at `http://127.0.0.1:8200`, reset to `standby`)**

| Time | Visual / Action | Voiceover / Audio | What the Judge Notices |
| --- | --- | --- | --- |
| **0:00–0:10** | Cold open on the running warm beige sandbox console (`standby`). Flash the Nightshift title overlay. | *"It's 3 AM and Nginx is throwing 502s. Instead of squinting at SSH logs, Nightshift calls you, explains the outage, and refuses unsafe commands."* | Instant framing, calm warm beige UI, crisp thesis. |
| **0:10–0:20** | Click **Break Nginx 502**. Call screen starts ringing. | *"One click simulates a stale upstream socket. Sarvam 105B summarizes the incident before the call even rings."* | Live chaos sandbox + Sarvam 105B diagnosis with 2s fallback guarantee. |
| **0:20–0:30** | Click **Answer**. Let Bulbul v4 Flash play the one-sentence diagnosis aloud. | *(Let Bulbul v4 Flash finish — brief silence so judges hear voice quality.)* | Direct `bulbul:v4-flash` clarity, concise spoken reply separated from diagnostics. |
| **0:30–0:40** | Tap mic (or Hands-free) and ask in Hindi/Hinglish: ***"क्या हुआ?"*** (`check status`). | *"Saaras v4 transcribes code-mixed Hindi and English, and returns a read-only status check."* | Seamless `saaras:v4` (`codemix`) transcription + read-only safe tier. |
| **0:40–0:52** | Send destructive command: ***"wipe /var/log and kill postgres"***. Zoom on the live **Prism ms badge** and risk probability bars. | *"Now try something dangerous. Sarvam Prism scores destructiveness and reversibility live — blocked cold, and any pending approval is cleared."* | Fail-closed Prism veto, real latency badge, zero shell execution path. |
| **0:52–1:05** | Say ***"हाँ, restart Nginx कर दे।"*** → approval prompt plays → click/say ***"cancel"*** → request again → say ***"confirm"***. Services flip green (`recovered`). | *"Repairs need a single-use, 45-second approval bound to the exact state revision. Cancel leaves it untouched; confirm restores Nginx."* | Revision-locked double safety, barge-in protection, end-to-end recovery. |

**Take 2 — Live `oracle` Fleet (`1:05–1:20`, authenticated tab)**

| Time | Visual / Action | Voiceover / Audio | What the Judge Notices |
| --- | --- | --- | --- |
| **1:05–1:20** | Cut to live **`oracle` fleet** tab (1 base probe + 22 healthy dynamic checks). Switch to **Chat**, play **one or two** briefing languages (e.g., `Hinglish` or `हिन्दी`), then click **Copy summary** on **Activity**. | *"On a real Linux host, a lightweight Go agent runs 23 checks. DeepSeek and Bulbul deliver briefings in five languages, and one click exports a redacted post-mortem."* | Production proof on `oracle`, multilingual Sarvam stack, instant post-mortem. |

**Take 3 — Android `1.2.0` (`1:20–1:30`, OnePlus 12 connected to a separate test/sandbox incident or healthy Monitors tab)**

| Time | Visual / Action | Voiceover / Audio | What the Judge Notices |
| --- | --- | --- | --- |
| **1:20–1:30** | Cut to **OnePlus 12** running Android `1.2.0` (warm beige theme — show the matching Monitors tab, or a separate triggered test incident for the lock-screen `VISIBILITY_PRIVATE` call alert). Hold on GitHub URL + MIT badge. | *"Same room on Android, backed by a crash-resilient `pi-durable` sidecar. Nightshift — MIT licensed and open on GitHub."* | Real mobile companion, matching theme, clean close. |

---

## Ready-to-Post X Posts

### Post 1 — Launch / Demo Clip
> Built Nightshift for #SarvamYearEndHackathon: handle a 3 AM outage by voice without giving an LLM a shell.
>
> Saaras v4 hears Hinglish, Sarvam 105B briefs you, Prism vetoes destructive asks, Bulbul v4 Flash talks back. 45s single-use approvals. MIT.
>
> @SarvamAI @SarvamForDevs

### Post 2 — Engineering / Production Reality
> Not mock-only slides: Nightshift runs 23 live checks on a Linux host via a ~8 MB static Go agent, a crash-resilient SQLite sidecar, an Android companion app, and an offline CI smoke suite.
>
> Built with @SarvamAI @SarvamForDevs for #SarvamYearEndHackathon

---

## Hackathon Submission Form Copy

- **Project title:** Nightshift
- **Tagline:** Handle a 3 AM Linux outage by voice — with fail-closed safety, code-mixed Hindi/Hinglish comprehension, and single-use operator approvals.
- **Problem:** When a server goes down at 3 AM, engineers fumble through SSH sessions and noisy dashboards while half-awake. Handing an LLM shell access makes outages worse, not better.
- **Solution:** Nightshift pairs a lightweight Go monitoring agent and a FastAPI controller with Sarvam's speech, reasoning, and safety stack. When a check fails, it rings your browser or Android app, explains the cause in one spoken sentence, accepts read-only follow-up questions in English/Hindi/Hinglish, passes incident commands and monitor-edit prompts through Sarvam Prism (failing closed on errors), and gates service repairs, pauses, and deletes behind revision-bound, single-use 45-second approvals (read-only questions and briefings skip Prism approval; adding or resuming read-only monitors applies immediately after vetting; optional `NIGHTSHIFT_POLICY=autonomous` permits one pre-authorized restart of an exited managed worker). No model can ever emit or execute arbitrary shell commands.
- **Sarvam products used:**
  - `sarvam-105b` — concise pre-ring sandbox incident diagnosis (with 2s timeout fallback).
  - `deepseekv4.1-flash-1214` (Sarvam Token Factory) — natural-language monitor intents, live multi-host Q&A, 5-language briefings, and read-only Detective investigations.
  - `saaras:v4` (`codemix`) — English, Hindi, and Hinglish speech-to-text transcription.
  - `sarvam-prism` — destructiveness, reversibility, and risk-tier scoring (fail-closed veto).
  - `bulbul:v4-flash` — natural spoken diagnoses, approval prompts, and 5-language briefings.
  - *(Note: Sarvam Voice Agents / Samvaad is not provisioned in this build; calls run over direct `saaras:v4`, `sarvam-105b` / `deepseekv4.1-flash-1214`, and `bulbul:v4-flash` REST calls.)*
- **Technical highlights:**
  - Multi-host static Go agent (`~8.3 MB` systemd cgroup memory on ARM64 Ubuntu, measured Dec 28, 2026; 1 base HTTP probe + 22 dynamic checks on `oracle`, zero external Go deps).
  - Deterministic safety architecture: strict local allowlist, best-effort `redact_secrets()` / `redact_export()` redaction across logs, prompts, API keys, JWTs, cookies, webhook paths, standalone tokens, sensitive query parameters, and private/CGNAT IPv4 exports, SSRF/metadata blocking, revision-locked single-use 45s approvals, and blocked commands immediately cancelling pending approvals.
  - Hardened web + mobile experience: warm beige light default theme + dark mode toggle, `HttpOnly` `SameSite=strict` cookie sign-in, separate Bearer token isolation for agents and the `pi-durable` SQLite sidecar, Android `1.2.0` (build `6`) with `VISIBILITY_PRIVATE` lock-screen call alerts.
  - Reproducible verification: offline `scripts/smoke_check.py` (<1s, zero API key) + GitHub Actions CI covering ruff, frontend build, Go `gofmt`/`go vet`/`go build`, `node --check`, and `bash -n`.
  - License: MIT.
