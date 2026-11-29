from datetime import timedelta
from django.conf import settings
from django.core.management.base import BaseCommand,CommandError
from django.utils import timezone
from research.models import Maintenance
class Command(BaseCommand):
    help='Exit nonzero when purge is overdue; output no participant information.'
    def handle(self,*args,**options):
        row=Maintenance.objects.filter(name='purge').first()
        if not row or timezone.now()-row.last_success>timedelta(hours=settings.PURGE_MAX_AGE_HOURS):raise CommandError('Retention maintenance overdue')
        self.stdout.write('Retention maintenance current')
