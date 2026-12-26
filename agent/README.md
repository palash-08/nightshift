# Nightshift Agent

Minimal Go standard-library agent that probes one local HTTP health endpoint and reports its status to the Nightshift controller.

See [controller setup](../docs/real-hosts.md) first.

## Requirements

- Go 1.22+ (no external dependencies)
- `NIGHTSHIFT_AGENT_TOKEN` environment variable (required; agent fails closed if unset or blank)

## Flags

| Flag | Default | Description |
| --- | --- | --- |
| `-url` | `http://127.0.0.1:18990/health` | Local HTTP health endpoint to probe (`http`/`https`, no userinfo). |
| `-controller` | `http://127.0.0.1:8000` | Nightshift controller base URL (`http`/`https`, no userinfo). |
| `-interval` | `3s` | Probe and report interval (must be positive). |
| `-demo` | `false` | Supervise a disposable demo HTTP worker on `127.0.0.1:18990` via the same binary. |

## Usage

Probe an existing local service:

```bash
export NIGHTSHIFT_AGENT_TOKEN="replace-with-shared-secret"
go run . -url http://127.0.0.1:18990/health -controller http://127.0.0.1:8000 -interval 3s
```

Run with the disposable demo worker:

```bash
export NIGHTSHIFT_AGENT_TOKEN="replace-with-shared-secret"
go build -o nightshift-agent .
./nightshift-agent -demo -controller http://127.0.0.1:8000 -interval 3s
```

Simulate a worker crash from loopback (cross-origin browser requests are rejected with `403`):

```bash
curl -X POST http://127.0.0.1:18990/crash
```

## Controller Contract

Every `-interval`, the agent sends `POST <controller>/api/agent/report` with:

- `Authorization: Bearer <NIGHTSHIFT_AGENT_TOKEN>`
- `Content-Type: application/json`
- Body:

```json
{
  "healthy": true,
  "detail": "HTTP 200",
  "managed": false,
  "stopped": false,
  "boot_id": "32-char-random-hex"
}
```

- `detail` reports the HTTP status (including redirects) or `"unreachable"`. Only HTTP 200 is healthy.
- `managed` is `true` only with `-demo`.
- `stopped` is `true` only with `-demo` when the supervised demo child has exited.
- `boot_id` is randomly generated once per agent startup.

Expected `200 OK` response:

```json
{"action": "restart_worker"}
```

or:

```json
{"action": null}
```

## Security Properties

- Fails closed on missing/blank `NIGHTSHIFT_AGENT_TOKEN`, invalid URLs, non-positive `-interval`, unexpected arguments, non-200 controller responses, unknown JSON fields, or unknown actions.
- Does not follow HTTP redirects when probing or reporting (prevents leaking the bearer token).
- No shell execution, no arbitrary commands, and no system service changes.
- Only restarts its own exited demo child process when `-demo` is active and the controller returns `{"action":"restart_worker"}`.
- Demo worker binds strictly to `127.0.0.1:18990`, accepts `POST /crash` only from loopback without cross-origin browser headers, and does not inherit `NIGHTSHIFT_AGENT_TOKEN`.

## Tests

```bash
go test -v ./...
```
