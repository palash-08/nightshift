"""Shared browser call lifecycle and sandbox actions."""

import asyncio
import logging
import time
from datetime import datetime, timezone
from typing import Literal
from uuid import uuid4

import httpx
from fastapi import HTTPException
from pydantic import BaseModel, Field

from .monitors import redact_export, redact_secrets
from .prism_gate import APPROVE, DENY, REPAIRS, Decision, classify, normalize
from .sandbox import Sandbox
from .speech import concise, speech_for

logger = logging.getLogger(__name__)

API_ERRORS = (
    httpx.HTTPError,
    ValueError,
    KeyError,
    TypeError,
    IndexError,
    AttributeError,
    asyncio.TimeoutError,
    RuntimeError,
    OSError,
    OverflowError,
)


def report_failure(operation):
    logger.warning('{"event":"provider_failure","operation":"%s"}', operation)


async def classify_with_timeout(scenario, text, provider):
    try:
        return await classify(scenario, text, provider)
    except API_ERRORS:
        report_failure("prism")
        return Decision("block", None, "Prism unavailable")


class Event(BaseModel):
    revision: str
    kind: Literal[
        "trigger", "answer", "hangup", "resume", "say", "approve", "deny", "reset"
    ]
    value: str = Field(default="", max_length=400)
    approval: str | None = None


class Room:
    def __init__(self, provider=None):
        self.provider = provider
        self.lock = asyncio.Lock()
        self.listeners = set()
        self.snapshot_seq = 1
        self.server_epoch = uuid4().hex[:16]
        self.incident = None
        self.reset()

    def reset(self):
        self.incident = None
        self.sandbox = Sandbox()
        self.phase = "standby"
        self.revision = uuid4().hex
        self.pending = self.decision = None
        self.transcript = []
        self.audit = []
        self.brief = ""
        self.triage = None

    def snapshot(self):
        return {
            "revision": self.revision,
            "snapshot_seq": self.snapshot_seq,
            "server_epoch": self.server_epoch,
            "incident_id": self.incident,
            "phase": self.phase,
            "scenario": self.sandbox.scenario,
            "services": [dict(s, host_id="default") for s in self.sandbox.services()],
            "pending": self.pending,
            "decision": self.decision,
            "transcript": [
                dict(line, spoken=speech_for(line, self.pending))
                if line["speaker"] == "Nightshift"
                else line
                for line in self.transcript
            ],
            "audit": self.audit,
            "triage": self.triage,
            "live": bool(self.provider),
            "repair": REPAIRS.get(self.sandbox.scenario, (None, None))[1],
        }

    def postmortem(self):
        """Export a point-in-time view without mutating state; callers expire first."""
        state = self.snapshot()
        generated_at = int(time.time() * 1000)

        def timestamp(ms):
            return datetime.fromtimestamp(ms / 1000, timezone.utc).isoformat(
                timespec="seconds"
            )

        def item(*fields):
            # Keep user text inside one code span, even for pasted Markdown or HTML.
            parts = []
            for field in fields:
                if field is not None:
                    clean = " ".join(redact_export(str(field)).split())
                    parts.append(clean.replace("`", "'"))
            return "- `" + " · ".join(parts) + "`"

        last_resolved = state.get("last_resolved")
        incident_label = state["incident_id"] or "None"
        if not state["incident_id"] and last_resolved:
            resolved_ref = " · ".join(
                part
                for part in (
                    last_resolved.get("id"),
                    last_resolved.get("host_id"),
                    last_resolved.get("name"),
                )
                if part
            )
            if resolved_ref:
                incident_label = f"None (last resolved: {resolved_ref})"

        lines = [
            "# Nightshift post-mortem",
            "",
            item("Generated", timestamp(generated_at)),
            item("Phase", state["phase"]),
            item("Scenario", state["scenario"] or "None"),
            item("Incident", incident_label),
            "",
            "## Hosts",
            "",
        ]
        if "hosts" not in state:
            lines.append("Sandbox")
        elif not state["hosts"]:
            lines.append("No hosts have reported.")
        for host in state.get("hosts", []):
            metrics = None
            if host["online"] and host["metrics_available"]:
                metrics = (
                    f"CPU {host['cpu_pct']:g}% · RAM {host['mem_pct']:g}% · "
                    f"Disk {host['disk_pct']:g}%"
                )
            lines.append(
                item(host["id"], "online" if host["online"] else "offline", metrics)
            )
        lines.extend(["", "## Services", ""])
        for service in state["services"]:
            lines.append(
                item(
                    service["host_id"],
                    service["name"],
                    service["status"],
                    service["detail"],
                )
            )
        if not state["services"]:
            lines.append("No services reported.")

        lines.extend(["", "## Decision", ""])
        decision = state["decision"]
        if decision:
            ms = decision.get("latency_ms")
            lines.append(
                item(
                    decision.get("source"),
                    f"{ms} ms" if ms is not None else None,
                    decision.get("tier"),
                    decision.get("action"),
                    decision.get("outcome"),
                )
            )
        else:
            lines.append("No decision recorded.")

        detective = state.get("durable", {}).get("detective")
        lines.extend(["", "## Detective", ""])
        if detective:
            if detective.get("incident_id") != state["incident_id"]:
                lines.append("Previous incident")
            confidence = detective.get("confidence")
            lines.append(
                item(
                    detective.get("incident_id"),
                    detective.get("source"),
                    detective.get("brief"),
                    detective.get("action"),
                    f"Confidence {confidence:.0%}" if confidence is not None else None,
                )
            )
        else:
            lines.append("No investigation recorded.")

        lines.extend(["", "## Audit (UTC)", ""])
        for entry in reversed(state["audit"]):
            lines.append(item(timestamp(entry["at"]), entry["tier"], entry["message"]))
        if not state["audit"]:
            lines.append("No activity recorded.")
        lines.extend(["", "## Transcript", ""])
        for line in state["transcript"]:
            lines.append(item(line["speaker"], line["text"]))
        if not state["transcript"]:
            lines.append("No conversation recorded.")
        return {"markdown": "\n".join(lines) + "\n", "generated_at": generated_at}

    def log(self, message, tier="info"):
        self.audit = [
            {
                "message": redact_secrets(message),
                "tier": tier,
                "at": int(time.time() * 1000),
            },
            *self.audit[:39],
        ]

    def line(
        self, text, speaker="Nightshift", *, spoken=None, approval=False, lang=None
    ):
        line = {"id": uuid4().hex, "speaker": speaker, "text": redact_secrets(text)}
        if speaker == "Nightshift":
            line["spoken"] = concise(
                spoken if spoken is not None else text, briefing=bool(lang)
            )
            if approval:
                line["approval_id"] = self.pending["id"]
                line["approval_expires"] = self.pending["expires"]
            if lang:
                line["lang"] = lang
        self.transcript = [*self.transcript[-23:], line]

    def publish(self, *, meaningful=True):
        self.snapshot_seq += 1
        if meaningful:
            self.revision = uuid4().hex
        for listener in self.listeners:
            listener.set()

    def _finish_approval(self, outcome="cancelled"):
        if self.pending:
            self.pending = None
            # Replace the decision so a rolled-back live transition cannot alter it.
            self.decision = {**(self.decision or {}), "outcome": outcome}

    def expire(self):
        if self.pending and time.time() >= self.pending["expires"]:
            self._finish_approval("expired")
            self.log("Approval expired", "block")
            self.line("Approval expired. Nothing changed.")
            self.publish()

    def check_revision(self, revision):
        if revision is not None and revision != self.revision:
            raise HTTPException(409, "Incident changed. Check the latest state.")

    async def trigger(self, event):
        scenario = event.value
        if (
            scenario == "worker_down"
            or scenario not in REPAIRS
            or self.sandbox.scenario
        ):
            raise HTTPException(409, "Choose a valid incident while healthy.")
        sandbox = Sandbox()
        sandbox.trigger(scenario)
        brief, triage = sandbox.brief(), "Sandbox"
        if self.provider:
            try:
                brief = await asyncio.wait_for(
                    self.provider.diagnose(redact_secrets(sandbox.inspect())), 2
                )
                triage = "Sarvam 105B"
            except API_ERRORS:
                report_failure("diagnose")
                triage = "Sandbox fallback"
        async with self.lock:
            self.check_revision(event.revision)
            self.reset()
            self.incident = uuid4().hex
            self.sandbox = sandbox
            self.brief = concise(brief, sandbox.brief())
            self.triage = triage if self.brief == brief else "Sandbox fallback"
            self.log(f"Alert · {scenario.replace('_', ' ').upper()}", "block")
            self.log(f"{self.triage} · diagnosis ready")
            self.phase = "ringing"
            self.publish()
            return self.snapshot()

    def resolve(self, approve):
        pending = self.pending
        self._finish_approval("approved" if approve else "denied")
        if approve:
            self.line(self.sandbox.recover(pending["action"]))
            self.log(f"{pending['label']} · approved", "confirm")
            self.log("Health check passed", "safe")
            self.phase = "recovered"
            self.incident = None
        else:
            self.log("Request denied", "block")
            self.line("Cancelled. The incident is still open.")

    async def say(self, event):
        text = event.value.strip()
        verdict = await classify_with_timeout(
            self.sandbox.scenario, text, self.provider
        )
        async with self.lock:
            self.expire()
            self.check_revision(event.revision)
            self._record_decision(text, verdict)
            self.publish()
            return self.snapshot()

    def _record_decision(self, text, verdict):
        self.line(text, "You")
        if self.pending and verdict.tier != "safe":
            self.log("Previous approval cancelled")
            self._finish_approval()
            self.line("The previous approval was cancelled.")
        if not self.pending:
            outcome = {"safe": "safe", "confirm": "pending", "block": "blocked"}
            self.decision = {**vars(verdict), "outcome": outcome[verdict.tier]}
        self.log(f"{verdict.audit_source} · {text}", verdict.tier)
        if verdict.tier == "safe":
            self.line(
                self.sandbox.inspect(),
                spoken=self.sandbox.brief().partition(". ")[0] + ".",
            )
        elif verdict.tier == "confirm":
            label = REPAIRS[self.sandbox.scenario][1]
            self.pending = {
                "id": uuid4().hex,
                "action": verdict.action,
                "label": label,
                "expires": time.time() + 45,
            }
            self.line(
                f"{label}? Say “confirm” or “cancel” within 45 seconds.", approval=True
            )
        elif verdict.source == "Prism unavailable":
            self.line("I couldn't verify that request with Prism. Nothing changed.")
        else:
            self.line(
                f"I blocked that request. Try check status or {REPAIRS[self.sandbox.scenario][1].lower()}."
            )

    async def apply(self, event):
        async with self.lock:
            self.expire()
            self.check_revision(event.revision)
            if event.kind == "say":
                phrase = normalize(event.value)
                if not phrase:
                    raise HTTPException(422, "Empty input.")
                if self.pending and phrase in APPROVE | DENY:
                    if event.approval != self.pending["id"]:
                        raise HTTPException(409, "Approval changed.")
                    return self._apply_event(
                        event.model_copy(
                            update={"kind": "approve" if phrase in APPROVE else "deny"}
                        )
                    )
                if self.phase != "active":
                    raise HTTPException(409, "Action unavailable.")
            elif event.kind != "trigger":
                return self._apply_event(event)
        # Provider work runs without the room lock. Both paths check the
        # original revision again before applying their result.
        if event.kind == "trigger":
            return await self.trigger(event)
        return await self.say(event)

    def _apply_event(self, event):
        if event.kind == "reset":
            self.reset()
        elif event.kind == "answer" and self.phase == "ringing":
            self.phase = "active"
            self.line(self.brief)
            self.log("Call answered")
        elif event.kind == "hangup" and self.phase in ("active", "ringing"):
            self.phase = "paused"
            self._finish_approval()
            self.log("Call ended · incident open")
        elif event.kind == "resume" and self.phase == "paused":
            self.phase = "ringing"
        elif (
            event.kind in ("approve", "deny")
            and self.pending
            and self.pending["id"] == event.approval
        ):
            self.line(event.value.strip() or event.kind.capitalize(), "You")
            self.resolve(event.kind == "approve")
        else:
            raise HTTPException(409, "Action unavailable.")
        self.publish()
        return self.snapshot()
