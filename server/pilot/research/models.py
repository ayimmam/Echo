import uuid
from django.db import models

class Grant(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    # Reference to approved consent evidence, never a participant name or school roster.
    consent_reference = models.CharField(max_length=100, unique=True)
    study = models.CharField(max_length=16, default='primary')
    schema_version = models.PositiveSmallIntegerField(default=1)
    created_at = models.DateTimeField()
    expires_at = models.DateTimeField()
    withdrawn_at = models.DateTimeField(null=True)
    enrollment_hash = models.CharField(max_length=64, unique=True)
    enrollment_expires_at = models.DateTimeField()
    enrolled_at = models.DateTimeField(null=True)
    token_hash = models.CharField(max_length=64, unique=True, null=True)
    roster_entry = models.OneToOneField("RosterEntry", on_delete=models.SET_NULL, null=True, blank=True)

    class Meta:
        permissions = [('view_research_aggregate', 'View suppressed primary pilot aggregates'),
                       ('view_secondary_aggregate', 'View suppressed secondary pilot aggregates'),
                       ('view_pilot_operations', 'View pilot service operations')]

class Summary(models.Model):
    grant = models.ForeignKey(Grant, on_delete=models.CASCADE)
    record_id = models.UUIDField()
    collected_at = models.DateTimeField()
    expires_at = models.DateTimeField(db_index=True)
    payload_hash = models.CharField(max_length=64)
    # Strictly validated numeric/enumerated payload; free text/audio are forbidden.
    payload = models.JSONField()
    received_at = models.DateTimeField(auto_now_add=True, null=True)

    @property
    def recording_hours(self):
        return round(self.payload["saved_seconds"] / 3600, 3)
    class Meta:
        constraints = [models.UniqueConstraint(fields=['grant','record_id'],name='unique_grant_record')]

class RateWindow(models.Model):
    key = models.CharField(max_length=64, primary_key=True)
    started_at = models.DateTimeField()
    hits = models.PositiveIntegerField(default=0)

class Maintenance(models.Model):
    name = models.CharField(max_length=32, primary_key=True)
    last_success = models.DateTimeField()
    deleted_count = models.PositiveIntegerField(default=0)


class PracticeRevision(models.Model):
    card_id = models.SlugField(max_length=48)
    revision = models.PositiveIntegerField()
    content = models.JSONField()
    submitted_by = models.ForeignKey("auth.User", on_delete=models.PROTECT)
    submitted_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=["card_id", "revision"], name="unique_practice_revision")]
        permissions = [
            ("review_pedagogy", "Review classroom practices as an educator"),
            ("review_amharic", "Review classroom practices for language"),
            ("publish_practice", "Approve and publish classroom practices"),
        ]


class PracticeDecision(models.Model):
    revision = models.ForeignKey(PracticeRevision, on_delete=models.PROTECT, related_name="decisions")
    actor = models.ForeignKey("auth.User", on_delete=models.PROTECT)
    action = models.CharField(max_length=16)
    note = models.CharField(max_length=300, blank=True)
    at = models.DateTimeField(auto_now_add=True)


class PracticePack(models.Model):
    # One locked row serializes publication and preserves monotonic version numbers.
    version = models.PositiveIntegerField(default=0)
    revisions = models.ManyToManyField(PracticeRevision)
    envelope = models.JSONField(default=dict)


class School(models.Model):
    name = models.CharField(max_length=100)
    administrators = models.ManyToManyField("auth.User", related_name="pilot_schools")
    observers = models.ManyToManyField("auth.User", related_name="pilot_observation_schools")


class RosterEntry(models.Model):
    school = models.ForeignKey(School, on_delete=models.PROTECT, related_name="roster")
    alias = models.CharField(max_length=60)
    active = models.BooleanField(default=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=["school", "alias"], name="unique_school_roster_alias")]


class Observation(models.Model):
    teacher = models.ForeignKey(RosterEntry, on_delete=models.CASCADE, related_name="observations")
    created_at = models.DateTimeField(auto_now_add=True)


class ObservationRevision(models.Model):
    observation = models.ForeignKey(Observation, on_delete=models.CASCADE, related_name="revisions")
    observer = models.ForeignKey("auth.User", on_delete=models.PROTECT)
    date = models.DateField()
    subject = models.CharField(max_length=16)
    movement = models.CharField(max_length=20)
    language = models.CharField(max_length=12)
    method = models.CharField(max_length=24)
    created_at = models.DateTimeField(auto_now_add=True)


class OperationsDay(models.Model):
    day = models.DateField(primary_key=True)
    accepted = models.PositiveIntegerField(default=0)
    duplicates = models.PositiveIntegerField(default=0)
    failures = models.PositiveIntegerField(default=0)
