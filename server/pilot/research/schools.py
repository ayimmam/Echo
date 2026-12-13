from datetime import timedelta

from django import forms
from django.contrib.auth.decorators import login_required
from django.db import transaction
from django.http import Http404
from django.shortcuts import get_object_or_404, redirect, render
from django.utils import timezone
from django.views.decorators.http import require_http_methods

from .content import SUBJECTS
from .models import Observation, ObservationRevision, RosterEntry, School, Summary


class ObservationForm(forms.Form):
    date = forms.DateField(widget=forms.DateInput(attrs={"type": "date"}))
    subject = forms.ChoiceField(choices=[(subject, subject) for subject in SUBJECTS])
    movement = forms.ChoiceField(choices=[
        ("mostly_stationary", "Mostly stationary"), ("moved", "Moved around classroom"), ("unclear", "Unclear")
    ])
    language = forms.ChoiceField(choices=[
        ("am", "Amharic"), ("en", "English"), ("both", "Both"), ("other", "Another language"), ("unclear", "Unclear")
    ])
    method = forms.ChoiceField(choices=[
        ("explanation", "Explanation or demonstration"), ("discussion", "Discussion"),
        ("guided_practice", "Guided practice"), ("independent", "Independent practice"), ("other", "Other")
    ])

    def clean_date(self):
        date = self.cleaned_data["date"]
        if not timezone.localdate() - timedelta(days=29) <= date <= timezone.localdate():
            raise forms.ValidationError("Choose a date in the last 30 days.")
        return date


def active_summaries(now):
    return Summary.objects.filter(
        expires_at__gt=now, grant__withdrawn_at__isnull=True, grant__expires_at__gt=now
    )


@login_required
def schools(request):
    return render(request, "research/schools.html", {
        "admin_schools": request.user.pilot_schools.all(),
        "observation_schools": request.user.pilot_observation_schools.all(),
    })


@login_required
def school_dashboard(request, school_id):
    school = get_object_or_404(School, pk=school_id, administrators=request.user)
    now = timezone.now()
    roster = school.roster.filter(active=True).order_by("alias")
    summaries = active_summaries(now).filter(
        grant__roster_entry__in=roster, grant__schema_version=3
    ).select_related("grant__roster_entry").order_by("-received_at")
    observations = Observation.objects.filter(
        teacher__in=roster, created_at__gt=now - timedelta(days=30),
    ).prefetch_related("revisions__observer").select_related("teacher").order_by("-created_at")
    return render(request, "research/school_dashboard.html", {
        "school": school, "roster": roster, "summaries": summaries, "observations": observations,
    })


@login_required
@require_http_methods(["GET", "POST"])
def observe(request, school_id, teacher_id, observation_id=None):
    school = get_object_or_404(School, pk=school_id, observers=request.user)
    teacher = get_object_or_404(RosterEntry, pk=teacher_id, school=school, active=True)
    observation = None
    latest = None
    if observation_id is not None:
        observation = get_object_or_404(
            Observation, pk=observation_id, teacher=teacher,
            created_at__gt=timezone.now() - timedelta(days=30),
        )
        latest = observation.revisions.order_by("-pk").first()
        if latest.observer_id != request.user.pk:
            raise Http404
    initial = {field: getattr(latest, field) for field in ObservationForm.base_fields} if latest else None
    form = ObservationForm(request.POST if request.method == "POST" else None, initial=initial)
    if request.method == "POST" and form.is_valid():
        with transaction.atomic():
            if observation is None:
                observation = Observation.objects.create(teacher=teacher)
            else:
                observation = Observation.objects.select_for_update().get(pk=observation.pk)
            if latest is None or any(getattr(latest, field) != value for field, value in form.cleaned_data.items()):
                ObservationRevision.objects.create(observation=observation, observer=request.user, **form.cleaned_data)
        return redirect("pilot-observers", school_id=school.pk)
    return render(request, "research/observe.html", {"school": school, "teacher": teacher, "form": form})


@login_required
def observers(request, school_id):
    school = get_object_or_404(School, pk=school_id, observers=request.user)
    observations = Observation.objects.filter(
        teacher__school=school, teacher__active=True, revisions__observer=request.user,
        created_at__gt=timezone.now() - timedelta(days=30),
    ).distinct().select_related("teacher")
    return render(request, "research/observers.html", {
        "school": school, "roster": school.roster.filter(active=True), "observations": observations,
    })
