# Durable incident coordination

**Status** — Implemented as an optional sidecar in [orchestrator/](../orchestrator/README.md) using pinned `@earendil-works/pi-durable@1.12.0` and SQLite (missed-call escalation, timed monitor snoozes, and read-only Detective investigations). FastAPI remains authoritative for state, permissions, and execution. The original evaluation notes are kept below for context.

## Where recovery matters

Imagine an incident opens at 03:00. An operator has not answered by 03:01. If a deployment restarts the coordinator at 03:00:40, it should resume the remaining 20 seconds, check the current incident and send one reminder if still needed. It should stay quiet if the service recovered while the coordinator was down.

A durable task records the incident ID, source event, deadline and next phase. The scheduler can release the running task while waiting. A signal can wake it early. Someone still has to restart the host or arrange a wakeup. A phone being offline is a separate delivery problem.

The monitor already records incidents, attempt timestamps and audit history in SQLite. It requires three healthy samples and enforces a 15-minute automatic restart cooldown. It deliberately requests fresh evidence after reopening. The sandbox is ephemeral. Current WebSocket snapshots lack a stable incident ID and a durable event sequence, so a reliable worker needs more than a subscription to the UI feed.

## Proposed boundary

1. Write an incident event to an outbox in the same SQLite transaction as the incident transition. Give each event a stable ID, incident ID and per-incident sequence. Keep the changing room revision for optimistic concurrency.
2. Deliver events to a single local Node worker with its own SQLite file. Deduplicate submissions by event ID. Reconcile open incidents on recovery. Keep transcripts, raw audio and credentials outside the worker.
3. Start one coordinator per incident. A read-only DeepSeek specialist can explain evidence. Add a second specialist only if an independent runbook lookup improves diagnosis. Use ordinary deterministic tasks for escalation deadlines and probe verification. Display task states from the task graph separately from the controller's audit history.
4. Cancel reminders on answer, decline or recovery. At the deadline send a uniquely keyed reminder request to FastAPI. The controller must check the incident is still current and ringing and deduplicate the reminder. Add a distinct reminder event to the phone protocol before expecting another alert.
5. Keep recovery behind existing allowlists, policy, Prism and approval checks. Bind any future approval signal to an authenticated operator, incident, target, boot ID, specific action and arguments, evidence revision, nonce and original expiry. Invalidate on changed evidence. A signal wakes the decision process. FastAPI still decides whether authority is valid.

## Failure tests before rollout

- Kill the worker during a wait and restart after the deadline. Expect one reminder for an unanswered incident and none for a resolved one.
- Deliver the same event twice and an old event after a newer incident starts. Expect no duplicate or misdirected page.
- Interrupt delivery after the host may have acted. Mark the outcome unknown, check the action ledger and fresh probes, and escalate uncertainty. Never replay a restart on a timeout alone.
- Compare diagnosis time, unnecessary alerts, correct escalation rate and model spend against today's single-model path.

## Evidence and limits

A temporary Node 24.22.0 experiment using version 1.12.0 and SQLite passed five model-free cases. It exercised deadline waits across reopen, signal validation and deduplication, expiry, a forced child-process kill while sleeping, and a signal delivered before the wait began. It used a controlled clock. It did not test Sarvam tool calling, power loss, a crash during a remote repair or Android delivery.

The [upstream guide](https://github.com/earendil-works/pi/blob/main/packages/durable/README.md) describes an experimental API, one writer per storage and host-owned authentication. Pin versions. See the [approval gate](https://github.com/earendil-works/pi/blob/main/packages/durable/test/examples/44-approval-gate.ts) and [background agents](https://github.com/earendil-works/pi/blob/main/packages/durable/test/examples/22-subagent-background.ts) for the mechanics.
