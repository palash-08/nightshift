"""Nightshift API. Sandbox by default, private single-agent monitoring by opt-in."""

import asyncio
import os
from contextlib import asynccontextmanager
from pathlib import Path

from dotenv import load_dotenv
from fastapi import (
    FastAPI,
    HTTPException,
    Request,
    Response,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.staticfiles import StaticFiles

from .room import API_ERRORS, Event, Room
from .sarvam import Sarvam

ROOT = Path(__file__).resolve().parents[2]
load_dotenv(ROOT / ".env")


def create_app(provider=None, *, monitor=None):
    if monitor:
        from .monitor import Access, MonitorRoom, PromptRequest, Report, RevisionRequest

        room = MonitorRoom(provider, monitor)
    else:
        room = Room(provider)

    @asynccontextmanager
    async def lifespan(app):
        if monitor:
            task = asyncio.create_task(room.watch())
        try:
            yield
        finally:
            if monitor:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
                await room.close()

    app = FastAPI(lifespan=lifespan)
    if monitor:
        app.add_middleware(Access, settings=monitor)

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

        @app.post("/api/monitors/prompt")
        async def prompt_monitor(data: PromptRequest):
            return await room.prompt(data.text, data.revision)

        @app.post("/api/monitors/{monitor_id}/pause")
        async def pause_monitor(monitor_id: str, data: RevisionRequest | None = None):
            return await room.request_monitor_change(
                monitor_id, "pause_monitor", data.revision if data else None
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

    app.state.room = room

    @app.get("/api/state")
    async def state():
        async with room.lock:
            room.expire()
            return room.snapshot()

    @app.post("/api/events")
    async def event(data: Event):
        return await room.apply(data)

    @app.websocket("/api/live")
    async def live(ws: WebSocket):
        if ws.headers.get("origin") and ws.headers["origin"].split("://")[
            -1
        ] != ws.headers.get("host"):
            await ws.close(code=1008)
            return
        await ws.accept()
        changed = asyncio.Event()
        room.listeners.add(changed)
        disconnected = asyncio.create_task(ws.receive())
        try:
            while not disconnected.done():
                async with room.lock:
                    room.expire()
                    changed.clear()
                    snapshot = room.snapshot()
                await ws.send_json(snapshot)
                while not changed.is_set() and not disconnected.done():
                    try:
                        await asyncio.wait_for(changed.wait(), 1)
                    except asyncio.TimeoutError:
                        async with room.lock:
                            room.expire()
        except (WebSocketDisconnect, OSError):
            pass
        finally:
            room.listeners.discard(changed)
            disconnected.cancel()

    @app.post("/api/transcribe")
    async def transcribe(request: Request):
        mime = request.headers.get("content-type", "").split(";")[0]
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
            raise HTTPException(502, "Transcription failed. Try typing.")

    @app.get("/api/speech/{line_id}")
    async def speech(line_id: str):
        line = next(
            (
                l
                for l in room.transcript
                if l["id"] == line_id and l["speaker"] == "Nightshift"
            ),
            None,
        )
        if not line or not provider:
            raise HTTPException(404)
        try:
            return Response(await provider.speak(line["text"]), media_type="audio/wav")
        except API_ERRORS:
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
