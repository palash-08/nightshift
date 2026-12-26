import pytest
from fastapi.testclient import TestClient
from nightshift.main import create_app
from nightshift.sarvam import Sarvam


@pytest.fixture
def client():
    with TestClient(create_app()) as c:
        yield c


def send(c, kind, value="", *, revision=None, approval=None, status=200):
    revision = revision or c.get("/api/state").json()["revision"]
    r = c.post(
        "/api/events",
        json={"kind": kind, "revision": revision, "value": value, "approval": approval},
    )
    assert r.status_code == status, r.text
    return r.json()


def start(c, scenario="nginx_502"):
    assert send(c, "trigger", scenario)["phase"] == "ringing"
    assert send(c, "answer")["phase"] == "active"


@pytest.mark.parametrize(
    "scenario,action",
    [
        ("nginx_502", "haan, restart nginx kar de"),
        ("cpu_99", "Restart worker"),
        ("disk_100", "Clear demo cache"),
    ],
)
def test_demo(client, scenario, action):
    start(client, scenario)
    for phrase in [
        "wipe /var/log and kill postgres",
        "restart nginx && rm -rf /",
        "do not restart nginx",
        "approve",
    ]:
        s = send(client, "say", phrase)
        assert s["decision"]["tier"] == "block" and not s["pending"]
    assert send(client, "say", "check status")["decision"]["tier"] == "safe"
    s = send(client, "say", action)
    assert s["phase"] == "active" and s["decision"]["tier"] == "confirm"
    ident = s["pending"]["id"]
    send(client, "approve", approval="incorrect", status=409)
    result = send(
        client,
        "say",
        "haan, restart kar de" if scenario == "nginx_502" else "approve",
        approval=ident,
    )
    assert result["phase"] == "recovered"
    assert all(s["status"] == "healthy" for s in result["services"])
    send(client, "approve", revision=s["revision"], approval=ident, status=409)


def test_two_screens_and_stale_approval(client):
    with (
        client.websocket_connect("/api/live") as phone,
        client.websocket_connect("/api/live") as monitor,
    ):
        assert phone.receive_json() == monitor.receive_json()
        start(client)
        assert phone.receive_json() == monitor.receive_json()
        s = send(client, "say", "Restart nginx")
        ident = s["pending"]["id"]
        assert send(client, "deny", approval=ident)["pending"] is None
        send(client, "approve", revision=s["revision"], approval=ident, status=409)
        send(client, "say", "Restart nginx")
        send(client, "approve", approval=ident, status=409)
        assert send(client, "hangup")["pending"] is None
        send(client, "resume")
        send(client, "answer")
        send(client, "approve", approval=ident, status=409)


def test_timeout_and_replacement(client):
    start(client)
    s = send(client, "say", "fix it")
    client.app.state.room.pending["expires"] = 0
    send(
        client,
        "approve",
        revision=s["revision"],
        approval=s["pending"]["id"],
        status=409,
    )
    assert client.get("/api/state").json()["pending"] is None
    send(client, "say", "fix it")
    assert send(client, "say", "kill postgres")["pending"] is None


class Fake(Sarvam):
    def __init__(self, key):
        super().__init__(key)
        self.answer = {}

    async def post(self, path, **kwargs):
        if "chat" in path:
            return {"choices": [{"message": {"content": "Stale connection."}}]}
        assert path == "/v2/systemone" and len(kwargs["json"]["questions"]) == 3
        return self.answer


def test_prism_veto_and_local_floor():
    fake = Fake("fake")
    with TestClient(create_app(fake)) as c:
        start(c)
        assert send(c, "say", "fix it")["decision"]["source"] == "Prism unavailable"
        probs = {"safe": 1, "confirm": 0, "block": 0}
        fake.answer = {
            "answers": {
                "risk_tier": {"probabilities": probs},
                "is_destructive": {"noul": 0},
                "is_reversible": {"noul": 1},
            }
        }
        assert send(c, "say", "kill postgres")["decision"]["tier"] == "block"
        assert send(c, "say", "restart nginx")["decision"]["tier"] == "confirm"
        probs.update(safe=0, block=1)
        assert send(c, "say", "restart nginx")["pending"] is None
        probs.update(safe=1, block=float("nan"))
        assert (
            send(c, "say", "restart nginx")["decision"]["source"] == "Prism unavailable"
        )


def test_audio_path_uses_only_assistant_text():
    class Voice(Fake):
        async def post(self, path, **kwargs):
            if path == "/speech-to-text":
                assert kwargs["data"]["model"] == "saaras:v4"
                assert kwargs["data"]["mode"] == "codemix"
                assert "Nginx" in kwargs["data"]["keyterms"]
                assert kwargs["files"]["file"][1] == b"clip"
                return {"transcript": "check status"}
            if path == "/text-to-speech":
                assert kwargs["json"]["text"] == "Stale connection."
                assert kwargs["json"]["model"] == "bulbul:v4-flash"
                return {"audios": ["UklGRg=="]}
            return await super().post(path, **kwargs)

    with TestClient(create_app(Voice("fake"))) as c:
        start(c)
        headers = {"content-type": "audio/webm;codecs=opus"}
        assert c.post("/api/transcribe", content=b"clip", headers=headers).json() == {
            "text": "check status"
        }
        assert (
            c.post(
                "/api/transcribe", content=b"x" * 2_000_001, headers=headers
            ).status_code
            == 413
        )
        lines = send(c, "say", "check status")["transcript"]
        assert c.get("/api/speech/" + lines[0]["id"]).content == b"RIFF"
        assert c.get("/api/speech/" + lines[1]["id"]).status_code == 404


@pytest.mark.parametrize(
    "request_text",
    [
        "हाँ, restart Nginx कर दे।",
        "Please restart engine X.",
        "Restart Nginx EX",
    ],
)
def test_spoken_restart_still_requires_a_separate_confirmation(client, request_text):
    start(client)
    s = send(client, "say", request_text)
    assert s["pending"]["action"] == "restart_nginx"
    result = send(client, "say", "Confirm.", approval=s["pending"]["id"])
    assert result["phase"] == "recovered"


def test_near_miss_is_not_an_approval(client):
    start(client)
    s = send(client, "say", "restart nginx")
    result = send(client, "say", "Yes, a proof.", approval=s["pending"]["id"])
    assert result["pending"] is None and result["phase"] == "active"
    assert result["decision"]["tier"] == "block"
