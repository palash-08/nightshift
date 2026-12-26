# Connecting a real host

These are design notes for a future deployment. The current controller runs a simulator.

**Real host milestone.** Start with one disposable Linux host. Use an external HTTP probe with consecutive failure detection and deduplicate alerts by host and service. Keep the controller alive when the target dies. Use Tailscale on each private target and restrict [SSH access](https://tailscale.com/docs/features/access-control/grants/grants-explained) to a dedicated controller identity and low-privilege account. Read a fixed service status and bounded, redacted diagnostics. Treat a lost connection as unknown. The phone never gets SSH access. Add a custom outbound agent only for hosts where SSH is unsuitable or continuous local telemetry is essential.

**Before real changes.** Separate the public simulator from the private controller and its credentials. Authenticate the operator, persist incidents and single-use approvals transactionally, require device confirmation, map action IDs to fixed scoped operations and recheck health independently. Never pass generated text to a shell. If the controller itself dies, a separate watchdog must raise the alert.
