"""Fleet telemetry with dynamic checks and repairs bound to the primary host.

Action delivery only occurs on a fresh probe. Monitor specs are validated strictly
and never carry shell commands.
"""

import asyncio
import base64
import json
import logging
import math
import os
import re
import secrets
import sqlite3
import time
from collections import OrderedDict, deque
from copy import copy
from dataclasses import dataclass
from functools import wraps
from hashlib import sha256
from pathlib import Path
from typing import Literal
from uuid import uuid4

from fastapi import HTTPException
from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    ValidationError,
    field_validator,
    model_validator,
)
from starlette.requests import HTTPConnection
from starlette.responses import PlainTextResponse

from . import reasoning
from .monitors import (
    MAX_AUDIT_ROWS,
    MAX_MONITORS,
    HostSummary,
    MonitorRequest,
    MonitorResult,
    MonitorSpec,
    fallback_monitor_intent,
    find_monitor_match,
    is_monitor_question,
    is_unsafe_monitor_prompt,
    looks_like_monitor_request,
    redact_fields,
    redact_secrets,
    sanitize_host_id,
    sanitize_log,
)
from .prism_gate import (
    APPROVE,
    DENY,
    Decision,
    classify,
    classify_monitor_action,
    normalize,
)
from .room import API_ERRORS, Room, classify_with_timeout, report_failure
from .speech import concise, fleet_summary

logger = logging.getLogger(__name__)

BASE_MONITOR_ID = "worker"
DEFAULT_COOLDOWN_SEC = 600
HEARTBEAT_TIMEOUT = 15
BRIEFING_LANGUAGES = {
    "english": "en-IN",
    "hinglish": "hinglish",
    "hindi": "hi-IN",
    "marathi": "mr-IN",
    "tamil": "ta-IN",
}


@dataclass(frozen=True)
class Settings:
    token: str
    password: str
    policy: str = "assisted"
    database: str = ":memory:"
    orchestrator_token: str = ""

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
        if self.orchestrator_token and (
            self.orchestrator_token in {self.token, self.password}
            or len(self.orchestrator_token.strip()) < 16
            or not self.orchestrator_token.isascii()
            or self.orchestrator_token.strip() != self.orchestrator_token
        ):
            raise ValueError(
                "NIGHTSHIFT_ORCHESTRATOR_TOKEN must be distinct (16+ ASCII characters)"
            )

    @classmethod
    def from_env(cls):
        return cls(
            os.getenv("NIGHTSHIFT_AGENT_TOKEN", ""),
            os.getenv("NIGHTSHIFT_OPERATOR_PASSWORD", ""),
            os.getenv("NIGHTSHIFT_POLICY", "assisted"),
            os.getenv("NIGHTSHIFT_DB", "nightshift.sqlite3"),
            os.getenv("NIGHTSHIFT_ORCHESTRATOR_TOKEN", ""),
        )


SESSION_COOKIE = "nightshift_session"
SESSION_TTL = 604800
DEMO_SESSION_TTL = 3600
OPERATOR = "nightshift"


class LoginRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    username: str = Field(max_length=128)
    password: str = Field(max_length=4096)


class AuthFailures:
    """Share the per-client failure budget across login, HTTP and WS."""

    def __init__(self):
        self.failures = OrderedDict()

    def throttled(self, scope, *, record_failure=False):
        ip = (scope.get("client") or ("unknown",))[0]
        now = time.monotonic()
        attempts = self.failures.setdefault(ip, deque(maxlen=20))
        self.failures.move_to_end(ip)
        if len(self.failures) > 4096:
            self.failures.popitem(last=False)
        while attempts and now - attempts[0] >= 60:
            attempts.popleft()
        if len(attempts) >= 20:
            return True
        if record_failure:
            attempts.append(now)
            logger.warning('{"event":"auth_failure","attempt":%d}', len(attempts))
        return False


def public_shell(path):
    if path in {
        "/healthz",
        "/readyz",
        "/",
        "/index.html",
        "/frames.js",
        "/favicon.ico",
        "/favicon.svg",
    }:
        return True
    # ASGI path is already URL-decoded. Only admit unambiguous asset segments.
    return path.startswith("/assets/") and all(
        re.fullmatch(r"[a-zA-Z0-9_@-][a-zA-Z0-9_@.-]*", segment) and ".." not in segment
        for segment in path.split("/")[2:]
    )


class Access:
    """Keep agent, orchestrator, and operator permissions separate, including WebSockets."""

    def __init__(self, app, room, failures):
        self.app = app
        self.room = room
        self.failures = failures
        settings = room.settings
        self.agent = f"Bearer {settings.token}".encode()
        self.orchestrator = (
            f"Bearer {settings.orchestrator_token}".encode()
            if settings.orchestrator_token
            else None
        )
        self.operator = b"Basic " + base64.b64encode(
            f"{OPERATOR}:{settings.password}".encode()
        )

    async def __call__(self, scope, receive, send):
        if scope["type"] not in {"http", "websocket"}:
            return await self.app(scope, receive, send)
        path = scope["path"]
        method = scope.get("method")
        if scope["type"] == "http" and (
            (method in {"GET", "HEAD"} and public_shell(path))
            or (
                method == "POST"
                and path in {"/api/auth/login", "/api/auth/logout", "/api/auth/demo"}
            )
        ):
            return await self.app(scope, receive, send)

        connection = HTTPConnection(scope)
        authorization = connection.headers.get("authorization", "").encode()
        agent = path == "/api/agent/report"
        orchestrator = path.startswith("/api/orchestrator/")
        if agent or orchestrator:
            expected = self.agent if agent else self.orchestrator
            if not expected:
                return await PlainTextResponse("Orchestrator disabled", 404)(
                    scope, receive, send
                )
            authenticated = secrets.compare_digest(authorization, expected)
        else:
            token = connection.cookies.get(SESSION_COOKIE)
            role = self.room.session_role(token)
            via_cookie = role is not None
            basic_ok = (
                bool(authorization)
                and not self.failures.throttled(scope)
                and secrets.compare_digest(authorization, self.operator)
            )
            if basic_ok:
                role = "operator"
            authenticated = via_cookie or basic_ok
            connection.state.role = role
            if method == "GET" and path == "/api/auth/session":
                if authorization and not authenticated:
                    self.failures.throttled(scope, record_failure=True)
                connection.state.authenticated = authenticated
                connection.state.via_cookie = via_cookie
                return await self.app(scope, receive, send)
            if via_cookie and scope["type"] == "websocket":
                connection.state.session_token = token

        if not authenticated:
            throttled = self.failures.throttled(scope, record_failure=True)
            if scope["type"] == "websocket":
                return await send({"type": "websocket.close", "code": 1008})
            if throttled:
                return await PlainTextResponse(
                    "Too many attempts", 429, headers={"Retry-After": "30"}
                )(scope, receive, send)
            return await PlainTextResponse(
                "Unauthorized",
                401,
                headers={"WWW-Authenticate": "Bearer"} if agent or orchestrator else {},
            )(scope, receive, send)
        if not (agent or orchestrator) and role == "demo":
            allowed_ws = scope["type"] == "websocket" and path == "/api/live"
            allowed_read = (
                scope["type"] == "http"
                and method in {"GET", "HEAD"}
                and (
                    path
                    in {
                        "/api/auth/session",
                        "/api/state",
                        "/api/monitors",
                        "/api/export/postmortem",
                    }
                    or path.startswith("/api/speech/")
                )
            )
            allowed_post = (
                scope["type"] == "http"
                and method == "POST"
                and path
                in {
                    "/api/auth/logout",
                    "/api/briefing",
                    "/api/monitors/prompt",
                    "/api/transcribe",
                }
            )
            if not (allowed_ws or allowed_read or allowed_post or public_shell(path)):
                if scope["type"] == "websocket":
                    return await send({"type": "websocket.close", "code": 4403})
                return await PlainTextResponse(
                    '{"detail":"Demo accounts are read-only."}',
                    403,
                    media_type="application/json",
                )(scope, receive, send)
        await self.app(scope, receive, send)


class Report(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    host_id: str = "default"
    _sanitize_host_id = field_validator("host_id")(sanitize_host_id)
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
    host: HostSummary | None = None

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


class BriefingRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    lang: Literal["en-IN", "hinglish", "hi-IN", "mr-IN", "ta-IN"] = "en-IN"


class InvestigationRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    event_id: str = Field(min_length=1, max_length=96)
    incident_id: str = Field(min_length=1, max_length=64)
    brief: str = Field(min_length=1, max_length=300)
    action: Literal["restart_worker", "escalate"]
    confidence: float = Field(ge=0, le=1)
    source: str = Field(min_length=1, max_length=64)


class RevisionRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    revision: str | None = None
    duration_sec: int = Field(default=0, ge=0, le=86400)


class ReminderRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    event_id: str = Field(min_length=1, max_length=96)
    incident_id: str = Field(min_length=1, max_length=64)
    message: str = Field(default="", max_length=240)


class UnpauseRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    event_id: str = Field(min_length=1, max_length=96)
    monitor_id: str = Field(min_length=1, max_length=32)
    expected_unpause_at: int | None = None
    pause_gen: int | None = None


class DurableTaskView(BaseModel):
    model_config = ConfigDict(extra="forbid")
    id: str = Field(min_length=1, max_length=40)
    kind: str = Field(min_length=1, max_length=64)
    label: str = Field(min_length=1, max_length=120)
    status: str = Field(min_length=1, max_length=32)
    wake_at: int | None = None
    target_id: str | None = Field(default=None, max_length=64)


class DurableGraphRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    tasks: list[DurableTaskView] = Field(default_factory=list, max_length=40)
    updated_at: int | None = None


def _new_monitor_state():
    return {
        "status": "unknown",
        "detail": "Waiting for first sample",
        "value": None,
        "failures": 0,
        "successes": 0,
        "last_seen": None,
        "last_alert": None,
        "suppressed": None,
        "checked_at": None,
        "error_indicator": "",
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


def _error_indicator(detail: str, log: str) -> str:
    """Only return fixed categories or a validated status code, never journal text."""
    if re.fullmatch(r"HTTP [45]\d\d", detail, re.ASCII):
        return detail
    evidence = (detail + " " + sanitize_log(log)).lower()
    for category in (
        "out of memory",
        "permission denied",
        "connection refused",
        "timed out",
        "timeout",
        "port closed",
        "unreachable",
        "inactive",
        "failed",
        "error",
    ):
        if category in evidence:
            return category
    return "probe failure"


def _add_scope(spec: MonitorSpec) -> str:
    return (
        f"Adding a read-only Nightshift {spec.kind} monitor named '{spec.name}' "
        f"targeting {_describe_spec(spec)}. Does not execute shell commands, restart "
        "services, or modify data."
    )


def atomic(method):
    """Stage a synchronous transition. Nested helpers join the same transaction.

    Reports, specs, audit and transcript lines are replaced, never edited in
    place. Only the mutable host and per-check counters need individual copies.
    No listeners or investigation tasks are started until SQLite commits.
    """

    @wraps(method)
    def transition(self, *args, **kwargs):
        if self._staged:
            return method(self, *args, **kwargs)
        draft = copy(self)
        draft._staged = True
        draft.listeners = set()
        draft.monitors = self.monitors.copy()
        draft.resume_config_version = self.resume_config_version.copy()
        draft.pauses = self.pauses.copy()
        draft.hosts = {k: v.copy() for k, v in self.hosts.items()}
        draft.monitor_states = {k: v.copy() for k, v in self.monitor_states.items()}
        try:
            with self.db:
                result = method(draft, *args, **kwargs)
                for key in ("transcript", "latest_briefing"):
                    value = getattr(draft, key)
                    if value is not getattr(self, key):
                        draft._save_meta(key, json.dumps(value, ensure_ascii=False))
        except sqlite3.Error as exc:
            logger.error(
                '{"event":"database_error","operation":"%s","error":"%s"}',
                method.__name__,
                type(exc).__name__,
            )
            raise
        changed = self.snapshot_seq != draft.snapshot_seq
        draft._staged = False
        draft.listeners = self.listeners
        self.__dict__.update(draft.__dict__)
        if (
            self.investigation
            and not self.investigation.done()
            and (self._investigate_args or self.phase != "investigating")
            and self.investigation is not asyncio.current_task()
        ):
            self.investigation.cancel()
        if self._investigate_args:
            args, self._investigate_args = self._investigate_args, None
            self.investigation = asyncio.create_task(self.investigate(*args))
        if changed:
            for listener in self.listeners:
                listener.set()
        return result

    return transition


def open_database(database):
    path = None if str(database) == ":memory:" else Path(database)
    if path:
        os.umask(0o077)
        path.parent.mkdir(parents=True, exist_ok=True)
        for suffix in ("", "-wal", "-shm"):
            file = Path(str(path) + suffix)
            if file.exists():
                file.chmod(0o600)
    db = sqlite3.connect(database, check_same_thread=False)
    db.executescript("""
        PRAGMA busy_timeout=5000;
        PRAGMA journal_mode=WAL;
        PRAGMA synchronous=FULL;
        PRAGMA foreign_keys=ON;
    """)
    return db


class MonitorRoom(Room):
    _staged = False
    _investigate_args = None
    _pending_error = None

    def __init__(self, provider, settings):
        super().__init__(provider)
        self.settings = settings
        self.watch_ready = True
        self.watch_failures = 0
        self.last_resolved = None
        self.cooldown_sec = max(
            0, int(os.getenv("NIGHTSHIFT_ALERT_COOLDOWN_SEC", DEFAULT_COOLDOWN_SEC))
        )
        self.db = open_database(settings.database)
        self.db.executescript("""
          CREATE TABLE IF NOT EXISTS sessions(
            token_hash TEXT PRIMARY KEY,
            pw_tag TEXT NOT NULL,
            created_at REAL NOT NULL,
            expires_at REAL NOT NULL,
            role TEXT NOT NULL DEFAULT 'operator'
          );
          CREATE TABLE IF NOT EXISTS incidents(
            id TEXT PRIMARY KEY,
            opened REAL,
            closed REAL,
            attempted REAL,
            monitor_id TEXT,
            host_id TEXT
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
          CREATE TABLE IF NOT EXISTS sidecar_actions(
            event_id TEXT PRIMARY KEY,
            kind TEXT NOT NULL,
            applied_at REAL NOT NULL
          );
          CREATE TABLE IF NOT EXISTS investigations(
            incident_id TEXT PRIMARY KEY REFERENCES incidents(id) ON DELETE CASCADE,
            data TEXT NOT NULL
          );
          CREATE INDEX IF NOT EXISTS incidents_closed ON incidents(closed);
          CREATE INDEX IF NOT EXISTS outbox_seq ON outbox(seq);
          CREATE INDEX IF NOT EXISTS events_incident ON events(incident);
        """)
        with self.db:
            self.db.execute("BEGIN IMMEDIATE")
            cols = {row[1] for row in self.db.execute("PRAGMA table_info(incidents)")}
            for column in ("monitor_id", "host_id", "kind"):
                if column not in cols:
                    self.db.execute(f"ALTER TABLE incidents ADD COLUMN {column} TEXT")
            cols = {row[1] for row in self.db.execute("PRAGMA table_info(monitors)")}
            if "pause_gen" not in cols:
                self.db.execute(
                    "ALTER TABLE monitors ADD COLUMN pause_gen INTEGER NOT NULL DEFAULT 0"
                )
            if "resume_config_version" not in cols:
                self.db.execute(
                    "ALTER TABLE monitors ADD COLUMN resume_config_version INTEGER NOT NULL DEFAULT 0"
                )
            if "unpause_at" not in cols:
                self.db.execute("ALTER TABLE monitors ADD COLUMN unpause_at INTEGER")
                # Before the migration the only durable snooze deadline was
                # the last monitor_paused event. Manual pauses have no deadline.
                for mid, payload in self.db.execute("""
                    SELECT id, (SELECT payload FROM outbox WHERE monitor_id=monitors.id
                                AND event_type='monitor_paused' ORDER BY seq DESC LIMIT 1)
                    FROM monitors WHERE paused=1
                """).fetchall():
                    deadline = (
                        json.loads(payload).get("unpause_at") if payload else None
                    )
                    self.db.execute(
                        "UPDATE monitors SET pause_gen=1, unpause_at=? WHERE id=?",
                        (deadline if type(deadline) is int else None, mid),
                    )

        self.audit = [
            {"at": t, "message": redact_secrets(m), "tier": k}
            for t, m, k in self.db.execute(
                "SELECT at,message,tier FROM events ORDER BY rowid DESC LIMIT 40"
            )
        ]
        meta = dict(self.db.execute("SELECT key, value FROM meta"))
        self.config_version = int(meta.get("config_version", 1))
        self.transcript = redact_fields(json.loads(meta.get("transcript", "[]"))[-24:])
        self.latest_briefing = redact_fields(
            json.loads(meta.get("latest_briefing", "null"))
        )
        self.monitors: dict[str, MonitorSpec] = {}
        self.resume_config_version: dict[str, int] = {}
        self.pauses: dict[str, tuple[int, int | None]] = {}
        self.monitor_states: dict[tuple[str, str], dict] = {}
        for row in self.db.execute(
            "SELECT id,name,kind,target,interval,threshold,mount,paused,pause_gen,"
            "unpause_at,resume_config_version FROM monitors ORDER BY created_at ASC"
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
            self.pauses[spec.id] = (row[8], row[9])
            self.resume_config_version[spec.id] = row[10]

        previous = self.db.execute(
            "SELECT id, attempted, monitor_id, host_id, kind FROM incidents WHERE closed IS NULL ORDER BY opened DESC LIMIT 1"
        ).fetchone()
        self.incident = previous[0] if previous else None
        self.attempted = bool(previous and previous[1] is not None)
        self.active_monitor_id = (
            (previous[2] or BASE_MONITOR_ID) if previous else BASE_MONITOR_ID
        )
        self.incident_host_id = (previous[3] or "default") if previous else None
        self.incident_kind = (
            (
                previous[4]
                or (
                    "worker" if self.active_monitor_id == BASE_MONITOR_ID else "monitor"
                )
            )
            if previous
            else None
        )
        self.hosts: dict[str, dict] = {}
        self.primary_host_id = meta.get("primary_host_id", self.incident_host_id)
        with self.db:
            if self.primary_host_id and "primary_host_id" not in meta:
                self._save_meta("primary_host_id", self.primary_host_id)
            if "config_version" not in meta:
                self._save_meta("config_version", str(self.config_version))
        self.next_prune = 0
        self.boot_id = None
        self.sample = None
        self.last_seen = None
        self.failures = self.successes = 0
        self.request = None
        self.delivered = None
        self.investigation = None
        saved = self.db.execute(
            "SELECT data FROM investigations WHERE incident_id=?", (self.incident,)
        ).fetchone()
        self.detective = redact_fields(json.loads(saved[0])) if saved else None
        self.reminder = None
        self.reminder_count = 0
        self.durable_tasks: list[dict] = []
        self.durable_seen = 0.0
        self.host_summary: dict | None = None
        self._last_revision_key = None
        if previous:
            if self.active_monitor_id in self.monitors:
                state = _new_monitor_state()
                # Bound the wait for first evidence even if the agent never reconnects.
                state["last_seen"] = time.monotonic()
                self.monitor_states[(self.incident_host_id, self.active_monitor_id)] = (
                    state
                )
            self.ring(
                "Controller restarted during an incident. Waiting for fresh evidence."
            )
        self._last_revision_key = self._revision_key()

    async def close(self):
        if self.investigation:
            self.investigation.cancel()
            await asyncio.gather(self.investigation, return_exceptions=True)
        self.db.close()

    def _ensure_session_role_column(self):
        cols = {row[1] for row in self.db.execute("PRAGMA table_info(sessions)")}
        if "role" not in cols:
            with self.db:
                self.db.execute(
                    "ALTER TABLE sessions ADD COLUMN role TEXT NOT NULL DEFAULT 'operator'"
                )

    def create_session(self, role="operator"):
        if role not in {"operator", "demo"}:
            raise ValueError("Invalid session role")
        self._ensure_session_role_column()
        token = secrets.token_urlsafe(32)
        now = time.time()
        ttl = DEMO_SESSION_TTL if role == "demo" else SESSION_TTL
        with self.db:
            self.db.execute(
                "INSERT INTO sessions(token_hash, pw_tag, created_at, expires_at, role) VALUES(?,?,?,?,?)",
                (
                    sha256(token.encode()).hexdigest(),
                    sha256(self.settings.password.encode()).hexdigest(),
                    now,
                    now + ttl,
                    role,
                ),
            )
        return token

    def session_role(self, token):
        if not token or not re.fullmatch(r"[A-Za-z0-9_-]{43}", token):
            return None
        self._ensure_session_role_column()
        row = self.db.execute(
            "SELECT pw_tag, expires_at, role FROM sessions WHERE token_hash=?",
            (sha256(token.encode()).hexdigest(),),
        ).fetchone()
        if not row:
            return None
        if (
            row[1] <= time.time()
            or row[0] != sha256(self.settings.password.encode()).hexdigest()
        ):
            self.revoke_session(token)
            return None
        return row[2] if row[2] in {"operator", "demo"} else "operator"

    def valid_session(self, token):
        return self.session_role(token) is not None

    def revoke_session(self, token):
        with self.db:
            self.db.execute(
                "DELETE FROM sessions WHERE token_hash=?",
                (sha256(token.encode()).hexdigest(),),
            )

    def _save_meta(self, key, value):
        self.db.execute("INSERT OR REPLACE INTO meta VALUES(?,?)", (key, value))

    def _revision_key(self):
        # Only changes that could invalidate an operator action advance revision.
        # Every publication (including passive telemetry) still advances snapshot_seq.
        active = self.monitor_states.get(
            (self.incident_host_id, self.active_monitor_id), {}
        )
        owner = self.hosts.get(self.incident_host_id, {})
        return (
            self.incident,
            self.phase,
            self.pending["id"] if self.pending else None,
            self.config_version,
            tuple(self.pauses.items()),
            self.attempted,
            self.eligible,
            self._evidence(self.sample, self.incident),
            owner.get("offline", False),
            self._evidence(owner.get("sample"), self.incident)
            if self.incident_kind in {"worker", "heartbeat"}
            else None,
            tuple(
                active.get(k)
                for k in (
                    "status",
                    "detail",
                    "value",
                    "error_indicator",
                    "failures",
                    "successes",
                )
            ),
        )

    def publish(self):
        key = self._revision_key()
        super().publish(meaningful=key != self._last_revision_key)
        self._last_revision_key = key

    def expire(self):
        if self.pending and time.time() >= self.pending["expires"]:
            self._expire_approval()

    @atomic
    def _expire_approval(self):
        super().expire()

    def _emit_outbox(
        self,
        event_type: str,
        monitor_id: str | None,
        payload: dict,
        *,
        incident_id=None,
    ):
        self.db.execute(
            "INSERT INTO outbox(event_id, incident_id, monitor_id, event_type, payload, created_at) VALUES(?,?,?,?,?,?)",
            (
                uuid4().hex,
                incident_id or self.incident,
                monitor_id,
                event_type,
                json.dumps(redact_fields(payload), ensure_ascii=False),
                time.time(),
            ),
        )

    def _bump_config_version(self):
        self.config_version += 1
        self._save_meta("config_version", str(self.config_version))

    @atomic
    def log(self, message, tier="info"):
        super().log(message, tier)
        self.db.execute(
            "INSERT INTO events VALUES(?,?,?,?)",
            (self.incident, self.audit[0]["at"], self.audit[0]["message"], tier),
        )
        self.db.execute(
            "DELETE FROM events WHERE rowid <= (SELECT rowid FROM events ORDER BY rowid DESC LIMIT 1 OFFSET ?)",
            (MAX_AUDIT_ROWS,),
        )

    @atomic
    def line(self, text, speaker="Nightshift", **options):
        super().line(text, speaker, **options)

    @property
    def eligible(self):
        return bool(
            self.incident
            and self.incident_kind == "worker"
            and self.incident_host_id == self.primary_host_id
            and self.provider
            and self.sample
            and self.sample.base_probe
            and self.sample.stopped
            and self.sample.detail == "unreachable"
            and self.failures >= 2
            and self.settings.policy != "observe"
            and not self.attempted
            and self.last_seen is not None
            and time.monotonic() - self.last_seen < HEARTBEAT_TIMEOUT
        )

    def _monitor_views(self) -> list[dict]:
        views = []
        hosts = list(self.hosts) or [self.primary_host_id or "default"]
        for host in hosts:
            for mid, spec in self.monitors.items():
                state = self.monitor_states.get((host, mid)) or _new_monitor_state()
                generation, deadline = self.pauses[mid]
                views.append(
                    {
                        **redact_fields(spec.agent_dict()),
                        "host_id": host,
                        "pause_gen": generation,
                        "unpause_at": deadline,
                        "status": "unknown" if spec.paused else state["status"],
                        "detail": ("Snoozed" if deadline else "Paused")
                        if spec.paused
                        else state["detail"],
                        "value": None if spec.paused else state["value"],
                        "failures": state["failures"],
                        "successes": state["successes"],
                    }
                )
        return views

    def _host_views(self, now: float) -> list[dict]:
        return [
            {
                "id": host_id,
                "online": now - entry["last_seen"] < HEARTBEAT_TIMEOUT,
                "last_seen_ms": entry["last_seen_ms"],
                "metrics_available": entry["host_summary"] is not None,
                "base_probe": entry["base_probe"],
                "managed": entry["managed"] and host_id == self.primary_host_id,
                "detail": entry["detail"],
                **(
                    entry["host_summary"]
                    or {
                        "cpu_pct": 0.0,
                        "mem_pct": 0.0,
                        "mem_gb": 0.0,
                        "total_gb": 0.0,
                        "disk_pct": 0.0,
                        "load_1": 0.0,
                        "load_5": 0.0,
                        "top_cpu": [],
                        "top_mem": [],
                    }
                ),
            }
            for host_id, entry in self.hosts.items()
        ]

    def _live_summary(self, now: float) -> dict | None:
        live = (
            entry
            for entry in self.hosts.values()
            if entry["host_summary"] and now - entry["last_seen"] < HEARTBEAT_TIMEOUT
        )
        latest = max(
            live,
            key=lambda entry: (
                entry["sample"].host_id == self.primary_host_id,
                entry["last_seen"],
            ),
            default=None,
        )
        return latest["host_summary"] if latest else None

    def snapshot(self):
        data = super().snapshot()
        now = time.monotonic()
        host_id = self.incident_host_id or self.primary_host_id
        owner = self.hosts.get(host_id, {})
        online = bool(owner and now - owner["last_seen"] < HEARTBEAT_TIMEOUT)
        any_online = any(
            now - entry["last_seen"] < HEARTBEAT_TIMEOUT
            for entry in self.hosts.values()
        )
        other_online = sum(
            1
            for hid, entry in self.hosts.items()
            if hid != host_id and now - entry["last_seen"] < HEARTBEAT_TIMEOUT
        )
        report = owner.get("sample") if online else None
        base_active = bool(report and report.base_probe)
        managed = bool(
            base_active and report.managed and host_id == self.primary_host_id
        )
        if online:
            detail = (
                report.detail
                if base_active
                else f"{len(self.monitors)} dynamic monitors"
            )
        elif self.incident is None and other_online > 0:
            noun = "host" if other_online == 1 else "hosts"
            detail = f"Primary offline; {other_online} other {noun} online"
        else:
            detail = "Heartbeat lost" if owner or self.incident else "Waiting for agent"
        services = []
        for host, entry in self.hosts.items():
            if not entry["base_probe"]:
                continue
            sample = entry["sample"]
            live = now - entry["last_seen"] < HEARTBEAT_TIMEOUT
            services.append(
                {
                    "host_id": host,
                    "id": BASE_MONITOR_ID,
                    "name": (
                        "Demo worker"
                        if sample.managed and host == self.primary_host_id
                        else "HTTP service"
                    ),
                    "status": ("healthy" if sample.healthy else "critical")
                    if live
                    else "unknown",
                    "detail": sample.detail if live else "Heartbeat lost",
                }
            )
        views = self._monitor_views()
        services.extend(
            {k: m[k] for k in ("host_id", "id", "name", "status", "detail")}
            for m in views
        )
        if len(self.hosts) > 1:
            for service in services:
                service["name"] = f"{service['host_id']} · {service['name']}"
        active_spec = self.monitors.get(self.active_monitor_id)
        counters = (
            self.monitor_states.get((host_id, self.active_monitor_id), {})
            if active_spec
            else owner
        )
        data.update(
            last_resolved=self.last_resolved,
            incident_kind=self.incident_kind,
            incident_host_id=self.incident_host_id,
            monitor={
                "primary_host_id": self.primary_host_id,
                "host_id": host_id,
                "incident_host_id": self.incident_host_id,
                "kind": self.incident_kind,
                "policy": self.settings.policy
                if managed and self.provider
                else "observe",
                "online": online,
                "any_host_online": any_online,
                "detail": detail,
                "managed": managed,
                "failures": counters.get("failures", 0),
                "successes": counters.get("successes", 0),
                "attempted": self.attempted,
                "config_version": self.config_version,
                "count": len(self.monitors),
                "suppressed_failures": (
                    sum(
                        bool(st.get("suppressed"))
                        for st in self.monitor_states.values()
                    )
                    + sum(
                        bool(entry.get("suppressed")) for entry in self.hosts.values()
                    )
                ),
                "base_probe": base_active,
                "active_monitor_id": self.active_monitor_id if self.incident else None,
            },
            host=self._live_summary(now),
            hosts=self._host_views(now),
            briefing=self.latest_briefing,
            monitors=views,
            services=services,
            scenario=(
                f"heartbeat:{host_id}"
                if self.incident_kind == "heartbeat"
                else f"monitor:{active_spec.id}"
                if (self.incident and active_spec)
                else ("worker_down" if self.incident else None)
            ),
            repair="Restart worker" if self.eligible else None,
            reminder=self.reminder if self.phase == "ringing" else None,
            durable={
                "enabled": bool(self.settings.orchestrator_token),
                "online": self._durable_online(now),
                "tasks": self.durable_tasks,
                "detective": self.detective,
            },
        )
        return data

    def _incident_summary(self):
        host = self.incident_host_id or self.primary_host_id
        entry = self.hosts.get(host)
        if not entry or time.monotonic() - entry["last_seen"] >= HEARTBEAT_TIMEOUT:
            return "The agent stopped reporting. Service health is unknown."
        spec = self.monitors.get(self.active_monitor_id)
        if spec:
            state = self.monitor_states.get((host, spec.id), {})
            if state.get("status") != "critical":
                return (
                    "The incident is still open. Check Monitors for the latest reading."
                )
            return concise(
                f"The {spec.name} check is failing on {host}. See Monitors for details.",
                "A monitored check is failing. See Monitors for details.",
            )
        sample = entry["sample"]
        if not sample.base_probe:
            return "The service probe is disabled. Service health is unknown."
        if sample.stopped:
            return "The demo worker has stopped. Its health check is failing."
        if sample.healthy:
            return "The latest check passed. Recovery still needs verification."
        if sample.detail.startswith("HTTP "):
            return f"The service returned {sample.detail}. The cause is unconfirmed."
        return "The service is unreachable. The cause is unconfirmed."

    def facts(self):
        host = self.incident_host_id or self.primary_host_id
        entry = self.hosts.get(host)
        if not entry or entry.get("offline"):
            return "Agent heartbeat missing. Service state unknown."
        sample = entry["sample"]
        spec = self.monitors.get(self.active_monitor_id)
        if spec:
            st = self.monitor_states.get((host, spec.id)) or _new_monitor_state()
            parts = [
                f"Read-only {spec.kind} monitor '{spec.name}'.",
                f"Status: {st['status']}. Consecutive failures: {st['failures']}. Managed restart unavailable.",
            ]
            if spec.kind == "metric" and st["value"] is not None:
                parts.append(
                    f"{_describe_spec(spec)} required, observed {st['value']:g}%."
                )
            if st["status"] == "critical":
                parts.append(f"Error indicator: {st['error_indicator']}.")
            return redact_secrets(" ".join(parts))
        if not sample.base_probe:
            return self.host_facts()
        target = "Disposable demo worker" if sample.managed else "Read-only HTTP target"
        evidence = (
            "Process confirmed stopped."
            if sample.stopped
            else "No confirmed process exit."
        )
        return f"{target}: {sample.detail}. {evidence} Consecutive failures: {entry['failures']}. Restart attempted: {self.attempted}."

    @atomic
    def begin(self, monitor_id=BASE_MONITOR_ID, host_id=None, kind=None):
        self.last_resolved = None
        self.incident = uuid4().hex
        self.incident_host_id = host_id or self.primary_host_id
        self.incident_kind = kind or (
            "worker" if monitor_id == BASE_MONITOR_ID else "monitor"
        )
        self.detective = self.reminder = None
        self.reminder_count = 0
        self.active_monitor_id = monitor_id
        self.transcript = []
        self.attempted = False
        if self.pending:
            self._finish_approval()
            self.log("Previous approval cancelled · new incident")
        else:
            self.decision = None
        self.delivered = self.request = None
        self.triage = "Probe"
        self.db.execute(
            "INSERT INTO incidents(id,opened,monitor_id,host_id,kind) VALUES (?,?,?,?,?)",
            (
                self.incident,
                time.time(),
                monitor_id,
                self.incident_host_id,
                self.incident_kind,
            ),
        )
        self._emit_outbox(
            "incident_opened",
            monitor_id,
            {
                "monitor_id": monitor_id,
                "host_id": self.incident_host_id,
                "kind": self.incident_kind,
            },
        )

    @atomic
    def _close_incident(self, reason: str, *, recovered=True):
        mid = self.active_monitor_id
        self.db.execute(
            "UPDATE incidents SET closed=? WHERE id=?", (time.time(), self.incident)
        )
        self._emit_outbox("incident_closed", mid, {"reason": reason})
        state = self.monitor_states.get((self.incident_host_id, mid))
        if state:
            state["incident_id"] = None
        self.log(reason, "safe" if recovered else "info")
        if recovered:
            spec = self.monitors.get(mid)
            self.last_resolved = {
                "id": self.incident,
                "name": spec.name
                if spec
                else ("Heartbeat" if self.incident_kind == "heartbeat" else "Worker"),
                "host_id": self.incident_host_id,
            }
            self.line("Three checks passed. Service restored.")
        else:
            self.line(reason)
        self._finish_approval()
        self.incident = self.incident_host_id = self.incident_kind = None
        self.request = self.detective = None
        self.active_monitor_id = BASE_MONITOR_ID
        self.reminder = None
        self.reminder_count = 0
        self.phase = "recovered" if recovered else "standby"

    @atomic
    def ring(self, brief):
        self.phase = "ringing"
        self.brief = redact_secrets(brief)
        self.triage = self.triage or "Probe"
        self._finish_approval()
        self.request = self.reminder = None
        self.log(self.brief, "block")
        self._emit_ringing()

    def _emit_ringing(self):
        if self.incident:
            spec = self.monitors.get(self.active_monitor_id)
            self._emit_outbox(
                "incident_ringing",
                self.active_monitor_id,
                {
                    "incident_id": self.incident,
                    "kind": self.incident_kind,
                    "host_id": self.incident_host_id or "default",
                    "label": spec.name
                    if spec
                    else (
                        "Heartbeat" if self.incident_kind == "heartbeat" else "Worker"
                    ),
                    "brief": (self.brief or "")[:240],
                },
            )

    @staticmethod
    def _evidence(report, incident):
        if report is None:
            return None
        return (
            report.host_id,
            report.boot_id,
            incident,
            report.base_probe,
            report.managed,
            report.stopped,
            report.healthy,
            report.detail,
        )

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
                    verdict = await classify(
                        "worker_down", "Restart worker", self.provider, timeout=5
                    )
        except API_ERRORS:
            report_failure("investigation")
        async with self.lock:
            self._finish_investigation(incident, sample, allow_auto, plan, verdict)

    @atomic
    def _finish_investigation(self, incident, sample, allow_auto, plan, verdict):
        if self.incident != incident or self.phase != "investigating":
            return
        fallback = self._incident_summary()
        self.brief = concise(plan.brief, fallback) if plan else fallback
        self.triage = (
            "DeepSeek V4.1 Flash"
            if plan and self.brief == plan.brief
            else "Probe fallback"
        )
        if verdict:
            self.log(f"{verdict.audit_source} · restart assessment", verdict.tier)
            self.decision = {**vars(verdict), "outcome": "blocked"}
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
            and self._evidence(self.sample, self.incident)
            == self._evidence(sample, incident)
            and not recent
            and verdict
            and verdict.tier == "confirm"
            and verdict.action == "restart_worker"
            and verdict.probabilities["confirm"] >= 0.7
        ):
            self.decision = {**vars(verdict), "outcome": "approved"}
            self.log(self.brief)
            self.queue("Policy pre-authorized one restart")
        else:
            if recent:
                self.log("Automatic restart cooldown active")
            self.ring(self.brief)
        self.publish()

    def queue(self, reason):
        self.request = (
            self._evidence(self.sample, self.incident),
            time.monotonic() + 15,
        )
        self.phase = "verifying"
        self.log(reason, "confirm")

    def _start_investigation(self, report, monitor_id):
        self.begin(monitor_id, report.host_id)
        self.phase = "investigating"
        facts = self.facts()
        self.log(facts[:240], "block")
        allow_auto = (
            monitor_id == BASE_MONITOR_ID and report.host_id == self.primary_host_id
        )
        self._investigate_args = (self.incident, report, facts, allow_auto)

    def _verify(self, successes, reason):
        self.phase = "verifying"
        self._finish_approval()
        self.request = self.reminder = None
        if successes >= 3:
            self._close_incident(reason)

    def _suppress(self, state, host, name, reason):
        if state.get("suppressed") != reason:
            state["suppressed"] = reason
            self.log(f"Alert suppressed · {host} · {name} · {reason}", "block")

    def _process_monitor_results(self, report: Report, now_mono: float):
        now_wall = time.time()
        for res in report.monitors:
            spec = self.monitors.get(res.id)
            if (
                not spec
                or spec.paused
                or report.config_version < self.resume_config_version.get(res.id, 0)
            ):
                continue
            key = report.host_id, res.id
            st = self.monitor_states.setdefault(key, _new_monitor_state())
            if st["checked_at"] is not None and res.checked_at <= st["checked_at"]:
                continue
            st.update(
                last_seen=now_mono,
                checked_at=res.checked_at,
                detail=redact_secrets(res.detail),
                value=res.value,
                error_indicator=""
                if res.healthy
                else _error_indicator(res.detail, res.log),
            )
            fail_limit = (
                3 if spec.kind == "metric" and spec.target == "cpu_percent" else 2
            )
            owns = self.incident and key == (
                self.incident_host_id,
                self.active_monitor_id,
            )
            if res.healthy:
                st["suppressed"] = None
                st["failures"] = 0
                st["successes"] = min(3, st["successes"] + 1)
                st["status"] = "healthy"
                if owns:
                    self._verify(
                        st["successes"], f"{spec.name} recovered (three healthy probes)"
                    )
            else:
                st["successes"] = 0
                st["failures"] = min(fail_limit, st["failures"] + 1)
                st["status"] = "critical"
                if st["failures"] < fail_limit:
                    continue
                if owns and self.phase == "verifying":
                    self.ring(f"{spec.name} is failing again. Please investigate.")
                elif owns:
                    continue
                elif self.incident:
                    self._suppress(
                        st, report.host_id, spec.name, "another incident is open"
                    )
                elif (
                    st["last_alert"] is not None
                    and now_wall - st["last_alert"] < self.cooldown_sec
                ):
                    self._suppress(st, report.host_id, spec.name, "alert cooldown")
                else:
                    st["suppressed"] = None
                    st["last_alert"] = now_wall
                    self._start_investigation(report, res.id)
                    st["incident_id"] = self.incident

    @atomic
    def receive(self, report: Report) -> dict:
        now = time.monotonic()
        host = report.host_id
        previous = self.hosts.get(host)
        if previous and now - previous["last_seen"] >= HEARTBEAT_TIMEOUT:
            if not previous.get("offline"):
                self.disconnect(host)
        elif previous and previous["boot_id"] != report.boot_id:
            logger.warning(
                '{"event":"agent_boot_conflict","host":"%s","retry_after":3,"timeout":%d}',
                host,
                HEARTBEAT_TIMEOUT,
            )
            raise HTTPException(
                409,
                "Another agent is active on this host. Retry after heartbeat timeout.",
                headers={"Retry-After": "3"},
            )
        self.expire()
        if self.primary_host_id is None:
            self.primary_host_id = host
            self._save_meta("primary_host_id", host)
        previous = previous or {}
        old = None if previous.get("offline") else previous.get("sample")
        summary = (
            redact_fields(report.host.model_dump())
            if report.host
            else previous.get("host_summary")
            if previous.get("boot_id") == report.boot_id
            else None
        )
        entry = self.hosts[host] = {
            "sample": report,
            "host_summary": summary,
            "last_seen": now,
            "last_seen_ms": int(time.time() * 1000),
            "detail": report.detail,
            "base_probe": report.base_probe,
            "managed": report.managed,
            "boot_id": report.boot_id,
            "failures": previous.get("failures", 0),
            "successes": previous.get("successes", 0),
            "suppressed": previous.get("suppressed") if report.base_probe else None,
        }
        if host == self.primary_host_id:
            self.boot_id, self.sample, self.last_seen = report.boot_id, report, now
            self.host_summary = summary
            if not report.base_probe:
                self.failures = self.successes = 0
        if (
            self.incident_host_id == host
            and self.incident_kind == "worker"
            and not report.base_probe
        ):
            self._close_incident(
                "Base probe disabled; worker health no longer probed", recovered=False
            )
        if self._evidence(old, self.incident) != self._evidence(report, self.incident):
            entry["successes"] = 0
            if (
                not old
                or old.healthy
                or report.healthy
                or old.stopped != report.stopped
                or old.base_probe != report.base_probe
            ):
                entry["failures"] = 0
            if self.incident_host_id == host and self.incident_kind == "worker":
                if self.pending and self.pending.get("kind") != "monitor":
                    self._finish_approval()
                if self.request:
                    self.request = None
                    if not report.healthy:
                        self.ring("Evidence changed. The queued restart was cancelled.")
        heartbeat = self.incident_host_id == host and self.incident_kind == "heartbeat"
        action = None
        if heartbeat or report.base_probe:
            healthy = report.healthy if report.base_probe else True
            if healthy:
                entry["suppressed"] = None
            entry["successes"] = min(3, entry["successes"] + 1) if healthy else 0
            entry["failures"] = 0 if healthy else min(2, entry["failures"] + 1)
            if host == self.primary_host_id:
                self.failures, self.successes = entry["failures"], entry["successes"]
            owns = self.incident_host_id == host and self.incident_kind in {
                "worker",
                "heartbeat",
            }
            if healthy and owns:
                self._verify(
                    entry["successes"], "Recovery verified by three healthy probes"
                )
            elif not healthy and entry["failures"] >= 2:
                if not self.incident:
                    entry["suppressed"] = None
                    self._start_investigation(report, BASE_MONITOR_ID)
                elif not owns:
                    self._suppress(entry, host, "Worker", "another incident is open")
                elif owns and self.phase == "verifying" and not self.request:
                    self.ring("The service is still failing. Please investigate.")
            if self.request and owns and host == self.primary_host_id:
                action = self._deliver_restart(report, now)
        self._process_monitor_results(report, now)
        self.publish()
        payload = {"action": action, "config_version": self.config_version}
        if report.config_version != self.config_version:
            payload["monitors"] = [
                m.agent_dict() for m in self.monitors.values() if not m.paused
            ]
        return payload

    def _deliver_restart(self, report, now):
        expected, until = self.request
        self.request = None
        if (
            self.eligible
            and expected == self._evidence(report, self.incident)
            and now < until
        ):
            changed = self.db.execute(
                "UPDATE incidents SET attempted=? WHERE id=? AND attempted IS NULL AND closed IS NULL",
                (time.time(), self.incident),
            )
            if changed.rowcount:
                self.delivered = now
                self.attempted = True
                self.hosts[report.host_id]["failures"] = self.failures = 0
                self.log("Restart issued · checking recovery", "confirm")
                return "restart_worker"
        self.ring("Restart expired or unavailable. Check the service.")

    def _durable_online(self, now):
        return bool(
            self.settings.orchestrator_token
            and self.durable_seen
            and now - self.durable_seen < 15
        )

    async def watch(self):
        while True:
            await asyncio.sleep(min(2**self.watch_failures, 8))
            try:
                async with self.lock:
                    self._watch_tick()
            except Exception as exc:  # noqa: BLE001 - supervise the entire atomic tick
                # The tick is atomic. Retry transient database and OS errors, and
                # bound unexpected failures too. Cancellation propagates normally.
                self.watch_failures += 1
                logger.error(
                    '{"event":"watch_failed","error":"%s","consecutive":%d}',
                    type(exc).__name__,
                    self.watch_failures,
                )
                if self.watch_failures >= 5:
                    self.watch_ready = False
                    logger.critical('{"event":"watch_restart_required"}')
                    # systemd uses Restart=on-failure. A normal shutdown exits zero.
                    os._exit(1)
                    return
            else:
                self.watch_failures = 0

    @atomic
    def _watch_tick(self):
        self.expire()
        now, wall = time.monotonic(), time.time()
        for host, entry in self.hosts.items():
            if now - entry["last_seen"] >= HEARTBEAT_TIMEOUT and (
                not entry.get("offline") or not self.incident
            ):
                self.disconnect(host)
        stale = False
        for (host, mid), st in self.monitor_states.items():
            if (
                st["last_seen"] is not None
                and (
                    not self.hosts.get(host, {}).get("offline")
                    or (host, mid) == (self.incident_host_id, self.active_monitor_id)
                )
                and (st["status"] != "unknown" or st["detail"] != "Stale sample")
                and now - st["last_seen"] > max(45, self.monitors[mid].interval * 3)
            ):
                st.update(
                    status="unknown",
                    detail="Stale sample",
                    suppressed=None,
                    value=None,
                    failures=0,
                    successes=0,
                    error_indicator="",
                )
                if (host, mid) == (
                    self.incident_host_id,
                    self.active_monitor_id,
                ) and self.phase == "verifying":
                    self.ring(
                        "Monitor samples stopped. Evidence is missing, so recovery "
                        "cannot be verified. Reset to close without claiming recovery."
                    )
                stale = True
        if stale:
            self.publish()
        durable_online = self._durable_online(now)
        if not durable_online and self.durable_seen:
            self.durable_seen = 0.0
            self.publish()
        grace_ms = 30000 if durable_online else 3000
        for mid, (generation, deadline) in list(self.pauses.items()):
            if deadline and wall * 1000 > deadline + grace_ms:
                self.apply_unpause(
                    UnpauseRequest(
                        event_id=f"local-{mid}-{generation}",
                        monitor_id=mid,
                        expected_unpause_at=deadline,
                        pause_gen=generation,
                    )
                )
        if now >= self.next_prune:
            self._prune(wall)
            self.next_prune = now + 600

    def _prune(self, now):
        self.db.execute("DELETE FROM sessions WHERE expires_at <= ?", (now,))
        self.db.execute(
            "DELETE FROM outbox WHERE created_at < ? OR seq <= "
            "(SELECT seq FROM outbox ORDER BY seq DESC LIMIT 1 OFFSET 5000)",
            (now - 7 * 86400,),
        )
        self.db.execute(
            "DELETE FROM sidecar_actions WHERE applied_at < ? OR rowid <= "
            "(SELECT rowid FROM sidecar_actions ORDER BY rowid DESC LIMIT 1 OFFSET 5000)",
            (now - 30 * 86400,),
        )
        self.db.execute(
            "DELETE FROM incidents WHERE id IN (SELECT id FROM incidents WHERE closed IS NOT NULL "
            "ORDER BY closed DESC LIMIT -1 OFFSET 500)"
        )

    @atomic
    def disconnect(self, host=None):
        host = host or self.primary_host_id
        entry = self.hosts[host]
        entry.update(offline=True, failures=0, successes=0, suppressed=None)
        if host == self.primary_host_id:
            self.sample = self.boot_id = self.host_summary = None
            self.failures = self.successes = 0
        for (owner, _), st in self.monitor_states.items():
            if owner == host:
                st.update(
                    status="unknown",
                    detail="Heartbeat lost",
                    suppressed=None,
                    value=None,
                    failures=0,
                    successes=0,
                    error_indicator="",
                )
        if not self.incident:
            if entry["base_probe"]:
                self.begin(BASE_MONITOR_ID, host)
            else:
                self.begin("heartbeat", host, "heartbeat")
        if self.incident_host_id == host:
            self.ring(f"Agent heartbeat lost on {host}. Service health is unknown.")
        self.publish()

    def _protect_active(self, monitor_id):
        if self.incident and monitor_id == self.active_monitor_id:
            raise HTTPException(
                409, "Resolve or close the active incident before pausing this monitor."
            )

    async def _authorize_change(self, action, request, scope, revision):
        verdict = await classify_monitor_action(action, request, self.provider, scope)
        if verdict.tier != "block" and verdict.action == action:
            return verdict
        detail = (
            "Prism could not approve this request. Nothing changed."
            if self.provider
            else "Prism safety gate requires SARVAM_API_KEY."
        )
        async with self.lock:
            self.expire()
            # A delayed veto must never cancel a newer operator's approval.
            self.check_revision(revision)
            result = self._respond(request, "blocked", detail, verdict)
        raise HTTPException(403, result["reply"]) from None

    async def add_monitor(
        self, data: MonitorRequest, *, prompt=None, revision=None
    ) -> dict:
        try:
            spec = MonitorSpec(**data.model_dump())
            if spec.contains_credentials():
                raise HTTPException(
                    422,
                    "Monitor settings cannot contain credentials or control characters.",
                )
        except ValidationError:
            raise HTTPException(422, "Invalid monitor settings.") from None
        async with self.lock:
            self.expire()
            self.check_revision(revision)
            if self.pending and revision is None:
                raise HTTPException(409, "Approval pending. Check the latest state.")
            self._validate_new_monitor(spec)
            revision = self.revision
        request = (
            prompt
            or f"Add {spec.kind} monitor {spec.name} for {_describe_spec(spec)} every {spec.interval}s"
        )
        verdict = await self._authorize_change(
            "add_monitor", request, _add_scope(spec), revision
        )
        async with self.lock:
            self.expire()
            self.check_revision(revision)
            return self._commit_monitor(spec, verdict, request)

    async def request_monitor_change(
        self, monitor_id, action, revision=None, duration_sec=0, *, prompt=None
    ):
        async with self.lock:
            self.expire()
            spec = self.monitors.get(monitor_id)
            if not spec:
                raise HTTPException(404, "Monitor not found")
            if action in {"pause_monitor", "remove_monitor"}:
                self._protect_active(monitor_id)
            self.check_revision(revision)
            revision = self.revision
            duration_sec = (
                max(0, min(86400, duration_sec)) if action == "pause_monitor" else 0
            )
            verb = {
                "remove_monitor": "Remove",
                "pause_monitor": "Pause",
                "resume_monitor": "Resume",
            }[action]
            label = (
                f"Snooze monitor {spec.name} ({duration_sec}s)"
                if duration_sec
                else f"{verb} monitor {spec.name}"
            )
            scope = f"{label}. Only edits the Nightshift check. No underlying service or data is changed."
        verdict = await self._authorize_change(action, prompt or label, scope, revision)
        async with self.lock:
            self.expire()
            self.check_revision(revision)
            return self._commit_monitor(
                spec, verdict, prompt or label, label, duration_sec
            )

    @atomic
    def _commit_monitor(self, spec, verdict, request, label=None, duration_sec=0):
        action = verdict.action
        self._finish_approval()
        self.decision = {**vars(verdict), "outcome": "safe"}
        self.line(request, "You")
        if verdict.tier == "safe":
            self.log(f"{verdict.audit_source} · {action}", "safe")
        if action == "add_monitor":
            reply = self._add_monitor_spec(spec)
        elif action == "resume_monitor":
            reply = self._apply_pause_monitor(spec.id, False)
        else:
            self._protect_active(spec.id)
            self.decision = {**vars(verdict), "outcome": "pending"}
            self.pending = {
                "id": uuid4().hex,
                "kind": "monitor",
                "action": action,
                "monitor_id": spec.id,
                "duration_sec": duration_sec,
                "label": label,
                "expires": time.time() + 45,
            }
            reply = f"{label}? Confirm or cancel within 45 seconds."
            self.log(f"{verdict.audit_source} · pending · {label}", "confirm")
        spoken = (
            f"Watching {spec.name} every {spec.interval} seconds."
            if action == "add_monitor"
            else None
        )
        self.line(reply, spoken=spoken, approval=self.pending is not None)
        self.publish()
        return {
            "handled": True,
            "intent": action,
            "reply": reply,
            "snapshot": self.snapshot(),
        }

    def _validate_new_monitor(self, spec: MonitorSpec) -> None:
        if spec.contains_credentials():
            raise HTTPException(
                422,
                "Monitor settings cannot contain credentials or control characters.",
            )
        if len(self.monitors) >= MAX_MONITORS:
            raise HTTPException(400, f"Monitor limit reached ({MAX_MONITORS} max)")
        for existing in self.monitors.values():
            if (existing.kind, existing.target, existing.mount) == (
                spec.kind,
                spec.target,
                spec.mount,
            ):
                raise HTTPException(
                    400, f"Already watching {spec.target} as '{existing.name}'"
                )

    @atomic
    def _add_monitor_spec(self, spec: MonitorSpec) -> str:
        self._validate_new_monitor(spec)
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
        self.monitors[spec.id] = spec.model_copy()
        self.pauses[spec.id] = (0, None)
        self._bump_config_version()
        self._emit_outbox("monitor_added", spec.id, spec.agent_dict())
        self.log(f"Monitor added · {spec.name} ({_describe_spec(spec)})", "safe")
        return f"Watching {spec.name} ({_describe_spec(spec)}) every {spec.interval}s."

    @atomic
    def _apply_remove_monitor(self, monitor_id: str) -> str:
        self._protect_active(monitor_id)
        spec = self.monitors.pop(monitor_id, None)
        if not spec:
            return "That monitor was already removed."
        self.pauses.pop(monitor_id)
        self.resume_config_version.pop(monitor_id, None)
        self.monitor_states = {
            key: st for key, st in self.monitor_states.items() if key[1] != monitor_id
        }
        self.db.execute("DELETE FROM monitors WHERE id=?", (monitor_id,))
        # Also close orphaned rows from older controllers, preserving outbox history.
        for (incident,) in self.db.execute(
            "SELECT id FROM incidents WHERE monitor_id=? AND closed IS NULL",
            (monitor_id,),
        ).fetchall():
            self.db.execute(
                "UPDATE incidents SET closed=? WHERE id=?", (time.time(), incident)
            )
            self._emit_outbox(
                "incident_closed",
                monitor_id,
                {"reason": "monitor_removed"},
                incident_id=incident,
            )
        self._bump_config_version()
        self._emit_outbox("monitor_removed", monitor_id, {"name": spec.name})
        self.log(f"Monitor removed · {spec.name}", "confirm")
        return f"Removed monitor {spec.name}."

    @atomic
    def _apply_pause_monitor(self, monitor_id, paused, duration_sec=0):
        if paused:
            self._protect_active(monitor_id)
        spec = self.monitors.get(monitor_id)
        if not spec:
            return "Monitor not found."
        if not paused and not spec.paused:
            return f"{spec.name} is already active."
        previous_generation, previous_deadline = self.pauses[monitor_id]
        generation = previous_generation + 1
        deadline = (
            int((time.time() + duration_sec) * 1000)
            if paused and duration_sec
            else None
        )
        if deadline is not None and deadline == previous_deadline:
            deadline += 1
        self._bump_config_version()
        if not paused:
            self.resume_config_version[monitor_id] = self.config_version
        self.db.execute(
            "UPDATE monitors SET paused=?, pause_gen=?, unpause_at=?, "
            "resume_config_version=? WHERE id=?",
            (
                int(paused),
                generation,
                deadline,
                self.resume_config_version.get(monitor_id, 0),
                monitor_id,
            ),
        )
        self.monitors[monitor_id] = spec.model_copy(update={"paused": paused})
        self.pauses[monitor_id] = (generation, deadline)
        for (_, mid), st in self.monitor_states.items():
            if mid == monitor_id:
                st.update(
                    _new_monitor_state(),
                    checked_at=None if not paused else st["checked_at"],
                )
        payload = {"name": spec.name, "pause_gen": generation}
        if deadline:
            payload.update(duration_sec=duration_sec, unpause_at=deadline)
        self._emit_outbox(
            "monitor_paused" if paused else "monitor_resumed", monitor_id, payload
        )
        if deadline:
            self.log(f"Snoozed monitor · {spec.name} for {duration_sec}s", "confirm")
            return f"Snoozed {spec.name} for {duration_sec}s."
        verb = "Paused" if paused else "Resumed"
        self.log(f"{verb} monitor · {spec.name}", "confirm" if paused else "safe")
        return f"{verb} {spec.name}."

    def outbox_after(self, after: int, limit: int = 50) -> dict:
        limit = max(1, min(100, limit))
        rows = self.db.execute(
            "SELECT seq, event_id, incident_id, monitor_id, event_type, payload, created_at "
            "FROM outbox WHERE seq > ? ORDER BY seq ASC LIMIT ?",
            (max(0, after), limit),
        ).fetchall()
        events = [
            {
                "seq": r[0],
                "event_id": r[1],
                "incident_id": r[2],
                "monitor_id": r[3],
                "event_type": r[4],
                "payload": redact_fields(json.loads(r[5])),
                "created_at": r[6],
            }
            for r in rows
        ]
        head_row = self.db.execute(
            "SELECT COALESCE("
            "(SELECT MAX(seq) FROM outbox), "
            "(SELECT seq FROM sqlite_sequence WHERE name='outbox'), "
            "0)"
        ).fetchone()
        return {
            "events": events,
            "head_seq": int(head_row[0]) if head_row else 0,
            "incident_id": self.incident,
            "phase": self.phase,
        }

    def orchestrator_facts(self, incident_id: str) -> dict:
        if self.incident != incident_id:
            raise HTTPException(404, "No matching active incident")
        spec = self.monitors.get(self.active_monitor_id)
        host_id = self.incident_host_id or "default"
        entry = self.hosts.get(host_id)
        live = bool(entry and time.monotonic() - entry["last_seen"] < HEARTBEAT_TIMEOUT)
        worker = entry["sample"] if live and self.incident_kind == "worker" else None
        # Build facts from constrained probe fields. Logs, raw result details,
        # URLs, process names and transcript text can all contain credentials.
        if not live:
            facts = "Agent heartbeat missing. Service state unknown."
        elif spec:
            state = self.monitor_states.get((host_id, spec.id)) or _new_monitor_state()
            facts = (
                f"Read-only {spec.kind} monitor. Status: {state['status']}. "
                f"Consecutive failures: {state['failures']}. Managed restart unavailable."
            )
            if spec.kind == "metric" and state["value"] is not None:
                facts += (
                    f" {_describe_spec(spec)} required, observed {state['value']:g}%."
                )
        elif worker and worker.base_probe:
            facts = self.facts()
        else:
            facts = "Agent online. No base probe configured."
        if live and entry["host_summary"]:
            h = entry["host_summary"]
            facts += (
                f" CPU {h['cpu_pct']:.1f}%, RAM {h['mem_pct']:.1f}%, "
                f"disk {h['disk_pct']:.1f}%."
            )
        label = (
            spec.name
            if spec
            else ("Heartbeat" if self.incident_kind == "heartbeat" else "Worker")
        )
        for secret in (
            self.settings.token,
            self.settings.password,
            self.settings.orchestrator_token,
        ):
            if secret:
                label = label.replace(secret, "[redacted]")
                host_id = host_id.replace(secret, "redacted")
        return {
            "incident_id": incident_id,
            "label": redact_secrets(label),
            "facts": redact_secrets(facts)[:1024],
            "managed": bool(
                worker
                and worker.managed
                and self.incident_host_id == self.primary_host_id
            ),
            "stopped": bool(worker and worker.stopped),
            "host_id": host_id,
        }

    def _claim_action(self, event_id, kind):
        return self.db.execute(
            "INSERT OR IGNORE INTO sidecar_actions VALUES(?,?,?)",
            (redact_secrets(event_id), kind, time.time()),
        ).rowcount

    @atomic
    def apply_investigation(self, data: InvestigationRequest) -> dict:
        if self.incident != data.incident_id:
            return {"status": "stale"}
        if not self._claim_action(data.event_id, "investigation"):
            return {"status": "duplicate"}
        self.detective = {
            **redact_fields(data.model_dump(exclude={"event_id"})),
            "at": int(time.time() * 1000),
        }
        self.db.execute(
            "INSERT OR REPLACE INTO investigations VALUES(?,?)",
            (self.incident, json.dumps(self.detective, ensure_ascii=False)),
        )
        self.log(
            f"Detective · {data.action} ({data.confidence:.0%})",
            "confirm" if data.action == "restart_worker" else "safe",
        )
        self.publish()
        return {"status": "ok"}

    @atomic
    def apply_reminder(self, data: ReminderRequest) -> dict:
        ringing = self.incident == data.incident_id and self.phase == "ringing"
        if not self._claim_action(
            data.event_id, "reminder" if ringing else "reminder_ignored"
        ):
            return {"status": "duplicate"}
        if not ringing:
            return {"status": "ignored", "reason": "not_ringing"}
        self.reminder_count += 1
        msg = (
            redact_secrets(data.message.strip())
            or "Reminder: unanswered incident still active."
        )
        self.reminder = {
            "id": redact_secrets(data.event_id),
            "incident_id": data.incident_id,
            "at": int(time.time() * 1000),
            "count": self.reminder_count,
            "message": msg,
        }
        self.log(msg, "block")
        self.publish()
        return {"status": "delivered", "count": self.reminder_count}

    @atomic
    def apply_unpause(self, data: UnpauseRequest) -> dict:
        mid = data.monitor_id
        spec = self.monitors.get(mid)
        generation, deadline = self.pauses.get(mid, (None, None))
        expected = data.expected_unpause_at
        # Older sidecars encoded the deadline only in their idempotency key.
        if expected is None:
            prefix = f"unpause-{mid}-"
            suffix = data.event_id.removeprefix(prefix)
            if suffix != data.event_id and suffix.isdecimal():
                expected = int(suffix)
        matched = bool(
            spec
            and spec.paused
            and deadline
            and (expected is None or expected == deadline)
            and (data.pause_gen is None or data.pause_gen == generation)
            and (expected is not None or data.pause_gen is not None or generation == 1)
        )
        if matched and time.time() * 1000 < deadline:
            raise HTTPException(409, "Snooze deadline not reached.")
        valid = matched
        if not self._claim_action(
            data.event_id, "unpause" if valid else "unpause_ignored"
        ):
            return {"status": "duplicate"}
        if not valid:
            return {"status": "ignored", "reason": "pause_changed"}
        reply = self._apply_pause_monitor(mid, False)
        self.line(f"Snooze expired. {reply}")
        self.publish()
        return {"status": "resumed", "reply": reply}

    def update_durable_graph(self, data: DurableGraphRequest) -> dict:
        was_online = self._durable_online(time.monotonic())
        self.durable_seen = time.monotonic()
        next_tasks = redact_fields([t.model_dump() for t in data.tasks])
        if not was_online or next_tasks != self.durable_tasks:
            self.durable_tasks = next_tasks
            self.publish()
        return {"status": "ok", "count": len(next_tasks)}

    def host_facts(self) -> str:
        parts = []
        now = time.monotonic()
        for host_id, entry in self.hosts.items():
            prefix = (
                f"Host {host_id}:"
                if len(self.hosts) > 1 or host_id != "default"
                else "Host"
            )
            if now - entry["last_seen"] >= HEARTBEAT_TIMEOUT:
                parts.append(f"{prefix} offline.")
                continue
            h = entry["host_summary"]
            if not h:
                parts.append(
                    f"{prefix} online, {entry['detail']}. No resource metrics."
                )
                continue
            parts.append(
                f"{prefix} CPU {h['cpu_pct']:.1f}%, load {h['load_1']:.2f}/{h['load_5']:.2f}, "
                f"RAM {h['mem_gb']:.1f}/{h['total_gb']:.1f} GiB ({h['mem_pct']:.1f}%), "
                f"disk / {h['disk_pct']:.1f}%."
            )
            if entry["base_probe"]:
                parts.append(f"Probe: {entry['detail']}.")
            if h.get("top_cpu"):
                top_cpu = ", ".join(
                    f"{p['name']} {p['cpu']:.1f}% ({p['mem_mb']:.0f} MiB)"
                    for p in h["top_cpu"][:5]
                )
                parts.append(f"Top CPU processes: {top_cpu}.")
            if h.get("top_mem"):
                top_mem = ", ".join(
                    f"{p['name']} {p['mem_mb']:.0f} MiB" for p in h["top_mem"][:3]
                )
                parts.append(f"Top RAM processes: {top_mem}.")
        if self.monitors:
            mons = ", ".join(
                f"{m['name']} ({'paused' if m['paused'] else m['status']})"
                for m in self._monitor_views()
            )
            parts.append(f"Configured monitors: {mons}.")
        else:
            parts.append("Configured monitors: none.")
        return " ".join(parts)

    def _briefing_facts(self) -> dict:
        now = time.monotonic()
        hosts = []
        for host_id, entry in self.hosts.items():
            online = now - entry["last_seen"] < HEARTBEAT_TIMEOUT
            host = {"id": host_id, "online": online}
            if online:
                host["probe"] = entry["detail"] if entry["base_probe"] else "disabled"
                summary = entry["host_summary"]
                if summary:
                    for key in ("cpu_pct", "mem_pct", "disk_pct", "load_1", "load_5"):
                        host[key] = summary[key]
            hosts.append(host)
        monitors = [
            {
                "name": m["name"],
                "host_id": m["host_id"],
                "kind": m["kind"],
                "status": m["detail"] if m["paused"] else m["status"],
                "value": m["value"],
            }
            for m in self._monitor_views()
        ]
        recent = self.db.execute(
            "SELECT host_id, monitor_id, closed FROM incidents WHERE closed >= ? "
            "ORDER BY closed DESC LIMIT 5",
            (time.time() - 86400,),
        )
        return {
            "hosts": hosts,
            "monitors": monitors,
            "active_incident": (
                {"phase": self.phase, **self.orchestrator_facts(self.incident)}
                if self.incident
                else None
            ),
            "closed_in_last_day": [
                {
                    "host": host_id or "default",
                    "monitor": self.monitors[mid].name
                    if mid in self.monitors
                    else ("Worker" if mid == BASE_MONITOR_ID else "Removed monitor"),
                    "minutes_ago": int((time.time() - closed) / 60),
                }
                for host_id, mid, closed in recent
            ],
            "durable_tasks": [
                {"label": task["label"], "status": task["status"]}
                for task in self.durable_tasks
                if task["status"].lower()
                not in {"completed", "done", "cancelled", "canceled", "failed"}
            ],
            "detective_brief": (
                self.detective["brief"]
                if self.detective and self.detective["incident_id"] == self.incident
                else None
            ),
        }

    async def briefing(self, lang="en-IN", prompt=None, revision=None):
        async with self.lock:
            self.expire()
            self.check_revision(revision)
            revision = self.revision
            facts = self._briefing_facts()
        text = await reasoning.briefing(self.provider, facts, lang)
        async with self.lock:
            self.expire()
            if revision != self.revision or not concise(text, "", briefing=True):
                text = reasoning.briefing_fallback(self._briefing_facts(), lang)
            return self._store_briefing(text, lang, prompt)

    @atomic
    def _store_briefing(self, text, lang, prompt):
        if prompt:
            self.line(prompt, "You")
        self.line(text, lang=lang)
        line = self.transcript[-1]
        self.latest_briefing = {
            "id": line["id"],
            "text": line["text"],
            "spoken": line["spoken"],
            "lang": lang,
            "at": int(time.time() * 1000),
        }
        self.log(f"Briefing · {lang}", "safe")
        self.publish()
        return {
            "id": line["id"],
            "reply": line["text"],
            "lang": lang,
            "snapshot": self.snapshot(),
        }

    def _list_monitors_text(self) -> str:
        if not self.monitors:
            return "No dynamic monitors configured yet."
        items = []
        for m in self._monitor_views():
            state = "paused" if m["paused"] else m["status"]
            prefix = f"{m['host_id']} · " if len(self.hosts) > 1 else ""
            items.append(f"{prefix}{m['name']} ({state})")
        return f"Watching {len(items)}: " + ", ".join(items) + "."

    async def handle_monitor_prompt(self, text, revision=None, *, read_only=False):
        raw = text.strip()
        if not raw:
            raise HTTPException(422, "Empty prompt")
        async with self.lock:
            self.expire()
            self.check_revision(revision)
            revision = self.revision
            specs = list(self.monitors.values())
            if is_unsafe_monitor_prompt(raw) or redact_secrets(raw) != raw:
                return self._respond(
                    raw,
                    "blocked",
                    "I blocked that request. I can only manage read-only monitors.",
                )
            if is_monitor_question(raw):
                return None
        # Resolve explicit commands locally first. A model must not pick one of
        # several partial matches or reinterpret a status question as a change.
        parsed = fallback_monitor_intent(raw, specs)
        if not parsed and self.provider:
            try:
                parsed = await asyncio.wait_for(
                    reasoning.parse_monitor_intent(
                        self.provider, raw, [m.agent_dict() for m in specs]
                    ),
                    8,
                )
            except API_ERRORS:
                report_failure("parse_monitor_intent")
        if not parsed or parsed["intent"] == "none":
            return None
        intent = parsed["intent"]
        if read_only and intent != "list_monitors":
            raise HTTPException(
                403,
                "Demo accounts are read-only. Try asking about status, monitors, or a briefing.",
            )
        if intent == "add_monitor":
            if not re.search(
                r"(?i)\b(?:watch|monitor|track|add|alert|notify|dekh|nazar)\b|देख|नज़र|जोड़",
                raw,
            ):
                return None
            try:
                data = MonitorRequest(
                    name=parsed.get("name") or parsed.get("target") or "Monitor",
                    kind=parsed.get("kind"),
                    target=parsed.get("target"),
                    interval=parsed.get("interval") or 0,
                    threshold=parsed.get("threshold") or None,
                    mount=parsed.get("mount") or None,
                )
            except ValidationError:
                raise HTTPException(422, "Invalid monitor settings.") from None
            return await self.add_monitor(data, prompt=raw, revision=revision)
        async with self.lock:
            self.expire()
            self.check_revision(revision)
            if intent == "list_monitors":
                return self._respond(raw, intent, self._list_monitors_text())
            match = self.monitors.get(parsed.get("monitor_id")) or find_monitor_match(
                specs, parsed.get("name") or raw
            )
            if not match:
                return self._respond(
                    raw,
                    intent,
                    "I couldn't identify a single monitor. Use its exact name or ID.",
                )
        return await self.request_monitor_change(
            match.id, intent, revision, parsed.get("duration_sec", 0), prompt=raw
        )

    async def prompt(
        self, text: str, revision: str | None = None, *, read_only: bool = False
    ) -> dict:
        cleaned = text.strip()
        phrase = normalize(cleaned)
        languages = "|".join(BRIEFING_LANGUAGES)
        match = re.fullmatch(
            r"(?:(?:can|could|would) you )?(?:please )?(?:(?:give|read|tell|show) me )?(?:(?:a|the|my) )?"
            rf"(?:(?:morning|status|daily|quick|fleet|({languages})) )*"
            rf"(?:briefing|summary)(?: in ({languages}))?(?: please)?",
            phrase,
        )
        if match:
            lang = BRIEFING_LANGUAGES[match[2] or match[1] or "english"]
            return {
                "handled": True,
                "intent": "briefing",
                **await self.briefing(lang, cleaned, revision),
            }
        async with self.lock:
            self.expire()
            self.check_revision(revision)
            revision = self.revision
        result = await self.handle_monitor_prompt(cleaned, revision, read_only=read_only)
        if result:
            return result
        return await self._answer(cleaned, revision, in_call=False)

    async def _answer(self, text, revision, *, in_call):
        async with self.lock:
            self.expire()
            self.check_revision(revision)
            facts = self.facts() if in_call else self.host_facts()
            fallback = (
                self._incident_summary()
                if in_call
                else fleet_summary(self._host_views(time.monotonic()), text)
            )
            transcript = self.transcript
            can_answer = bool(in_call or self.hosts or self.monitors)
            scenario = "worker_down" if self.incident else "nginx_502"
        verdict = None
        if in_call and not is_monitor_question(text):
            verdict = await classify_with_timeout(scenario, text, self.provider)
        reply = (
            facts
            if can_answer
            else "Try asking about CPU, RAM, disk, or top processes."
        )
        spoken = fallback if can_answer else reply
        if self.provider and can_answer and (not verdict or verdict.tier == "safe"):
            try:
                reply = await asyncio.wait_for(
                    reasoning.answer(self.provider, facts, transcript, text), 7
                )
                spoken = concise(reply, fallback)
            except API_ERRORS:
                report_failure("answer")
        async with self.lock:
            self.expire()
            self.check_revision(revision)
            return self._respond(text, "status", reply, verdict, spoken=spoken)

    @atomic
    def _respond(self, text, intent, reply, verdict=None, *, spoken=None):
        self.line(text, "You")
        approval = False
        if verdict:
            self.log(f"{verdict.audit_source} · {text}", verdict.tier)
        else:
            self.log(
                f"{intent} · {redact_secrets(text)[:80]}",
                "block" if intent == "blocked" else "safe",
            )
        if verdict and intent != "blocked":
            if verdict.tier == "confirm" and self.eligible:
                self._finish_approval()
                approval = True
                self.decision = {**vars(verdict), "outcome": "pending"}
                self.pending = {
                    "id": uuid4().hex,
                    "action": "restart_worker",
                    "label": "Restart worker",
                    "expires": time.time() + 45,
                }
                reply = (
                    "Restart the demo worker? Say confirm or cancel within 45 seconds."
                )
            elif verdict.tier != "safe":
                intent = "blocked"
                reply = "I can't do that. Ask for status or manage a monitor."
        # Questions, lists and briefings keep an existing approval and its
        # original deadline. A blocked command always invalidates it.
        if intent == "blocked":
            spoken = reply
            if self.pending:
                self._finish_approval()
                self.log("Previous approval cancelled · blocked request", "block")
                reply += " The previous approval was cancelled."
                spoken = "Request blocked. The previous approval was cancelled."
            self.decision = {
                **vars(verdict or Decision("block", None)),
                "tier": "block",
                "outcome": "blocked",
            }
        elif not self.pending:
            self.decision = {
                **vars(verdict or Decision("safe", "inspect")),
                "outcome": "safe",
            }
        if intent == "list_monitors" and self.monitors:
            count = len(self.monitors)
            noun = "monitor" if count == 1 else "monitors"
            spoken = f"You have {count} configured {noun}. The full list is on screen."
        if approval:
            # Always speak the actual decision, never the proposed status summary.
            spoken = reply
        self.line(reply, spoken=spoken, approval=approval)
        self.publish()
        return {
            "handled": True,
            "intent": intent,
            "reply": self.transcript[-1]["text"],
            "snapshot": self.snapshot(),
        }

    def resolve(self, approve):
        pending = self.pending
        if pending and pending.get("kind") == "monitor":
            if not approve:
                self._finish_approval("denied")
                self.log("Monitor change denied", "block")
                self.line("Cancelled. Monitor unchanged.")
                return
            action = pending["action"]
            mid = pending["monitor_id"]
            try:
                if action == "remove_monitor":
                    reply = self._apply_remove_monitor(mid)
                elif action == "pause_monitor":
                    reply = self._apply_pause_monitor(
                        mid, True, int(pending.get("duration_sec") or 0)
                    )
                else:
                    reply = "Unknown monitor action."
            except HTTPException as exc:
                if exc.status_code != 409 or not self._staged:
                    raise
                self._finish_approval()
                self.log("Approval cancelled · active incident", "block")
                self.line("That monitor has an active incident. Nothing changed.")
                self._pending_error = exc
                return
            self._finish_approval("approved")
            self.line(reply)
            return
        if not approve:
            return super().resolve(False)
        if self.eligible:
            self._finish_approval("approved")
            self.queue("Operator approved a restart")
        else:
            self._finish_approval()
            self.line("Conditions changed. No restart was issued.")

    async def say(self, event):
        text = event.value.strip()
        if (
            looks_like_monitor_request(text)
            or is_unsafe_monitor_prompt(text)
            or redact_secrets(text) != text
        ):
            result = await self.handle_monitor_prompt(text, event.revision)
            if result:
                return result["snapshot"]
        result = await self._answer(text, event.revision, in_call=True)
        return result["snapshot"]

    async def apply(self, event):
        async with self.lock:
            self.expire()
            self.check_revision(event.revision)
            if (
                event.kind == "say"
                and self.phase == "standby"
                and self.pending
                and normalize(event.value) not in APPROVE | DENY
            ):
                revision = self.revision
            else:
                revision = None
        if revision is not None:
            return (await self.prompt(event.value, revision))["snapshot"]
        return await super().apply(event)

    async def trigger(self, event):
        raise HTTPException(409, "Live monitoring is enabled")

    def _apply_event(self, event):
        result = self._apply_event_tx(event)
        if self._pending_error is not None:
            exc, self._pending_error = self._pending_error, None
            raise exc
        return result

    @atomic
    def _apply_event_tx(self, event):
        if event.kind == "reset" and self.phase != "recovered":
            state = self.monitor_states.get(
                (self.incident_host_id, self.active_monitor_id)
            )
            if not (
                self.incident
                and self.incident_kind == "monitor"
                and (
                    self.active_monitor_id not in self.monitors
                    or (
                        state
                        and state["status"] == "unknown"
                        and state["detail"] == "Stale sample"
                    )
                )
            ):
                raise HTTPException(409, "Live monitoring is enabled")
            self._close_incident(
                "Manual close · evidence missing (recovery not claimed)",
                recovered=False,
            )
        before = self.phase
        if before == "ringing" and event.kind in {"answer", "hangup"}:
            self.reminder = None
        result = super()._apply_event(event)
        if before == "ringing" and self.phase in {"active", "paused"}:
            self._emit_outbox(
                "call_answered" if self.phase == "active" else "call_declined",
                self.active_monitor_id,
                {"incident_id": self.incident},
            )
        elif before == "paused" and self.phase == "ringing" and self.incident:
            self._emit_ringing()
        return result

    def reset(self):
        if not hasattr(self, "db"):
            return super().reset()
        self.phase = "standby"
        self.last_resolved = None
        self.pending = None
        self.transcript = []
        self.decision = self.triage = None
        self.attempted = False
        self.delivered = None
