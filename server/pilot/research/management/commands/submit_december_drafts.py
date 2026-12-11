import json
from pathlib import Path

from django.contrib.auth import get_user_model
from django.core.management.base import BaseCommand, CommandError
from django.db import transaction

from research.content_views import apply_action
from research.models import PracticeRevision


class Command(BaseCommand):
    help = "Submit the five implementation-plan practices as drafts under a named Echo Team account."

    def add_arguments(self, parser):
        parser.add_argument("username")

    @transaction.atomic
    def handle(self, *args, **options):
        user = get_user_model().objects.filter(username=options["username"], is_active=True).first()
        if user is None or not user.has_perm("research.add_practicerevision"):
            raise CommandError("Supply an active account with practice draft permission.")
        source = Path(__file__).resolve().parents[2] / "december_practice_drafts.json"
        count = 0
        for card in json.loads(source.read_text()):
            if not PracticeRevision.objects.filter(card_id=card["id"]).exists():
                apply_action(user, "draft", {"content": json.dumps(card)})
                count += 1
        self.stdout.write(f"Submitted {count} drafts for review.")
