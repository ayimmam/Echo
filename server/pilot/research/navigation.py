from django.urls import reverse

from .content_views import PERMISSIONS


def portal_navigation(request):
    user = request.user
    if not user.is_authenticated:
        return {"portal_links": []}

    current = request.resolver_match.url_name if request.resolver_match else None
    links = []

    def add(route, label, description, related=()):
        links.append({"url": reverse(route), "label": label, "description": description,
                      "current": current in (route, *related)})

    if any(user.has_perm(f"research.{permission}") for permission in dict.fromkeys(PERMISSIONS.values())):
        add("pilot-practices", "Practice library", "Review and publish bilingual teaching cards.")
    if user.pilot_schools.exists() or user.pilot_observation_schools.exists():
        add("pilot-schools", "Schools", "Open the rosters, reports and observations you have access to.",
            ("pilot-school", "pilot-school-report", "pilot-observers", "pilot-observe", "pilot-edit-observation"))
    if user.has_perm("research.view_pilot_operations"):
        add("pilot-team-report", "Team report", "Track enrollment and weekly submissions across schools.")
        add("pilot-operations", "Operations", "Check submissions and retention jobs.")
    if user.has_perm("research.view_research_aggregate"):
        add("pilot-primary-research", "Primary research", "View restricted aggregate findings.")
    if user.has_perm("research.view_secondary_aggregate"):
        add("pilot-secondary-research", "Secondary research", "View restricted secondary study findings.")
    return {"portal_links": links}
