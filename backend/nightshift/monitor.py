"""A private single-host monitor supporting dynamic agent-synced checks.

Action delivery only occurs on a fresh probe. Monitor specs are validated strictly
and never carry shell commands.
"""

import asyncio
import base64
import json
import math
import os
import secrets
import sqlite3
import time
from dataclasses import dataclass
from uuid import uuid4

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator
from starlette.datastructures import Headers
from starlette.responses import PlainTextResponse

from . import reasoning
from .monitors import (
    MAX_AUDIT_ROWS,
    MAX_MONITORS,
    MonitorResult,
    MonitorSpec,
    fallback_monitor_intent,
    find_monitor_match,
    is_unsafe_monitor_prompt,
    looks_like_monitor_request,
    sanitize_log,
)
from .prism_gate import APPROVE, DENY, classify, classify_monitor_action, normalize
from .room import API_ERRORS, Room

BASE_MONITOR_ID = "worker"
DEFAULT_COOLDOWN_SEC = 600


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
            scope.get("method") in {"POST", "DELETE"}
            and h.get("origin")
            and h["origin"]
            not in {f"{proto}://{h.get('host')}" for proto in ("http", "https")}
        ):
            return await PlainTextResponse("Origin mismatch", 403)(scope, receive, send)
        await self.app(scope, receive, send)


class Report(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    boot_id: str = Field(pattern="^[a-f0-9]{32}$")
    healthy: bool = True
    detail: str = Field(
        default="HTTP 200", pattern=r"^(HTTP [1-5][0-9]{2}|unreachable|idle)$"
    )
    managed: bool = False
    stopped: bool = False
    base_probe: bool = True
    config_version: int = Field(default=0, ge=0)
    monitors: list[MonitorResult] = Field(default_factory=list, max_length=MAX_MONITORS)

    @model_validator(mode="after")
    def consistent(self):
        if self.base_probe:
            if self.healthy != (self.detail == "HTTP 200") or (
                self.stopped and (not self.managed or self.healthy)
            ):
                raise ValueError("Inconsistent probe")
        elif self.stopped or self.managed:
            raise ValueError("Managed worker requires base_probe")
        for res in self.monitors:
            if res.value is not None and not math.isfinite(res.value):
                raise ValueError("Non-finite monitor value")
        return self


class PromptRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    text: str = Field(min_length=1, max_length=400)
    revision: str | None = None


class RevisionRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    revision: str | None = None


def _new_monitor_state():
    return {
        "status": "unknown",
        "detail": "Waiting for first sample",
        "value": None,
        "failures": 0,
        "successes": 0,
        "last_seen": None,
        "last_alert": 0.0,
        "checked_at": 0,
        "log": "",
        "incident_id": None,
    }


def _describe_spec(spec: MonitorSpec) -> str:
    if spec.kind == "metric":
        label = {
            "cpu_percent": "CPU",
            "memory_percent": "Memory",
            "disk_percent": f"Disk ({spec.mount or '/'})",
        }[spec.target]
        return f"{label} < {spec.threshold:g}%"
    return spec.target


class MonitorRoom(Room):
    def __init__(self, provider, settings):
        super().__init__(provider)
        self.settings = settings
        self.db = sqlite3.connect(settings.database, check_same_thread=False)
        self.db.executescript("""
          CREATE TABLE IF NOT EXISTS incidents(
            id TEXT PRIMARY KEY,
            opened REAL,
            closed REAL,
            attempted REAL,
            monitor_id TEXT
          );
          CREATE TABLE IF NOT EXISTS events(
            incident TEXT,
            at INTEGER,
            message TEXT,
            tier TEXT
          );
          CREATE TABLE IF NOT EXISTS monitors(
            id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            kind TEXT NOT NULL,
            target TEXT NOT NULL,
            interval INTEGER NOT NULL,
            threshold REAL,
            mount TEXT,
            paused INTEGER NOT NULL DEFAULT 0,
            created_at REAL NOT NULL
          );
          CREATE TABLE IF NOT EXISTS meta(
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
          );
          CREATE TABLE IF NOT EXISTS outbox(
            seq INTEGER PRIMARY KEY AUTOINCREMENT,
            event_id TEXT UNIQUE NOT NULL,
            incident_id TEXT,
            monitor_id TEXT,
            event_type TEXT NOT NULL,
            payload TEXT NOT NULL,
            created_at REAL NOT NULL
          );
        """)
        cols = {row[1] for row in self.db.execute("PRAGMA table_info(incidents)")}
        if "monitor_id" not in cols:
            self.db.execute("ALTER TABLE incidents ADD COLUMN monitor_id TEXT")

        self.audit = [
            {"at": t, "message": m, "tier": k}
            for t, m, k in self.db.execute(
                "SELECT at,message,tier FROM events ORDER BY rowid DESC LIMIT 40"
            )
        ]
        ver_row = self.db.execute(
            "SELECT value FROM meta WHERE key='config_version'"
        ).fetchone()
        self.config_version = int(ver_row[0]) if ver_row else 1
        if not ver_row:
            with self.db:
                self.db.execute(
                    "INSERT OR REPLACE INTO meta VALUES('config_version', ?)",
                    (str(self.config_version),),
                )
        self.monitors: dict[str, MonitorSpec] = {}
        self.monitor_states: dict[str, dict] = {}
        for row in self.db.execute(
            "SELECT id,name,kind,target,interval,threshold,mount,paused FROM monitors ORDER BY created_at ASC"
        ):
            spec = MonitorSpec(
                id=row[0],
                name=row[1],
                kind=row[2],
                target=row[3],
                interval=row[4],
                threshold=row[5],
                mount=row[6],
                paused=bool(row[7]),
            )
            self.monitors[spec.id] = spec
            st = _new_monitor_state()
            if spec.paused:
                st["detail"] = "Paused"
            self.monitor_states[spec.id] = st

        previous = self.db.execute(
            "SELECT id, attempted, monitor_id FROM incidents WHERE closed IS NULL ORDER BY opened DESC LIMIT 1"
        ).fetchone()
        self.incident = previous[0] if previous else None
        self.attempted = bool(previous and previous[1] is not None)
        self.active_monitor_id = (
            previous[2] if previous and previous[2] else BASE_MONITOR_ID
        )
        if previous and self.active_monitor_id in self.monitor_states:
            self.monitor_states[self.active_monitor_id]["incident_id"] = self.incident

        self.boot_id = None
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

    def _emit_outbox(self, event_type: str, monitor_id: str | None, payload: dict):
        with self.db:
            self.db.execute(
                "INSERT INTO outbox(event_id, incident_id, monitor_id, event_type, payload, created_at) VALUES(?,?,?,?,?,?)",
                (
                    uuid4().hex,
                    self.incident,
                    monitor_id,
                    event_type,
                    json.dumps(payload, ensure_ascii=False),
                    time.time(),
                ),
            )

    def _bump_config_version(self):
        self.config_version += 1
        with self.db:
            self.db.execute(
                "INSERT OR REPLACE INTO meta VALUES('config_version', ?)",
                (str(self.config_version),),
            )

    def log(self, message, tier="info"):
        super().log(message, tier)
        with self.db:
            self.db.execute(
                "INSERT INTO events VALUES(?,?,?,?)",
                (self.incident, self.audit[0]["at"], message, tier),
            )
            self.db.execute(
                "DELETE FROM events WHERE rowid NOT IN (SELECT rowid FROM events ORDER BY rowid DESC LIMIT ?)",
                (MAX_AUDIT_ROWS,),
            )

    @property
    def eligible(self):
        return bool(
            self.incident
            and self.active_monitor_id == BASE_MONITOR_ID
            and self.provider
            and self.sample
            and self.sample.base_probe
            and self.sample.stopped
            and self.sample.detail == "unreachable"
            and self.failures >= 2
            and self.settings.policy != "observe"
            and not self.attempted
            and self.last_seen is not None
            and time.monotonic() - self.last_seen < 15
        )

    def _monitor_views(self) -> list[dict]:
        views = []
        for mid, spec in self.monitors.items():
            st = self.monitor_states.setdefault(mid, _new_monitor_state())
            status = "unknown" if spec.paused else st["status"]
            detail = "Paused" if spec.paused else st["detail"]
            views.append(
                {
                    "id": spec.id,
                    "name": spec.name,
                    "kind": spec.kind,
                    "target": spec.target,
                    "interval": spec.interval,
                    "threshold": spec.threshold,
                    "mount": spec.mount,
                    "paused": spec.paused,
                    "status": status,
                    "detail": detail,
                    "value": None if spec.paused else st["value"],
                    "failures": st["failures"],
                    "successes": st["successes"],
                }
            )
        return views

    def snapshot(self):
        data = super().snapshot()
        report = self.sample
        has_agent = bool(report)
        base_active = bool(report and report.base_probe)
        detail = (
            (report.detail if base_active else f"{len(self.monitors)} dynamic monitors")
            if has_agent
            else ("Heartbeat lost" if self.last_seen else "Waiting for agent")
        )
        base_status = (
            "unknown"
            if not base_active
            else (
                "healthy"
                if report.healthy and self.active_monitor_id != BASE_MONITOR_ID
                else (
                    "healthy"
                    if report.healthy and not self.incident
                    else "critical"
                )
            )
        )
        managed = bool(base_active and report.managed)
        services = []
        if base_active or not self.monitors:
            services.append(
                {
                    "id": BASE_MONITOR_ID,
                    "name": "Demo worker"
                    if managed
                    else ("HTTP service" if base_active else "Agent"),
                    "status": base_status,
                    "detail": report.detail if base_active else detail,
                }
            )
        for m in self._monitor_views():
            services.append(
                {
                    "id": m["id"],
                    "name": m["name"],
                    "status": m["status"],
                    "detail": m["detail"],
                }
            )

        active_spec = self.monitors.get(self.active_monitor_id or "")
        data.update(
            monitor={
                "policy": self.settings.policy
                if managed and self.provider
                else "observe",
                "online": has_agent,
                "detail": detail,
                "managed": managed,
                "failures": (
                    self.monitor_states.get(self.active_monitor_id, {}).get(
                        "failures", 0
                    )
                    if active_spec
                    else self.failures
                ),
                "successes": (
                    self.monitor_states.get(self.active_monitor_id, {}).get(
                        "successes", 0
                    )
                    if active_spec
                    else self.successes
                ),
                "attempted": self.attempted,
                "config_version": self.config_version,
                "count": len(self.monitors),
            },
            monitors=self._monitor_views(),
            services=services,
            scenario=(
                f"monitor:{active_spec.id}"
                if (self.incident and active_spec)
                else ("worker_down" if self.incident else None)
            ),
            repair="Restart worker" if self.eligible else None,
        )
        return data

    def facts(self):
        if not self.sample:
            return "Agent heartbeat missing. Service state unknown."
        spec = self.monitors.get(self.active_monitor_id or "")
        if spec:
            st = self.monitor_states.get(spec.id, _new_monitor_state())
            parts = [
                f"Read-only {spec.kind} monitor '{spec.name}' targeting {_describe_spec(spec)}: {st['detail']}.",
                f"Status: {st['status']}. Consecutive failures: {st['failures']}. Managed restart unavailable.",
            ]
            if st.get("log"):
                parts.append(f"Recent sanitized log snippet:\n{st['log']}")
            return " ".join(parts)
        if not self.sample.base_probe:
            summary = [
                f"{m.name} ({m.kind}): {self.monitor_states.get(m.id, {}).get('detail', 'unknown')}"
                for m in self.monitors.values()
                if not m.paused
            ]
            return (
                "Dynamic monitors: " + "; ".join(summary)
                if summary
                else "Agent online. No active monitors configured yet."
            )
        target = (
            "Disposable demo worker" if self.sample.managed else "Read-only HTTP target"
        )
        evidence = (
            "Process confirmed stopped."
            if self.sample.stopped
            else "No confirmed process exit."
        )
        return f"{target}: {self.sample.detail}. {evidence} Consecutive failures: {self.failures}. Restart attempted: {self.attempted}."

    def begin(self, monitor_id: str = BASE_MONITOR_ID):
        self.incident = uuid4().hex
        self.active_monitor_id = monitor_id
        self.transcript = []
        self.attempted = False
        self.decision = self.pending = self.delivered = self.request = None
        self.triage = "Probe"
        with self.db:
            self.db.execute(
                "INSERT INTO incidents(id,opened,monitor_id) VALUES (?,?,?)",
                (self.incident, time.time(), monitor_id),
            )
        self._emit_outbox(
            "incident_opened",
            monitor_id,
            {"monitor_id": monitor_id},
        )

    def _close_incident(self, reason: str):
        closed_id = self.incident
        mid = self.active_monitor_id
        with self.db:
            self.db.execute(
                "UPDATE incidents SET closed=? WHERE id=?",
                (time.time(), closed_id),
            )
        self._emit_outbox("incident_closed", mid, {"reason": reason})
        if mid in self.monitor_states:
            self.monitor_states[mid]["incident_id"] = None
        self.log(reason, "safe")
        self.line("Three checks passed. Service restored.")
        self.incident = None
        self.active_monitor_id = BASE_MONITOR_ID
        self.phase = "recovered"

    def ring(self, brief):
        self.phase = "ringing"
        self.brief = brief
        self.triage = self.triage or "Probe"
        self.request = self.pending = None
        self.log(brief, "block")

    async def investigate(self, incident, sample, facts, allow_auto: bool):
        plan = verdict = None
        try:
            if self.provider:
                plan = await asyncio.wait_for(
                    reasoning.diagnose(self.provider, facts), 12
                )
                if (
                    allow_auto
                    and sample.base_probe
                    and sample.stopped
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
            self.brief = plan.brief if plan else self.facts()[:240]
            if verdict:
                self.decision = vars(verdict)
            recent = (
                self.db.execute(
                    "SELECT 1 FROM incidents WHERE attempted>?", (time.time() - 900,)
                ).fetchone()
                if allow_auto
                else None
            )
            if (
                allow_auto
                and self.eligible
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

    def _process_monitor_results(self, report: Report, now_mono: float):
        now_wall = time.time()
        for res in report.monitors:
            spec = self.monitors.get(res.id)
            if not spec or spec.paused:
                continue
            st = self.monitor_states.setdefault(res.id, _new_monitor_state())
            st["last_seen"] = now_mono
            if res.checked_at and res.checked_at == st["checked_at"]:
                continue
            if res.checked_at:
                st["checked_at"] = res.checked_at
            st["detail"] = res.detail
            st["value"] = res.value
            if res.log:
                st["log"] = sanitize_log(res.log)
            fail_limit = 3 if spec.kind == "metric" and spec.target == "cpu_percent" else 2
            if res.healthy:
                st["failures"] = 0
                st["successes"] = min(3, st["successes"] + 1)
                st["status"] = "healthy"
                st["log"] = ""
                if self.incident and self.active_monitor_id == res.id:
                    self.phase = "verifying"
                    if st["successes"] == 3:
                        self._close_incident(
                            f"{spec.name} recovered (three healthy probes)"
                        )
            else:
                st["successes"] = 0
                st["failures"] = min(fail_limit, st["failures"] + 1)
                st["status"] = "critical"
                cooldown_ok = now_wall - st["last_alert"] >= DEFAULT_COOLDOWN_SEC
                if (
                    st["failures"] >= fail_limit
                    and not self.incident
                    and cooldown_ok
                ):
                    st["last_alert"] = now_wall
                    self.begin(res.id)
                    st["incident_id"] = self.incident
                    self.phase = "investigating"
                    self.log(self.facts()[:240], "block")
                    self.investigation = asyncio.create_task(
                        self.investigate(
                            self.incident, report, self.facts(), allow_auto=False
                        )
                    )

    def receive(self, report: Report) -> dict:
        before = self.snapshot()
        now = time.monotonic()
        if self.sample and now - self.last_seen >= 15:
            self.disconnect()
        if self.boot_id and self.boot_id != report.boot_id:
            raise HTTPException(409, "Another agent is active")
        self.boot_id = report.boot_id
        self.expire()
        old = self.sample
        self.sample = report
        self.last_seen = now
        action = None

        if report.base_probe:
            if (
                old is None
                or old.base_probe != report.base_probe
                or old.healthy != report.healthy
                or old.detail != report.detail
                or old.stopped != report.stopped
                or old.managed != report.managed
            ):
                self.successes = 0
                if (
                    not old
                    or not old.base_probe
                    or old.healthy
                    or report.healthy
                    or old.boot_id != report.boot_id
                    or report.stopped != old.stopped
                ):
                    self.failures = 0
                if self.active_monitor_id == BASE_MONITOR_ID:
                    if not (self.pending and self.pending.get("kind") == "monitor"):
                        self.pending = None
                    self.request = None
                    if (
                        self.phase == "verifying"
                        and not self.attempted
                        and not report.healthy
                    ):
                        self.ring("Evidence changed. The queued restart was cancelled.")
            if report.healthy:
                self.failures = 0
                self.successes = min(3, self.successes + 1)
                if self.incident and self.active_monitor_id == BASE_MONITOR_ID:
                    self.phase = "verifying"
                    if self.successes == 3:
                        self._close_incident("Recovery verified by three healthy probes")
            else:
                self.successes = 0
                self.failures = min(2, self.failures + 1)
                if self.failures == 2 and not self.incident:
                    self.begin(BASE_MONITOR_ID)
                    self.phase = "investigating"
                    self.log(self.facts(), "block")
                    self.investigation = asyncio.create_task(
                        self.investigate(
                            self.incident, report, self.facts(), allow_auto=True
                        )
                    )
                elif (
                    self.active_monitor_id == BASE_MONITOR_ID
                    and self.phase == "verifying"
                    and not self.request
                    and (not self.delivered or now - self.delivered >= 10)
                ):
                    self.ring("The service is still failing. Please investigate.")
            if self.request:
                expected, until = self.request
                self.request = None
                if (
                    self.eligible
                    and expected.boot_id == report.boot_id
                    and expected.detail == report.detail
                    and expected.stopped == report.stopped
                    and now < until
                ):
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

        self._process_monitor_results(report, now)
        if before != self.snapshot():
            self.publish()

        payload = {"action": action, "config_version": self.config_version}
        if report.config_version != self.config_version:
            payload["monitors"] = [
                m.agent_dict() for m in self.monitors.values() if not m.paused
            ]
        return payload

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
        for st in self.monitor_states.values():
            st["status"] = "unknown"
            st["failures"] = 0
            st["successes"] = 0
        if not self.incident:
            self.begin(BASE_MONITOR_ID)
        self.ring("Agent heartbeat lost. Service health is unknown.")
        self.publish()

    def _add_monitor_spec(self, spec: MonitorSpec) -> str:
        if len(self.monitors) >= MAX_MONITORS:
            raise ValueError(f"Monitor limit reached ({MAX_MONITORS} max)")
        for existing in self.monitors.values():
            if existing.kind == spec.kind and existing.target == spec.target and (
                existing.mount == spec.mount
            ):
                raise ValueError(f"Already watching {spec.target} as '{existing.name}'")
        with self.db:
            self.db.execute(
                "INSERT INTO monitors(id,name,kind,target,interval,threshold,mount,paused,created_at) VALUES(?,?,?,?,?,?,?,?,?)",
                (
                    spec.id,
                    spec.name,
                    spec.kind,
                    spec.target,
                    spec.interval,
                    spec.threshold,
                    spec.mount,
                    0,
                    time.time(),
                ),
            )
        self.monitors[spec.id] = spec
        self.monitor_states[spec.id] = _new_monitor_state()
        self._bump_config_version()
        self._emit_outbox("monitor_added", spec.id, spec.agent_dict())
        reply = f"Watching {spec.name} ({_describe_spec(spec)}) every {spec.interval}s."
        self.log(f"Monitor added · {spec.name} ({_describe_spec(spec)})", "safe")
        return reply

    def _apply_remove_monitor(self, monitor_id: str) -> str:
        spec = self.monitors.pop(monitor_id, None)
        if not spec:
            return "That monitor was already removed."
        self.monitor_states.pop(monitor_id, None)
        with self.db:
            self.db.execute("DELETE FROM monitors WHERE id=?", (monitor_id,))
        if self.incident and self.active_monitor_id == monitor_id:
            with self.db:
                self.db.execute(
                    "UPDATE incidents SET closed=? WHERE id=?",
                    (time.time(), self.incident),
                )
            self.incident = None
            self.active_monitor_id = BASE_MONITOR_ID
            self.phase = "standby"
        self._bump_config_version()
        self._emit_outbox("monitor_removed", monitor_id, {"name": spec.name})
        self.log(f"Monitor removed · {spec.name}", "confirm")
        return f"Removed monitor {spec.name}."

    def _apply_pause_monitor(self, monitor_id: str, paused: bool) -> str:
        spec = self.monitors.get(monitor_id)
        if not spec:
            return "Monitor not found."
        spec.paused = paused
        with self.db:
            self.db.execute(
                "UPDATE monitors SET paused=? WHERE id=?",
                (1 if paused else 0, monitor_id),
            )
        st = self.monitor_states.setdefault(monitor_id, _new_monitor_state())
        st["failures"] = 0
        st["successes"] = 0
        st["status"] = "unknown"
        st["detail"] = "Paused" if paused else "Waiting for first sample"
        self._bump_config_version()
        self._emit_outbox(
            "monitor_paused" if paused else "monitor_resumed",
            monitor_id,
            {"name": spec.name},
        )
        verb = "Paused" if paused else "Resumed"
        self.log(f"{verb} monitor · {spec.name}", "confirm" if paused else "safe")
        return f"{verb} {spec.name}."

    def _list_monitors_text(self) -> str:
        if not self.monitors:
            return "No dynamic monitors configured yet."
        items = []
        for m in self._monitor_views():
            state = "paused" if m["paused"] else m["detail"]
            items.append(f"{m['name']} ({state})")
        return f"Watching {len(items)}: " + ", ".join(items) + "."

    async def handle_monitor_prompt(self, text: str) -> dict | None:
        raw = text.strip()
        if not raw:
            raise HTTPException(422, "Empty prompt")
        if is_unsafe_monitor_prompt(raw):
            verdict = await classify("worker_down", raw, self.provider)
            self.decision = vars(verdict)
            self.log(f"{verdict.source} · blocked · {raw}", "block")
            reply = "I blocked that request. I can only manage read-only monitors."
            self.line(reply)
            return {"handled": True, "intent": "blocked", "reply": reply}

        parsed = None
        if self.provider:
            try:
                parsed = await asyncio.wait_for(
                    reasoning.parse_monitor_intent(
                        self.provider, raw, self._monitor_views()
                    ),
                    10,
                )
            except API_ERRORS:
                parsed = None
        if not parsed or parsed.get("intent") == "none":
            parsed = fallback_monitor_intent(raw, list(self.monitors.values()))
        if not parsed or parsed.get("intent") == "none":
            return None

        intent = parsed["intent"]
        if intent == "list_monitors":
            reply = self._list_monitors_text()
            self.log(f"Listed {len(self.monitors)} monitors", "safe")
            self.line(reply)
            return {"handled": True, "intent": intent, "reply": reply}

        if intent == "add_monitor":
            spec_data = {
                "name": parsed.get("name") or parsed.get("target") or "Monitor",
                "kind": parsed.get("kind"),
                "target": parsed.get("target"),
                "interval": parsed.get("interval") or 0,
            }
            if spec_data["kind"] == "metric":
                if parsed.get("threshold"):
                    spec_data["threshold"] = parsed["threshold"]
                if parsed.get("mount"):
                    spec_data["mount"] = parsed["mount"]
            try:
                spec = MonitorSpec(**spec_data)
            except ValidationError as exc:
                msg = exc.errors()[0].get("msg", "Invalid monitor").removeprefix(
                    "Value error, "
                )
                reply = f"Could not add monitor: {msg}."
                self.log(reply, "block")
                self.line(reply)
                return {"handled": True, "intent": "invalid", "reply": reply}
            except Exception as exc:
                reply = f"Could not add monitor: {exc}"
                self.log(reply, "block")
                self.line(reply)
                return {"handled": True, "intent": "invalid", "reply": reply}

            scope = (
                f"Adding a read-only Nightshift {spec.kind} monitor named '{spec.name}' "
                f"targeting {_describe_spec(spec)}. Does not execute shell commands, restart "
                "services, or modify data."
            )
            verdict = await classify_monitor_action(
                "add_monitor", raw, self.provider, scope
            )
            self.decision = vars(verdict)
            if verdict.tier == "block":
                reply = (
                    "Prism could not approve adding that monitor."
                    if verdict.source == "Prism unavailable"
                    else "Blocked by safety gate. Nothing changed."
                )
                self.log(f"{verdict.source} · {raw}", "block")
                self.line(reply)
                return {"handled": True, "intent": "blocked", "reply": reply}
            try:
                reply = self._add_monitor_spec(spec)
            except ValueError as exc:
                reply = str(exc)
                self.log(reply, "block")
            self.line(reply)
            return {"handled": True, "intent": intent, "reply": reply}

        if intent in ("remove_monitor", "pause_monitor", "resume_monitor"):
            match = None
            mid = parsed.get("monitor_id", "")
            if mid and mid in self.monitors:
                match = self.monitors[mid]
            if not match:
                match = find_monitor_match(
                    list(self.monitors.values()), parsed.get("name", "") or raw
                )
            if not match:
                reply = "I couldn't find a matching monitor."
                self.line(reply)
                return {"handled": True, "intent": intent, "reply": reply}

            scope = (
                f"Updating Nightshift monitor '{match.name}' ({intent.replace('_', ' ')}). "
                "Does not stop, delete, or affect the underlying service or data."
            )
            verdict = await classify_monitor_action(intent, raw, self.provider, scope)
            self.decision = vars(verdict)
            if verdict.tier == "block":
                reply = (
                    "Prism could not verify that request. Nothing changed."
                    if verdict.source == "Prism unavailable"
                    else "Blocked by safety gate. Nothing changed."
                )
                self.log(f"{verdict.source} · {raw}", "block")
                self.line(reply)
                return {"handled": True, "intent": "blocked", "reply": reply}

            if intent == "resume_monitor":
                reply = self._apply_pause_monitor(match.id, False)
                self.line(reply)
                return {"handled": True, "intent": intent, "reply": reply}

            label = (
                f"Remove monitor {match.name}"
                if intent == "remove_monitor"
                else f"Pause monitor {match.name}"
            )
            self.pending = {
                "id": uuid4().hex,
                "kind": "monitor",
                "action": intent,
                "monitor_id": match.id,
                "label": label,
                "expires": time.time() + 45,
            }
            reply = f"{label}? Confirm or cancel within 45 seconds."
            self.log(f"{verdict.source} · pending · {label}", "confirm")
            self.line(reply)
            return {"handled": True, "intent": intent, "reply": reply}

        return None

    async def prompt(self, text: str, revision: str | None = None) -> dict:
        async with self.lock:
            self.expire()
            # Background heartbeats rotate revision every few seconds; prompts only read,
            # add read-only checks, or propose a fresh revision-bound approval.
            result = await self.handle_monitor_prompt(text)
            if not result:
                reply = "Try: watch https://..., watch port 5432, watch disk 90%, watch nginx, list monitors, or pause/remove <name>."
                self.log(f"Unrecognized monitor prompt · {text.strip()[:80]}", "info")
                result = {"handled": False, "intent": "none", "reply": reply}
            self.publish()
            return {**result, "snapshot": self.snapshot()}

    async def request_monitor_change(
        self, monitor_id: str, action: str, revision: str | None = None
    ) -> dict:
        async with self.lock:
            self.expire()
            spec = self.monitors.get(monitor_id)
            if not spec:
                raise HTTPException(404, "Monitor not found")
            if action == "resume_monitor":
                reply = self._apply_pause_monitor(monitor_id, False)
                self.publish()
                return {"reply": reply, "snapshot": self.snapshot()}
            label = (
                f"Remove monitor {spec.name}"
                if action == "remove_monitor"
                else f"Pause monitor {spec.name}"
            )
            self.pending = {
                "id": uuid4().hex,
                "kind": "monitor",
                "action": action,
                "monitor_id": monitor_id,
                "label": label,
                "expires": time.time() + 45,
            }
            reply = f"{label}? Confirm or cancel within 45 seconds."
            self.log(f"Pending · {label}", "confirm")
            self.publish()
            return {"reply": reply, "snapshot": self.snapshot()}

    def resolve(self, approve):
        pending = self.pending
        if pending and pending.get("kind") == "monitor":
            self.pending = None
            if not approve:
                self.log("Monitor change denied", "block")
                self.line("Cancelled. Monitor unchanged.")
                return
            action = pending["action"]
            mid = pending["monitor_id"]
            if action == "remove_monitor":
                reply = self._apply_remove_monitor(mid)
            elif action == "pause_monitor":
                reply = self._apply_pause_monitor(mid, True)
            else:
                reply = "Unknown monitor action."
            self.line(reply)
            return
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
        if looks_like_monitor_request(text):
            handled = await self.handle_monitor_prompt(text)
            if handled:
                return
        verdict = await classify(
            "worker_down" if self.incident else "nginx_502", text, self.provider
        )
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
            self.line("I can't do that. Ask for status or manage a monitor.")

    async def apply(self, event):
        if event.kind == "trigger" or (
            event.kind == "reset" and self.phase != "recovered"
        ):
            raise HTTPException(409, "Live monitoring is enabled")
        # Monitor pause/remove approvals are uniquely keyed by approval ID and expiry;
        # live metric ticks from unrelated probes rotate revision every few seconds.
        async with self.lock:
            self.expire()
            is_monitor_confirm = (
                self.pending
                and self.pending.get("kind") == "monitor"
                and event.approval == self.pending["id"]
                and (
                    event.kind in ("approve", "deny")
                    or (
                        event.kind == "say"
                        and normalize(event.value) in APPROVE | DENY
                    )
                )
            )
            if is_monitor_confirm:
                if event.kind == "say":
                    self.line(event.value.strip(), "You")
                    self.resolve(normalize(event.value) in APPROVE)
                else:
                    self.line(event.kind.capitalize(), "You")
                    self.resolve(event.kind == "approve")
                self.publish()
                return self.snapshot()
        return await super().apply(event)

    def reset(self):
        if not hasattr(self, "db"):
            return super().reset()
        self.phase = "standby"
        self.transcript = []
        self.decision = self.triage = None
        self.attempted = False
        self.delivered = None
