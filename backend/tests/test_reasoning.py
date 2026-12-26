"""Mocked tests for DeepSeek diagnosis and read-only follow-ups."""

from __future__ import annotations

import asyncio
import json

import pytest
from nightshift.reasoning import (
    Plan,
    answer,
    confirmed_stopped_disposable_worker,
    diagnose,
)

STOPPED_FACTS = (
    '{"healthy": false, "detail": "unreachable", "managed": true, "stopped": true}'
)
RUNNING_FACTS = (
    '{"healthy": false, "detail": "HTTP 503", "managed": true, "stopped": false}'
)
UNMANAGED_FACTS = (
    '{"healthy": false, "detail": "unreachable", "managed": false, "stopped": true}'
)


class FakeProvider:
    def __init__(self, content, *, payload=None):
        self.content = content
        self.payload = payload
        self.calls = []

    async def post(self, path, **kwargs):
        self.calls.append((path, kwargs))
        if self.payload is not None:
            return self.payload
        return {"choices": [{"message": {"content": self.content}}]}


def run(coro):
    return asyncio.run(coro)


def plan_json(**overrides):
    body = {
        "brief": "The disposable demo worker has stopped.",
        "action": "restart_worker",
        "confidence": 0.91,
    }
    body.update(overrides)
    return json.dumps(body)


def test_diagnose_restart_only_when_stopped_disposable_worker():
    provider = FakeProvider(plan_json())
    plan = run(diagnose(provider, STOPPED_FACTS))
    assert plan == Plan(
        brief="The disposable demo worker has stopped.",
        action="restart_worker",
        confidence=0.91,
    )
    path, kwargs = provider.calls[0]
    assert path == "/v2/chat/completions"
    body = kwargs["json"]
    assert body["model"] == "deepseekv4.1-flash-1214"
    assert body["reasoning_effort"] == "none"
    assert body["response_format"]["type"] == "json_schema"
    user = json.loads(body["messages"][1]["content"])
    assert user == {"facts": STOPPED_FACTS}
    assert "never authorize" in body["messages"][0]["content"]


def test_diagnose_escalate_when_worker_not_confirmed_stopped():
    provider = FakeProvider(
        plan_json(
            brief="The worker is unhealthy and needs a human check.",
            action="escalate",
            confidence=0.7,
        )
    )
    plan = run(diagnose(provider, RUNNING_FACTS))
    assert plan.action == "escalate"


@pytest.mark.parametrize("facts", [RUNNING_FACTS, UNMANAGED_FACTS, "CPU is at 99%."])
def test_diagnose_rejects_restart_without_confirmed_stop(facts):
    provider = FakeProvider(plan_json())
    with pytest.raises(ValueError):
        run(diagnose(provider, facts))


@pytest.mark.parametrize(
    "content",
    [
        "not json",
        "[]",
        '{"brief": "Worker stopped.", "action": "restart_worker"}',
        plan_json(extra=True),
        plan_json(action="restart_nginx"),
        plan_json(action="wipe_logs"),
        plan_json(confidence=1.5),
        plan_json(confidence=-0.1),
        plan_json(confidence=float("nan")),
        plan_json(confidence=True),
        plan_json(brief=""),
        plan_json(brief="One. Two. Three."),
        plan_json(brief="Run `systemctl restart worker` now."),
        '```json\n{"brief": "Stopped.", "action": "escalate", "confidence": 0.2}\n```',
        '{"brief": "Stopped.", "brief": "Again.", "action": "escalate", "confidence": 0.2}',
    ],
)
def test_diagnose_fail_closed_on_bad_model_output(content):
    provider = FakeProvider(content)
    with pytest.raises(ValueError):
        run(diagnose(provider, STOPPED_FACTS))


@pytest.mark.parametrize(
    "payload",
    [
        {},
        {"choices": []},
        {"choices": [{"message": {}}]},
        {"choices": [{"message": {"content": None}}]},
        {"choices": [{"message": {"content": "   "}}]},
    ],
)
def test_diagnose_fail_closed_on_bad_response_shape(payload):
    provider = FakeProvider("", payload=payload)
    with pytest.raises(ValueError):
        run(diagnose(provider, STOPPED_FACTS))


def test_diagnose_rejects_empty_facts_without_calling_provider():
    provider = FakeProvider(plan_json())
    with pytest.raises(ValueError):
        run(diagnose(provider, "  "))
    assert provider.calls == []


def test_answer_returns_short_read_only_voice_reply():
    provider = FakeProvider("The disposable worker is stopped and the health check failed.")
    text = run(
        answer(
            provider,
            STOPPED_FACTS,
            [{"speaker": "Nightshift", "text": "The worker looks down."}],
            "what happened?",
        )
    )
    assert text == "The disposable worker is stopped and the health check failed."
    path, kwargs = provider.calls[0]
    assert path == "/v2/chat/completions"
    body = kwargs["json"]
    assert body["model"] == "deepseekv4.1-flash-1214"
    user = json.loads(body["messages"][1]["content"])
    assert user["question"] == "what happened?"
    assert user["facts"] == STOPPED_FACTS
    assert "read-only" in body["messages"][0]["content"]
    assert "Hinglish" in body["messages"][0]["content"]


def test_answer_supports_hinglish_question_and_reply():
    provider = FakeProvider("Worker ruk gaya hai, health check fail ho raha hai.")
    text = run(answer(provider, STOPPED_FACTS, [], "kya hua, status batao"))
    assert "Worker ruk gaya hai" in text
    user = json.loads(provider.calls[0][1]["json"]["messages"][1]["content"])
    assert user["question"] == "kya hua, status batao"


@pytest.mark.parametrize(
    "content",
    [
        "",
        "   ",
        "Line one.\nLine two.",
        "See `systemctl status worker`.",
        "Run sudo systemctl restart worker.",
        "I will restart the worker now.",
        "One. Two. Three.",
        "x" * 241,
    ],
)
def test_answer_fail_closed_on_unsafe_or_invalid_output(content):
    provider = FakeProvider(content)
    with pytest.raises(ValueError):
        run(answer(provider, STOPPED_FACTS, [], "what happened?"))


def test_answer_rejects_bad_inputs_without_calling_provider():
    provider = FakeProvider("The worker is stopped.")
    with pytest.raises(ValueError):
        run(answer(provider, STOPPED_FACTS, [], " "))
    with pytest.raises(ValueError):
        run(answer(provider, STOPPED_FACTS, "nope", "status?"))
    with pytest.raises(ValueError):
        run(answer(provider, STOPPED_FACTS, ["bad"], "status?"))
    assert provider.calls == []


def test_confirmed_stop_requires_managed_and_stopped():
    assert confirmed_stopped_disposable_worker(STOPPED_FACTS)
    assert confirmed_stopped_disposable_worker(
        "managed=true stopped=true healthy=false disposable demo worker"
    )
    assert not confirmed_stopped_disposable_worker(RUNNING_FACTS)
    assert not confirmed_stopped_disposable_worker(UNMANAGED_FACTS)
    assert not confirmed_stopped_disposable_worker("disposable worker is still running")
