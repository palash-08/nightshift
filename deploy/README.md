# Nightshift Production Deployment

Hardened `systemd` units, environment templates, cross-host agent installer, online SQLite backups, and release artifact builder.

## Layout

| File | Purpose |
| --- | --- |
| `nightshift-controller.service` | FastAPI controller (`127.0.0.1:8100`, `--proxy-headers`, WAL SQLite under `/var/lib/nightshift`) |
| `nightshift-orchestrator.service` | Optional `pi-durable` sidecar (`EscalationTask`, `SnoozeTask`, `DetectiveTask`) |
| `nightshift-agent.service` | Hardened read-only Go monitoring agent (`ProtectSystem=strict`, `NoNewPrivileges=yes`, `systemd-journal` group only) |
| `nightshift.env.example` | Environment template for `/etc/nightshift/{controller,orchestrator,agent}.env` (`0600`) |
| `install-agent.sh` | One-command installer for adding remote Linux hosts over Tailscale/HTTPS |
| `backup.sh` | Online SQLite backup with `integrity_check`, `0600` files, and 7-day retention |
| `build-release.sh` | Builds `frontend/dist`, `linux/arm64` + `linux/amd64` static Go agents, APK, and SHA-256 checksums |

## Add a Remote Host (e.g. over Tailscale)

```sh
./deploy/build-release.sh
# Copy dist-release/nightshift-agent-linux-amd64 (or arm64) and deploy/ to the target host, then:
sudo NIGHTSHIFT_AGENT_TOKEN="$AGENT_TOKEN" \
  ./deploy/install-agent.sh ./nightshift-agent-linux-amd64 aws https://your-controller.ts.net:8443
```

## Health, Logs & Backups

- Liveness: `curl -fsS http://127.0.0.1:8100/healthz`
- Readiness: `curl -fsS http://127.0.0.1:8100/readyz`
- Logs: `journalctl -u nightshift-controller -u nightshift-orchestrator -u nightshift-agent -n 100 -f`
- Backup: `sudo ./deploy/backup.sh /var/lib/nightshift /var/backups/nightshift 7`
- Cron suggestion: `15 3 * * * /opt/nightshift/deploy/backup.sh /var/lib/nightshift /var/backups/nightshift 7`

## Security Notes

- Keep `/etc/nightshift/*.env` owned by `root:root` mode `0600` (with distinct 16+ char ASCII secrets).
- Never pass `-demo` on production hosts.
- Restrict controller ingress to Tailscale Serve or a private HTTPS reverse proxy. Set `NIGHTSHIFT_ALLOWED_ORIGINS` to your external HTTPS origin(s).
- SQLite files in `/var/lib/nightshift` contain operational state and should remain `0700` dir / `0600` files.
