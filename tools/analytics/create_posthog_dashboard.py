#!/usr/bin/env python3
"""Create (or update) the "Echo pilot usability" dashboard in a PostHog project and share it.

Stdlib only. Needs a *personal* API key (phx_...) in POSTHOG_PERSONAL_API_KEY with scopes
dashboard:read, dashboard:write, insight:read, insight:write, sharing_configuration:read and
sharing_configuration:write, plus the numeric project ID. The key never goes in git or the APK.

  POSTHOG_PERSONAL_API_KEY=phx_... python3 tools/analytics/create_posthog_dashboard.py --project-id 12345
  python3 tools/analytics/create_posthog_dashboard.py --dry-run     # print what would be created

Idempotent: an existing dashboard with the same name is reused and only missing insights are added.
Sharing is then enabled and the shared/embedded links are printed, with the line to set as
ECHO_POSTHOG_DASHBOARD_URL on the research service (Render). Anyone holding that link can view the
dashboard, so treat it as a secret: never commit it. --rotate-sharing issues a new link (old one stops working).

Use the app host (https://eu.posthog.com for the Echo EU project), not the eu.i. ingestion host.
"""
import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

OPENED = "Application Opened"  # sent by the SDK's lifecycle capture
RANGE = {"date_from": "-30d"}
NAME = "Echo pilot usability"
DESCRIPTION = "Are teachers recording, reviewing and coming back? Events carry no names, notes or audio."
# Optional sound-estimate card event. The brief named it sound_estimate_viewed; the Android code on the
# launch branch sends sound_estimate_shown. Both are charted until that is settled (an event with no
# data is just a flat line). The insight is created even with no data yet, and a failure to create it
# never stops the script. Override with --sound-estimate-event.
SOUND_ESTIMATE = ("sound_estimate_shown", "sound_estimate_viewed")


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


def optional_insights(names=SOUND_ESTIMATE):
    return [
        ("Sound estimate card seen", "Phones that saw the sound estimate card each day. "
         "Empty until a build that sends " + " / ".join(names) + " is in use.",
         trend(events(*names, math="dau"))),
    ]


def with_environment(query, environment):
    """Restrict an insight to one build environment (super property), e.g. live, to drop test builds."""
    if environment:
        query["source"]["properties"] = [
            {"key": "environment", "value": [environment], "operator": "exact", "type": "event"}]
    return query


def call(host, key, path, body=None, method=None):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(f"{host}{path}", data=data, method=method or ("GET" if body is None else "POST"),
                                     headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=30) as response:
        raw = response.read()
        return json.loads(raw) if raw else {}


def find_dashboard(host, key, base):
    path = f"{base}/dashboards/?" + urllib.parse.urlencode({"search": NAME, "limit": 100})
    while path:
        page = call(host, key, path)
        for dashboard in page.get("results", []):
            if dashboard.get("name") == NAME and not dashboard.get("deleted"):
                return dashboard
        following = page.get("next")
        path = following[len(host):] if following and following.startswith(host + "/") else None
    return None


def existing_insight_names(host, key, base, dashboard_id):
    detail = call(host, key, f"{base}/dashboards/{dashboard_id}/")
    names = set()
    for tile in detail.get("tiles") or []:
        insight = tile.get("insight") or {}
        if insight.get("name") and not insight.get("deleted"):
            names.add(insight["name"])
    return names


def enable_sharing(host, key, base, dashboard_id, rotate=False):
    path = f"{base}/dashboards/{dashboard_id}/sharing/"
    try:
        sharing = call(host, key, path, {"enabled": True}, method="PATCH")
    except urllib.error.HTTPError as error:
        if error.code not in (404, 405):
            raise
        sharing = call(host, key, path, {"enabled": True}, method="POST")
    if rotate:
        sharing = call(host, key, f"{path}refresh/", {})
    token = sharing.get("access_token")
    if not sharing.get("enabled") or not token:
        raise RuntimeError("PostHog did not return an enabled sharing configuration with an access token.")
    return token


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--host", default="https://eu.posthog.com", help="PostHog app host (default: EU)")
    parser.add_argument("--project-id")
    parser.add_argument("--environment", choices=("live", "synthetic", "offline"),
                        help="Only count phones built for this environment. Leave unset if the pilot may fall back to offline builds.")
    parser.add_argument("--no-sound-estimate", action="store_true", help="Skip the optional sound-estimate insight.")
    parser.add_argument("--sound-estimate-event", action="append",
                        help=f"Event name(s) for the optional insight (default: {', '.join(SOUND_ESTIMATE)}).")
    parser.add_argument("--no-sharing", action="store_true", help="Do not enable the shared/embedded link.")
    parser.add_argument("--rotate-sharing", action="store_true", help="Issue a new shared link; the old one stops working.")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    required = [(name, text, with_environment(query, args.environment)) for name, text, query in insights()]
    optional = [] if args.no_sound_estimate else [
        (name, text, with_environment(query, args.environment))
        for name, text, query in optional_insights(tuple(args.sound_estimate_event or SOUND_ESTIMATE))]
    if args.dry_run:
        print(json.dumps({
            "host": args.host, "dashboard": {"name": NAME, "description": DESCRIPTION},
            "insights": [{"name": name, "description": text, "query": query} for name, text, query in required],
            "optional_insights": [{"name": name, "description": text, "query": query} for name, text, query in optional],
            "sharing": "disabled" if args.no_sharing else "enabled; prints the shared/embedded links and ECHO_POSTHOG_DASHBOARD_URL",
        }, indent=2))
        return 0
    key = os.environ.get("POSTHOG_PERSONAL_API_KEY", "")
    if not key.startswith("phx_") or not (args.project_id or "").isdigit() or not args.host.startswith("https://"):
        parser.error("set POSTHOG_PERSONAL_API_KEY=phx_..., a numeric --project-id and an https --host")
    host = args.host.rstrip("/")
    base = f"/api/projects/{args.project_id}"
    try:
        dashboard = find_dashboard(host, key, base)
        if dashboard:
            print(f"Reusing dashboard {dashboard['id']} ({NAME}).")
            present = existing_insight_names(host, key, base, dashboard["id"])
        else:
            dashboard = call(host, key, f"{base}/dashboards/", {"name": NAME, "description": DESCRIPTION})
            print(f"Created dashboard {dashboard['id']} ({NAME}).")
            present = set()
        for group, optional_group in ((required, False), (optional, True)):
            for name, text, query in group:
                if name in present:
                    print(f"  = {name} (already on the dashboard)")
                    continue
                try:
                    call(host, key, f"{base}/insights/", {"name": name, "description": text, "query": query,
                                                          "dashboards": [dashboard["id"]]})
                    print(f"  + {name}")
                except urllib.error.HTTPError as error:
                    if not optional_group:
                        raise
                    print(f"  ! optional insight '{name}' skipped (HTTP {error.code}); the dashboard is still usable.")
        print(f"Dashboard (team login): {host}/project/{args.project_id}/dashboard/{dashboard['id']}")
        if args.no_sharing:
            return 0
        token = enable_sharing(host, key, base, dashboard["id"], rotate=args.rotate_sharing)
    except urllib.error.HTTPError as error:
        # Never print the request headers (they hold the personal key).
        print(f"PostHog API error: HTTP {error.code} for {error.url.replace(host, '')}. "
              "Check the project ID, host region and the key's scopes.", file=sys.stderr)
        return 1
    print()
    print("Sharing is ON. Anyone with these links can view the dashboard; keep them out of git and chat logs.")
    print(f"  Shared:   {host}/shared/{token}")
    print(f"  Embedded: {host}/embedded/{token}")
    print()
    print("Set this on the Render web service (Environment, secret value), then redeploy:")
    print(f"  ECHO_POSTHOG_DASHBOARD_URL={host}/embedded/{token}")
    if host != "https://eu.posthog.com":
        print("Note: the research service only accepts https://eu.posthog.com links.", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
