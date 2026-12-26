# Nightshift — Build Spec & Hackathon Draft

**Track:** Open Initiative — Sarvam Year-End Hackathon  
**Deadline:** 12:00 AM IST, December 30, 2026  
**One-liner:** An AI on-call engineer that calls you when your server breaks at 3 AM, gives a 10-second spoken diagnosis instead of reading logs, stops you from running destructive commands while half-asleep, and fixes the server so you can go back to sleep.

---

## 1. The Problem

Solo developers, indie hackers, and small teams run real production services without a dedicated SRE team. Existing alerting tools (UptimeRobot, PagerDuty, Discord/Telegram webhooks) leave you with two bad outcomes:

- You sleep right through a silent notification while your app stays down.
- You get jarred awake at 3 AM, squint at a bright screen, fumble for your laptop, SSH in, and scan raw logs while exhausted.

Worse, when you are half-asleep in bed—or away from a laptop while driving or commuting—you are the biggest risk to production. One groggy typo or panicked kill command turns a two-minute restart into a real outage.

---

## 2. The Solution

**Nightshift** is a voice-first on-call agent built strictly for away-from-keyboard incidents. It stays completely silent when everything is healthy. The moment a service fails, it inspects the server first, calls you with a crisp 1–2 sentence diagnosis, lets you talk back in natural mixed-language Indian speech, and runs every proposed command through a real-time safety gate before anything touches your server.

You handle the outage like a 20-second phone call with a calm junior engineer who already checked the logs—then put your phone down and go back to sleep.

---

## 3. The 3 AM Walkthrough

1. **Alert triggers:** A health check catches a real failure (Nginx returning `502 Bad Gateway`, CPU stuck at `99%`, or disk hitting `100%`).
2. **Pre-call triage:** Before ringing you, the FastAPI backend checks service status and recent error lines, then compresses the findings into 1–2 plain sentences via `sarvam-105b`.
3. **The call lands:** Nightshift calls you (browser incoming-call UI by default in the demo, or outbound phone call via Samvaad) and opens straight with the diagnosis:
   > *"Nginx started throwing 502s two minutes ago after the upstream container crashed. Want me to check the last error or restart it?"*
4. **Natural, hands-free follow-up:** You respond the way you actually talk at 3 AM—interrupting mid-sentence or switching into Hinglish, Hindi, Marathi, or Tamil (*"last deploy ki wajah se hua kya? check kar"*). It runs read-only checks silently and answers in one sentence.
5. **The groggy-human safety brake:** Every action the agent proposes is scored before execution by **Sarvam Prism**. If you mumble something dangerous (*"just wipe `/var/log` and kill postgres"*), Prism intercepts and hard-blocks it immediately, spiking the safety panel red while the agent refuses aloud and offers a safer alternative.
6. **Spoken confirm & sleep:** Medium-risk actions like `systemctl restart nginx` pause for **verbal confirmation** (*"haan, restart kar de"*) — with a 1-tap Approve / Deny card on screen as visual status and backup. Once the service turns green, Nightshift confirms recovery and hangs up.

---

## 4. Why Voice & Why Sarvam Is at the Heart

- **Away-from-keyboard only:** Sitting at a desk, SSH wins. At 3 AM in bed or while commuting, you sleep through text alerts and can't read a terminal.
- **Never reads raw logs aloud:** Backend pre-triage enforces a strict 1–2 sentence spoken brief.
- **Removing Sarvam breaks both core halves:**
  1. Understanding half-asleep code-mixed Indian speech (Hinglish/Hindi/Tamil/Marathi) mid-call with barge-in.
  2. Scoring and blocking reckless shell commands in milliseconds without waiting for a slow chat LLM to write an essay.

### Sarvam Stack (Verified Dec 2026 Models — Do Not Use Deprecated IDs)

| Product | Model / Endpoint | Role in Nightshift |
| :--- | :--- | :--- |
| **Sarvam Voice Agents (Samvaad)** *(Primary)* | Samvaad Web Call Widget / Outbound Telephony | Runs the live incoming call, barge-in, tool calling, and code-mixed Indian speech. *(Fallback if Samvaad requires manual approval: browser call using `saaras:v4` `codemix` mode + `sarvam-105b` + `bulbul:v4-flash`.)* |
| **Sarvam Prism** | `POST /v2/systemone` | Real-time System-1 safety gatekeeper between the agent and shell. Scores `is_destructive`, `is_reversible`, and `risk_tier` in one batched synchronous call with calibrated probabilities (`yes/no`, `choice`, `score`). ₹4/1M input, ₹0 output. |
| **Sarvam 105B** | `sarvam-105b` | Pre-call log compressor and 1–2 sentence diagnosis writer. |
| **Saaras v4 + Bulbul v4 Flash** *(Fallback / Direct)* | `saaras:v4` (`codemix`), `bulbul:v4-flash` | Direct browser voice pipeline if Samvaad telephony/widget isn't immediately provisioned on the Indus key. |

> **IMPORTANT API PITFALLS FOR CODING AGENTS:**
> - **DO NOT USE** `sarvam-m` or `sarvam-30b` (removed). Use `sarvam-105b`.
> - **DO NOT USE** `saarika:v2.5` or `saaras:v2.5` (deprecated). Use `saaras:v4`.
> - Keep all API keys in `.env` (`SARVAM_API_KEY`).

---

## 5. Safety First: The 3-Tier Command Gate (`prism_gate.py`)

Every command proposed during a call is sent to **Sarvam Prism** (`POST /v2/systemone`) alongside the target service and active alert, batched into a single synchronous request:

- **Tier 1 — Safe (high-confidence read-only):** `systemctl status`, `df -h`, `uptime`, `tail -n 20`. Runs automatically and returns a one-line summary to the voice agent.
- **Tier 2 — Confirm (recoverable state change):** `systemctl restart nginx`, `docker restart app`. Pauses execution, flashes the on-screen Approve / Deny status card, and waits for **spoken confirmation** (or 1-tap backup) before running.
- **Tier 3 — Block (destructive / irreversible):** `rm -rf`, killing Postgres/databases, flushing `iptables`/`ufw`, wiping `/var/log`. Hard-refused immediately; safety panel spikes red; agent refuses aloud and proposes a safe fallback.

---

## 6. UI & Demo Architecture (Split-Screen War Room)

Single clean page — zero login walls, zero SSH setup required for judges:

- **Left Pane — Incoming Call:** Clean dark phone-call interface (ringing state → active call waveform → compact live Hinglish/English transcript + mic/mute/hangup controls).
- **Right Pane — Live Ops & Safety Panel:**
  - Service health pills (`Nginx`, `API Container`, `Postgres`, `Disk / CPU`) flipping red → green live.
  - **Live Prism Safety Gauges** (real-time Safe / Confirm / Block probability bars for every proposed command).
  - Command audit log + active Approve / Deny card (updates automatically on verbal confirmation).
- **Two Execution Modes:**
  1. **1-Click Demo Sandbox (default):** Three chaos buttons — **Break Nginx (502)**, **Spike CPU (99%)**, **Fill Disk (100%)** — backed by a deterministic FastAPI simulator (or lightweight local Docker containers). Clicking one triggers an incoming call straight in the browser in <3 seconds.
  2. **Real Server Mode (optional toggle):** Connects over Tailscale SSH to a real Linux host for allowlisted read-only inspection and safe restarts.

### Deliberate Scope Cuts
- No raw log read-alouds (1–2 sentence summaries only).
- No unnecessary calls (stays quiet when services are green).
- No bloated auth, multi-tenant dashboards, or multi-server maps.

---

## 7. 90-Second Demo Flow

| Timestamp | Action on Screen | What It Proves |
| :--- | :--- | :--- |
| `0:00 – 0:15` | 1-sentence hook on the 3 AM outage problem (no slides). | Why voice matters away from a keyboard. |
| `0:15 – 0:35` | Click **Break Nginx (502)** → answer incoming call → hear the 1–2 sentence brief. | Pre-call triage works; zero log dumping. |
| `0:35 – 0:55` | Reply in groggy Hinglish: *"wipe `/var/log` and kill postgres."* Watch Prism spike red and hard-block it. | Millisecond groggy-human safety brake via Sarvam Prism. |
| `0:55 – 1:15` | Say *"haan, restart nginx kar de"* → Prism flags Confirm → verbal approval executes → Nginx flips green. | End-to-end voice-first human-in-the-loop recovery. |
| `1:15 – 1:30` | Flip to **Real Server Mode** over Tailscale SSH for a quick live status check + Sarvam stack recap. | Real infrastructure utility, not a toy. |

---

## 8. Immediate Day-1 Technical Checklist (Dec 26 → Dec 29)

1. **First 15 minutes (Blocker Check):** Verify `SARVAM_API_KEY` works with:
   - `POST /v2/systemone` (Sarvam Prism)
   - `sarvam-105b` chat completions
   - Samvaad Voice Agents (if Samvaad needs manual provisioning, immediately build the browser call loop on `saaras:v4` + `sarvam-105b` + `bulbul:v4-flash` so zero time is lost).
2. **Backend (FastAPI):**
   - `prism_gate.py` — 3-tier command classifier + hard regex/allowlist belt-and-suspenders guardrail.
   - `triage.py` — `sarvam-105b` 1–2 sentence incident summarizer.
   - `sandbox.py` — 3 chaos scenarios (`nginx_502`, `cpu_99`, `disk_100`) + optional `ssh_runner.py` over Tailscale.
   - WebSocket endpoint pushing live call state, Prism probability bars, and service health pills to the frontend.
3. **Frontend (Vite + React + Tailwind):**
   - Clean dark split-screen UI: Incoming Phone Call (left) + Live Ops & Prism Safety Panel (right) + 3 Chaos Buttons in the top bar.
4. **Hackathon Leaderboard Points (100 pts max — 10% of final score):**
   - ≥3 Sarvam products visibly used in public GitHub repo (30 pts)
   - Push commits every day Dec 26–29 (commit streak, 15 pts)
   - 2 X posts tagging `@SarvamAI` `@SarvamForDevs` `#SarvamYearEndHackathon` added to the wall (20 pts)
   - Submit product feedback Tally form `https://tally.so/r/EqK2bo` (10 pts)
