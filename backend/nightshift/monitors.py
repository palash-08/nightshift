"""Validated dynamic monitor definitions, limits, and offline command fallback."""

from __future__ import annotations

import ipaddress
import re
from typing import Literal
from urllib.parse import urlsplit
from uuid import uuid4

from pydantic import BaseModel, ConfigDict, Field, model_validator

MAX_MONITORS = 25
MIN_INTERVAL = 5
MAX_INTERVAL = 300
DEFAULT_INTERVAL = 10
DEFAULT_METRIC_INTERVAL = 15
MAX_LOG_BYTES = 2048
MAX_AUDIT_ROWS = 500
MAX_PROBES_PER_HOST = MAX_MONITORS

METRICS = frozenset({"cpu_percent", "memory_percent", "disk_percent"})
ALLOWED_MOUNTS = frozenset({"/", "/home", "/var", "/tmp"})
UNIT_RE = re.compile(r"^[a-zA-Z0-9@_.-]{1,80}\.service$")
NAME_RE = re.compile(r"^[a-zA-Z0-9][a-zA-Z0-9 _.:/()%-]{0,47}$")
MONITOR_ID_RE = re.compile(r"^[a-f0-9]{12,32}$")
METADATA_HOSTS = frozenset(
    {
        "169.254.169.254",
        "100.100.100.200",
        "metadata.google.internal",
        "metadata.goog",
        "fd00:ec2::254",
    }
)
UNSAFE_PROMPT = re.compile(
    r"""(?ix)
    `|```|\$\(|;\s*(?:rm|kill|curl|wget|bash|sh|sudo)
    |\b(?:rm\s+-|kill(?:all)?\b|wipe\b|truncate\b|iptables\b|ufw\b|flush\b|drop\s+table)
    |\b(?:sudo|chmod|chown|mkfs|dd\s+if=|reboot|shutdown|poweroff)\b
    |\b(?:bash|sh)\s+-c\b|/bin/(?:sh|bash)
    |\bsystemctl\s+(?:stop|disable|mask|kill|restart|reload)\b
    |\bdocker\s+(?:rm|kill|stop|exec|restart)\b
    """
)
MONITOR_HINT = re.compile(
    r"""(?ix)
    \b(?:watch|monitor|track|alert|notify|ping|probe|check|add|remove|delete|drop|stop\s+watching|unwatch|pause|mute|snooze|resume|unpause|list|showing|watching|monitors|checks|cpu|ram|memory|disk|port|tcp|http|https|systemd|service|nginx|postgres|redis|mariadb|mysql|ssh|sshd)\b
    |\b(?:dekh|nazar|hata|rok|band|chalu|dikhao|batao)\b
    |(?:देख|नज़र|हटा|रोक|बंद|चालू|दिखाओ|बताओ)
    """
)


def is_metadata_host(host: str) -> bool:
    clean = host.strip().strip("[]").rstrip(".").lower()
    if clean in METADATA_HOSTS:
        return True
    try:
        ip = ipaddress.ip_address(clean)
        if ip.is_link_local and str(ip) in METADATA_HOSTS:
            return True
        if str(ip) == "fd00:ec2::254":
            return True
    except ValueError:
        pass
    return False


def validate_http_target(raw: str) -> str:
    value = raw.strip()
    parts = urlsplit(value)
    if parts.scheme not in {"http", "https"}:
        raise ValueError("HTTP monitor URL must use http or https")
    if not parts.hostname:
        raise ValueError("HTTP monitor URL requires a host")
    if parts.username is not None or parts.password is not None:
        raise ValueError("Credentials are not allowed in monitor URLs")
    if is_metadata_host(parts.hostname):
        raise ValueError("Cloud metadata addresses cannot be monitored")
    _ = parts.port  # validates numeric port range
    return value


def validate_tcp_target(raw: str) -> str:
    value = raw.strip()
    if not value or any(ch.isspace() for ch in value) or "/" in value:
        raise ValueError("TCP target must be host:port")
    if value.startswith("["):
        end = value.find("]")
        if end == -1 or end + 2 >= len(value) or value[end + 1] != ":":
            raise ValueError("IPv6 TCP target must be [host]:port")
        host = value[1:end]
        port_text = value[end + 2 :]
    else:
        if value.count(":") != 1:
            raise ValueError("TCP target must be host:port")
        host, port_text = value.rsplit(":", 1)
    if not host or not port_text.isdigit():
        raise ValueError("TCP target must include a valid host and port")
    port = int(port_text)
    if not 1 <= port <= 65535:
        raise ValueError("TCP port must be between 1 and 65535")
    if is_metadata_host(host):
        raise ValueError("Cloud metadata addresses cannot be monitored")
    return f"[{host}]:{port}" if ":" in host else f"{host}:{port}"


def normalize_unit(raw: str) -> str:
    value = raw.strip()
    if not value:
        raise ValueError("Systemd unit name is required")
    if not value.endswith(".service") and "." not in value:
        value = f"{value}.service"
    if not UNIT_RE.fullmatch(value):
        raise ValueError("Invalid systemd service unit name")
    return value


class MonitorSpec(BaseModel):
    model_config = ConfigDict(extra="forbid")

    id: str = Field(default_factory=lambda: uuid4().hex[:12], pattern=MONITOR_ID_RE.pattern)
    name: str = Field(min_length=1, max_length=48)
    kind: Literal["http", "tcp", "metric", "systemd"]
    target: str = Field(min_length=1, max_length=256)
    interval: int = Field(default=0, ge=0, le=MAX_INTERVAL)
    threshold: float | None = None
    mount: str | None = None
    paused: bool = False

    @model_validator(mode="after")
    def validate_spec(self):
        self.name = self.name.strip()
        if not NAME_RE.fullmatch(self.name):
            raise ValueError("Monitor name contains unsupported characters")
        if self.interval == 0:
            self.interval = (
                DEFAULT_METRIC_INTERVAL if self.kind == "metric" else DEFAULT_INTERVAL
            )
        if self.interval < MIN_INTERVAL:
            raise ValueError(f"Minimum interval is {MIN_INTERVAL}s")
        if self.kind == "http":
            self.target = validate_http_target(self.target)
            self.threshold = None
            self.mount = None
        elif self.kind == "tcp":
            self.target = validate_tcp_target(self.target)
            self.threshold = None
            self.mount = None
        elif self.kind == "systemd":
            self.target = normalize_unit(self.target)
            self.threshold = None
            self.mount = None
        elif self.kind == "metric":
            metric = self.target.strip().lower()
            if metric not in METRICS:
                raise ValueError(
                    "Metric must be cpu_percent, memory_percent, or disk_percent"
                )
            self.target = metric
            if self.threshold is None:
                self.threshold = 90.0 if metric == "disk_percent" else 85.0
            if not (1 <= float(self.threshold) <= 99):
                raise ValueError("Metric threshold must be between 1 and 99")
            self.threshold = round(float(self.threshold), 1)
            if metric == "disk_percent":
                mount = (self.mount or "/").strip()
                if mount not in ALLOWED_MOUNTS:
                    raise ValueError(
                        f"Disk mount must be one of: {', '.join(sorted(ALLOWED_MOUNTS))}"
                    )
                self.mount = mount
            else:
                self.mount = None
        return self

    def agent_dict(self) -> dict:
        return {
            "id": self.id,
            "name": self.name,
            "kind": self.kind,
            "target": self.target,
            "interval": self.interval,
            "threshold": self.threshold,
            "mount": self.mount,
            "paused": self.paused,
        }


class MonitorResult(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    id: str = Field(pattern=MONITOR_ID_RE.pattern)
    healthy: bool
    detail: str = Field(min_length=1, max_length=160)
    value: float | None = None
    log: str = Field(default="", max_length=MAX_LOG_BYTES)
    checked_at: int = Field(default=0, ge=0)


def sanitize_log(text: str) -> str:
    cleaned = "".join(ch if ch == "\n" or 32 <= ord(ch) < 127 else " " for ch in text)
    return cleaned.strip()[:MAX_LOG_BYTES]


def looks_like_monitor_request(text: str) -> bool:
    return bool(MONITOR_HINT.search(text))


def is_unsafe_monitor_prompt(text: str) -> bool:
    return bool(UNSAFE_PROMPT.search(text))


def fallback_monitor_intent(text: str, monitors: list[MonitorSpec]) -> dict | None:
    """Deterministic fallback parser when no LLM provider is configured."""
    raw = text.strip()
    lower = raw.lower()
    if re.search(r"\b(list|show|what are you watching|active monitors)\b", lower):
        return {"intent": "list_monitors"}

    for verb, intent in (
        (r"(?:remove|delete|drop|stop watching|unwatch)", "remove_monitor"),
        (r"(?:pause|mute|snooze)", "pause_monitor"),
        (r"(?:resume|unpause)", "resume_monitor"),
    ):
        match = re.match(rf"(?i)^(?:please\s+)?{verb}\s+(?:the\s+)?(.+?)(?:\s+(?:monitor|check))?\.?$", raw)
        if match:
            query = match.group(1).strip().lower()
            target = _find_monitor(monitors, query)
            return {
                "intent": intent,
                "monitor_id": target.id if target else "",
                "name": match.group(1).strip()[:48],
            }

    url_match = re.search(r"(https?://\S+)", raw, re.I)
    if url_match and re.search(r"\b(watch|monitor|track|add|alert|check|ping)\b", lower):
        url = url_match.group(1).rstrip(".,;)")
        host = urlsplit(url).hostname or "HTTP check"
        interval = _extract_interval(lower, DEFAULT_INTERVAL)
        return {
            "intent": "add_monitor",
            "kind": "http",
            "target": url,
            "name": host[:48],
            "interval": interval,
        }

    tcp_match = re.search(
        r"\b(?:watch|monitor|track|add|alert|check)\b.*?\b([a-zA-Z0-9.-]+):(\d{1,5})\b",
        raw,
        re.I,
    )
    if tcp_match:
        target = f"{tcp_match.group(1)}:{tcp_match.group(2)}"
        return {
            "intent": "add_monitor",
            "kind": "tcp",
            "target": target,
            "name": f"TCP {tcp_match.group(2)}",
            "interval": _extract_interval(lower, DEFAULT_INTERVAL),
        }

    port_match = re.search(
        r"\b(?:watch|monitor|track|add|alert|check)\b.*?\bport\s+(\d{1,5})\b",
        raw,
        re.I,
    )
    if port_match:
        port = port_match.group(1)
        label = _extract_service_label(lower) or f"Port {port}"
        return {
            "intent": "add_monitor",
            "kind": "tcp",
            "target": f"127.0.0.1:{port}",
            "name": label,
            "interval": _extract_interval(lower, DEFAULT_INTERVAL),
        }

    metric_match = re.search(r"\b(cpu|ram|memory|disk)\b", lower)
    if metric_match and re.search(
        r"\b(watch|monitor|track|add|alert|above|over|hits|exceeds|>)\b", lower
    ):
        word = metric_match.group(1)
        metric = (
            "cpu_percent"
            if word == "cpu"
            else "memory_percent"
            if word in ("ram", "memory")
            else "disk_percent"
        )
        pct = re.search(r"(\d{1,2})\s*%?", lower[metric_match.end() :])
        threshold = float(pct.group(1)) if pct else (90.0 if word == "disk" else 85.0)
        mount = "/" if metric == "disk_percent" else None
        for candidate in sorted(ALLOWED_MOUNTS, key=len, reverse=True):
            if candidate != "/" and re.search(rf"(?<!\S){re.escape(candidate)}(?!\S)", lower):
                mount = candidate
                break
        label = "CPU" if word == "cpu" else "Memory" if word in ("ram", "memory") else f"Disk {mount}"
        return {
            "intent": "add_monitor",
            "kind": "metric",
            "target": metric,
            "name": label,
            "threshold": threshold,
            "mount": mount,
            "interval": _extract_interval(lower, DEFAULT_METRIC_INTERVAL),
        }

    svc_match = re.match(
        r"(?i)^(?:please\s+)?(?:watch|monitor|track|add)\s+(?:service\s+|systemd\s+)?([a-zA-Z0-9@_.-]+(?:\.service)?)(?:\s+(?:service|monitor|check))?\.?$",
        raw,
    )
    if svc_match:
        unit = svc_match.group(1)
        if unit.lower() not in {"cpu", "ram", "memory", "disk", "http", "tcp"}:
            return {
                "intent": "add_monitor",
                "kind": "systemd",
                "target": unit,
                "name": unit.removesuffix(".service")[:48],
                "interval": _extract_interval(lower, DEFAULT_INTERVAL),
            }
    return None


def find_monitor_match(monitors: list[MonitorSpec], query: str) -> MonitorSpec | None:
    return _find_monitor(monitors, query.strip().lower())


def _find_monitor(monitors: list[MonitorSpec], query: str) -> MonitorSpec | None:
    if not query:
        return None
    for m in monitors:
        if m.id == query or m.name.lower() == query or m.target.lower() == query:
            return m
    for m in monitors:
        if query in m.name.lower() or query in m.target.lower():
            return m
    return None


def _extract_interval(lower: str, default: int) -> int:
    match = re.search(r"\bevery\s+(\d+)\s*(s|sec|secs|second|seconds|m|min|mins)\b", lower)
    if not match:
        return default
    value = int(match.group(1))
    if match.group(2).startswith("m"):
        value *= 60
    return max(MIN_INTERVAL, min(MAX_INTERVAL, value))


def _extract_service_label(lower: str) -> str | None:
    for name in ("postgres", "redis", "mariadb", "mysql", "nginx", "caddy", "ssh"):
        if name in lower:
            return name.title()
    return None
