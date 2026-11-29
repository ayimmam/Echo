from datetime import timedelta
from pathlib import Path

import certifi

from django.core.exceptions import ImproperlyConfigured
from django.test import RequestFactory, TestCase, override_settings
from django.utils import timezone

from pilot_backend.vercel_config import database

from .models import Maintenance
from .vercel_views import purge_rehearsal


class VercelRehearsalTests(TestCase):
    def test_dedicated_database_requires_a_single_tls_hostname(self):
        config = database("postgresql://test:p%40ss@db.example.test/staging?sslmode=disable")
        self.assertEqual(config["PASSWORD"], "p@ss")
        self.assertEqual(config["OPTIONS"]["sslmode"], "verify-full")
        self.assertEqual(config["OPTIONS"]["sslrootcert"], certifi.where())
        self.assertTrue(Path(config["OPTIONS"]["sslrootcert"]).is_file())
        for value in ("", "sqlite:///test.db", "postgres://test@db.example.test/staging",
                      "postgres://test:password@db.example.test/staging?hostaddr=192.0.2.1",
                      "postgres://test:password@db.example.test/staging?host=other.example.test"):
            with self.subTest(value=value), self.assertRaises(ImproperlyConfigured):
                database(value)

    @override_settings(VERCEL_STAGING=True, VERCEL_CRON_SECRET="a" * 32, PURGE_MAX_AGE_HOURS=48)
    def test_rehearsal_cron_requires_its_own_token(self):
        factory = RequestFactory()
        endpoint = "/internal/vercel/purge"
        self.assertEqual(purge_rehearsal(factory.post(endpoint)).status_code, 405)
        self.assertEqual(purge_rehearsal(factory.get(endpoint)).status_code, 401)
        authorized = factory.get(endpoint, HTTP_AUTHORIZATION=f"Bearer {'a' * 32}")
        self.assertEqual(purge_rehearsal(authorized).status_code, 200)
        self.assertTrue(Maintenance.objects.filter(name="purge").exists())

    def test_rehearsal_cron_is_absent_from_field_service(self):
        self.assertEqual(self.client.get("/internal/vercel/purge").status_code, 404)

    def test_field_readiness_keeps_the_one_hour_threshold(self):
        Maintenance.objects.create(name="purge", last_success=timezone.now() - timedelta(hours=2))
        self.assertEqual(self.client.get("/readyz").status_code, 503)
        with override_settings(PURGE_MAX_AGE_HOURS=48):
            self.assertEqual(self.client.get("/readyz").status_code, 200)
