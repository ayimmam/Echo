from datetime import timedelta

from django.contrib.auth.decorators import login_required, permission_required
from django.db import DatabaseError
from django.db.models import Count, F, Max, Sum
from django.shortcuts import render
from django.utils import timezone
from django.views.decorators.http import require_safe

from .models import Maintenance, OperationsDay
from .schools import active_summaries

OPERATIONS = {"accepted", "duplicates", "failures"}


def count_request(result):
    if result not in OPERATIONS:
        raise ValueError("Unsupported operational outcome")
    try:
        day = timezone.localdate()
        OperationsDay.objects.get_or_create(day=day)
        OperationsDay.objects.filter(day=day).update(**{result: F(result) + 1})
    except DatabaseError:
        # A metrics write should not change the status of a research submission.
        return


@login_required
@permission_required("research.view_pilot_operations", raise_exception=True)
@require_safe
def dashboard(request):
    now = timezone.now()
    summaries = active_summaries(now).filter(grant__study="primary", grant__schema_version=3)
    cohort = summaries.aggregate(participants=Count("grant", distinct=True), freshness=Max("received_at"))
    recording_hours = None
    if cohort["participants"] >= 5:
        recording_hours = round(sum(row["saved_seconds"] for row in summaries.values_list("payload", flat=True)) / 3600, 2)
    totals = OperationsDay.objects.filter(day__gte=timezone.localdate(now) - timedelta(days=6)).aggregate(
        **{event: Sum(event, default=0) for event in OPERATIONS}
    )
    return render(request, "research/operations.html", {
        "freshness": cohort["freshness"], "recording_hours": recording_hours, "totals": totals,
        "requests": sum(totals.values()), "maintenance": Maintenance.objects.filter(name="purge").first(),
    })
