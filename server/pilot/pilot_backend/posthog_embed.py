"""Validate the PostHog dashboard link shown to the Echo team (ECHO_POSTHOG_DASHBOARD_URL).

Only an EU-region shared or embedded dashboard link is accepted. The access token is a bearer secret:
anyone with the link can view the dashboard, so it lives in the host's environment, never in git.
Plain module (no Django imports) so settings.py can use it.
"""
import re

ORIGIN = "https://eu.posthog.com"
_PATTERN = re.compile(r"https://eu\.posthog\.com/(?:embedded|shared)/([A-Za-z0-9_-]{8,128})/?")


def parse_dashboard_url(value):
    """Return None for an empty value, a dict of safe URLs for a valid link, else raise ValueError."""
    value = (value or "").strip()
    if not value:
        return None
    match = _PATTERN.fullmatch(value)
    if not match:
        raise ValueError(
            "ECHO_POSTHOG_DASHBOARD_URL must be https://eu.posthog.com/embedded/<token> or /shared/<token>, "
            "with no query string or fragment."
        )
    token = match.group(1)
    return {
        "origin": ORIGIN,
        "embed_url": f"{ORIGIN}/embedded/{token}",
        "share_url": f"{ORIGIN}/shared/{token}",
    }
