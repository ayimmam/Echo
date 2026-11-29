import json
import os
import uuid
from datetime import date, datetime, time, timedelta
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from django.core.management.base import BaseCommand, CommandError
from django.utils import timezone

from research.models import OperationsDay


class DenyRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Command(BaseCommand):
    help = "Print or deliver one closed day of allowlisted, aggregate PostHog operations events."

    def add_arguments(self, parser):
        parser.add_argument("--date", type=date.fromisoformat)
        parser.add_argument("--send", action="store_true")

    def handle(self, *args, **options):
        today = timezone.localdate()
        day = options["date"] or today - timedelta(days=1)
        if not today - timedelta(days=30) <= day < today:
            raise CommandError("Select a completed day within the last 30 days.")
        row = OperationsDay.objects.filter(pk=day).first()
        if row is None:
            return
        timestamp = timezone.make_aware(datetime.combine(day, time.min)).isoformat()
        events = [
            {
                "event": name,
                "timestamp": timestamp,
                "properties": {
                    "distinct_id": "echo-pilot-service",
                    "$insert_id": str(uuid.uuid5(uuid.NAMESPACE_URL, f"echo-pilot:{day}:{name}")),
                    "$process_person_profile": False,
                    "$geoip_disable": True,
                    "count": count,
                },
            }
            for name, count in (
                ("echo summary accepted", row.accepted),
                ("echo summary retried", row.duplicates),
                ("echo summary failed", row.failures),
            )
        ]
        if not options["send"]:
            self.stdout.write(json.dumps(events))
            return

        origin = os.environ.get("ECHO_POSTHOG_ORIGIN", "")
        token = os.environ.get("ECHO_POSTHOG_PROJECT_TOKEN", "")
        parsed = urlsplit(origin)
        if (os.environ.get("ECHO_POSTHOG_APPROVED") != "yes" or not token or
                parsed.scheme != "https" or not parsed.hostname or parsed.username or
                parsed.password or parsed.path not in {"", "/"} or parsed.query or parsed.fragment):
            raise CommandError("Configure the approved PostHog HTTPS origin and project token.")
        body = json.dumps({"api_key": token, "batch": events}).encode("utf-8")
        request = Request(origin.rstrip("/") + "/batch/", data=body, headers={"Content-Type": "application/json"})
        try:
            with build_opener(DenyRedirects).open(request, timeout=8) as response:
                if response.status not in {200, 201, 202}:
                    raise CommandError("PostHog did not acknowledge the operations batch.")
        except OSError as error:
            raise CommandError("PostHog delivery failed. Retry the same date.") from error
