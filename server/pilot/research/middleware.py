from django.conf import settings

CSP = "default-src 'none'; style-src 'self'; img-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'"


class PrivateResponses:
    def __init__(self, get_response): self.get_response = get_response
    def __call__(self, request):
        response = self.get_response(request)
        response['Cache-Control'] = 'no-store'
        # Same-origin forms need their Origin or Referer for Django's HTTPS CSRF checks.
        response['Referrer-Policy'] = 'same-origin'
        response['X-Frame-Options'] = 'DENY'
        policy = CSP
        # A view may opt in to framing the configured PostHog dashboard origin, and nothing else.
        # This only lets the page embed that origin; nobody may frame Echo (frame-ancestors/X-Frame-Options).
        dashboard = getattr(settings, 'POSTHOG_DASHBOARD', None)
        if dashboard and getattr(response, 'echo_frame_src', None) == dashboard['origin']:
            policy += f"; frame-src {dashboard['origin']}"
        response['Content-Security-Policy'] = policy
        return response
