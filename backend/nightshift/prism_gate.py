"""Only named sandbox actions exist. The model can veto, never grant access."""

import asyncio
import logging
import re
import time
from dataclasses import dataclass

import httpx

from .monitors import redact_secrets

logger = logging.getLogger(__name__)

REPAIRS = {
    "worker_down": ("restart_worker", "Restart worker"),
    "nginx_502": ("restart_nginx", "Restart Nginx"),
    "cpu_99": ("restart_worker", "Restart worker"),
    "disk_100": ("clear_demo_cache", "Clear demo cache"),
}
APPROVE = {
    "approve",
    "confirm",
    "yes",
    "yes approve",
    "haan",
    "haan kar de",
    "haan restart kar de",
    "हाँ",
    "हां",
    "हाँ कर दे",
    "हाँ restart कर दे",
    "हां restart कर दे",
    "मी मंजुरी देतो",
    "मी मंजुरी देते",
    "ஒப்புதல் அளிக்கிறேன்",
    "நான் ஒப்புதல் அளிக்கிறேன்",
}
DENY = {
    "deny",
    "no",
    "cancel",
    "stop",
    "nahi",
    "नहीं",
    "नही",
    "रद्द करा",
    "मंजुरी देऊ नका",
    "ரத்து செய்",
    "ரத்து செய்யுங்கள்",
}
INSPECT = {
    "check status",
    "check logs",
    "check the logs",
    "show me the logs",
    "what's wrong",
    "what went wrong",
    "what is the status",
    "what's the status",
    "क्या हुआ",
    "क्या हुआ है",
    "status बताओ",
    "logs check करो",
    "status",
    "inspect",
    "what happened",
    "last deploy ki wajah se hua kya check kar",
    "logs dikhao",
    "check kar",
    "चेक कर",
    "logs दिखाओ",
    "स्थिती तपासा",
    "लॉग दाखवा",
    "நிலையைச் சரிபார்க்கவும்",
    "பதிவுகளைக் காட்டு",
}


@dataclass
class Decision:
    tier: str
    action: str | None
    source: str = "Local rules"
    probabilities: dict | None = None
    latency_ms: int | None = None

    @property
    def audit_source(self):
        if self.latency_ms is None:
            return self.source
        return f"{self.source} · {self.latency_ms} ms"


def normalize(text):
    return re.sub(r"\s+", " ", text.lower().replace(",", " ")).strip(" .?!।")


def propose(scenario, text):
    phrase = normalize(text)
    action, label = REPAIRS[scenario]
    phrase = phrase.removeprefix("please ").removesuffix(" please")
    if scenario == "worker_down" and phrase.startswith(
        (
            "why ",
            "what ",
            "when ",
            "how ",
            "did ",
            "is ",
            "was ",
            "kya ",
            "kyun ",
            "क्या ",
            "क्यों ",
        )
    ):
        # Questions can only enter the read-only path. Prism still vets the full request.
        return Decision("safe", "inspect")
    if phrase in INSPECT:
        return Decision("safe", "inspect")
    requests = {label.lower(), "fix it", "recover service", "इसे ठीक करो"}
    if scenario == "nginx_502":
        requests.update(
            {
                "haan restart nginx kar de",
                "restart nginx kar de",
                "restart nginx ex",
                "restart engine x",
                "restart enginex",
                "restartengine x",
                "restart nginx कर दे",
                "nginx restart कर दो",
                "restart nginx कर दो",
                "can you restart nginx",
                "restart the nginx service",
                "nginx restart kar de",
                "हाँ restart nginx कर दे",
                "हाँ restart nginx कर दें",
                "हां restart nginx कर दें",
                "हां restart nginx कर दे",
                "nginx restart कर दे",
                "systemctl restart nginx",
            }
        )
    if phrase in requests:
        return Decision("confirm", action)
    return Decision("block", None)


async def classify(scenario, text, provider, *, timeout=7):
    decision = propose(scenario, text)
    if not provider:
        return decision
    return await _vet(decision, provider, scenario, text, timeout=timeout)


async def classify_monitor_action(intent, text, provider, scope):
    if not provider:
        return Decision("block", None, "Prism unavailable")
    tier = "confirm" if intent in ("remove_monitor", "pause_monitor") else "safe"
    return await _vet(
        Decision(tier, intent),
        provider,
        "monitor_config",
        text,
        timeout=8,
        scope=redact_secrets(scope),
        monitor=True,
    )


async def _vet(decision, provider, scenario, text, *, timeout, **options):
    utterance = redact_secrets(text)
    started = time.perf_counter()
    try:
        probs, destructive, reversible = await asyncio.wait_for(
            provider.score(scenario, utterance, decision.action, **options), timeout
        )
        elapsed = round((time.perf_counter() - started) * 1000)
        blocked = (
            decision.tier == "block"
            or destructive >= 0.5
            or reversible < 0.5
            or probs["block"] >= 0.35
            or (
                not options.get("monitor")
                and decision.tier == "safe"
                and probs["safe"] < 0.8
            )
        )
    except (
        asyncio.TimeoutError,
        httpx.HTTPError,
        ValueError,
        TypeError,
        KeyError,
        IndexError,
        AttributeError,
        RuntimeError,
        OSError,
        OverflowError,
    ):
        elapsed = round((time.perf_counter() - started) * 1000)
        logger.warning('{"event":"provider_failure","operation":"prism"}')
        return Decision("block", None, "Prism unavailable", latency_ms=elapsed)
    if blocked:
        return Decision("block", None, "Prism", probs, elapsed)
    return Decision(decision.tier, decision.action, "Prism", probs, elapsed)
