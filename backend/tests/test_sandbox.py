"""Unit tests for the deterministic Nightshift sandbox domain module."""

from __future__ import annotations

import re
import unittest

from nightshift.sandbox import Sandbox

EXPECTED_KEYS = {"id", "name", "status", "detail"}
VALID_STATUSES = {"healthy", "critical"}
SCENARIO_ACTIONS = {
    "nginx_502": "restart_nginx",
    "cpu_99": "restart_worker",
    "disk_100": "clear_demo_cache",
}


def _sentence_count(text: str) -> int:
    return len([part for part in re.split(r"[.!?]+", text.strip()) if part.strip()])


class SandboxTests(unittest.TestCase):
    def _assert_service_schema(self, services: list[dict[str, str]]) -> None:
        self.assertIsInstance(services, list)
        self.assertGreater(len(services), 0)
        for svc in services:
            self.assertIsInstance(svc, dict)
            self.assertEqual(set(svc.keys()), EXPECTED_KEYS)
            self.assertIn(svc["status"], VALID_STATUSES)
            self.assertTrue(svc["id"])
            self.assertTrue(svc["name"])
            self.assertTrue(svc["detail"])

    def test_initial_state_is_healthy(self) -> None:
        sandbox = Sandbox()
        self.assertIsNone(sandbox.scenario)
        services = sandbox.services()
        self._assert_service_schema(services)
        self.assertTrue(all(svc["status"] == "healthy" for svc in services))
        self.assertIn(_sentence_count(sandbox.brief()), (1, 2))
        self.assertTrue(sandbox.inspect().strip())

    def test_trigger_invalid_scenario_raises_value_error(self) -> None:
        sandbox = Sandbox()
        for invalid in ("", "unknown", "disk_full", "NGINX_502"):
            with self.subTest(scenario=invalid), self.assertRaises(ValueError):
                sandbox.trigger(invalid)
        self.assertIsNone(sandbox.scenario)

    def test_trigger_while_active_raises_runtime_error(self) -> None:
        sandbox = Sandbox()
        sandbox.trigger("nginx_502")
        with self.assertRaises(RuntimeError):
            sandbox.trigger("cpu_99")
        with self.assertRaises(RuntimeError):
            sandbox.trigger("nginx_502")
        self.assertEqual(sandbox.scenario, "nginx_502")

    def test_invalid_trigger_while_active_raises_value_error(self) -> None:
        sandbox = Sandbox()
        sandbox.trigger("disk_100")
        with self.assertRaises(ValueError):
            sandbox.trigger("invalid_scenario")
        self.assertEqual(sandbox.scenario, "disk_100")

    def test_recover_when_healthy_raises_value_error(self) -> None:
        sandbox = Sandbox()
        for action in SCENARIO_ACTIONS.values():
            with self.subTest(action=action), self.assertRaises(ValueError):
                sandbox.recover(action)
        self.assertIsNone(sandbox.scenario)

    def test_each_scenario_brief_inspect_and_recovery(self) -> None:
        for scenario, correct_action in SCENARIO_ACTIONS.items():
            with self.subTest(scenario=scenario):
                sandbox = Sandbox()
                sandbox.trigger(scenario)
                self.assertEqual(sandbox.scenario, scenario)

                services = sandbox.services()
                self._assert_service_schema(services)
                critical = [svc for svc in services if svc["status"] == "critical"]
                self.assertGreaterEqual(len(critical), 1)

                brief = sandbox.brief()
                self.assertIn(_sentence_count(brief), (1, 2))
                self.assertTrue(brief.strip())

                obs = sandbox.inspect()
                self.assertTrue(obs.strip())

                # Wrong actions are rejected without altering state.
                wrong_actions = [
                    a for a in SCENARIO_ACTIONS.values() if a != correct_action
                ] + ["wipe_logs"]
                for wrong in wrong_actions:
                    with self.assertRaises(ValueError):
                        sandbox.recover(wrong)
                self.assertEqual(sandbox.scenario, scenario)

                message = sandbox.recover(correct_action)
                self.assertIsInstance(message, str)
                self.assertTrue(message.strip())
                self.assertIsNone(sandbox.scenario)

                recovered_services = sandbox.services()
                self._assert_service_schema(recovered_services)
                self.assertTrue(
                    all(svc["status"] == "healthy" for svc in recovered_services)
                )

    def test_nginx_502_recoverable_by_restart_nginx(self) -> None:
        sandbox = Sandbox()
        sandbox.trigger("nginx_502")
        by_id = {svc["id"]: svc for svc in sandbox.services()}
        self.assertEqual(by_id["nginx"]["status"], "critical")
        self.assertIn("502", by_id["nginx"]["detail"])

        sandbox.recover("restart_nginx")
        by_id_after = {svc["id"]: svc for svc in sandbox.services()}
        self.assertEqual(by_id_after["nginx"]["status"], "healthy")
        self.assertIsNone(sandbox.scenario)

    def test_services_returns_defensive_copies(self) -> None:
        sandbox = Sandbox()
        first = sandbox.services()
        first[0]["status"] = "critical"
        first.clear()
        second = sandbox.services()
        self.assertEqual(len(second), 4)
        self.assertTrue(all(svc["status"] == "healthy" for svc in second))

    def test_can_trigger_new_scenario_after_recovery(self) -> None:
        sandbox = Sandbox()
        sandbox.trigger("cpu_99")
        sandbox.recover("restart_worker")
        sandbox.trigger("disk_100")
        self.assertEqual(sandbox.scenario, "disk_100")
        sandbox.recover("clear_demo_cache")
        self.assertIsNone(sandbox.scenario)


if __name__ == "__main__":
    unittest.main()
