#!/usr/bin/env python3
"""Create the "Echo pilot usability" dashboard in a PostHog project.

Stdlib only. Needs a *personal* API key (phx_..., scopes: dashboard:write, insight:write) in
POSTHOG_PERSONAL_API_KEY and the numeric project ID. The key never goes in git or the APK.

  POSTHOG_PERSONAL_API_KEY=phx_... python3 tools/analytics/create_posthog_dashboard.py --project-id 12345
  python3 tools/analytics/create_posthog_dashboard.py --dry-run     # print what would be created

Use the app host (https://us.posthog.com or https://eu.posthog.com), not the i. ingestion host.
"""
import argparse
import json
import os
import sys
import urllib.request

OPENED = "Application Opened"  # sent by the SDK's lifecycle capture
RANGE = {"date_from": "-30d"}


def events(*names, math="total"):
    return [{"kind": "EventsNode", "event": name, "name": name, "math": math} for name in names]


def trend(series, interval="day", breakdown=None, display="ActionsLineGraph"):
    source = {"kind": "TrendsQuery", "series": series, "interval": interval, "dateRange": RANGE,
              "trendsFilter": {"display": display}}
    if breakdown:
        source["breakdownFilter"] = {"breakdown": breakdown, "breakdown_type": "event"}
    return {"kind": "InsightVizNode", "source": source}


def insights():
    return [
        ("Teachers using Echo each day", "Unique phones that opened the app.", trend(events(OPENED, math="dau"))),
        ("Weekly active teachers", "Target: at least 6 of 8 teachers every week.", trend(events(OPENED, math="dau"), interval="week")),
        ("Recordings saved, by length", "Short recordings may mean accidental stops or set-up trouble.",
         trend(events("recording_saved"), breakdown="duration_bucket", display="ActionsBar")),
        ("Record → save → open → rate", "Where teachers drop out of the weekly loop.", {
            "kind": "InsightVizNode", "source": {
                "kind": "FunnelsQuery", "dateRange": RANGE,
                "series": events("recording_started", "recording_saved", "lesson_opened", "lesson_rated"),
                "funnelsFilter": {"funnelWindowInterval": 7, "funnelWindowIntervalUnit": "day"}}}),
        ("Stop button: confirmed vs cancelled", "Cancelled = the confirmation prevented an accidental stop.",
         trend(events("recording_stopped", "recording_stop_cancelled"))),
        ("Weekly retention", "Teachers who return in later weeks after first opening Echo.", {
            "kind": "InsightVizNode", "source": {
                "kind": "RetentionQuery", "dateRange": {"date_from": "-8w"},
                "retentionFilter": {"targetEntity": {"id": OPENED, "type": "events"},
                                    "returningEntity": {"id": OPENED, "type": "events"},
                                    "period": "Week", "totalIntervals": 6, "retentionType": "retention_first_time"}}}),
        ("Playback: play, seek, switch recordings", "Do teachers listen back, and do they jump around?",
         trend(events("playback_started", "playback_seeked", "recording_switched"))),
        ("Practice card relevance", "Teacher ratings of the suggested card per lesson.",
         trend(events("lesson_rated"), breakdown="relevance", display="ActionsBar")),
        ("Microphone check results", "Failures point to K9 pairing or cable problems.",
         trend(events("mic_check_result"), breakdown="result", display="ActionsBar")),
        ("PIN unlocks and wrong PINs", "Many wrong PINs may mean a teacher forgot theirs.",
         trend(events("app_unlocked"), breakdown="result", display="ActionsBar")),
        ("Recordings renamed", "How often teachers name their recordings.", trend(events("recording_renamed"), breakdown="kind")),
    ]


def call(host, key, path, body):
    request = urllib.request.Request(f"{host}{path}", data=json.dumps(body).encode(), method="POST",
                                     headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--host", default="https://us.posthog.com")
    parser.add_argument("--project-id")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    if args.dry_run:
        print(json.dumps([{"name": name, "description": text, "query": query} for name, text, query in insights()], indent=2))
        return 0
    key = os.environ.get("POSTHOG_PERSONAL_API_KEY", "")
    if not key.startswith("phx_") or not args.project_id or not args.host.startswith("https://"):
        parser.error("set POSTHOG_PERSONAL_API_KEY=phx_..., --project-id and an https --host")
    base = f"/api/projects/{args.project_id}"
    dashboard = call(args.host, key, f"{base}/dashboards/", {
        "name": "Echo pilot usability",
        "description": "Are teachers recording, reviewing and coming back? Events carry no names, notes or audio."})
    for name, text, query in insights():
        call(args.host, key, f"{base}/insights/", {"name": name, "description": text, "query": query,
                                                   "dashboards": [dashboard["id"]]})
    print(f"Created dashboard {dashboard['id']}: {args.host}/project/{args.project_id}/dashboard/{dashboard['id']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
