"""Short phone replies. Never use serialized diagnostics as a speech fallback."""

import re
import time

from .monitors import redact_secrets

SCREEN_ONLY = "The details are in the transcript."
CLOSED_PROMPT = (
    "That approval is no longer active. Check the current request on screen."
)

# Defense in depth for generated prose. Raw evidence follows a separate path.
_TECHNICAL = re.compile(
    r"https?://|(?:^|\s)/[\w.-]+/|[`{}<>|\n\r]|\[redacted\]|"
    r"\b(?:traceback|exception|stderr|stack trace|log snippet|systemctl|sudo)\b|"
    r"\b\w+=\S|\b\d{4}-\d\d-\d\d[T ]\d\d:|\b(?:\d{1,3}\.){3}\d{1,3}\b",
    re.IGNORECASE,
)


def concise(text: str, fallback: str = SCREEN_ONLY, *, briefing=False) -> str:
    clean = redact_secrets(text).strip()
    if (
        not clean
        or len(clean) > (400 if briefing else 240)
        or len(clean.split()) > (44 if briefing else 28)
        or len(re.split(r"(?<=[.!?।])\s+", clean)) > 2
        or _TECHNICAL.search(text)
        or _TECHNICAL.search(clean)
    ):
        return fallback
    return clean


def speech_for(line, pending):
    """Historical lines may lack speech or refer to a superseded approval."""
    if line.get("approval_id"):
        if (
            not pending
            or pending["id"] != line["approval_id"]
            or pending["expires"] <= time.time()
        ):
            return CLOSED_PROMPT
        action = pending.get("action")
        if action in {"pause_monitor", "remove_monitor"}:
            verb = "Remove" if action == "remove_monitor" else "Pause"
            duration = pending.get("duration_sec")
            if duration:
                verb = "Snooze"
            label = concise(pending.get("label", ""), "")
            if not label or len(label.split()) > 15:
                label = f"{verb} the configured check"
                if duration:
                    label += f" for {duration} seconds"
        else:
            label = {
                "restart_worker": "Restart the demo worker",
                "restart_nginx": "Restart Nginx",
                "clear_demo_cache": "Clear the demo cache",
            }.get(action, "Proceed with the requested change")
        return f"{label}? Say confirm or cancel."
    return line.get("spoken") or SCREEN_ONLY


def fleet_summary(hosts, question):
    """Summarize structured readings without echoing process lists or diagnostics."""
    if not hosts:
        return "No hosts have reported yet."
    online = [h for h in hosts if h["online"]]
    if not online:
        return "No hosts are online. Current readings are unavailable."
    if len(hosts) > 1:
        offline = len(hosts) - len(online)
        if offline:
            verb = "is" if offline == 1 else "are"
            return f"{offline} of {len(hosts)} hosts {verb} offline. Check Monitors for details."
        return f"All {len(hosts)} hosts are online. Check Monitors for individual readings."
    host = online[0]
    if not host["metrics_available"]:
        return "The host is online. Resource readings are unavailable."
    readings = [
        ("CPU", host["cpu_pct"], r"\bcpu\b"),
        ("Memory", host["mem_pct"], r"\b(?:memory|ram)\b"),
        ("Disk", host["disk_pct"], r"\b(?:disk|storage)\b"),
    ]
    asked = [item for item in readings if re.search(item[2], question, re.IGNORECASE)]
    label, value, _ = max(asked or readings, key=lambda item: item[1])
    percent = f"{value:.1f}".removesuffix(".0")
    return f"The host is online. {label} usage is at {percent} percent."
