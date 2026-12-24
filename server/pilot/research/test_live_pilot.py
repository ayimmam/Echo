"""PostHog dashboard embed (team-only) and the live-pilot setup commands."""
import os
import subprocess
import sys
from datetime import timedelta
from io import StringIO
from pathlib import Path
from unittest.mock import patch

from django.contrib.auth import get_user_model
from django.contrib.auth.models import Permission
from django.core.management import call_command
from django.core.management.base import CommandError
from django.test import SimpleTestCase, TestCase, override_settings
from django.utils import timezone

from pilot_backend.posthog_embed import parse_dashboard_url

from .models import Maintenance, RosterEntry, School
from .services import issue_grant

TOKEN = "AbCdEf123_-xyz9876"
DASHBOARD = parse_dashboard_url(f"https://eu.posthog.com/shared/{TOKEN}")


class DeploymentSettingsTests(TestCase):
    def test_retired_hosts_and_environments_refuse_to_start(self):
        for extra, message in (({"VERCEL": "1"}, "no longer runs on Vercel"),
                               ({"ECHO_ENV": "vercel-staging"}, "Unknown ECHO_ENV")):
            with self.subTest(extra=extra):
                result = subprocess.run([sys.executable, "-c", "import pilot_backend.settings"], capture_output=True,
                                        text=True, cwd=Path(__file__).resolve().parents[1], env={**os.environ, **extra})
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)

    def test_readiness_fails_when_the_purge_is_two_hours_old(self):
        Maintenance.objects.create(name="purge", last_success=timezone.now() - timedelta(hours=2))
        self.assertEqual(self.client.get("/readyz").status_code, 503)
        Maintenance.objects.update(last_success=timezone.now())
        self.assertEqual(self.client.get("/readyz").status_code, 200)


class PortalNavigationTests(TestCase):
    def test_public_setup_assets_and_staff_boundary(self):
        self.assertContains(self.client.get("/"), 'href="/teacher-setup/"')
        self.assertContains(self.client.get("/teacher-setup/"), "On your first day")
        self.assertRedirects(self.client.get("/pilot/"), "/accounts/login/?next=/pilot/")
        for asset, content_type in (("pilot.css", "text/css"), ("echo-mark.jpg", "image/jpeg")):
            with self.subTest(asset=asset):
                response = self.client.get(f"/static/research/{asset}")
                self.assertEqual(response.status_code, 200)
                self.assertEqual(response["Content-Type"], content_type)
                self.assertTrue(b"".join(response.streaming_content))
        self.assertEqual(self.client.get("/static/research/december_practice_drafts.json").status_code, 404)

    def test_reviewer_sees_only_authorized_workspace_links(self):
        reviewer = get_user_model().objects.create_user("educator")
        reviewer.user_permissions.add(Permission.objects.get(codename="review_pedagogy"))
        self.client.force_login(reviewer)
        page = self.client.get("/pilot/")
        self.assertContains(page, 'href="/team/practices/"')
        for route in ("/team/report/", "/team/operations/", "/schools/", "/research/"):
            self.assertNotContains(page, f'href="{route}"')


class DashboardUrlTests(SimpleTestCase):
    def test_empty_means_hidden(self):
        self.assertIsNone(parse_dashboard_url(""))
        self.assertIsNone(parse_dashboard_url("   "))
        self.assertIsNone(parse_dashboard_url(None))

    def test_shared_and_embedded_links_normalise(self):
        for kind in ("shared", "embedded"):
            parsed = parse_dashboard_url(f"https://eu.posthog.com/{kind}/{TOKEN}/")
            self.assertEqual(parsed, {"origin": "https://eu.posthog.com",
                                      "embed_url": f"https://eu.posthog.com/embedded/{TOKEN}",
                                      "share_url": f"https://eu.posthog.com/shared/{TOKEN}"})

    def test_invalid_links_rejected(self):
        for value in (
            f"http://eu.posthog.com/shared/{TOKEN}",              # not HTTPS
            f"https://us.posthog.com/shared/{TOKEN}",             # wrong region
            f"https://eu.i.posthog.com/shared/{TOKEN}",           # ingestion host
            f"https://eu.posthog.com.evil.example/shared/{TOKEN}",
            f"https://evil.example/https://eu.posthog.com/shared/{TOKEN}",
            f"https://eu.posthog.com/project/1/dashboard/{TOKEN}",  # private dashboard URL
            f"https://eu.posthog.com/shared/{TOKEN}?x=1",
            f"https://eu.posthog.com/shared/{TOKEN}#x",
            "https://eu.posthog.com/shared/short",
            f"https://eu.posthog.com/shared/{TOKEN}\"><script>",
            f"https://user@eu.posthog.com/shared/{TOKEN}",
            "javascript:alert(1)",
        ):
            with self.subTest(value=value), self.assertRaises(ValueError):
                parse_dashboard_url(value)


    def test_settings_refuse_to_start_with_an_invalid_link(self):
        manage = Path(__file__).resolve().parent.parent / "manage.py"
        for value, ok in ((f"https://us.posthog.com/shared/{TOKEN}", False), (f"https://eu.posthog.com/shared/{TOKEN}", True)):
            env = {**os.environ, "ECHO_ENV": "development", "ECHO_POSTHOG_DASHBOARD_URL": value}
            result = subprocess.run([sys.executable, str(manage), "check"], env=env, capture_output=True, text=True, timeout=60)
            with self.subTest(value=value):
                self.assertEqual(result.returncode == 0, ok, result.stderr[-500:])
                if not ok:
                    self.assertIn("ECHO_POSTHOG_DASHBOARD_URL must be", result.stderr)
                    self.assertNotIn(TOKEN, result.stderr)  # never echo the secret link


class TeamDashboardEmbedTests(TestCase):
    def setUp(self):
        users = get_user_model().objects
        self.team = users.create_user("echo-team")
        self.team.user_permissions.add(Permission.objects.get(codename="view_pilot_operations"))
        self.admin = users.create_user("school-admin")
        self.school = School.objects.create(name="Synthetic School A")
        self.school.administrators.add(self.admin)
        self.school.observers.add(self.admin)

    def test_hidden_when_unset(self):
        self.client.force_login(self.team)
        with override_settings(POSTHOG_DASHBOARD=None):
            page = self.client.get("/team/report/")
        self.assertEqual(page.status_code, 200)
        self.assertNotContains(page, "<iframe")
        self.assertNotContains(page, "posthog.com")
        self.assertNotIn("frame-src", page["Content-Security-Policy"])

    @override_settings(POSTHOG_DASHBOARD=DASHBOARD)
    def test_shown_to_team_with_only_that_origin_framed(self):
        self.client.force_login(self.team)
        page = self.client.get("/team/report/")
        self.assertContains(page, f'<iframe src="https://eu.posthog.com/embedded/{TOKEN}"')
        self.assertContains(page, f'href="https://eu.posthog.com/shared/{TOKEN}"')
        self.assertContains(page, "Open in PostHog")
        csp = page["Content-Security-Policy"]
        self.assertTrue(csp.endswith("; frame-src https://eu.posthog.com"))
        for kept in ("default-src 'none'", "frame-ancestors 'none'", "form-action 'self'", "base-uri 'none'"):
            self.assertIn(kept, csp)
        self.assertEqual(page["X-Frame-Options"], "DENY")
        self.assertEqual(page["Referrer-Policy"], "same-origin")
        # The CSV export and every other page keep the strict policy.
        self.assertNotIn("frame-src", self.client.get("/team/report/?format=csv")["Content-Security-Policy"])
        self.assertNotIn("frame-src", self.client.get("/pilot/")["Content-Security-Policy"])

    @override_settings(POSTHOG_DASHBOARD=DASHBOARD)
    def test_absent_for_school_admins_and_anonymous(self):
        self.client.force_login(self.admin)
        self.assertEqual(self.client.get("/team/report/").status_code, 403)
        for path in ("/pilot/", "/schools/", f"/schools/{self.school.pk}/", f"/schools/{self.school.pk}/report/",
                     f"/schools/{self.school.pk}/observations/"):
            with self.subTest(path=path):
                page = self.client.get(path)
                self.assertEqual(page.status_code, 200)
                self.assertNotContains(page, "posthog")
                self.assertNotContains(page, TOKEN)
                self.assertNotIn("frame-src", page["Content-Security-Policy"])
        self.client.logout()
        self.assertEqual(self.client.get("/team/report/").status_code, 302)


class SetupCommandTests(TestCase):
    def run_command(self, *args, password=None):
        out = StringIO()
        with patch("getpass.getpass", side_effect=[password, password] if password else []):
            call_command(*args, stdout=out)
        return out.getvalue()

    def test_account_roles_are_scoped_and_never_staff(self):
        output = self.run_command("pilot_account", "lead", "--role", "team", password="a-Long-private-pass-42")
        self.assertIn("Created account lead", output)
        user = get_user_model().objects.get(username="lead")
        self.assertFalse(user.is_staff or user.is_superuser)
        self.assertTrue(user.has_perm("research.view_pilot_operations"))
        self.assertFalse(user.has_perm("research.publish_practice"))
        self.run_command("pilot_account", "lead", "--role", "publisher")  # existing account: no password prompt
        user = get_user_model().objects.get(username="lead")
        self.assertTrue(user.has_perm("research.publish_practice"))
        self.assertTrue(user.check_password("a-Long-private-pass-42"))
        with self.assertRaises(CommandError):
            self.run_command("pilot_account", "weak", password="12345")
        self.assertFalse(get_user_model().objects.filter(username="weak").exists())

    def test_school_roster_is_idempotent_and_lists_ids(self):
        get_user_model().objects.create_user("hw1-admin")
        self.run_command("pilot_school", "HW1", "--alias", "HW1-T1", "--alias", "HW1-T2", "--admin", "hw1-admin")
        output = self.run_command("pilot_school", "HW1", "--alias", "HW1-T1")
        self.assertEqual(School.objects.filter(name="HW1").count(), 1)
        school = School.objects.get(name="HW1")
        self.assertEqual(sorted(school.roster.values_list("alias", flat=True)), ["HW1-T1", "HW1-T2"])
        self.assertTrue(school.administrators.filter(username="hw1-admin").exists())
        entry = school.roster.get(alias="HW1-T1")
        self.assertIn(f"{entry.pk}  {school.pk}  HW1  HW1-T1  yes  none", output)
        issue_grant("consent-ref-1", schema_version=3, roster_entry=entry)
        self.assertIn("HW1-T1  yes  code issued", self.run_command("pilot_school"))

    def test_school_rejects_names_and_unknown_people(self):
        for alias in ("Abebe Kebede", "", "x" * 61, "a;b"):
            with self.subTest(alias=alias), self.assertRaises(CommandError):
                self.run_command("pilot_school", "HW2", "--alias", alias)
        with self.assertRaises(CommandError):
            self.run_command("pilot_school", "HW2", "--admin", "nobody")
        self.assertFalse(School.objects.filter(name="HW2").exists())
        self.assertFalse(RosterEntry.objects.exists())
