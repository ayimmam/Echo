from datetime import date, timedelta
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch
import base64
import json
import subprocess
import uuid

from django.contrib.auth import get_user_model
from django.contrib.auth.models import Permission
from django.test import TestCase
from django.utils import timezone

from .models import Observation, OperationsDay, PracticeRevision, RosterEntry, School
from .services import enroll, issue_grant


class PracticePublicationTests(TestCase):
    def test_reject_revise_dual_review_publish_verify_and_withdraw(self):
        users = get_user_model().objects
        author = users.create_user("author")
        author.user_permissions.add(Permission.objects.get(codename="add_practicerevision"))
        educator = users.create_user("educator")
        educator.user_permissions.add(Permission.objects.get(codename="review_pedagogy"))
        reviewer = users.create_user("amharic")
        reviewer.user_permissions.add(Permission.objects.get(codename="review_amharic"))
        publisher = users.create_superuser("publisher")
        draft = json.loads(Path(__file__).with_name("december_practice_drafts.json").read_text())[0]

        def action(user, name, status=302, **fields):
            self.client.force_login(user)
            response = self.client.post("/team/practices/", {"action": name, **fields})
            self.assertEqual(response.status_code, status, response.content.decode())
            return response

        self.assertEqual(self.client.get("/api/v1/pilot/practices").status_code, 404)
        action(author, "draft", content=json.dumps(draft))
        first = PracticeRevision.objects.get()
        action(author, "publish", 403, revision=first.pk)
        action(publisher, "approve", 400, revision=first.pk)
        action(publisher, "request_edits", revision=first.pk)
        action(educator, "educator", 400, revision=first.pk)
        incomplete = dict(draft, texts={"en": draft["texts"]["en"]})
        action(author, "draft", 400, content=json.dumps(incomplete))
        action(author, "draft", content=json.dumps(draft))
        second = PracticeRevision.objects.get(revision=2)
        decision = action(educator, "educator", revision=second.pk)
        self.assertEqual(decision.url, f"/team/practices/#revision-{second.pk}")
        action(reviewer, "language", revision=second.pk)
        self.client.force_login(publisher)
        pending = self.client.get("/team/practices/")
        self.assertContains(pending, "Ready for approval")
        self.assertContains(pending, "Approve revision")
        self.assertNotContains(pending, "Publish revision")
        action(publisher, "approve", revision=second.pk)
        self.assertEqual(self.client.get("/api/v1/pilot/practices").status_code, 404)
        with TemporaryDirectory() as directory:
            key = Path(directory) / "private.pem"
            public = Path(directory) / "public.pem"
            signature = Path(directory) / "signature"
            subprocess.run(["openssl", "ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", key], check=True)
            subprocess.run(["openssl", "pkey", "-in", key, "-pubout", "-out", public], check=True)
            with patch.dict("os.environ", ECHO_CONTENT_SIGNING_KEY=str(key)):
                action(publisher, "publish", revision=second.pk)
                pack = self.client.get("/api/v1/pilot/practices").json()
                payload = base64.b64decode(pack["payload"])
                signature.write_bytes(base64.b64decode(pack["signature"]))
                verify = ["openssl", "dgst", "-sha256", "-verify", public, "-signature", signature]
                self.assertEqual(subprocess.run(verify, input=payload, capture_output=True).returncode, 0)
                self.assertNotEqual(subprocess.run(verify, input=payload + b" ", capture_output=True).returncode, 0)
                self.assertEqual(json.loads(payload)["cards"][0]["revision"], 2)
                action(publisher, "withdraw", revision=second.pk)
        withdrawal = self.client.get("/api/v1/pilot/practices").json()
        self.assertEqual(json.loads(base64.b64decode(withdrawal["payload"]))["cards"], [])
        self.assertEqual(json.loads(base64.b64decode(withdrawal["payload"]))["version"], 2)
        self.assertTrue(first.decisions.filter(action="request_edits").exists())


class SchoolFlowTests(TestCase):
    def test_scoped_synthetic_week_with_retries_observations_and_withdrawal(self):
        users = get_user_model().objects
        admin = users.create_user("school-admin")
        observer = users.create_user("observer")
        other_admin = users.create_user("other-school-admin")
        team = users.create_user("team")
        team.user_permissions.add(Permission.objects.get(codename="view_pilot_operations"))
        school = School.objects.create(name="Synthetic School A")
        school.administrators.add(admin)
        school.observers.add(observer)
        other = School.objects.create(name="Synthetic School B")
        other.administrators.add(other_admin)
        teacher = RosterEntry.objects.create(school=school, alias="A-teacher")
        _, code = issue_grant("test-approval-with-explicit-school-scope", schema_version=3, roster_entry=teacher)
        enrollment = enroll(code)
        self.assertTrue(enrollment["school_summary"])
        token = enrollment["token"]
        now = timezone.now()
        today = timezone.localdate()
        week = date.fromordinal(today.toordinal() - today.weekday())
        payload = {
            "schema_version": 3, "revision": 1, "record_id": str(uuid.uuid4()), "collected_at_ms": int(now.timestamp() * 1000),
            "grade": 2, "language": "am", "class_size_band": "40-70", "lesson_count": 2,
            "recorded_minutes": 60, "rating": 5, "practice": "none", "content_version": "december-1",
            "follow_up": "unknown", "reflection_completed": True, "subject": "Reading", "week": week.isoformat(),
            "saved_seconds": 3600, "attempted_seconds": 3900, "timed_saved_seconds": 3600,
            "timed_lesson_count": 2, "lesson_reviews_answered": 1, "relevant_reviews": 1,
            "teacher_languages": {"am": 1, "en": 0, "both": 0, "other": 0, "unsure": 0},
        }

        def post(path, body):
            return self.client.post(path, body, content_type="application/json", HTTP_AUTHORIZATION=f"Bearer {token}")

        summary_path = "/api/v1/research/summaries"
        self.assertEqual(post(summary_path, payload).json(), {"status": "accepted"})
        self.assertEqual(post(summary_path, payload).json(), {"status": "duplicate"})
        self.assertEqual(post(summary_path, dict(payload, lesson_reviews_answered=3)).status_code, 400)
        updated = dict(payload, revision=2, lesson_reviews_answered=2)
        self.assertEqual(post(summary_path, updated).json(), {"status": "accepted"})
        self.assertEqual(post(summary_path, payload).json(), {"status": "duplicate"})
        self.client.force_login(observer)
        details = {"date": today.isoformat(), "subject": "Reading", "movement": "moved",
                   "language": "both", "method": "discussion"}
        self.assertEqual(self.client.post(f"/schools/{school.pk}/observations/{teacher.pk}/new/", details).status_code, 302)
        item = Observation.objects.get()
        details["movement"] = "mostly_stationary"
        self.assertEqual(self.client.post(
            f"/schools/{school.pk}/observations/{teacher.pk}/{item.pk}/", details
        ).status_code, 302)
        self.assertEqual(item.revisions.count(), 2)
        self.client.force_login(admin)
        self.assertContains(self.client.get(f"/schools/{school.pk}/"), "3600 / 3900")
        self.assertContains(self.client.get(f"/schools/{school.pk}/"), "mostly_stationary")
        self.client.force_login(other_admin)
        self.assertEqual(self.client.get(f"/schools/{school.pk}/").status_code, 404)
        self.assertNotContains(self.client.get(f"/schools/{other.pk}/"), "A-teacher")
        self.assertEqual(self.client.post(f"/schools/{school.pk}/observations/{teacher.pk}/new/", details).status_code, 404)
        self.client.force_login(team)
        self.assertContains(self.client.get("/team/operations/"), "2 / 2 / 1")
        self.assertEqual(post("/api/v1/research/withdraw", {}).status_code, 200)
        self.assertEqual(post(summary_path, payload).status_code, 403)
        self.client.force_login(admin)
        self.assertNotContains(self.client.get(f"/schools/{school.pk}/"), "3600 / 3900")
        self.assertEqual(OperationsDay.objects.get().failures, 2)

    def test_observation_retention_uses_original_timestamp(self):
        old = timezone.now() - timedelta(days=31)
        school = School.objects.create(name="Retention fixture")
        teacher = RosterEntry.objects.create(school=school, alias="test")
        observation = Observation.objects.create(teacher=teacher)
        Observation.objects.filter(pk=observation.pk).update(created_at=old)
        from .services import purge
        purge()
        self.assertFalse(Observation.objects.exists())


class OperationsExportTests(TestCase):
    def test_export_has_only_aggregate_events_and_captures_no_user_properties(self):
        from io import StringIO
        from django.core.management import call_command

        day = timezone.localdate() - timedelta(days=1)
        OperationsDay.objects.create(day=day, accepted=4, duplicates=2, failures=1)
        result = StringIO()
        call_command("export_pilot_operations", date=day, stdout=result)
        events = json.loads(result.getvalue())
        self.assertEqual([event["properties"]["count"] for event in events], [4, 2, 1])
        for event in events:
            self.assertEqual(set(event), {"event", "timestamp", "properties"})
            self.assertEqual(set(event["properties"]), {
                "distinct_id", "count", "$insert_id", "$process_person_profile", "$geoip_disable",
            })
            self.assertIs(event["properties"]["$process_person_profile"], False)
            self.assertIs(event["properties"]["$geoip_disable"], True)
        repeated = StringIO()
        call_command("export_pilot_operations", date=day, stdout=repeated)
        self.assertEqual(result.getvalue(), repeated.getvalue())
