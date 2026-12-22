# Usability analytics (PostHog)

Purpose: know whether teachers actually use Echo during the pilot and where they get stuck. Not for evaluating teachers.

## What is sent — and what never is

| Sent (only after the teacher taps **Allow**) | Never sent |
|---|---|
| Allowlisted events in [`Analytics.kt`](../edge/android/app/src/main/java/org/ethioware/echo/pilot/Analytics.kt): app opened/backgrounded, PIN unlock result, recording started/stopped/saved (length bucket only), stop cancelled, rename (custom/default), lesson opened, playback/seek/switch, language confirmation completed, lesson and weekly rating completed, mic check result, support opened, sound estimate card shown (`sound_estimate_shown`, no properties) | Audio, transcripts, recording names, notes, class names, learner details, research summaries, enrollment codes |
| Super properties: environment, app version, UI language, grade, subject | Name, phone number, school (map phones to teachers yourself via the Support ID) |
| Screen replay is disabled in current builds | Screen replay and PIN touches |

The teacher can switch it off any time in Settings → Privacy & data. Opting out stops capture immediately.

## Plug in the key

1. Create a PostHog project and use the approved ingestion host for its region. Keep session replay disabled.
2. Build the APK with the project key (`phc_...`). Keep it out of git — CI's secret guard rejects it.

   ```sh
   ECHO_POSTHOG_KEY=phc_... ./gradlew :app:assembleRelease -PechoFieldRelease=true -PechoPilotAssets=/abs/ASSETS \
     -PechoPosthogHost=https://eu.i.posthog.com   # the Echo pilot project is in the EU region
   ```

   Without a key the APK contains no analytics SDK at all.
3. Create the dashboard once with a personal API key (scopes `dashboard:read/write`, `insight:read/write`, `sharing_configuration:read/write`). The script defaults to `https://eu.posthog.com`, reuses an existing "Echo pilot usability" dashboard, turns on sharing and prints the `ECHO_POSTHOG_DASHBOARD_URL=https://eu.posthog.com/embedded/<token>` line for the research service (team-only section on `/team/report/`):

   ```sh
   POSTHOG_PERSONAL_API_KEY=phx_... python3 tools/analytics/create_posthog_dashboard.py --project-id 12345
   ```

   It adds: daily and weekly active teachers, recordings by length, record→save→open→rate funnel, accidental-stop prevention, weekly retention, playback behaviour, rating completion, mic check results, PIN failures, renames.

## Reading it

- **Adoption target** (README): at least 6 of 8 teachers active in 3 of 4 weeks → "Weekly active teachers" and "Weekly retention".
- A teacher's Support ID (Settings → Privacy) is the first 8 characters of their PostHog person ID; use it to open their test events when they report a problem.
- Use isolated project traffic to verify that revocation stops delivery, including events queued before opt-out.

Before field use, record advisor approval for this processing (see DECEMBER_PILOT_RELEASE.md, PostHog section) and add it to the consent script read to teachers.
