# Private HTTP monitoring

Use a separate controller process for one Go agent and one HTTP endpoint. The default sandbox stays available in a different process. Only the disposable worker started by the agent can be restarted. Existing services are always read-only.

## Start a local demo

From the repo root, follow the [Python and frontend setup](../README.md#quick-start), then install Go 1.22+ on Linux. To enable diagnosis and recovery, set `SARVAM_API_KEY` in the controller's private `.env`. Without it you can still monitor and receive browser alerts.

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
./agent/nightshift-agent -demo -controller http://127.0.0.1:8100 &
agent_pid=$!
```

Open [the private console](http://127.0.0.1:8100) with username `nightshift` and the printed password. Select **Enable ringtone** and keep the tab open. Once the worker is healthy, simulate a crash in the same shell.

```sh
curl -X POST http://127.0.0.1:18990/crash
```

Answer the call, ask “What happened?”, then request “Restart worker”. Confirm in a second turn or use the approval card. Three consecutive healthy checks close the incident. When finished, stop just these two processes.

```sh
kill "$agent_pid" "$controller_pid"
unset NIGHTSHIFT_AGENT_TOKEN operator_password
```

For a real HTTP endpoint, replace `-demo` with `-url http://127.0.0.1:YOUR_PORT/health` on the machine that runs the [agent](../agent/README.md). Keep the controller outside the monitored host's failure domain. Use a private HTTPS endpoint for remote clients and agents. Basic auth and bearer tokens require protected transport. Use distinct secrets of at least 16 ASCII characters and keep the Sarvam key and operator password off the agent.

## Response policy

The agent reports every three seconds. Two consecutive failures start diagnosis. A 15-second heartbeat gap after connection raises an unknown-health alert and cancels pending actions. Running a single controller process is required. Do not share its database across different targets.

| NIGHTSHIFT_POLICY | Stopped demo worker |
| --- | --- |
| `observe` | Diagnose and escalate only. |
| `assisted` (default) | Require a Prism check and a separate operator approval. |
| `autonomous` | Permit one restart without ringing if the evidence and model checks below pass. Escalate otherwise. |

Autonomous mode pre-authorizes only an exited, unreachable demo child. DeepSeek V4.1 Flash 1214 must recommend that repair with confidence of at least 0.8. Prism must pass the local safety gate and assign at least 0.7 to the confirm tier. These are prototype thresholds. The controller checks a fresh matching report before sending a restart. No model can supply a shell command.

There is one restart attempt per incident and a 15-minute cooldown on automatic restarts. If the service stays down after the attempt, Nightshift rings for manual investigation. Read-only questions can use up to 12 recent messages for context. The controller sends sanitized health facts and conversational input to Sarvam. Probe response bodies stay off the controller.

The SQLite file (`NIGHTSHIFT_DB`, default `nightshift.sqlite3`) stores incident timing, attempts and activity including operator requests. Protect it as private data. The console shows the latest 40 events. A controller restart drops approvals and escalates unfinished incidents instead of replaying queued actions. The browser must be connected for calls. There is no background phone delivery or independent controller watchdog yet.
