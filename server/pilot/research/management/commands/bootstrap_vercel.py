import os

from django.conf import settings
from django.contrib.auth import get_user_model, password_validation
from django.contrib.auth.models import Permission
from django.core.exceptions import ValidationError
from django.core.management import call_command
from django.core.management.base import BaseCommand, CommandError
from django.db import connection, transaction

from research.content_views import PERMISSIONS


class Command(BaseCommand):
    help = "Migrate and initialize the isolated Vercel rehearsal database."

    def handle(self, *args, **options):
        if not settings.VERCEL_STAGING or connection.vendor != "postgresql":
            raise CommandError("This command only initializes the synthetic Vercel PostgreSQL database.")
        user_model = get_user_model()
        operator = user_model(username="echo-rehearsal")
        password = os.environ.get("ECHO_VERCEL_OPERATOR_PASSWORD", "")
        try:
            password_validation.validate_password(password, operator)
        except ValidationError:
            raise CommandError("Set a strong, private ECHO_VERCEL_OPERATOR_PASSWORD.") from None

        # Serialize builds targeting the same disposable database, even across separate deployments.
        # Use a direct PostgreSQL URL so the session lock stays with this connection.
        with connection.cursor() as lock:
            lock.execute("SELECT pg_try_advisory_lock(%s)", [177957307])
            if not lock.fetchone()[0]:
                raise CommandError("Another Vercel build is migrating this database. Retry after it finishes.")
            try:
                call_command("migrate", interactive=False, stdout=self.stdout)
                call_command("purge_research", stdout=self.stdout)
                with transaction.atomic():
                    operator, created = user_model.objects.get_or_create(username=operator.username)
                    if created:
                        operator.set_password(password)
                        operator.save(update_fields=["password"])
                    permissions = Permission.objects.filter(
                        content_type__app_label="research",
                        codename__in=[*PERMISSIONS.values(), "view_pilot_operations", "view_research_aggregate"],
                    )
                    operator.user_permissions.add(*permissions)
            finally:
                lock.execute("SELECT pg_advisory_unlock(%s)", [177957307])
        self.stdout.write("Synthetic rehearsal database ready.")
