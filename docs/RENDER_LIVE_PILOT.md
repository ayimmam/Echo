# Render: live December pilot runbook

13 December 2026 · applies from Mon 14 Dec 2026 · owner: lead (Anteneh)

> **Deviation, not yet approved.** The in-country hosting requirement in `TEAM_CONTEXT.md` §6.8 and
> `DECEMBER_PILOT_DEPLOYMENT.md` says real research data needs an approved Ethiopian PostgreSQL host.
> By lead decision D2 (`FINAL_IMPLEMENTATION_PLAN.md`), the existing Render blueprint (`render.yaml`,
> previously labelled "synthetic-only") receives the 8 pilot teachers' **numeric weekly summaries**.
> Still owed: **advisor sign-off** and a **hosting ADR** that records provider, region, backups (PITR
> window), deletion date and the move to an in-country host. `ECHO_HOSTING_APPROVED=yes` and
> `ECHO_RETENTION_APPROVED=yes` in `render.yaml` record the lead's decision, not that approval.

What the service holds: hashed enrollment codes and tokens, consent *references* (never names), school
labels, teacher **pseudonyms**, numeric weekly summaries (30-day expiry), staff accounts and the signed
practice pack. No audio, notes, transcripts or teacher names ever reach it (rule 1).

## 1. Before deploying (once)

1. **Plans.** In the Render dashboard confirm the web service and `echo-synthetic-db` are **not** on the
   Free plan. Free web services sleep after 15 minutes idle (the phone times out after 4–10 s, so the
   first sync of the day would fail), have no Shell and no pre-deploy command. Free Postgres expires 30
   days after creation, is deleted 14 days later, and has no backups. Cron jobs have no free plan.
2. **Do not rename** anything in `render.yaml`. Render matches resources by name, so a rename creates a
   new, empty database and orphans the old one. The `echo-synthetic-*` names are historical.
3. **Region.** Note the service and database region in the ADR (it cannot be changed in place).
4. **Clear rehearsal data** (Render Shell on `echo-synthetic-research`; `cd server/pilot` first if
   `manage.py` is not in the current directory). Look first, then delete:

   ```sh
   python manage.py shell -c "from research.models import *; print({m.__name__: m.objects.count() for m in (Grant, Summary, School, RosterEntry, Observation, OperationsDay)})"
   python manage.py shell <<'PY'
   from django.db import transaction
   from research.models import Grant, Observation, OperationsDay, RateWindow, RosterEntry, School
   with transaction.atomic():
       Grant.objects.all().delete()          # cascades to Summary
       Observation.objects.all().delete()
       RosterEntry.objects.all().delete()
       School.objects.all().delete()
       OperationsDay.objects.all().delete()
       RateWindow.objects.all().delete()
   PY
   python manage.py shell -c "from django.contrib.auth.models import User; print(list(User.objects.values_list('username', 'is_active')))"
   # Deactivate every rehearsal/test account that is not a real person on the team:
   python manage.py shell -c "from django.contrib.auth.models import User; User.objects.filter(username__in=['echo-rehearsal']).update(is_active=False)"
   ```

   Practice revisions and the pack are kept (they are the December content).

## 2. Environment (web service `echo-synthetic-research`)

| Variable | Value | Notes |
|---|---|---|
| `ECHO_ENV` | `production` | from blueprint |
| `ECHO_SECRET_KEY` | generated | from blueprint |
| `ECHO_ALLOWED_HOSTS` | `echo-synthetic-research.onrender.com` (copy the exact host from the dashboard) | Render's health check uses this host. Add a custom domain here too (comma-separated) if you add one |
| `ECHO_TRUSTED_PROXY` | `yes` | Render terminates TLS and sets `X-Forwarded-Proto` |
| `ECHO_HSTS_INCLUDE_SUBDOMAINS`, `ECHO_HSTS_PRELOAD` | `no` | HSTS max-age is 1 year; never preload `onrender.com` |
| `ECHO_CONTENT_SIGNING_KEY` | `/etc/secrets/practice-signing-key.pem` | Secret File, section 3 |
| `ECHO_POSTHOG_DASHBOARD_URL` | `https://eu.posthog.com/embedded/<token>` | Secret; section 6. **Leave empty on the two cron jobs** |
| `ECHO_DB_*` | from `echo-synthetic-db` | `ECHO_DB_SSLMODE=require` encrypts but does not verify the server certificate; record in ADR |

An invalid `ECHO_POSTHOG_DASHBOARD_URL` stops the service at start-up. On the web service Render then
cancels the deploy and keeps the previous version serving; on a cron job it would stop the retention
purge, which is why it stays empty there.

## 3. Signing key (practice packs)

The phones accept cards only from a pack signed by the private key whose public half
(`pilot/practice-key.der`) is bundled in the **live APK**.

1. Use the field P-256 key that produced the APK's `practice-key.der` (not the Vercel rehearsal key).
2. Render → `echo-synthetic-research` → Environment → **Secret Files** → add `practice-signing-key.pem`
   with the PEM contents. It is mounted at `/etc/secrets/practice-signing-key.pem`.
3. In the Shell, confirm it matches the APK and that `openssl` exists (signing calls the `openssl` CLI):
   `which openssl && openssl pkey -in /etc/secrets/practice-signing-key.pem -pubout -outform DER | sha256sum`
   and compare with `sha256sum pilot/practice-key.der` on the release machine.
4. If the pack currently on Render was signed with another key, re-sign it: in `/team/practices/` a
   publisher publishes (or withdraws and republishes) a card. Every publish re-signs the whole pack
   with a higher version. Phones only replace their bundled pack with a **higher version**.
5. Verify from the release machine:

   ```sh
   mkdir -p /tmp/packcheck/pilot && cp ASSETS/pilot/practice-key.der /tmp/packcheck/pilot/
   curl -fsS https://HOST/api/v1/pilot/practices -o /tmp/packcheck/pilot/practice-pack.json
   python3 tools/release/verify_practice_pack.py /tmp/packcheck
   ```

## 4. Deploy

1. Merge the launch branch (or point the Blueprint at it) and **Manual Deploy → Deploy latest commit**.
   Pre-deploy runs `migrate` and `purge_research`.
2. Check: `curl -s https://HOST/healthz` → `{"status": "ok", ...}`; `curl -s https://HOST/readyz` →
   `ready` (needs the purge cron to have run within 1 h); `curl -sI https://HOST/api/v1/pilot/practices`
   → `200`.
3. Phones: build with `-PechoPilotEnvironment=live -PechoResearchOrigin=https://HOST` (exact host, no
   path; the app does not follow redirects).

What the phone uses: `GET /api/v1/pilot/practices` (signed pack), `POST /api/v1/research/enroll`,
`/summaries`, `/withdraw`. These are JSON-only POSTs authenticated by the one-time code or bearer
token, CSRF-exempt by design, no cookies, no CORS headers (not needed for a native app), body limit
4 KiB (the phone also refuses > 4 KiB), rate-limited. Staff pages keep Django CSRF; `/team/practices/`
accepts up to 24 KiB.

Known limit: behind Render's proxy all phones probably share one rate-limit bucket (the server keys on
the connecting address): 10 enrollments/min, 30 API calls/min, and 5 staff log-in attempts/min in
total. Enroll phones one after another; on HTTP 429 wait a minute.

## 5. Staff accounts

One account per person; never share. No Django admin site is installed; use the Shell.

```sh
python manage.py pilot_account <lead-username> --role team --role publisher
python manage.py pilot_account <name> --role team                 # sees /team/report/ incl. PostHog
python manage.py pilot_account <name> --role author               # December cards: author / educator / amharic / publisher
python manage.py pilot_account <school-admin-username>             # no role; school access comes from pilot_school --admin
```

New accounts prompt for a password (12+ characters, policy-checked). Existing accounts only gain roles.

## 6. PostHog dashboard embed

1. Personal API key (`phx_…`, scopes dashboard, insight, sharing_configuration read+write) from
   PostHog EU → Settings → Personal API keys. Project ID from Project settings.
2. `POSTHOG_PERSONAL_API_KEY=phx_... python3 tools/analytics/create_posthog_dashboard.py --project-id <ID>`
   (re-running is safe: it reuses the dashboard and adds only missing insights).
3. Copy the printed `ECHO_POSTHOG_DASHBOARD_URL=https://eu.posthog.com/embedded/<token>` into the web
   service's Environment (not the cron jobs) and save (Render redeploys).
4. Sign in → `/team/report/` → "App usage (PostHog)". Only users with the `team` role see it; school
   pages never do. The page's CSP allows framing `https://eu.posthog.com` only on that page.
5. The shared link is viewable by anyone who has it. If it leaks: `--rotate-sharing` and update the env
   var; or disable sharing in PostHog.

## 7. Enrollment: 4 schools, 8 teachers

Only after consent is recorded for each teacher, and linked to a school only when the consent covers
teacher-linked school access. Codes last **24 hours**; grants last **30 days from issue** (codes issued
on 14 Dec expire 13 Jan 2027). Issue codes on the day you sit with the teacher.

```sh
# Schools and pseudonyms (labels below are examples; never a teacher's name). Idempotent; prints roster IDs.
python manage.py pilot_school HW-S1 --alias S1-T1 --alias S1-T2
python manage.py pilot_school HW-S2 --alias S2-T1 --alias S2-T2
python manage.py pilot_school HW-S3 --alias S3-T1 --alias S3-T2
python manage.py pilot_school HW-S4 --alias S4-T1 --alias S4-T2
# Optional school admin / observer (accounts must exist):  --admin <username> --observer <username>
python manage.py pilot_school                      # list: roster_id school_id school alias active state

# One code per teacher, using that teacher's roster_id from the list. It asks for the consent
# evidence reference (e.g. the consent form number), never a name, and prints the code once.
python manage.py issue_enrollment --schema-version 3 --school-roster-entry <roster_id>
```

Enter the code on the teacher's phone together with them (Research enrollment field; it can be
pasted). Do not put codes in chat, tickets or spreadsheets. If the phone lost the response:
`python manage.py rotate_enrollment` (asks for the consent reference; resets that grant's data).

After enrolling: `python manage.py pilot_school` shows `enrolled` per pseudonym, and `/team/report/`
→ Enrollment shows "Phones enrolled". Summaries appear only after a teacher completes a **weekly
review** in the app (Reflection), not at enrollment; then the school row and "By week" fill in.

## 8. Daily checks

- `https://HOST/readyz` is `ready`; Render: last runs of `echo-synthetic-purge` (every 15 min) and
  `echo-synthetic-readiness` (hourly) succeeded. Turn on failure notifications for both.
- `/team/report/`: phones enrolled, teachers submitting in the last 7 days, last received.
- `/team/operations/`: failures in the last 7 days.
- Embedded PostHog: daily active teachers, record → save → open → rate, mic check failures.
- Never ask a teacher to send audio.

## 9. Rollback and pilot end

**Rollback (stop sending live data):** stop issuing codes; rebuild the APK with
`-PechoPilotEnvironment=offline` (no research origin), the same signing key and a **higher**
`echoVersionCode`, and install it as an in-place update (never uninstall: that deletes lessons). The
offline build sends nothing to the server; PostHog still works if the key is supplied. Keep the purge
cron running so existing summaries still expire. Server code rollback: Render → Deploys → roll back,
only to a build compatible with the applied migrations.

**Deletion at pilot end** (date to be fixed in the ADR):

1. Grants expire 30 days after issue and the purge cron deletes them with their summaries within
   15 minutes; summaries also expire 30 days after collection. A teacher's in-app withdrawal deletes
   their summaries immediately.
2. Then remove what the purge does not: schools and pseudonyms
   (`python manage.py shell -c "from research.models import *; Observation.objects.all().delete(); Grant.objects.all().delete(); RosterEntry.objects.all().delete(); School.objects.all().delete()"`)
   and deactivate staff accounts.
3. Wait out the database's point-in-time-recovery window (3 days on a Hobby workspace, 7 days on Pro or higher) and do not create
   exports. If the service is not moving to an in-country host, delete the Render database, then
   record the date in the ADR.
4. PostHog: disable dashboard sharing, and delete pilot persons/recordings per the advisor's decision.
