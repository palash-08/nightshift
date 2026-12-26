"""A private, single-target monitor. Action delivery only occurs on a fresh probe."""

import asyncio
import base64
import os
import secrets
import sqlite3
import time
from dataclasses import dataclass
from uuid import uuid4

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, model_validator
from starlette.datastructures import Headers
from starlette.responses import PlainTextResponse

from . import reasoning
from .prism_gate import APPROVE, DENY, classify, normalize
from .room import API_ERRORS, Room


@dataclass(frozen=True)
class Settings:
    token: str
    password: str
    policy: str = "assisted"
    database: str = ":memory:"

    def __post_init__(self):
        if self.policy not in {"observe", "assisted", "autonomous"}:
            raise ValueError("Unknown NIGHTSHIFT_POLICY")
        if self.token == self.password or any(
            len(v.strip()) < 16 or not v.isascii() or v.strip() != v
            for v in (self.token, self.password)
        ):
            raise ValueError(
                "Use distinct agent token and operator password (16+ ASCII characters each)"
            )

    @classmethod
    def from_env(cls):
        return cls(
            os.getenv("NIGHTSHIFT_AGENT_TOKEN", ""),
            os.getenv("NIGHTSHIFT_OPERATOR_PASSWORD", ""),
            os.getenv("NIGHTSHIFT_POLICY", "assisted"),
            os.getenv("NIGHTSHIFT_DB", "nightshift.sqlite3"),
        )


class Access:
    """Keep agent and operator permissions separate, including WebSocket upgrades."""

    def __init__(self, app, settings):
        self.app = app
        self.agent = f"Bearer {settings.token}".encode()
        self.operator = b"Basic " + base64.b64encode(
            f"nightshift:{settings.password}".encode()
        )

    async def __call__(self, scope, receive, send):
        if scope["type"] not in {"http", "websocket"}:
            return await self.app(scope, receive, send)
        h = Headers(scope=scope)
        agent = scope["path"] == "/api/agent/report"
        expected = self.agent if agent else self.operator
        if not secrets.compare_digest(h.get("authorization", "").encode(), expected):
            if scope["type"] == "websocket":
                return await send({"type": "websocket.close", "code": 1008})
            return await PlainTextResponse(
                "Unauthorized",
                401,
                headers={
                    "WWW-Authenticate": "Bearer"
                    if agent
                    else 'Basic realm="Nightshift"'
                },
            )(scope, receive, send)
        if (
            scope.get("method") == "POST"
            and h.get("origin")
            and h["origin"]
            not in {f"{proto}://{h.get('host')}" for proto in ("http", "https")}
        ):
            return await PlainTextResponse("Origin mismatch", 403)(scope, receive, send)
        await self.app(scope, receive, send)


class Report(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    boot_id: str = Field(pattern="^[a-f0-9]{32}$")
    healthy: bool
    detail: str = Field(pattern=r"^(HTTP [1-5][0-9]{2}|unreachable)$")
    managed: bool
    stopped: bool

    @model_validator(mode="after")
    def consistent(self):
        if self.healthy != (self.detail == "HTTP 200") or (
            self.stopped and (not self.managed or self.healthy)
        ):
            raise ValueError("Inconsistent probe")
        return self


class MonitorRoom(Room):
    def __init__(self, provider, settings):
        super().__init__(provider)
        self.settings = settings
        self.db = sqlite3.connect(settings.database, check_same_thread=False)
        self.db.executescript("""
          CREATE TABLE IF NOT EXISTS incidents(id TEXT PRIMARY KEY, opened REAL, closed REAL, attempted REAL);
          CREATE TABLE IF NOT EXISTS events(incident TEXT, at INTEGER, message TEXT, tier TEXT);
        """)
        self.audit = [
            {"at": t, "message": m, "tier": k}
            for t, m, k in self.db.execute(
                "SELECT at,message,tier FROM events ORDER BY rowid DESC LIMIT 40"
            )
        ]
        previous = self.db.execute(
            "SELECT id, attempted FROM incidents WHERE closed IS NULL ORDER BY opened DESC LIMIT 1"
        ).fetchone()
        self.incident, self.attempted = (
            (previous[0], previous[1] is not None) if previous else (None, False)
        )
        self.sample = None
        self.last_seen = None
        self.failures = self.successes = 0
        self.request = None
        self.delivered = None
        self.investigation = None
        if previous:
            self.ring(
                "Controller restarted during an incident. Waiting for fresh evidence."
            )

    async def close(self):
        if self.investigation:
            self.investigation.cancel()
            await asyncio.gather(self.investigation, return_exceptions=True)
        self.db.close()

    def log(self, message, tier="info"):
        super().log(message, tier)
        with self.db:
            self.db.execute(
                "INSERT INTO events VALUES(?,?,?,?)",
                (self.incident, self.audit[0]["at"], message, tier),
            )

    @property
    def eligible(self):
        return bool(
            self.incident
            and self.provider
            and self.sample
            and self.sample.stopped
            and self.sample.detail == "unreachable"
            and self.failures >= 2
            and self.settings.policy != "observe"
            and not self.attempted
            and time.monotonic() - self.last_seen < 15
        )

    def snapshot(self):
        data = super().snapshot()
        report = self.sample
        detail = (
            report.detail
            if report
            else ("Heartbeat lost" if self.last_seen else "Waiting for agent")
        )
        status = (
            "unknown"
            if not report
            else ("healthy" if report.healthy and not self.incident else "critical")
        )
        managed = bool(report and report.managed)
        data.update(
            monitor={
                "policy": self.settings.policy
                if managed and self.provider
                else "observe",
                "online": bool(report),
                "detail": detail,
                "managed": managed,
                "failures": self.failures,
                "successes": self.successes,
                "attempted": self.attempted,
            },
            services=[
                {
                    "id": "worker",
                    "name": "Demo worker" if managed else "HTTP service",
                    "status": status,
                    "detail": detail,
                }
            ],
            scenario="worker_down" if self.incident else None,
            repair="Restart worker" if self.eligible else None,
        )
        return data

    def facts(self):
        if not self.sample:
            return "Agent heartbeat missing. Service state unknown."
        target = (
            "Disposable demo worker" if self.sample.managed else "Read-only HTTP target"
        )
        evidence = (
            "Process confirmed stopped."
            if self.sample.stopped
            else "No confirmed process exit."
        )
        return f"{target}: {self.sample.detail}. {evidence} Consecutive failures: {self.failures}. Restart attempted: {self.attempted}."

    def begin(self):
        self.incident = uuid4().hex
        self.transcript = []
        self.attempted = False
        self.decision = self.pending = self.delivered = self.request = None
        self.triage = "Probe"
        with self.db:
            self.db.execute(
                "INSERT INTO incidents(id,opened) VALUES (?,?)",
                (self.incident, time.time()),
            )

    def ring(self, brief):
        self.phase = "ringing"
        self.brief = brief
        self.triage = self.triage or "Probe"
        self.request = self.pending = None
        self.log(brief, "block")

    async def investigate(self, incident, sample, facts):
        plan = verdict = None
        try:
            if self.provider:
                plan = await asyncio.wait_for(
                    reasoning.diagnose(self.provider, facts), 12
                )
                if (
                    sample.stopped
                    and plan.action == "restart_worker"
                    and plan.confidence >= 0.8
                    and self.settings.policy == "autonomous"
                ):
                    verdict = await asyncio.wait_for(
                        classify("worker_down", "Restart worker", self.provider), 5
                    )
        except API_ERRORS:
            pass
        async with self.lock:
            if self.incident != incident or self.phase != "investigating":
                return
            self.triage = "DeepSeek V4.1 Flash" if plan else "Probe fallback"
            self.brief = plan.brief if plan and self.sample == sample else self.facts()
            if verdict:
                self.decision = vars(verdict)
            recent = self.db.execute(
                "SELECT 1 FROM incidents WHERE attempted>?", (time.time() - 900,)
            ).fetchone()
            if (
                self.eligible
                and self.sample == sample
                and not recent
                and verdict
                and verdict.tier == "confirm"
                and verdict.action == "restart_worker"
                and verdict.probabilities["confirm"] >= 0.7
            ):
                self.log(self.brief)
                self.queue("Policy pre-authorized one restart")
            else:
                if recent:
                    self.log("Automatic restart cooldown active")
                self.ring(self.brief)
            self.publish()

    def queue(self, reason):
        self.request = (self.sample, time.monotonic() + 15)
        self.phase = "verifying"
        self.log(reason, "confirm")

    def receive(self, report):
        before = self.snapshot()
        now = time.monotonic()
        if self.sample and now - self.last_seen >= 15:
            self.disconnect()
        if self.sample and self.sample.boot_id != report.boot_id:
            raise HTTPException(409, "Another agent is active")
        self.expire()
        old = self.sample
        self.sample = report
        self.last_seen = now
        if old != report:
            self.successes = 0
            if (
                not old
                or old.healthy
                or report.healthy
                or old.boot_id != report.boot_id
                or report.stopped != old.stopped
            ):
                self.failures = 0
            self.pending = self.request = None
            if self.phase == "verifying" and not self.attempted and not report.healthy:
                self.ring("Evidence changed. The queued restart was cancelled.")
        if report.healthy:
            self.failures = 0
            self.successes = min(3, self.successes + 1)
            if self.incident:
                self.phase = "verifying"
                if self.successes == 3:
                    with self.db:
                        self.db.execute(
                            "UPDATE incidents SET closed=? WHERE id=?",
                            (time.time(), self.incident),
                        )
                    self.log("Recovery verified by three healthy probes", "safe")
                    self.line("Three checks passed. Service restored.")
                    self.incident = None
                    self.phase = "recovered"
        else:
            self.successes = 0
            self.failures = min(2, self.failures + 1)
            if self.failures == 2 and not self.incident:
                self.begin()
                self.phase = "investigating"
                self.log(self.facts(), "block")
                self.investigation = asyncio.create_task(
                    self.investigate(self.incident, report, self.facts())
                )
            elif (
                self.phase == "verifying"
                and not self.request
                and (not self.delivered or now - self.delivered >= 10)
            ):
                self.ring("The service is still failing. Please investigate.")
        action = None
        if self.request:
            expected, until = self.request
            self.request = None
            if self.eligible and expected == report and now < until:
                with self.db:
                    changed = self.db.execute(
                        "UPDATE incidents SET attempted=? WHERE id=? AND attempted IS NULL AND closed IS NULL",
                        (time.time(), self.incident),
                    )
                if changed.rowcount:
                    self.delivered = now
                    self.attempted = True
                    action = "restart_worker"
                    self.log("Restart issued · checking recovery", "confirm")
            if not action:
                self.ring("Restart expired or unavailable. Check the service.")
        if before != self.snapshot():
            self.publish()
        return action

    async def watch(self):
        while True:
            await asyncio.sleep(1)
            async with self.lock:
                self.expire()
                if self.sample and time.monotonic() - self.last_seen >= 15:
                    self.disconnect()

    def disconnect(self):
        self.sample = None
        self.failures = self.successes = 0
        if not self.incident:
            self.begin()
        self.ring("Agent heartbeat lost. Service health is unknown.")
        self.publish()

    def resolve(self, approve):
        if not approve:
            return super().resolve(False)
        self.pending = None
        if self.eligible:
            self.queue("Operator approved a restart")
        else:
            self.line("Conditions changed. No restart was issued.")

    async def say(self, event):
        text = event.value.strip()
        phrase = normalize(text)
        if not phrase:
            raise HTTPException(422, "Empty input")
        if self.pending and phrase in APPROVE | DENY:
            return await super().say(event)
        self.pending = None
        self.line(text, "You")
        verdict = await classify("worker_down", text, self.provider)
        self.decision = vars(verdict)
        self.log(f"{verdict.source} · {text}", verdict.tier)
        if verdict.tier == "confirm" and self.eligible:
            self.pending = {
                "id": uuid4().hex,
                "action": "restart_worker",
                "label": "Restart worker",
                "expires": time.time() + 45,
            }
            self.line(
                "Restart the demo worker? Say confirm or cancel within 45 seconds."
            )
        elif verdict.tier == "safe":
            reply = self.facts()
            if self.provider:
                try:
                    reply = await asyncio.wait_for(
                        reasoning.answer(
                            self.provider, self.facts(), self.transcript[:-1], text
                        ),
                        6,
                    )
                except API_ERRORS:
                    pass
            self.line(reply)
        else:
            self.line("I can't do that. Ask for status or check the service directly.")

    async def apply(self, event):
        if event.kind == "trigger" or (
            event.kind == "reset" and self.phase != "recovered"
        ):
            raise HTTPException(409, "Live monitoring is enabled")
        return await super().apply(event)

    def reset(self):
        if not hasattr(self, "db"):
            return super().reset()
        self.phase = "standby"
        self.transcript = []
        self.decision = self.triage = None
        self.attempted = False
        self.delivered = None
