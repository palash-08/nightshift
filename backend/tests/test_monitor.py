import time

import pytest
from fastapi.testclient import TestClient
from nightshift.main import create_app
from nightshift.monitor import Settings

TOKEN = "test-agent-token-000"
PASS = "test-password-000"
AUTH = ("nightshift", PASS)
REPORT = "/api/agent/report"
AGENT = {"Authorization": f"Bearer {TOKEN}"}
DOWN = {
    "healthy": False,
    "stopped": True,
    "managed": True,
    "detail": "unreachable",
    "boot_id": "a" * 32,
}
UP = dict(DOWN, healthy=True, stopped=False, detail="HTTP 200")


class AI:
    veto = False

    async def post(self, path, json):
        assert json["model"] == "deepseekv4.1-flash-1214"
        text = (
            '{"brief":"Demo worker stopped.","action":"restart_worker","confidence":0.96}'
            if "response_format" in json
            else "Two probes failed."
        )
        return {"choices": [{"message": {"content": text}}]}

    async def score(self, scenario, request, action):
        if self.veto:
            raise ValueError("Bad response")
        return (
            {"safe": 0.99, "block": 0, "confirm": 0.01}
            if action == "inspect"
            else {"safe": 0.05, "confirm": 0.93, "block": 0.02},
            0.1,
            0.94,
        )


def client(policy="assisted", db=":memory:", provider=None):
    return TestClient(
        create_app(provider or AI(), monitor=Settings(TOKEN, PASS, policy, db))
    )


def state(c):
    return c.get("/api/state", auth=AUTH).json()


def probe(c, data=DOWN):
    r = c.post(REPORT, headers=AGENT, json=data)
    assert r.status_code == 200, r.text
    return r.json()["action"]


def send(c, kind, value=""):
    s = state(c)
    r = c.post(
        "/api/events",
        auth=AUTH,
        json={
            "revision": s["revision"],
            "kind": kind,
            "value": value,
            "approval": (s["pending"] or {}).get("id"),
        },
    )
    assert r.status_code == 200, r.text
    return r.json()


def fail(c, data=DOWN):
    assert probe(c, data) is None
    assert probe(c, data) is None
    for _ in range(50):
        s = state(c)
        if s["phase"] != "investigating":
            return s
        time.sleep(0.01)
    pytest.fail("stuck investigation")


def test_isolation():
    with client() as c:
        assert c.get("/api/state").status_code == 401
        assert c.get("/api/state", headers=AGENT).status_code == 401
        assert c.post(REPORT, auth=AUTH, json=DOWN).status_code == 401
        assert (
            c.post(REPORT, headers=AGENT, json=dict(DOWN, managed=False)).status_code
            == 422
        )
        assert (
            c.post(
                "/api/events",
                auth=AUTH,
                json={
                    "kind": "trigger",
                    "value": "cpu_99",
                    "revision": state(c)["revision"],
                },
            ).status_code
            == 409
        )
        assert probe(c, UP) is None
        assert (
            c.post(REPORT, headers=AGENT, json=dict(DOWN, boot_id="b" * 32)).status_code
            == 409
        )


def test_auto_once_and_cooldown(tmp_path):
    path = str(tmp_path / "history.db")
    with client("autonomous", path) as c:
        assert fail(c)["phase"] == "verifying"
        assert probe(c) == "restart_worker"
        assert probe(c) is None
        for _ in range(2):
            assert probe(c, UP) is None
            assert state(c)["phase"] == "verifying"
        probe(c, UP)
        assert state(c)["phase"] == "recovered"
    with client("autonomous", path) as c:
        assert state(c)["audit"][0]["message"].startswith("Recovery verified")
        assert fail(c)["phase"] == "ringing"
        assert probe(c) is None


def test_interrupted_restart_not_repeated(tmp_path):
    path = str(tmp_path / "history.db")
    with client("autonomous", path) as c:
        fail(c)
        assert probe(c) == "restart_worker"
    with client("autonomous", path) as c:
        assert fail(c)["monitor"]["attempted"]
        assert probe(c) is None


def test_assisted():
    with client() as c:
        assert fail(c)["phase"] == "ringing"
        send(c, "answer")
        assert (
            send(c, "say", "Why is it down?")["transcript"][-1]["text"]
            == "Two probes failed."
        )
        assert send(c, "say", "Restart worker")["pending"]
        assert probe(c) is None
        send(c, "say", "confirm")
        assert probe(c) == "restart_worker"
        assert probe(c) is None


@pytest.mark.parametrize(
    "policy,data",
    [
        ("observe", DOWN),
        ("autonomous", dict(DOWN, managed=False, stopped=False)),
        ("autonomous", dict(DOWN, stopped=False)),
    ],
)
def test_read_only(policy, data):
    with client(policy) as c:
        assert not fail(c, data)["repair"]
        send(c, "answer")
        assert not send(c, "say", "restart worker")["pending"]
        assert probe(c, data) is None


def test_prism_unavailable():
    ai = AI()
    ai.veto = True
    with client("autonomous", provider=ai) as c:
        assert fail(c)["phase"] == "ringing"
        assert probe(c) is None


def test_recovery_cancels_action():
    with client("autonomous") as c:
        fail(c)
        assert probe(c, UP) is None
        assert probe(c) is None
        assert not state(c)["monitor"]["attempted"]


def test_lost_heartbeat_cancels_approval():
    with client() as c:
        fail(c)
        send(c, "answer")
        send(c, "say", "restart worker")
        c.app.state.room.last_seen -= 20
        assert probe(c) is None
        assert not state(c)["pending"]
        assert state(c)["phase"] == "ringing"
