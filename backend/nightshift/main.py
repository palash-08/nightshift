"""One shared demo room per process. No SSH, local commands or production targets."""

import asyncio
import os
import time
from pathlib import Path
from typing import Literal
from uuid import uuid4

import httpx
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
from pydantic import BaseModel, Field

from .prism_gate import APPROVE, DENY, REPAIRS, classify, normalize
from .sandbox import Sandbox
from .sarvam import Sarvam

ROOT = Path(__file__).resolve().parents[2]
load_dotenv(ROOT / ".env")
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
        if scenario not in REPAIRS or self.sandbox.scenario:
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


def create_app(provider=None):
    app = FastAPI()
    room = Room(provider)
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
app = create_app(Sarvam(key) if key else None)
