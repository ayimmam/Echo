import getpass

from django.contrib.auth import get_user_model, password_validation
from django.contrib.auth.models import Permission
from django.core.exceptions import ValidationError
from django.core.management.base import BaseCommand, CommandError
from django.db import transaction

# School administrator and observer roles are set per school with pilot_school --admin/--observer.
ROLES = {
    "team": "view_pilot_operations",          # /team/report/ (with the PostHog embed) and /team/operations/
    "author": "add_practicerevision",
    "educator": "review_pedagogy",
    "amharic": "review_amharic",
    "publisher": "publish_practice",
    "researcher": "view_research_aggregate",
    "secondary": "view_secondary_aggregate",
}


class Command(BaseCommand):
    help = ("Create an individual pilot account (never staff/superuser) or add roles to an existing one. "
            "One person per account; never share accounts.")

    def add_arguments(self, parser):
        parser.add_argument("username")
        parser.add_argument("--role", action="append", choices=sorted(ROLES), default=[])

    def handle(self, *args, **options):
        users = get_user_model().objects
        user = users.filter(username=options["username"]).first()
        if user is None:
            user = get_user_model()(username=options["username"])
            password = getpass.getpass("Private password for this person (min 12 chars): ")
            if password != getpass.getpass("Repeat password: "):
                raise CommandError("Passwords do not match")
            try:
                password_validation.validate_password(password, user)
            except ValidationError:
                raise CommandError("Password does not meet the configured policy") from None
            user.set_password(password)
            created = True
        else:
            created = False
        permissions = list(Permission.objects.filter(
            content_type__app_label="research", codename__in=[ROLES[role] for role in options["role"]]))
        with transaction.atomic():
            user.save()
            user.user_permissions.add(*permissions)
        roles = ", ".join(sorted(options["role"])) or "none"
        self.stdout.write(("Created" if created else "Updated") + f" account {user.username}; roles added: {roles}.")
