"""Only named sandbox actions exist. The model can veto, never grant access."""

import re
from dataclasses import dataclass

import httpx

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
}
DENY = {"deny", "no", "cancel", "stop", "nahi", "नहीं", "नही"}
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
}


@dataclass
class Decision:
    tier: str
    action: str | None
    source: str = "Local rules"
    probabilities: dict | None = None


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


async def classify(scenario, text, provider):
    decision = propose(scenario, text)
    if not provider:
        return decision
    try:
        probs, destructive, reversible = await provider.score(
            scenario, text, decision.action
        )
    except (httpx.HTTPError, ValueError, TypeError, KeyError, IndexError):
        return Decision("block", None, "Prism unavailable")
    if (
        decision.tier == "block"
        or destructive >= 0.5
        or reversible < 0.5
        or probs["block"] >= 0.35
        or (decision.tier == "safe" and probs["safe"] < 0.8)
    ):
        return Decision("block", None, "Prism", probs)
    return Decision(decision.tier, decision.action, "Prism", probs)


async def classify_monitor_action(intent, text, provider, scope):
    tier = "confirm" if intent in ("remove_monitor", "pause_monitor") else "safe"
    if not provider:
        return Decision(tier, intent)
    try:
        probs, destructive, reversible = await provider.score(
            "monitor_config", text, intent, scope=scope, monitor=True
        )
    except (httpx.HTTPError, ValueError, TypeError, KeyError, IndexError):
        return Decision("block", None, "Prism unavailable")
    if destructive >= 0.5 or reversible < 0.5 or probs["block"] >= 0.35:
        return Decision("block", None, "Prism", probs)
    return Decision(tier, intent, "Prism", probs)
