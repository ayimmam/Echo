from django import forms
from django.contrib.auth.decorators import login_required
from django.core.exceptions import PermissionDenied, ValidationError
from django.db import transaction
from django.http import Http404, JsonResponse
from django.shortcuts import get_object_or_404, redirect, render
from django.views.decorators.http import require_http_methods, require_safe

from .content import sign_pack, validate_card
from .models import PracticeDecision, PracticePack, PracticeRevision

PERMISSIONS = {
    "draft": "add_practicerevision",
    "educator": "review_pedagogy",
    "language": "review_amharic",
    "approve": "publish_practice",
    "request_edits": "publish_practice",
    "publish": "publish_practice",
    "withdraw": "publish_practice",
}


class DraftForm(forms.Form):
    content = forms.JSONField(widget=forms.Textarea)


class DecisionForm(forms.Form):
    revision = forms.IntegerField(min_value=1)
    note = forms.CharField(max_length=300, required=False)


@transaction.atomic
def apply_action(user, action, data):
    pack = PracticePack.objects.select_for_update().get(pk=1)
    if action == "draft":
        form = DraftForm(data)
        if not form.is_valid():
            raise ValidationError("Enter valid bilingual card JSON.")
        card = form.cleaned_data["content"]
        validate_card(card)
        prior = PracticeRevision.objects.filter(card_id=card["id"]).order_by("-revision").first()
        PracticeRevision.objects.create(
            card_id=card["id"], revision=prior.revision + 1 if prior else 1, content=card, submitted_by=user
        )
        return

    form = DecisionForm(data)
    if not form.is_valid():
        raise ValidationError("Select a revision and enter a note of at most 300 characters.")
    revision = get_object_or_404(PracticeRevision, pk=form.cleaned_data["revision"])
    decisions = set(revision.decisions.values_list("action", flat=True))
    if "request_edits" in decisions or "withdraw" in decisions:
        raise ValidationError("Submit a new revision for review.")
    if action in decisions:
        return
    if action in {"educator", "language"} and user == revision.submitted_by:
        raise ValidationError("A reviewer must be independent of the submitter.")
    if action == "approve" and not {"educator", "language"} <= decisions:
        raise ValidationError("Both reviews are required.")
    if action == "request_edits" and "publish" in decisions:
        raise ValidationError("Withdraw a published revision before replacing it.")
    if action in {"publish", "withdraw"}:
        active = {row.card_id: row for row in pack.revisions.all()}
        if action == "publish":
            if "approve" not in decisions:
                raise ValidationError("Approve the revision before publishing.")
            if revision.card_id in active and active[revision.card_id].revision >= revision.revision:
                raise ValidationError("A newer version of this practice is already published.")
            active[revision.card_id] = revision
        else:
            if active.get(revision.card_id) != revision:
                raise ValidationError("Only a currently published revision can be withdrawn.")
            del active[revision.card_id]
        pack.version += 1
        pack.envelope = sign_pack(
            pack.version, [dict(row.content, revision=row.revision) for _, row in sorted(active.items())],
            require_coverage=action == "publish",
        )
        pack.save(update_fields=["version", "envelope"])
        pack.revisions.set(active.values())
    PracticeDecision.objects.create(
        actor=user, revision=revision, action=action, note=form.cleaned_data["note"]
    )


@login_required
@require_http_methods(["GET", "POST"])
def practices(request):
    allowed = {action for action, permission in PERMISSIONS.items()
               if request.user.has_perm(f"research.{permission}")}
    if not allowed:
        raise PermissionDenied
    error = None
    if request.method == "POST":
        action = request.POST.get("action")
        if action not in allowed:
            raise PermissionDenied
        try:
            apply_action(request.user, action, request.POST)
        except ValidationError as exception:
            error = " ".join(exception.messages)
        else:
            return redirect("pilot-practices")
    return render(request, "research/practices.html", {
        "allowed": sorted(allowed), "error": error,
        "draft": DraftForm(request.POST if request.POST.get("action") == "draft" else None),
        "revisions": PracticeRevision.objects.select_related("submitted_by").prefetch_related(
            "decisions__actor"
        ).order_by("card_id", "-revision"),
        "pack": PracticePack.objects.get(pk=1),
    }, status=400 if error else 200)


@require_safe
def practice_pack(request):
    pack = PracticePack.objects.get(pk=1)
    if not pack.version:
        raise Http404
    return JsonResponse(pack.envelope)
