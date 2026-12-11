import uuid
from datetime import date

from django.contrib.auth import get_user_model
from django.contrib.auth.models import Permission
from django.test import TestCase
from django.utils import timezone

from .models import RosterEntry, School
from .services import enroll, issue_grant


def weekly(**overrides):
    today = timezone.localdate()
    week = date.fromordinal(today.toordinal() - today.weekday())
    payload = {
        "schema_version": 3, "revision": 1, "record_id": str(uuid.uuid4()),
        "collected_at_ms": int(timezone.now().timestamp() * 1000), "grade": 2, "language": "am",
        "class_size_band": "40-70", "lesson_count": 3, "recorded_minutes": 120, "rating": 5, "practice": "none",
        "content_version": "december-1", "follow_up": "unknown", "reflection_completed": True,
        "subject": "Reading", "week": week.isoformat(), "saved_seconds": 7200, "attempted_seconds": 7500,
        "timed_saved_seconds": 7200, "timed_lesson_count": 3, "lesson_reviews_answered": 2, "relevant_reviews": 1,
        "teacher_languages": {"am": 2, "en": 1, "both": 0, "other": 0, "unsure": 0},
    }
    payload.update(overrides)
    return payload


class PilotReportTests(TestCase):
    def setUp(self):
        users = get_user_model().objects
        self.admin = users.create_user("school-a-admin")
        self.other_admin = users.create_user("school-b-admin")
        self.team = users.create_user("echo-team")
        self.team.user_permissions.add(Permission.objects.get(codename="view_pilot_operations"))
        self.school = School.objects.create(name="Synthetic School A")
        self.school.administrators.add(self.admin)
        self.other = School.objects.create(name="Synthetic School B")
        self.other.administrators.add(self.other_admin)
        self.tokens = {}
        for alias, school in (("A-1", self.school), ("A-2", self.school), ("B-1", self.other)):
            entry = RosterEntry.objects.create(school=school, alias=alias)
            _, code = issue_grant(f"consent-{alias}", schema_version=3, roster_entry=entry)
            self.tokens[alias] = enroll(code)["token"]

    def submit(self, alias, payload, path="/api/v1/research/summaries"):
        return self.client.post(path, payload, content_type="application/json",
                                HTTP_AUTHORIZATION=f"Bearer {self.tokens[alias]}")

    def test_pipeline_counts_records_by_school_and_respects_scope_and_withdrawal(self):
        self.assertEqual(self.submit("A-1", weekly()).json(), {"status": "accepted"})
        self.assertEqual(self.submit("A-2", weekly(lesson_count=1, saved_seconds=1800, recorded_minutes=30,
                                                    timed_saved_seconds=1800, attempted_seconds=1800,
                                                    timed_lesson_count=1, lesson_reviews_answered=1,
                                                    relevant_reviews=1,
                                                    teacher_languages={"am": 1, "en": 0, "both": 0, "other": 0, "unsure": 0})).json(),
                         {"status": "accepted"})
        self.assertEqual(self.submit("B-1", weekly()).json(), {"status": "accepted"})

        self.client.force_login(self.team)
        page = self.client.get("/team/report/")
        self.assertEqual(page.status_code, 200)
        schools = {row["label"]: row for row in page.context["report"]["schools"]}
        self.assertEqual(schools["Synthetic School A"]["submissions"], 2)
        self.assertEqual(schools["Synthetic School A"]["lessons"], 4)
        self.assertEqual(schools["Synthetic School A"]["hours"], 2.5)
        self.assertEqual(schools["Synthetic School A"]["active_7_days"], 2)
        self.assertEqual(schools["Synthetic School B"]["lessons"], 3)
        self.assertEqual(page.context["report"]["funnel"], {"issued": 3, "enrolled": 3, "withdrawn": 0, "submitting": 3})
        self.assertNotContains(page, "A-1")  # team view is school level, no teacher aliases
        csv = self.client.get("/team/report/?format=csv")
        self.assertEqual(csv["Content-Type"], "text/csv; charset=utf-8")
        self.assertIn("Synthetic School A,2,2,1,4,2.5", csv.content.decode())

        self.client.force_login(self.admin)
        mine = self.client.get(f"/schools/{self.school.pk}/report/")
        self.assertEqual(mine.context["report"]["total"]["lessons"], 4)
        self.assertEqual(mine.context["report"]["enrolled"], 2)
        self.assertContains(mine, "A-2")
        self.assertNotContains(mine, "B-1")
        self.assertEqual(self.client.get(f"/schools/{self.other.pk}/report/").status_code, 404)
        self.assertEqual(self.client.get("/team/report/").status_code, 403)

        self.assertEqual(self.submit("A-1", {}, "/api/v1/research/withdraw").status_code, 200)
        mine = self.client.get(f"/schools/{self.school.pk}/report/")
        self.assertEqual(mine.context["report"]["total"]["lessons"], 1)
        self.assertEqual(mine.context["report"]["enrolled"], 1)

    def test_csv_neutralises_spreadsheet_formulas(self):
        School.objects.create(name="=HYPERLINK(\"x\")")
        self.client.force_login(self.team)
        self.assertIn("'=HYPERLINK", self.client.get("/team/report/?format=csv").content.decode())

    def test_reports_require_login(self):
        self.assertEqual(self.client.get("/team/report/").status_code, 302)
        self.assertEqual(self.client.get(f"/schools/{self.school.pk}/report/").status_code, 302)
