import re
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools/analytics"))
import create_posthog_dashboard as dashboard  # noqa: E402

ANALYTICS = ROOT / "edge/android/app/src/main/java/org/ethioware/echo/pilot/Analytics.kt"


def app_events():
    source = ANALYTICS.read_text(encoding="utf-8")
    block = source[source.index("val EVENTS = setOf("):source.index(")", source.index("val EVENTS = setOf("))]
    return set(re.findall(r'"([a-z_]+)"', block))


def used_events(node):
    if isinstance(node, dict):
        found = {node["event"]} if node.get("kind") == "EventsNode" else set()
        if "id" in node and node.get("type") == "events":
            found.add(node["id"])
        return found.union(*(used_events(value) for value in node.values())) if node else found
    if isinstance(node, list):
        return set().union(*(used_events(value) for value in node)) if node else set()
    return set()


class PosthogDashboardTests(unittest.TestCase):
    def test_every_insight_uses_an_event_the_app_actually_sends(self):
        sent = app_events() | {dashboard.OPENED}
        for name, _, query in dashboard.insights():
            with self.subTest(name):
                self.assertTrue(used_events(query) <= sent, used_events(query) - sent)
                self.assertEqual(query["kind"], "InsightVizNode")

    def test_dashboard_covers_core_pilot_questions(self):
        names = " ".join(name for name, _, _ in dashboard.insights()).lower()
        for topic in ("weekly active", "retention", "rate", "stop", "playback"):
            self.assertIn(topic, names)


if __name__ == "__main__":
    unittest.main()
