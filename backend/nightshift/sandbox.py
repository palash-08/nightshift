"""Deterministic in-memory incident sandbox for Nightshift demos."""

from __future__ import annotations

from dataclasses import dataclass

__all__ = ["Sandbox"]


@dataclass(frozen=True)
class _ServiceState:
    id: str
    name: str
    status: str
    detail: str

    def to_dict(self) -> dict[str, str]:
        return {
            "id": self.id,
            "name": self.name,
            "status": self.status,
            "detail": self.detail,
        }


@dataclass(frozen=True)
class _ScenarioSpec:
    recovery_action: str
    brief: str
    inspect: str
    recovery_message: str
    service_overrides: dict[str, _ServiceState]


_BASE_SERVICES: tuple[_ServiceState, ...] = (
    _ServiceState(
        id="nginx",
        name="Nginx",
        status="healthy",
        detail="200 OK; reverse proxy serving normally",
    ),
    _ServiceState(
        id="api",
        name="API Container",
        status="healthy",
        detail="Up; responding within normal latency",
    ),
    _ServiceState(
        id="postgres",
        name="Postgres",
        status="healthy",
        detail="Up; accepting connections",
    ),
    _ServiceState(
        id="disk_cpu",
        name="Disk / CPU",
        status="healthy",
        detail="CPU 12%; disk 38% used",
    ),
)

_HEALTHY_BRIEF = "All services are healthy and running normally. No action is needed."
_HEALTHY_INSPECT = (
    "All monitored services report healthy status. "
    "Nginx is serving 200 OK, API and Postgres are responsive, CPU is 12%, and disk is 38% used."
)

_SCENARIOS: dict[str, _ScenarioSpec] = {
    "nginx_502": _ScenarioSpec(
        recovery_action="restart_nginx",
        brief=(
            "Nginx is returning 502 Bad Gateway after losing its upstream socket connection. "
            "Restarting Nginx should restore traffic right away."
        ),
        inspect=(
            "Nginx is returning HTTP 502 Bad Gateway on proxied requests due to a stale upstream socket. "
            "API container and Postgres are healthy, CPU is 12%, and disk is 38% used."
        ),
        recovery_message="Restarted Nginx. All services are healthy again.",
        service_overrides={
            "nginx": _ServiceState(
                id="nginx",
                name="Nginx",
                status="critical",
                detail="502 Bad Gateway; stale upstream socket",
            ),
        },
    ),
    "cpu_99": _ScenarioSpec(
        recovery_action="restart_worker",
        brief=(
            "CPU usage is pinned at 99% due to a runaway background worker. "
            "Restarting the worker should bring load back to normal."
        ),
        inspect=(
            "CPU is saturated at 99% by a runaway background worker process. "
            "Nginx, API container, Postgres, and disk usage (38%) remain healthy."
        ),
        recovery_message="Restarted background worker. CPU load normalized and all services are healthy.",
        service_overrides={
            "disk_cpu": _ServiceState(
                id="disk_cpu",
                name="Disk / CPU",
                status="critical",
                detail="CPU 99%; runaway background worker loop",
            ),
        },
    ),
    "disk_100": _ScenarioSpec(
        recovery_action="clear_demo_cache",
        brief=(
            "Disk usage has hit 100% because the demo cache filled up. "
            "Clearing the demo cache should free enough space immediately."
        ),
        inspect=(
            "Disk utilization is at 100% with the demo cache directory consuming available space. "
            "Nginx, API container, Postgres, and CPU usage (12%) remain healthy."
        ),
        recovery_message="Cleared demo cache. Disk space recovered and all services are healthy.",
        service_overrides={
            "disk_cpu": _ServiceState(
                id="disk_cpu",
                name="Disk / CPU",
                status="critical",
                detail="Disk 100%; demo cache directory full",
            ),
        },
    ),
}


class Sandbox:
    """In-memory server simulator supporting deterministic chaos and recovery."""

    def __init__(self) -> None:
        self._scenario: str | None = None

    @property
    def scenario(self) -> str | None:
        return self._scenario

    def trigger(self, scenario: str) -> None:
        if scenario not in _SCENARIOS:
            valid = ", ".join(_SCENARIOS)
            raise ValueError(
                f"Unknown scenario {scenario!r}. Expected one of: {valid}."
            )
        if self._scenario is not None:
            raise RuntimeError(f"Scenario {self._scenario!r} is already active.")
        self._scenario = scenario

    def services(self) -> list[dict[str, str]]:
        overrides = (
            _SCENARIOS[self._scenario].service_overrides
            if self._scenario is not None
            else {}
        )
        return [overrides.get(svc.id, svc).to_dict() for svc in _BASE_SERVICES]

    def brief(self) -> str:
        if self._scenario is None:
            return _HEALTHY_BRIEF
        return _SCENARIOS[self._scenario].brief

    def inspect(self) -> str:
        if self._scenario is None:
            return _HEALTHY_INSPECT
        return _SCENARIOS[self._scenario].inspect

    def recover(self, action: str) -> str:
        if self._scenario is None:
            raise ValueError("No active scenario to recover.")
        spec = _SCENARIOS[self._scenario]
        if action != spec.recovery_action:
            raise ValueError(
                f"Action {action!r} is not valid for scenario {self._scenario!r}; "
                f"expected {spec.recovery_action!r}."
            )
        self._scenario = None
        return spec.recovery_message
