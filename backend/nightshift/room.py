"""Shared browser call lifecycle and sandbox actions."""

import asyncio
import time
from typing import Literal
from uuid import uuid4

import httpx
from fastapi import HTTPException
from pydantic import BaseModel, Field

from .prism_gate import APPROVE, DENY, REPAIRS, classify, normalize
from .sandbox import Sandbox

API_ERRORS = (
    httpx.HTTPError,
    ValueError,
    KeyError,
    TypeError,
    IndexError,
    AttributeError,
    asyncio.TimeoutError,
)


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
        self.reset()

    def reset(self):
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
            "phase": self.phase,
            "scenario": self.sandbox.scenario,
            "services": self.sandbox.services(),
            "pending": self.pending,
            "decision": self.decision,
            "transcript": self.transcript,
            "audit": self.audit,
            "triage": self.triage,
            "live": bool(self.provider),
            "repair": REPAIRS.get(self.sandbox.scenario, (None, None))[1],
        }

    def log(self, message, tier="info"):
        self.audit = [
            {"message": message, "tier": tier, "at": int(time.time() * 1000)},
            *self.audit[:39],
        ]

    def line(self, text, speaker="Nightshift"):
        self.transcript = [
            *self.transcript[-23:],
            {"id": uuid4().hex, "speaker": speaker, "text": text},
        ]

    def publish(self):
        self.revision = uuid4().hex
        for listener in self.listeners:
            listener.set()

    def expire(self):
        if self.pending and time.time() >= self.pending["expires"]:
            self.pending = None
            self.log("Approval expired", "block")
            self.line("Approval expired. Nothing changed.")
            self.publish()

    async def trigger(self, scenario):
        if (
            scenario == "worker_down"
            or scenario not in REPAIRS
            or self.sandbox.scenario
        ):
            raise HTTPException(409, "Choose a valid incident while healthy.")
        self.reset()
        self.sandbox.trigger(scenario)
        self.log(f"Alert · {scenario.replace('_', ' ').upper()}", "block")
        self.brief = self.sandbox.brief()
        self.triage = "Sandbox"
        if self.provider:
            try:
                self.brief = await asyncio.wait_for(
                    self.provider.diagnose(self.sandbox.inspect()), 2
                )
                self.triage = "Sarvam 105B"
            except API_ERRORS:
                self.triage = "Sandbox fallback"
        self.log(f"{self.triage} · diagnosis ready")
        self.phase = "ringing"

    def resolve(self, approve):
        pending = self.pending
        self.pending = None
        if approve:
            self.line(self.sandbox.recover(pending["action"]))
            self.log(f"{pending['label']} · approved", "confirm")
            self.log("Health check passed", "safe")
            self.phase = "recovered"
        else:
            self.log("Request denied", "block")
            self.line("Cancelled. The incident is still open.")

    async def say(self, event):
        text = event.value.strip()
        phrase = normalize(text)
        if not phrase:
            raise HTTPException(422, "Empty input.")
        if self.pending and phrase in APPROVE | DENY:
            if event.approval != self.pending["id"]:
                raise HTTPException(409, "Approval changed.")
            self.line(text, "You")
            self.resolve(phrase in APPROVE)
            return
        if self.pending:
            self.log("Previous approval cancelled")
            self.pending = None
        self.line(text, "You")
        verdict = await classify(self.sandbox.scenario, text, self.provider)
        self.decision = vars(verdict)
        self.log(f"{verdict.source} · {text}", verdict.tier)
        if verdict.tier == "safe":
            self.line(self.sandbox.inspect())
        elif verdict.tier == "confirm":
            label = REPAIRS[self.sandbox.scenario][1]
            self.pending = {
                "id": uuid4().hex,
                "action": verdict.action,
                "label": label,
                "expires": time.time() + 45,
            }
            self.line(f"{label}? Say “confirm” or “cancel” within 45 seconds.")
        elif verdict.source == "Prism unavailable":
            self.line("I couldn't verify that request with Prism. Nothing changed.")
        else:
            self.line(
                f"I blocked that request. Try check status or {REPAIRS[self.sandbox.scenario][1].lower()}."
            )

    async def apply(self, event):
        async with self.lock:
            self.expire()
            if event.revision != self.revision:
                raise HTTPException(409, "Incident changed. Check the latest state.")
            if event.kind == "trigger":
                await self.trigger(event.value)
            elif event.kind == "reset":
                self.reset()
            elif event.kind == "answer" and self.phase == "ringing":
                self.phase = "active"
                self.line(self.brief)
                self.log("Call answered")
            elif event.kind == "hangup" and self.phase in ("active", "ringing"):
                self.phase = "paused"
                self.pending = None
                self.log("Call ended · incident open")
            elif event.kind == "resume" and self.phase == "paused":
                self.phase = "ringing"
            elif event.kind == "say" and self.phase == "active":
                await self.say(event)
            elif (
                event.kind in ("approve", "deny")
                and self.pending
                and self.pending["id"] == event.approval
            ):
                self.line(event.kind.capitalize(), "You")
                self.resolve(event.kind == "approve")
            else:
                raise HTTPException(409, "Action unavailable.")
            self.publish()
            return self.snapshot()
