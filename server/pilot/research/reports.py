"""Basic pilot reporting from accepted weekly summaries.

School administrators see their own school (teacher aliases only). The Echo team sees every school at
school level, with no teacher aliases. Only active, unwithdrawn, unexpired summaries are counted, so a
withdrawal or expiry disappears from every report immediately.
"""
import csv
from collections import defaultdict
from datetime import timedelta

from django.conf import settings
from django.contrib.auth.decorators import login_required, permission_required
from django.http import HttpResponse
from django.shortcuts import get_object_or_404, render
from django.utils import timezone
from django.views.decorators.http import require_safe

from .models import Grant, School
from .schools import active_summaries

UNLINKED = "Not linked to a school"


def _seconds(payload):
    if payload.get("saved_seconds") is not None:
        return int(payload["saved_seconds"])
    return int(payload.get("recorded_minutes") or 0) * 60


def _empty():
    return {"submissions": 0, "teachers": set(), "weeks": set(), "lessons": 0, "seconds": 0,
            "answered": 0, "relevant": 0, "ratings": [], "last": None}


def _add(bucket, summary):
    data = summary.payload
    bucket["submissions"] += 1
    bucket["teachers"].add(summary.grant_id)
    if data.get("week"):
        bucket["weeks"].add(data["week"])
    bucket["lessons"] += int(data.get("lesson_count") or 0)
    bucket["seconds"] += _seconds(data)
    bucket["answered"] += int(data.get("lesson_reviews_answered") or 0)
    bucket["relevant"] += int(data.get("relevant_reviews") or 0)
    if data.get("rating") is not None:
        bucket["ratings"].append(data["rating"])
    if summary.received_at and (bucket["last"] is None or summary.received_at > bucket["last"]):
        bucket["last"] = summary.received_at


def _finish(label, bucket, **extra):
    answered = bucket["answered"]
    ratings = bucket["ratings"]
    return {
        "label": label, "submissions": bucket["submissions"], "teachers": len(bucket["teachers"]),
        "weeks": len(bucket["weeks"]), "lessons": bucket["lessons"],
        "hours": round(bucket["seconds"] / 3600, 2), "reviews_answered": answered,
        "relevant_reviews": bucket["relevant"],
        "relevant_percent": round(100 * bucket["relevant"] / answered) if answered else None,
        "weekly_rating": round(sum(ratings) / len(ratings), 2) if ratings else None,
        "last_received": bucket["last"], **extra,
    }


def _by_week(summaries):
    weeks = defaultdict(_empty)
    for summary in summaries:
        _add(weeks[summary.payload.get("week") or "unknown"], summary)
    return [_finish(week, bucket) for week, bucket in sorted(weeks.items(), reverse=True)]


def school_report(school, now=None):
    now = now or timezone.now()
    roster = list(school.roster.filter(active=True).order_by("alias"))
    summaries = list(active_summaries(now).filter(grant__roster_entry__in=roster).select_related("grant__roster_entry"))
    enrolled = Grant.objects.filter(roster_entry__in=roster, enrolled_at__isnull=False, withdrawn_at__isnull=True,
                                    expires_at__gt=now).count()
    per_teacher = {entry.pk: _empty() for entry in roster}
    total = _empty()
    for summary in summaries:
        _add(per_teacher[summary.grant.roster_entry_id], summary)
        _add(total, summary)
    since = now - timedelta(days=7)
    teachers = [_finish(entry.alias, per_teacher[entry.pk],
                        active_this_week=bool(per_teacher[entry.pk]["last"] and per_teacher[entry.pk]["last"] >= since))
                for entry in roster]
    return {
        "roster": len(roster), "enrolled": enrolled,
        "active_7_days": sum(1 for row in teachers if row["active_this_week"]),
        "total": _finish("All teachers", total), "teachers": teachers, "weeks": _by_week(summaries),
    }


def team_report(now=None):
    now = now or timezone.now()
    summaries = list(active_summaries(now).select_related("grant__roster_entry__school"))
    since = now - timedelta(days=7)
    by_school = defaultdict(_empty)
    recent = defaultdict(set)
    for summary in summaries:
        entry = summary.grant.roster_entry
        key = entry.school_id if entry else None
        _add(by_school[key], summary)
        if summary.received_at and summary.received_at >= since:
            recent[key].add(summary.grant_id)
    live = Grant.objects.filter(withdrawn_at__isnull=True, expires_at__gt=now)
    schools = []
    for school in School.objects.order_by("name"):
        schools.append(_finish(school.name, by_school[school.pk],
                               roster=school.roster.filter(active=True).count(),
                               enrolled=live.filter(roster_entry__school=school, enrolled_at__isnull=False).count(),
                               active_7_days=len(recent[school.pk])))
    if None in by_school:
        schools.append(_finish(UNLINKED, by_school[None], roster=None,
                               enrolled=live.filter(roster_entry__isnull=True, enrolled_at__isnull=False).count(),
                               active_7_days=len(recent[None])))
    total = _empty()
    for summary in summaries:
        _add(total, summary)
    grants = Grant.objects.all()
    return {
        "schools": schools, "total": _finish("All schools", total, active_7_days=len(set().union(*recent.values())) if recent else 0),
        "weeks": _by_week(summaries),
        "funnel": {"issued": grants.count(), "enrolled": grants.filter(enrolled_at__isnull=False).count(),
                   "withdrawn": grants.filter(withdrawn_at__isnull=False).count(),
                   "submitting": len(total["teachers"])},
    }


COLUMNS = ["label", "teachers", "submissions", "weeks", "lessons", "hours", "reviews_answered",
           "relevant_reviews", "relevant_percent", "weekly_rating", "last_received"]


def _safe(value):
    text = "" if value is None else str(value)
    return "'" + text if text[:1] in ("=", "+", "-", "@", "\t", "\r") else text  # spreadsheet formula injection


def _csv(filename, sections):
    response = HttpResponse(content_type="text/csv; charset=utf-8")
    response["Content-Disposition"] = f'attachment; filename="{filename}"'
    response["Cache-Control"] = "no-store"
    writer = csv.writer(response)
    for title, rows, extra in sections:
        writer.writerow([title])
        writer.writerow(COLUMNS + extra)
        for row in rows:
            writer.writerow([_safe(row.get(column)) for column in COLUMNS + extra])
        writer.writerow([])
    return response


@login_required
@permission_required("research.view_pilot_operations", raise_exception=True)
@require_safe
def team(request):
    report = team_report()
    if request.GET.get("format") == "csv":
        return _csv("echo-team-report.csv", [
            ("Schools", report["schools"], ["roster", "enrolled", "active_7_days"]),
            ("Weeks", report["weeks"], []),
        ])
    # Team-only: the PostHog usability dashboard (no names or research values) is never on school pages.
    dashboard = settings.POSTHOG_DASHBOARD
    response = render(request, "research/team_report.html",
                      {"report": report, "unlinked": UNLINKED, "posthog": dashboard})
    if dashboard:
        response.echo_frame_src = dashboard["origin"]
    return response


@login_required
@require_safe
def school(request, school_id):
    item = get_object_or_404(School, pk=school_id, administrators=request.user)
    report = school_report(item)
    if request.GET.get("format") == "csv":
        return _csv(f"echo-school-{item.pk}-report.csv", [
            ("Teachers", report["teachers"], ["active_this_week"]),
            ("Weeks", report["weeks"], []),
        ])
    return render(request, "research/school_report.html", {"school": item, "report": report})
