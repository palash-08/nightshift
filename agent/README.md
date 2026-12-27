# Nightshift Agent

Minimal Go standard-library agent that reports local health checks to the Nightshift controller and dynamically syncs monitor definitions over its heartbeat response.

See [controller setup](../docs/real-hosts.md) first.

## Requirements

- Go 1.22+ (no external dependencies)
- `NIGHTSHIFT_AGENT_TOKEN` environment variable (required; agent fails closed if unset or blank)

## Flags

| Flag | Default | Description |
| --- | --- | --- |
| `-url` | `http://127.0.0.1:18990/health` | Optional base HTTP health endpoint to probe (`http`/`https`, no userinfo). |
| `-controller` | `http://127.0.0.1:8000` | Nightshift controller base URL (`http`/`https`, no userinfo). |
| `-interval` | `3s` | Heartbeat interval (must be positive). |
| `-dynamic` | `false` | Run only controller-synced dynamic monitors (skip the base `-url` probe). |
| `-demo` | `false` | Supervise a local managed HTTP worker on `127.0.0.1:18990` via the same binary. |

## Usage

Dynamic-only monitoring (add, list, pause, resume, and remove checks from the console or via prompt):

```bash
export NIGHTSHIFT_AGENT_TOKEN="replace-with-shared-secret"
go build -o nightshift-agent .
./nightshift-agent -dynamic -controller http://127.0.0.1:8100 -interval 3s
```

Probe a base local HTTP service alongside dynamic monitors:

```bash
export NIGHTSHIFT_AGENT_TOKEN="replace-with-shared-secret"
./nightshift-agent -url http://127.0.0.1:8080/health -controller http://127.0.0.1:8100 -interval 3s
```

## Dynamic Monitor Probes

Synced monitors are executed with a max concurrency of `4`, `2s` timeouts, and a `5s` minimum interval:

- `http` — `GET` expecting `200 OK` (no redirects, no userinfo, cloud metadata hosts blocked, response body discarded up to `4 KB`).
- `tcp` — TCP dial check (`host:port`, cloud metadata hosts blocked).
- `metric` — `cpu_percent`, `memory_percent`, and `disk_percent` read directly from `/proc/stat`, `/proc/meminfo`, and `syscall.Statfs` with brief caching and zero subprocess forks.
- `systemd` — read-only `systemctl is-active <unit>` for validated `*.service` units. On failure transition only, fetches up to `15` lines / `2 KB` of sanitized `journalctl` output for diagnosis.

Each probe result includes a `checked_at` timestamp so cached readings reported on faster heartbeats are never double-counted toward failure or recovery thresholds.

## Controller Contract

Every `-interval`, the agent sends `POST <controller>/api/agent/report` with `Authorization: Bearer <NIGHTSHIFT_AGENT_TOKEN>` and JSON containing:

- Optional base probe fields (`healthy`, `detail`, `managed`, `stopped`, `base_probe`)
- `boot_id` (32-char random hex per startup)
- `config_version` (integer)
- `monitors` (latest cached per-monitor results)

The controller replies with:

```json
{
  "action": null,
  "config_version": 2,
  "monitors": []
}
```

`monitors` is included only when the agent's `config_version` differs from the controller's. `action` is `"restart_worker"` only when `-demo` is active and the supervised child has exited.

## Security Properties

- Fails closed on missing/blank `NIGHTSHIFT_AGENT_TOKEN`, invalid URLs, non-positive `-interval`, unexpected arguments, non-200 controller responses, unknown JSON fields, or unknown actions.
- Does not follow HTTP redirects when probing or reporting (prevents leaking the bearer token).
- No shell execution, no arbitrary commands, and no system service changes.
- Cloud metadata addresses (`169.254.169.254`, `100.100.100.200`, `metadata.google.internal`, `fd00:ec2::254`) are blocked on both controller and agent.
