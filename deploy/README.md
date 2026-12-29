# Nightshift Production Deployment

Hardened `systemd` units, environment templates, cross-host agent installer, online SQLite backups, a release artifact builder, and a local sandbox runner.

## Layout

| File | Purpose |
| --- | --- |
| `nightshift-controller.service` | FastAPI controller (`127.0.0.1:8100`, `--proxy-headers`, WAL SQLite under `/var/lib/nightshift`) |
| `nightshift-orchestrator.service` | Optional `pi-durable` sidecar (`EscalationTask`, `SnoozeTask`, `DetectiveTask`) |
| `nightshift-agent.service` | Hardened read-only Go monitoring agent (`ProtectSystem=strict`, `NoNewPrivileges=yes`, `systemd-journal` group only) |
| `nightshift.env.example` | Environment template for `/etc/nightshift/{controller,orchestrator,agent}.env` (`0600`) |
| `install-agent.sh` | One-command installer for adding remote Linux hosts over Tailscale/HTTPS |
| `backup.sh` | Online SQLite backup with `integrity_check`, `0600` files, and 7-day retention |
| `build-release.sh` | Builds `frontend/dist`, `linux/arm64` + `linux/amd64` static Go agents, optional APK, and SHA-256 checksums |
| `run-sandbox.sh` | Starts the unauthenticated in-memory sandbox controller for the local demo |
| `base-probe.conf` | Example `systemd` drop-in that adds a base HTTP probe to `nightshift-agent.service` |

## Install Controller and Orchestrator

Place the repository at `/opt/nightshift`, then install the service user, dependencies, environment files, and units:

```sh
sudo useradd --system --user-group --home-dir /var/lib/nightshift --shell /usr/sbin/nologin nightshift 2>/dev/null || true
cd /opt/nightshift
sudo python3 -m venv .venv
sudo .venv/bin/pip install -r backend/requirements.txt
sudo npm --prefix frontend ci
sudo npm --prefix frontend run build
sudo npm --prefix orchestrator ci

sudo install -d -o root -g root -m 0755 /etc/nightshift
sudo install -m 0600 deploy/nightshift.env.example /etc/nightshift/controller.env
sudo install -m 0600 deploy/nightshift.env.example /etc/nightshift/orchestrator.env
```

Edit `/etc/nightshift/controller.env` and `/etc/nightshift/orchestrator.env` to uncomment only their own sections from the template, using the same `NIGHTSHIFT_ORCHESTRATOR_TOKEN` in both and keeping both files `root:root` mode `0600`. The orchestrator unit expects Node.js `>= 22.19.0` at `/usr/local/bin/node`; update `ExecStart` if Node lives elsewhere.

```sh
sudo install -m 0644 deploy/nightshift-controller.service deploy/nightshift-orchestrator.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now nightshift-controller.service nightshift-orchestrator.service
```

## Add a Remote Host (e.g. over Tailscale)

```sh
./deploy/build-release.sh
# On the target host, copy deploy/ and dist-release/ from the repository root, then:
sudo NIGHTSHIFT_AGENT_TOKEN="$AGENT_TOKEN" \
  ./deploy/install-agent.sh ./dist-release/nightshift-agent-linux-amd64 aws https://your-controller.ts.net:8443
```

Use `./dist-release/nightshift-agent-linux-arm64` on ARM64 hosts.

### Optional base HTTP probe

`nightshift-agent.service` runs with `-dynamic` only. To also probe a base HTTP endpoint, install the drop-in, which overrides `ExecStart` without `-dynamic`:

```sh
sudo install -d -m 0755 /etc/systemd/system/nightshift-agent.service.d
sudo install -m 0644 deploy/base-probe.conf /etc/systemd/system/nightshift-agent.service.d/base-probe.conf
sudo systemctl daemon-reload
sudo systemctl restart nightshift-agent.service
```

The supplied drop-in probes `http://127.0.0.1:8100/readyz`; edit the URL in the drop-in if needed.

## Sandbox Demo

For the [recording walkthrough](../docs/demo-script.md), `deploy/run-sandbox.sh` starts the in-memory sandbox controller (`NIGHTSHIFT_MONITOR=0`) on `http://127.0.0.1:8200`. It loads `SARVAM_API_KEY` privately from the environment, repo `.env`, or `/etc/nightshift/controller.env` without printing it.

```sh
./deploy/run-sandbox.sh
# Optional overrides:
HOST=127.0.0.1 PORT=8200 ./deploy/run-sandbox.sh
```

The sandbox has no authentication; the script refuses a non-loopback `HOST` unless `ALLOW_NON_LOOPBACK=1` is set.

## Health, Logs & Backups

- Liveness: `curl -fsS http://127.0.0.1:8100/healthz`
- Readiness: `curl -fsS http://127.0.0.1:8100/readyz`
- Logs: `journalctl -u nightshift-controller -u nightshift-orchestrator -u nightshift-agent -n 100 -f`
- Backup: `sudo ./deploy/backup.sh /var/lib/nightshift /var/backups/nightshift 7`
- Cron suggestion: `15 3 * * * /opt/nightshift/deploy/backup.sh /var/lib/nightshift /var/backups/nightshift 7`

`backup.sh` snapshots each database independently and skips missing ones. Pass `--allow-missing` if neither database needs to exist.

## Security Notes

- Keep `/etc/nightshift/*.env` owned by `root:root` mode `0600` (with distinct 16+ char ASCII secrets).
- Never pass `-demo` on production hosts.
- Restrict controller ingress to Tailscale Serve or a private HTTPS reverse proxy. Set `NIGHTSHIFT_ALLOWED_ORIGINS` to your external HTTPS origin(s).
- SQLite files in `/var/lib/nightshift` contain operational state and should remain `0700` dir / `0600` files.
