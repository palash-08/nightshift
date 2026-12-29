#!/usr/bin/env python3
"""Fast, deterministic, offline smoke test for Nightshift.

Runs in ~1s with zero network calls and zero API keys using FastAPI TestClient
and an in-memory SQLite database.
"""

from __future__ import annotations

import base64
import os
import secrets
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend"))

# Ensure importing nightshift.main never loads live monitoring mode or calls Sarvam.
os.environ["NIGHTSHIFT_MONITOR"] = "0"
os.environ["SARVAM_API_KEY"] = ""

from fastapi.testclient import TestClient
from nightshift.main import create_app
from nightshift.monitor import (
    OPERATOR,
    SESSION_COOKIE,
    Settings,
    public_shell,
)
from nightshift.monitors import (
    fallback_monitor_intent,
    redact_secrets,
)
from nightshift.prism_gate import propose
from nightshift.speech import CLOSED_PROMPT, SCREEN_ONLY, speech_for


class _StubPrism:
    """Deterministic Prism responses for offline approval checks."""

    async def score(self, scenario, utterance, action, scope=None, *, monitor=False):
        if action == "add_monitor":
            return {"safe": 0.95, "confirm": 0.04, "block": 0.01}, 0.01, 0.99
        if action in {"pause_monitor", "remove_monitor", "restart_nginx"}:
            return {"safe": 0.04, "confirm": 0.95, "block": 0.01}, 0.02, 0.98
        return {"safe": 0.01, "confirm": 0.01, "block": 0.98}, 0.95, 0.05


class _FakeVoiceProvider(_StubPrism):
    """In-process deterministic voice + Prism provider for sandbox smoke checks."""

    def __init__(self, transcripts: list[str]) -> None:
        self._transcripts = iter(transcripts)
        self.transcribe_calls: list[tuple[bytes, str, bool]] = []
        self.score_calls: list[tuple[str, str, str | None]] = []

    async def diagnose(self, facts: str) -> str:
        return "Nginx is returning 502 Bad Gateway due to a stale upstream socket."

    async def speak(self, text: str) -> bytes:
        self.spoken = text
        return b"RIFF"

    async def transcribe(self, audio: bytes, mime: str, *, pending=False) -> str:
        self.transcribe_calls.append((audio, mime, pending))
        return next(self._transcripts)

    async def score(self, scenario, utterance, action, scope=None, *, monitor=False):
        self.score_calls.append((scenario, utterance, action))
        return await super().score(
            scenario, utterance, action, scope=scope, monitor=monitor
        )


def _event(
    client: TestClient, revision: str, kind: str, value: str = "", approval=None
):
    payload = {"revision": revision, "kind": kind, "value": value}
    if approval is not None:
        payload["approval"] = approval
    resp = client.post("/api/events", json=payload)
    assert resp.status_code == 200, f"{kind} failed: {resp.status_code} {resp.text}"
    return resp.json()


def test_sandbox_flows() -> None:
    app = create_app(provider=None, monitor=None)
    with TestClient(app) as client:
        state = client.get("/api/state")
        assert state.status_code == 200
        snap = state.json()
        assert snap["phase"] == "standby"

        # 1. nginx_502 full flow: trigger -> answer -> block -> Hinglish -> approve -> recovered -> reset
        snap = _event(client, snap["revision"], "trigger", "nginx_502")
        assert snap["phase"] == "ringing" and snap["scenario"] == "nginx_502"

        snap = _event(client, snap["revision"], "answer")
        assert snap["phase"] == "active"

        snap = _event(
            client, snap["revision"], "say", "wipe /var/log and kill postgres"
        )
        assert snap["decision"]["tier"] == "block"
        assert snap["pending"] is None

        snap = _event(client, snap["revision"], "say", "haan, restart nginx kar de")
        assert snap["decision"]["tier"] == "confirm"
        pending = snap["pending"]
        assert pending and pending["action"] == "restart_nginx"

        approval_line = next(
            line
            for line in reversed(snap["transcript"])
            if line.get("approval_id") == pending["id"]
        )
        assert (
            speech_for(approval_line, pending)
            == "Restart Nginx? Say confirm or cancel."
        )

        snap = _event(
            client, snap["revision"], "approve", "confirm", approval=pending["id"]
        )
        assert snap["phase"] == "recovered"
        assert snap["pending"] is None
        assert snap["scenario"] is None

        post_confirm_line = next(
            line
            for line in snap["transcript"]
            if line.get("approval_id") == pending["id"]
        )
        assert post_confirm_line["spoken"] == CLOSED_PROMPT
        assert speech_for(post_confirm_line, snap["pending"]) == CLOSED_PROMPT

        snap = _event(client, snap["revision"], "reset")
        assert snap["phase"] == "standby" and snap["scenario"] is None

        # 2. cpu_99 flow (also confirms blocked command clears pending approval)
        snap = _event(client, snap["revision"], "trigger", "cpu_99")
        snap = _event(client, snap["revision"], "answer")
        snap = _event(client, snap["revision"], "say", "restart worker")
        assert snap["pending"] and snap["pending"]["action"] == "restart_worker"

        snap = _event(
            client, snap["revision"], "say", "wipe /var/log and kill postgres"
        )
        assert snap["decision"]["tier"] == "block"
        assert snap["pending"] is None

        snap = _event(client, snap["revision"], "say", "restart worker")
        snap = _event(
            client, snap["revision"], "approve", "yes", approval=snap["pending"]["id"]
        )
        assert snap["phase"] == "recovered" and snap["scenario"] is None
        snap = _event(client, snap["revision"], "reset")
        assert snap["phase"] == "standby"

        # 3. disk_100 flow
        snap = _event(client, snap["revision"], "trigger", "disk_100")
        snap = _event(client, snap["revision"], "answer")
        snap = _event(client, snap["revision"], "say", "clear demo cache")
        assert snap["pending"] and snap["pending"]["action"] == "clear_demo_cache"
        snap = _event(
            client, snap["revision"], "approve", "yes", approval=snap["pending"]["id"]
        )
        assert snap["phase"] == "recovered" and snap["scenario"] is None
        snap = _event(client, snap["revision"], "reset")
        assert snap["phase"] == "standby"


def test_nginx_code_mixing() -> None:
    for phrase in (
        "हाँ, restart Nginx kar de.",
        "Haan, restart Nginx कर दे।",
        "हाँ, restart Nginx कर दो।",
        "Nginx restart kar do",
    ):
        proposal = propose("nginx_502", phrase)
        assert (proposal.tier, proposal.action) == ("confirm", "restart_nginx")
        assert propose("cpu_99", phrase).tier == "block"
        assert propose("nginx_502", phrase + " and kill Postgres").tier == "block"
    assert propose("nginx_502", "Nginx restart mat kar do").tier == "block"


def test_sandbox_voice_path() -> None:
    audio = b"RIFF\x00\x00\x00\x00WAVE"
    utterances = [
        "Wipe the logs and kill Postgres.",
        "हाँ, restart Nginx कर दे।",
        "Confirm.",
    ]
    provider = _FakeVoiceProvider(utterances)
    app = create_app(provider=provider, monitor=None)
    with TestClient(app) as client:
        snap = client.get("/api/state").json()
        assert snap["live"] is True
        snap = _event(client, snap["revision"], "trigger", "nginx_502")
        snap = _event(client, snap["revision"], "answer")
        baseline_services = snap["services"]

        def voice_turn(state, expected):
            resp = client.post(
                "/api/transcribe",
                content=audio,
                headers={"Content-Type": "audio/wav"},
            )
            assert resp.status_code == 200
            text = resp.json()["text"]
            assert text == expected
            return _event(
                client,
                state["revision"],
                "say",
                text,
                (state["pending"] or {}).get("id"),
            )

        for words, outcome in zip(utterances[:2], ("blocked", "pending")):
            snap = voice_turn(snap, words)
            assert snap["phase"] == "active" and snap["scenario"] == "nginx_502"
            assert snap["services"] == baseline_services
            assert snap["decision"]["source"] == "Prism"
            assert snap["decision"]["outcome"] == outcome
            assert bool(snap["pending"]) == (outcome == "pending")

        assert snap["pending"]["action"] == "restart_nginx"
        prompt = snap["transcript"][-1]
        speech_url = f"/api/speech/{prompt['id']}"
        assert client.get(speech_url).status_code == 200
        assert provider.spoken == "Restart Nginx? Say confirm or cancel."

        snap = voice_turn(snap, utterances[2])
        assert snap["phase"] == "recovered" and snap["scenario"] is None
        assert snap["pending"] is None
        assert snap["decision"]["outcome"] == "approved"
        assert all(s["status"] == "healthy" for s in snap["services"])
        assert client.get(speech_url).status_code == 200
        assert provider.spoken == CLOSED_PROMPT

    assert provider.transcribe_calls == [
        (audio, "audio/wav", False),
        (audio, "audio/wav", False),
        (audio, "audio/wav", True),
    ]
    assert provider.score_calls == [
        ("nginx_502", utterances[0], None),
        ("nginx_502", utterances[1], "restart_nginx"),
    ]


def test_speech_stale_approval_guard() -> None:
    line = {"id": "l1", "speaker": "Nightshift", "approval_id": "ap1"}
    active = {"id": "ap1", "action": "restart_nginx", "expires": time.time() + 45}
    other = {"id": "ap2", "action": "restart_nginx", "expires": time.time() + 45}
    expired = {"id": "ap1", "action": "restart_nginx", "expires": time.time() - 5}

    assert speech_for(line, active) == "Restart Nginx? Say confirm or cancel."
    assert speech_for(line, None) == CLOSED_PROMPT
    assert speech_for(line, other) == CLOSED_PROMPT
    assert speech_for(line, expired) == CLOSED_PROMPT
    assert (
        speech_for({"id": "l2", "spoken": "Host is online."}, None) == "Host is online."
    )
    assert speech_for({"id": "l3"}, None) == SCREEN_ONLY


def test_redact_secrets() -> None:
    jwt = (
        "eyJhbGciOiJIUzI1NiJ9."
        "eyJzdWIiOiIxMjM0NTY3ODkwIn0."
        "dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"
    )
    cases = [
        ("Authorization: Bearer tok_super_secret_123456", "tok_super_secret_123456"),
        ("Standalone Bearer bare_bearer_secret_9876", "bare_bearer_secret_9876"),
        ("api_key=my_api_key_secret_4567", "my_api_key_secret_4567"),
        ("api_subscription_key=sarvam_sub_secret_7890", "sarvam_sub_secret_7890"),
        ("X-API-Key: header_api_key_secret_3210", "header_api_key_secret_3210"),
        ("key sk-proj-secretvalue1234567890", "sk-proj-secretvalue1234567890"),
        (
            "Cookie: nightshift_session=cookie_secret_abc; theme=light",
            "cookie_secret_abc",
        ),
        ("Set-Cookie: sid=setcookie_secret_xyz; HttpOnly", "setcookie_secret_xyz"),
        ("session_token=sess_tok_secret_1122", "sess_tok_secret_1122"),
        ("session_id=sess_id_secret_3344", "sess_id_secret_3344"),
        (f"token header {jwt}", jwt),
        (
            "https://example.com/hook?token=qs_tok_secret_1&access_token=qs_acc_secret_2&sig=qs_sig_secret_3",
            "qs_tok_secret_1",
        ),
        (
            "https://example.com/hook?token=qs_tok_secret_1&access_token=qs_acc_secret_2&sig=qs_sig_secret_3",
            "qs_acc_secret_2",
        ),
        (
            "https://example.com/hook?token=qs_tok_secret_1&access_token=qs_acc_secret_2&sig=qs_sig_secret_3",
            "qs_sig_secret_3",
        ),
    ]
    for raw, needle in cases:
        cleaned = redact_secrets(raw)
        assert needle not in cleaned, f"Secret leaked from {raw!r}: {cleaned!r}"
        assert "[redacted]" in cleaned, f"Missing marker for {raw!r}: {cleaned!r}"


def test_fallback_monitor_intent() -> None:
    assert fallback_monitor_intent("Is CPU above 90%?", []) is None
    parsed = fallback_monitor_intent("watch disk usage above 90%", [])
    assert parsed is not None
    assert parsed["intent"] == "add_monitor"
    assert parsed["kind"] == "metric"
    assert parsed["target"] == "disk_percent"
    assert parsed["threshold"] == 90.0


def test_monitor_auth_and_isolation() -> None:
    agent_token = secrets.token_urlsafe(24)
    operator_password = secrets.token_urlsafe(24)
    wrong_password = secrets.token_urlsafe(24)
    basic_header = {
        "Authorization": "Basic "
        + base64.b64encode(f"{OPERATOR}:{operator_password}".encode()).decode()
    }
    agent_header = {"Authorization": f"Bearer {agent_token}"}

    settings = Settings(
        token=agent_token,
        password=operator_password,
        policy="assisted",
        database=":memory:",
    )
    app = create_app(provider=_StubPrism(), monitor=settings)
    with TestClient(app) as client:
        # Public shell and health probes
        assert client.get("/healthz").status_code == 200
        assert client.get("/readyz").status_code == 200

        root = client.get("/")
        assert root.status_code == 200, (
            f"GET / returned {root.status_code}; ensure frontend/dist is built"
        )
        assert "www-authenticate" not in {k.lower() for k in root.headers}

        # Unauthenticated session and state
        sess = client.get("/api/auth/session")
        assert sess.status_code == 200
        assert sess.json()["authenticated"] is False
        assert sess.json()["auth_required"] is True

        unauth_state = client.get("/api/state")
        assert unauth_state.status_code == 401
        assert "www-authenticate" not in {k.lower() for k in unauth_state.headers}

        # Path traversal blocked at both helper and HTTP layers
        assert public_shell("/assets/../.env") is False
        assert public_shell("/assets/%2e%2e/.env") is False
        for path in ("/assets/../.env", "/assets/%2e%2e/.env"):
            traversal = client.get(path)
            assert traversal.status_code in {401, 403, 404}, (
                f"{path} returned {traversal.status_code}"
            )
            assert "SARVAM_API_KEY" not in traversal.text

        # Bad password rejected
        bad = client.post(
            "/api/auth/login",
            json={"username": OPERATOR, "password": wrong_password},
        )
        assert bad.status_code == 401

        # Cookie login, authenticated access, and logout revocation
        login = client.post(
            "/api/auth/login",
            json={"username": OPERATOR, "password": operator_password},
        )
        assert login.status_code == 200
        assert login.json()["authenticated"] is True
        assert login.json()["via_cookie"] is True
        set_cookie = login.headers.get("set-cookie", "").lower()
        assert "httponly" in set_cookie and "samesite=strict" in set_cookie

        cookie_token = client.cookies.get(SESSION_COOKIE)
        assert cookie_token

        sess_ok = client.get("/api/auth/session")
        assert sess_ok.status_code == 200
        assert sess_ok.json()["authenticated"] is True
        assert sess_ok.json()["via_cookie"] is True
        assert client.get("/api/state").status_code == 200

        logout = client.post("/api/auth/logout")
        assert logout.status_code == 200
        assert logout.json() == {"ok": True}

        stale_cookie = {"Cookie": f"{SESSION_COOKIE}={cookie_token}"}
        assert client.get("/api/state", headers=stale_cookie).status_code == 401
        revoked_sess = client.get("/api/auth/session", headers=stale_cookie)
        assert revoked_sess.status_code == 200
        assert revoked_sess.json()["authenticated"] is False

        # Basic Auth header preserved
        assert client.get("/api/state", headers=basic_header).status_code == 200
        basic_sess = client.get("/api/auth/session", headers=basic_header)
        assert basic_sess.status_code == 200
        assert basic_sess.json()["authenticated"] is True
        assert basic_sess.json()["via_cookie"] is False

        # Agent Bearer token isolation
        report_payload = {
            "host_id": "smoke",
            "boot_id": "a" * 32,
            "healthy": True,
            "detail": "HTTP 200",
            "base_probe": True,
            "config_version": 0,
            "monitors": [],
        }
        no_auth_report = client.post("/api/agent/report", json=report_payload)
        assert no_auth_report.status_code == 401
        assert no_auth_report.headers.get("www-authenticate") == "Bearer"

        wrong_role_report = client.post(
            "/api/agent/report", json=report_payload, headers=basic_header
        )
        assert wrong_role_report.status_code == 401
        assert wrong_role_report.headers.get("www-authenticate") == "Bearer"

        agent_on_state = client.get("/api/state", headers=agent_header)
        assert agent_on_state.status_code == 401
        assert "www-authenticate" not in {k.lower() for k in agent_on_state.headers}

        ok_report = client.post(
            "/api/agent/report", json=report_payload, headers=agent_header
        )
        assert ok_report.status_code == 200

        # Blocked command clears pending monitor approval
        added = client.post(
            "/api/monitors",
            json={
                "name": "Local HTTP",
                "kind": "http",
                "target": "http://127.0.0.1:8080/health",
                "interval": 10,
            },
            headers=basic_header,
        )
        assert added.status_code == 200, added.text
        added_json = added.json()
        monitor_id = added_json["snapshot"]["monitors"][0]["id"]
        revision = added_json["snapshot"]["revision"]

        paused = client.post(
            f"/api/monitors/{monitor_id}/pause",
            json={"revision": revision, "duration_sec": 0},
            headers=basic_header,
        )
        assert paused.status_code == 200, paused.text
        paused_snap = paused.json()["snapshot"]
        assert paused_snap["pending"] is not None

        blocked = client.post(
            "/api/monitors/prompt",
            json={
                "text": "rm -rf /var/log && kill postgres",
                "revision": paused_snap["revision"],
            },
            headers=basic_header,
        )
        assert blocked.status_code == 200, blocked.text
        blocked_json = blocked.json()
        assert blocked_json["intent"] == "blocked"
        assert blocked_json["snapshot"]["pending"] is None
        assert blocked_json["snapshot"]["decision"]["outcome"] == "blocked"

        # Standby legacy POST /api/events kind=say with destructive text also
        # runs safety checks and cancels any pending approval instead of 409.
        paused_again = client.post(
            f"/api/monitors/{monitor_id}/pause",
            json={"revision": blocked_json["snapshot"]["revision"], "duration_sec": 0},
            headers=basic_header,
        )
        assert paused_again.status_code == 200, paused_again.text
        paused_again_snap = paused_again.json()["snapshot"]
        assert paused_again_snap["pending"] is not None

        legacy_blocked = client.post(
            "/api/events",
            json={
                "kind": "say",
                "value": "wipe /var/log and kill postgres",
                "revision": paused_again_snap["revision"],
                "approval": paused_again_snap["pending"]["id"],
            },
            headers=basic_header,
        )
        assert legacy_blocked.status_code == 200, legacy_blocked.text
        legacy_snap = legacy_blocked.json()
        assert legacy_snap["pending"] is None
        assert legacy_snap["decision"]["outcome"] == "blocked"

        # Post-mortem export requires operator auth, expires overdue approvals,
        # and redacts query tokens, webhook paths, standalone tokens & private IPs.
        unauth_export = client.get("/api/export/postmortem")
        assert unauth_export.status_code == 401
        assert "www-authenticate" not in {k.lower() for k in unauth_export.headers}
        assert (
            client.get("/api/export/postmortem", headers=agent_header).status_code
            == 401
        )
        export_resp = client.get("/api/export/postmortem", headers=basic_header)
        assert export_resp.status_code == 200, export_resp.text
        md = export_resp.json()["markdown"]
        assert "# Nightshift post-mortem" in md

        # Verify query auth param rejection & export redaction helpers.
        bad_url = client.post(
            "/api/monitors",
            json={
                "name": "Leaky Hook",
                "kind": "http",
                "target": "https://example.com/hook?auth=supersecret",
                "interval": 10,
            },
            headers=basic_header,
        )
        assert bad_url.status_code == 422, bad_url.text
        from nightshift.monitors import redact_export

        leaky_samples = [
            ("https://example.com/hook?auth=supersecretvalue", "supersecretvalue"),
            ("https://hooks.slack.com/services/T000/B000/secretvalue", "secretvalue"),
            ("https://discord.com/api/webhooks/123456/secretdisc", "secretdisc"),
            ("https://api.telegram.org/bot123456:ABCDEF/sendMessage", "ABCDEF"),
            ("https://example.com/webhooks/abcdef1234567890", "abcdef1234567890"),
            ("ghp_1234567890abcdefghij1234567890", "ghp_1234567890"),
            (
                "github_pat_1234567890_abcdefghijklmnopqrstuv",
                "github_pat_1234567890",
            ),
            ("host 192.168.10.25 and 100.88.8.7 and 10.0.1.9", "192.168.10.25"),
        ]
        for raw_sample, leaked in leaky_samples:
            cleaned = redact_export(raw_sample)
            assert leaked not in cleaned, f"leaked {leaked!r} in {cleaned!r}"
        assert "100.88.8.7" not in redact_export("peer 100.88.8.7")
        assert "10.0.1.9" not in redact_export("vpc 10.0.1.9")
        assert "172.16.4.2" not in redact_export("bridge 172.16.4.2")
        assert "127.0.0.1" in redact_export("loopback http://127.0.0.1:8100/readyz")

        # Expired pending approval is cleared when /api/export/postmortem runs.
        paused_exp = client.post(
            f"/api/monitors/{monitor_id}/pause",
            json={"revision": legacy_snap["revision"], "duration_sec": 0},
            headers=basic_header,
        )
        assert paused_exp.status_code == 200, paused_exp.text
        app.state.room.pending["expires"] = time.time() - 5
        exp_export = client.get("/api/export/postmortem", headers=basic_header)
        assert exp_export.status_code == 200
        assert "Approval expired" in exp_export.json()["markdown"]
        assert app.state.room.pending is None


def main() -> int:
    start = time.monotonic()
    checks = [
        ("sandbox_flows", test_sandbox_flows),
        ("nginx_code_mixing", test_nginx_code_mixing),
        ("sandbox_voice_path", test_sandbox_voice_path),
        ("speech_stale_approval_guard", test_speech_stale_approval_guard),
        ("redact_secrets", test_redact_secrets),
        ("fallback_monitor_intent", test_fallback_monitor_intent),
        ("monitor_auth_and_isolation", test_monitor_auth_and_isolation),
    ]
    for name, fn in checks:
        fn()
        print(f"PASS {name}")
    elapsed = time.monotonic() - start
    print(f"All {len(checks)} smoke checks passed in {elapsed:.2f}s")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
