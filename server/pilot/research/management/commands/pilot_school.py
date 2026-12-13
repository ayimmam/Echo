import re

from django.contrib.auth import get_user_model
from django.core.management.base import BaseCommand, CommandError
from django.db import transaction

from research.models import RosterEntry, School

# Pseudonyms only (for example HW1-T1). Spaces are refused so a full name is harder to slip in by habit.
ALIAS = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,59}")


class Command(BaseCommand):
    help = ("Create or update a pilot school, its teacher pseudonyms and its admins/observers. Idempotent. "
            "With no school name, list schools and roster entry IDs (needed for issue_enrollment).")

    def add_arguments(self, parser):
        parser.add_argument("school", nargs="?", help="School label as the team uses it (not a teacher name).")
        parser.add_argument("--alias", action="append", default=[], help="Teacher pseudonym, repeatable. Never a real name.")
        parser.add_argument("--admin", action="append", default=[], help="Existing username to make school administrator.")
        parser.add_argument("--observer", action="append", default=[], help="Existing username to make school observer.")

    def handle(self, *args, **options):
        if options["school"]:
            self._update(options)
        self._list()

    @transaction.atomic
    def _update(self, options):
        name = options["school"].strip()
        if not name or len(name) > 100:
            raise CommandError("School name must be 1-100 characters.")
        for alias in options["alias"]:
            if not ALIAS.fullmatch(alias):
                raise CommandError(f"Pseudonym {alias!r}: use letters, digits, '-' or '_' only (max 60), never a real name.")
        users = get_user_model().objects
        people = {}
        for role in ("admin", "observer"):
            people[role] = []
            for username in options[role]:
                user = users.filter(username=username).first()
                if user is None:
                    raise CommandError(f"No account {username!r}. Create it first with pilot_account.")
                people[role].append(user)
        matches = list(School.objects.filter(name=name))
        if len(matches) > 1:
            raise CommandError(f"More than one school is named {name!r}; fix this before adding teachers.")
        school = matches[0] if matches else School.objects.create(name=name)
        self.stdout.write(("Using" if matches else "Created") + f" school {school.pk}: {school.name}")
        for alias in options["alias"]:
            entry, created = RosterEntry.objects.get_or_create(school=school, alias=alias)
            if not created and not entry.active:
                self.stdout.write(f"  {alias} exists but is inactive; left inactive.")
        school.administrators.add(*people["admin"])
        school.observers.add(*people["observer"])

    def _list(self):
        self.stdout.write("roster_id  school_id  school  alias  active  enrolled_grant")
        for entry in RosterEntry.objects.select_related("school").order_by("school__name", "alias"):
            grant = getattr(entry, "grant", None)
            state = "none" if grant is None else ("withdrawn" if grant.withdrawn_at else ("enrolled" if grant.enrolled_at else "code issued"))
            self.stdout.write(f"{entry.pk}  {entry.school_id}  {entry.school.name}  {entry.alias}  {'yes' if entry.active else 'no'}  {state}")
