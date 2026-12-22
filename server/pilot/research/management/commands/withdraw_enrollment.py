import getpass

from django.core.management.base import BaseCommand, CommandError

from research.services import Rejected, withdraw_by_reference


class Command(BaseCommand):
    help = "Withdraw a grant after verifying a participant's request, including when the phone lost its token."

    def handle(self, *args, **options):
        reference = getpass.getpass("Consent reference from the verified withdrawal request: ")
        try:
            withdraw_by_reference(reference)
        except Rejected as error:
            raise CommandError("Grant not found. Check the study record privately.") from error
        self.stdout.write("Grant withdrawn and stored summaries removed.")
