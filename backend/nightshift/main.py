"""Nightshift API. Sandbox by default, private monitoring by opt-in."""

import asyncio
import logging
import os
import re
import secrets
import sqlite3
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import urlsplit

from dotenv import load_dotenv
from fastapi import (
    FastAPI,
    HTTPException,
    Request,
    Response,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.staticfiles import StaticFiles
from starlette.datastructures import Headers, MutableHeaders

from .room import API_ERRORS, Event, Room, report_failure
from .sarvam import Sarvam
from .speech import speech_for

logger = logging.getLogger(__name__)

ROOT = Path(__file__).resolve().parents[2]
_env_file = ROOT / ".env"
if _env_file.is_file() and os.access(_env_file, os.R_OK):
    load_dotenv(_env_file)


class BodyLimit:
    """Bound actual API bytes, including requests with chunked transfer encoding."""

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or not scope["path"].startswith("/api/"):
            return await self.app(scope, receive, send)
        path = scope["path"]
        if path == "/api/transcribe":
            limit = 2_000_000
        elif path == "/api/agent/report" and scope.get("method") == "POST":
            limit = 131072
        else:
            limit = 65536
        length = Headers(scope=scope).get("content-length", "0")
        too_large = JSONResponse({"detail": "Request too large."}, 413)
        if not length.isdecimal() or len(length) > 10 or int(length) > limit:
            return await too_large(scope, receive, send)
        body = bytearray()
        while True:
            msg = await receive()
            if msg["type"] == "http.disconnect":
                return
            chunk = msg.get("body", b"")
            if len(body) + len(chunk) > limit:
                return await too_large(scope, receive, send)
            body.extend(chunk)
            if not msg.get("more_body"):
                break
        consumed = False

        async def replay():
            nonlocal consumed
            if consumed:
                return await receive()
            consumed = True
            return {"type": "http.request", "body": bytes(body)}

        await self.app(scope, replay, send)


class Security:
    def __init__(self, app, authenticated):
        self.app = app
        self.authenticated = authenticated
        self.origins = {
            item.strip().lower()
            for item in os.getenv("NIGHTSHIFT_ALLOWED_ORIGINS", "").split(",")
            if item.strip()
        }
        for origin in self.origins:
            url = urlsplit(origin)
            if (
                url.scheme != "https"
                or not url.hostname
                or url.username is not None
                or origin != f"https://{url.netloc}"
                or not re.fullmatch(r"[a-z0-9.:\[\]-]+", url.netloc)
            ):
                raise ValueError(
                    "NIGHTSHIFT_ALLOWED_ORIGINS must contain HTTPS origins"
                )
            _ = url.port
        self.socket_sources = (
            " ".join(
                "wss://" + urlsplit(origin).netloc for origin in sorted(self.origins)
            )
            or "ws: wss:"
        )

    def allowed(self, scope):
        headers = Headers(scope=scope)
        origin = headers.get("origin")
        if origin is None:
            return self.authenticated or scope["type"] != "websocket"
        if self.origins:
            return origin.lower() in self.origins
        host = headers.get("host", "").lower()
        if not host:
            return False
        if origin.lower() == f"https://{host}" and "x-forwarded-proto" not in headers:
            return True
        proto = (
            headers.get("x-forwarded-proto", scope.get("scheme", "http"))
            .split(",")[0]
            .strip()
            .lower()
        )
        proto = {"ws": "http", "wss": "https"}.get(proto, proto)
        return proto in {"http", "https"} and origin.lower() == f"{proto}://{host}"

    async def __call__(self, scope, receive, send):
        if scope["type"] not in {"http", "websocket"}:
            return await self.app(scope, receive, send)
        started = False

        async def secure_send(message):
            nonlocal started
            if message["type"] in {
                "http.response.start",
                "websocket.http.response.start",
                "websocket.accept",
            }:
                started = True
                headers = MutableHeaders(scope=message)
                headers.update(
                    {
                        "X-Content-Type-Options": "nosniff",
                        "X-Frame-Options": "DENY",
                        "Referrer-Policy": "no-referrer",
                        "Permissions-Policy": "microphone=(self)",
                        "Content-Security-Policy": (
                            f"default-src 'self'; connect-src 'self' {self.socket_sources}; "
                            "media-src 'self' blob: data:; img-src 'self' blob: data:; "
                            "style-src 'self' 'unsafe-inline'; object-src 'none'; "
                            "base-uri 'self'; frame-ancestors 'none'"
                        ),
                    }
                )
                if scope["path"].startswith("/api/"):
                    headers["Cache-Control"] = "no-store"
            await send(message)

        if (
            scope["type"] == "websocket" or scope["path"].startswith("/api/")
        ) and not self.allowed(scope):
            if scope["type"] == "websocket":
                return await send({"type": "websocket.close", "code": 1008})
            return await JSONResponse({"detail": "Origin mismatch"}, 403)(
                scope, receive, secure_send
            )
        try:
            await self.app(scope, receive, secure_send)
        except Exception as exc:  # noqa: BLE001 - final ASGI boundary keeps errors private
            logger.error(
                '{"event":"%s","error":"%s"}',
                "database_error" if isinstance(exc, sqlite3.Error) else "request_error",
                type(exc).__name__,
            )
            if scope["type"] == "websocket":
                await send({"type": "websocket.close", "code": 1011})
            elif not started:
                await JSONResponse({"detail": "Internal server error."}, 500)(
                    scope, receive, secure_send
                )


def create_app(provider=None, *, monitor=None):
    if monitor:
        from .monitor import (
            DEMO_SESSION_TTL,
            OPERATOR,
            SESSION_COOKIE,
            SESSION_TTL,
            Access,
            AuthFailures,
            BriefingRequest,
            DurableGraphRequest,
            InvestigationRequest,
            LoginRequest,
            MonitorRoom,
            PromptRequest,
            ReminderRequest,
            Report,
            RevisionRequest,
            UnpauseRequest,
        )
        from .monitors import MonitorRequest

        try:
            room = MonitorRoom(provider, monitor)
        except sqlite3.Error as exc:
            logger.error(
                '{"event":"database_error","operation":"startup","error":"%s"}',
                type(exc).__name__,
            )
            raise RuntimeError("Could not open monitoring database.") from None
    else:
        room = Room(provider)

    def watcher_finished(task):
        if not task.cancelled():
            error = task.exception()
            logger.error(
                '{"event":"watcher_terminated","error":"%s"}', type(error).__name__
            )

    @asynccontextmanager
    async def lifespan(app):
        if isinstance(provider, Sarvam):
            provider.open()
        if monitor:
            task = asyncio.create_task(room.watch())
            app.state.watcher = task
            task.add_done_callback(watcher_finished)
        try:
            yield
        finally:
            if monitor:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
                await room.close()
            if isinstance(provider, Sarvam):
                await provider.close()

    app = FastAPI(lifespan=lifespan)
    app.add_middleware(BodyLimit)
    if monitor:
        failures = AuthFailures()
        app.add_middleware(Access, room=room, failures=failures)
    app.add_middleware(Security, authenticated=bool(monitor))

    @app.exception_handler(RequestValidationError)
    async def invalid_request(request, exc):
        # Even an extra field name in a validation location may be sensitive.
        if request.scope["path"] == "/api/auth/login":
            return JSONResponse({"detail": "Invalid sign-in request."}, 422)
        # Never echo raw inputs (credentials or unencodable NaN/Infinity).
        return JSONResponse(
            {
                "detail": [
                    {"loc": e["loc"], "type": e["type"], "msg": "Invalid input."}
                    for e in exc.errors()
                ]
            },
            422,
        )

    @app.api_route("/healthz", methods=["GET", "HEAD"])
    async def health():
        return {"ok": True}

    @app.api_route("/readyz", methods=["GET", "HEAD"])
    async def ready():
        ok = True
        if monitor:
            task = getattr(app.state, "watcher", None)
            try:
                ok = bool(
                    task
                    and not task.done()
                    and room.watch_ready
                    and room.db.execute("SELECT 1").fetchone() == (1,)
                )
            except sqlite3.Error:
                logger.error('{"event":"database_error","operation":"readiness"}')
                ok = False
        return JSONResponse({"ok": ok}, 200 if ok else 503)

    demo_login = bool(monitor and os.getenv("NIGHTSHIFT_DEMO_LOGIN") == "1")

    def session_status(authenticated, via_cookie, role=None):
        effective_role = (
            role if (monitor and authenticated and role in {"operator", "demo"}) else None
        )
        if monitor and authenticated and effective_role is None:
            effective_role = "operator"
        return {
            "authenticated": authenticated,
            "auth_required": bool(monitor),
            "username": (
                ("demo" if effective_role == "demo" else OPERATOR)
                if monitor and authenticated
                else None
            ),
            "role": effective_role,
            "via_cookie": via_cookie,
            "demo_login": demo_login,
        }

    @app.get("/api/auth/session")
    async def session(request: Request):
        if not monitor:
            return session_status(True, False)
        return session_status(
            request.state.authenticated,
            request.state.via_cookie,
            getattr(request.state, "role", None),
        )

    if monitor:

        def session_cookie(request, response, token, max_age=SESSION_TTL):
            proto = request.headers.get("x-forwarded-proto", request.url.scheme)
            response.set_cookie(
                SESSION_COOKIE,
                token,
                max_age=max_age if token else 0,
                path="/",
                secure=proto.split(",")[0].strip().lower() == "https",
                httponly=True,
                samesite="strict",
            )

        @app.post("/api/auth/login")
        async def login(data: LoginRequest, request: Request, response: Response):
            if failures.throttled(request.scope):
                raise HTTPException(
                    429, "Too many attempts", headers={"Retry-After": "30"}
                )
            valid_user = secrets.compare_digest(
                data.username.encode(), OPERATOR.encode()
            )
            valid_password = secrets.compare_digest(
                data.password.encode(), monitor.password.encode()
            )
            if not (valid_user and valid_password):
                failures.throttled(request.scope, record_failure=True)
                raise HTTPException(401, "Invalid username or password.")
            session_cookie(request, response, room.create_session("operator"))
            return session_status(True, True, "operator")

        @app.post("/api/auth/demo")
        async def demo_signin(request: Request, response: Response):
            if not demo_login:
                raise HTTPException(404, "Demo sign-in is disabled.")
            session_cookie(
                request,
                response,
                room.create_session("demo"),
                max_age=DEMO_SESSION_TTL,
            )
            return session_status(True, True, "demo")

        @app.post("/api/auth/logout")
        async def logout(request: Request, response: Response):
            token = request.cookies.get(SESSION_COOKIE)
            if token:
                room.revoke_session(token)
            session_cookie(request, response, "")
            return {"ok": True}

        @app.post("/api/agent/report")
        async def report(data: Report):
            async with room.lock:
                return room.receive(data)

        @app.get("/api/monitors")
        async def list_monitors():
            async with room.lock:
                return {
                    "config_version": room.config_version,
                    "monitors": room._monitor_views(),
                }

        @app.post("/api/monitors")
        async def add_monitor(data: MonitorRequest, revision: str | None = None):
            return await room.add_monitor(data, revision=revision)

        @app.post("/api/briefing")
        async def briefing(data: BriefingRequest | None = None):
            return await room.briefing(data.lang if data else "en-IN")

        @app.post("/api/monitors/prompt")
        async def prompt_monitor(data: PromptRequest, request: Request):
            return await room.prompt(
                data.text,
                data.revision,
                read_only=(getattr(request.state, "role", "operator") == "demo"),
            )

        @app.post("/api/monitors/{monitor_id}/pause")
        async def pause_monitor(monitor_id: str, data: RevisionRequest | None = None):
            return await room.request_monitor_change(
                monitor_id,
                "pause_monitor",
                data.revision if data else None,
                data.duration_sec if data else 0,
            )

        @app.post("/api/monitors/{monitor_id}/resume")
        async def resume_monitor(monitor_id: str, data: RevisionRequest | None = None):
            return await room.request_monitor_change(
                monitor_id, "resume_monitor", data.revision if data else None
            )

        @app.delete("/api/monitors/{monitor_id}")
        async def delete_monitor(monitor_id: str, revision: str | None = None):
            return await room.request_monitor_change(
                monitor_id, "remove_monitor", revision
            )

        @app.get("/api/orchestrator/outbox")
        async def orchestrator_outbox(after: int = 0, limit: int = 50):
            async with room.lock:
                return room.outbox_after(after, limit)

        @app.get("/api/orchestrator/facts/{incident_id}")
        async def orchestrator_facts(incident_id: str):
            async with room.lock:
                return room.orchestrator_facts(incident_id)

        @app.post("/api/orchestrator/investigation")
        async def orchestrator_investigation(data: InvestigationRequest):
            async with room.lock:
                return room.apply_investigation(data)

        @app.post("/api/orchestrator/reminder")
        async def orchestrator_reminder(data: ReminderRequest):
            async with room.lock:
                return room.apply_reminder(data)

        @app.post("/api/orchestrator/unpause")
        async def orchestrator_unpause(data: UnpauseRequest):
            async with room.lock:
                return room.apply_unpause(data)

        @app.post("/api/orchestrator/graph")
        async def orchestrator_graph(data: DurableGraphRequest):
            async with room.lock:
                return room.update_durable_graph(data)

    app.state.room = room

    @app.get("/api/state")
    async def state():
        async with room.lock:
            room.expire()
            return room.snapshot()

    @app.get("/api/export/postmortem")
    async def export_postmortem():
        async with room.lock:
            room.expire()
            return room.postmortem()

    @app.post("/api/events")
    async def event(data: Event):
        return await room.apply(data)

    @app.websocket("/api/live")
    async def live(ws: WebSocket):
        if len(room.listeners) >= 32:
            await ws.close(code=1013)
            return
        # Cookie sessions can expire or be revoked while the stream is open.
        session_token = getattr(ws.state, "session_token", None)
        changed = asyncio.Event()
        room.listeners.add(changed)
        reader = None

        async def read_until_disconnect():
            try:
                while (await ws.receive())["type"] != "websocket.disconnect":
                    pass
            finally:
                changed.set()

        try:
            await ws.accept()
            reader = asyncio.create_task(read_until_disconnect())
            while not reader.done():
                if session_token and not room.valid_session(session_token):
                    await ws.close(code=4401)
                    return
                async with room.lock:
                    room.expire()
                    changed.clear()
                    snapshot = room.snapshot()
                await asyncio.wait_for(ws.send_json(snapshot), 5)
                while not changed.is_set() and not reader.done():
                    try:
                        await asyncio.wait_for(changed.wait(), 1)
                    except asyncio.TimeoutError:
                        if session_token and not room.valid_session(session_token):
                            await ws.close(code=4401)
                            return
                        async with room.lock:
                            room.expire()
        except asyncio.TimeoutError:
            try:
                await asyncio.wait_for(ws.close(code=1013), 1)
            except (asyncio.TimeoutError, OSError, RuntimeError):
                pass
        except (WebSocketDisconnect, OSError, RuntimeError):
            pass
        finally:
            room.listeners.discard(changed)
            if reader:
                reader.cancel()
                await asyncio.gather(reader, return_exceptions=True)

    @app.post("/api/transcribe")
    async def transcribe(request: Request):
        mime = request.headers.get("content-type", "").split(";")[0].strip().lower()
        if not provider or mime not in {
            "audio/webm",
            "audio/ogg",
            "audio/mp4",
            "audio/wav",
        }:
            raise HTTPException(415, "Voice input unavailable.")
        audio = bytearray()
        async for chunk in request.stream():
            if len(audio) + len(chunk) > 2_000_000:
                raise HTTPException(413, "Clip too long.")
            audio.extend(chunk)
        try:
            return {
                "text": await provider.transcribe(
                    bytes(audio), mime, pending=room.pending is not None
                )
            }
        except API_ERRORS:
            report_failure("transcribe")
            raise HTTPException(502, "Transcription failed. Try typing.")

    def speech_line(line_id):
        line = next(
            (
                l
                for l in room.transcript
                if l["id"] == line_id and l["speaker"] == "Nightshift"
            ),
            None,
        )
        if (
            not line
            and monitor
            and room.latest_briefing
            and room.latest_briefing["id"] == line_id
        ):
            line = room.latest_briefing
        if line:
            return {
                key: line.get(key)
                for key in (
                    "id",
                    "text",
                    "spoken",
                    "lang",
                    "approval_id",
                    "approval_expires",
                )
            }

    @app.get("/api/speech/{line_id}")
    async def speech(line_id: str):
        line = speech_line(line_id)
        if not line or not provider:
            raise HTTPException(404)
        try:
            kwargs = {"lang": line["lang"]} if line["lang"] else {}
            spoken = speech_for(line, room.pending)
            audio = await provider.speak(spoken, **kwargs)
            current = speech_line(line_id)
            if current != line or speech_for(current, room.pending) != spoken:
                raise HTTPException(
                    409, "That reply is no longer current. Check the latest message."
                )
            return Response(audio, media_type="audio/wav")
        except API_ERRORS:
            report_failure("speech")
            raise HTTPException(502, "Speech unavailable.")

    dist = ROOT / "frontend/dist"
    if dist.is_dir():
        app.mount("/", StaticFiles(directory=dist, html=True))
    return app


key = os.getenv("SARVAM_API_KEY")
settings = None
mode = os.getenv("NIGHTSHIFT_MONITOR", "0")
if mode not in ("0", "1"):
    raise ValueError("Set NIGHTSHIFT_MONITOR to 0 or 1")
if mode == "1":
    from .monitor import Settings

    settings = Settings.from_env()
app = create_app(Sarvam(key) if key else None, monitor=settings)
