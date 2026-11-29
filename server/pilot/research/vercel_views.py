from django.conf import settings
from django.db import DatabaseError
from django.http import Http404, JsonResponse
from django.utils.crypto import constant_time_compare
from django.views.decorators.http import require_GET

from .services import purge


@require_GET
def purge_rehearsal(request):
    if not settings.VERCEL_STAGING:
        raise Http404
    supplied = request.headers.get("Authorization", "")
    if not settings.VERCEL_CRON_SECRET or not constant_time_compare(supplied, f"Bearer {settings.VERCEL_CRON_SECRET}"):
        return JsonResponse({"status": "unauthorized"}, status=401)
    try:
        purge()
    except DatabaseError:
        return JsonResponse({"status": "unavailable"}, status=503)
    return JsonResponse({"status": "ok"})
