# Echo status — 2026-12-13

Single place for "what works, what's pending, what's next". Update it in the PR that changes a feature's status. Detail lives in the linked docs; this page does not claim device or field validation that has not been recorded.

## Working today (automated checks pass)

**Teacher APK (`edge/android`)**
- Four-tab Compose app (Home, History, Reflection, Settings; recording starts from Home) in English and draft Amharic; class profiles, setup, permissions, accessibility labels.
- Guided lesson review after Stop and save (name → Review now/Later → language → goal + signed card → rating), with "lessons to review" entry points on Home, Lesson detail and Reflection. Short choices are radio lists, not dropdowns. **Not yet checked on a device.**
- Record/Stop with foreground service, screen-off capture, external K9/USB mic by default with routed-signal check and no silent fallback to the phone mic.
- 16 kHz mono AAC chunks, AES-GCM with per-file Keystore keys, app-private and backup-excluded, interrupted-session recovery, 30-day expiry + tombstone deletion.
- Private excerpt playback, combined recording, lesson exclusion/deletion, teacher notes.
- Lesson review: language confirmation (Amharic/English/both/other/unsure), goal choice, signed practice card, one required relevance rating; Sunday weekly reflection with separate weekly rating; opt-in Sunday 18:00 reminder.
- Signed practice-pack verification, offline cache, withdrawal on sync; historical ratings pinned to card revision.
- Field builds open the teacher setup on new installs and hide the rehearsal demo shortcut. Day-one release includes the verified general practice and uses teacher-confirmed language; model artifacts have a separate field validation gate.
- On-device ONNX language/sound models available when the runtime and approved assets are packaged; without them the app records, plays back and shows cards normally (language is teacher-confirmed). Launch models (lead decision D4/D5, [FINAL_IMPLEMENTATION_PLAN.md](FINAL_IMPLEMENTATION_PLAN.md)): pyannote segmentation-3.0 (sound) and VoxLingua107 ECAPA (language), exported with `ml/export/`. **Unvalidated; accuracy not measured.**
- Analysis rules `december-audio-v2` (`SoundAccounting.kt`): rejected input (partial, quiet, clipped) kept apart from model uncertainty; explicit model state (loaded/absent/failed + reason); failure reason codes.
- Lesson detail shows a sound estimate card (one voice / several voices at once / quiet / not sure / not checked, with a fixed caveat) when a sound model result exists. Draft Amharic. **Not yet checked on a device.**
- Opt-in encrypted research outbox (live builds only), idempotent retry, whole-grant withdrawal. The manifest declares `ACCESS_NETWORK_STATE` for the connectivity-constrained Android job. The fixed live debug build launched after an in-place update on a Pixel 8a with the same counts of encrypted lesson and audio files.

- 4-digit app PIN (PBKDF2 hash, throttled after 5 wrong tries, relock after 1 min in background; forgotten PIN = erase local data).
- Name recordings right after saving, rename any recording or combined recording.
- Whole-recording player: slider to any point, ±15 s, previous/next part, older/newer recording.
- Stop-recording confirmation so an accidental tap doesn't end the lesson.
- Opt-in PostHog usability analytics (see [ANALYTICS.md](ANALYTICS.md)).

**Service (`server/pilot`)**
- Django + PostgreSQL: roster/schools, scoped enrollment grants (v1/v2/v3), numeric weekly ingest, withdrawal, purge, backups, health/readiness.
- Practice dashboard at `/team/practices/`: bilingual drafts, educator + Amharic review records, approve/publish/withdraw, ECDSA-signed pack at `/api/v1/pilot/practices`, Grades 1–4 coverage check.
- Public site and teacher setup guide at `/` and `/teacher-setup/`; the signed-in workspace shows tools by role. Staff pages share Echo’s app styling and the practice library shows each revision’s review status.
- Reports: `/schools/<id>/report/` (school admins: per-teacher and per-week counts, hours, reviews) and `/team/report/` (Echo team: per-school counts, enrollment funnel, weekly trend), both with CSV export.
- School-scoped views, observer entries, operations export with PostHog allowlist (off unless explicitly approved).
- Synthetic rehearsal deployments: Render blueprint and Vercel/Neon staging.
- **Render blueprint used as the live December pilot host** under lead decision D2, pending advisor approval and a hosting ADR ([RENDER_LIVE_PILOT.md](RENDER_LIVE_PILOT.md)).
- PostHog dashboard (EU) embedded on `/team/report/` via `ECHO_POSTHOG_DASHBOARD_URL`; `tools/analytics/create_posthog_dashboard.py` defaults to EU and prints the embed link.
- Management commands `pilot_school` (schools + teacher pseudonyms) and `pilot_account` (team accounts and roles).

**Tooling/CI (this change)**
- `AGENTS.md`/`CLAUDE.md`, `SECURITY.md`, CODEOWNERS, PR template, Dependabot.
- Path-aware CI with one required check (`CI result`) and a secret guard.
- `-PechoFieldRelease=true` build gate (refuses to build without a signed pack) and env-only release signing.
- `tools/release/verify_practice_pack.py` checks a pack exactly as the phone will.

## Android follow-up in this checkout

- Research sharing starts after consented enrollment. Submitted summaries use an expedited network-constrained job, with **Sync now**, a submission preview, and separate pending, confirmed and support-needed withdrawal states.
- Keyed analytics starts after persisted opt-in. Recording start events follow microphone verification. Session replay is disabled pending device verification, and analytics events omit lesson language and rating values.
- The model runtime defaults on in development builds. Field builds still require the December asset gate to package models. Android schedules analysis while charging or device-idle and gives capture priority.
- Recording shows sustained low-input and clipping warnings. Verify warning thresholds on actual phone and mic pairs. The Android changes and draft Amharic strings need device and fluent-language review.
- Audio retention enforcement was deferred. See the [implementation and test plan](IMPLEMENTATION_AND_SYNC_TEST_PLAN.md) for the known late-deletion gap and staging scenarios.

## Pending (not done, or not evidenced)

| Item | Blocker / owner |
|---|---|
| Device check of the reworked teacher journey (four tabs, guided review, option lists) on the smallest pilot phone, in English and Amharic, at large text and with TalkBack; fluent-Amharic review of the new strings | Yoseph, Hanna; Amharic reviewer |
| Educator and fluent-Amharic approval of the remaining practice cards | Pack version 1 already contains the reviewed general practice, “Recall one idea” |
| Device matrix: every phone + K9 pair, screen-off, kill/reboot, low storage, battery/PSS, TalkBack, large text | Physical devices (Yoseph, Hanna) — no emulator in this repo's dev setup |
| Language/sound models: licensed artifact that fits the lowest-memory phone; frozen thresholds | ML (Yordanos, Anteneh). Not required for Monday — see runbook |
| Live service on an approved in-country host; TLS, backups/restore, alerts | Ops; Render/Vercel are synthetic-only |
| Consent, school permissions, annotation-audio custody route, advisor go/no-go record | Advisor and schools |
| PostHog: project key, replay setting, dashboard creation, advisor approval, add to teacher consent script | Anteneh + advisor; nothing is sent from builds without a key or teachers who decline |
| Reports only fill once phones are on a **live** build with enrollment; the Monday offline build sends no summaries | Live host + consent |
| WP9 reference annotation, WP10 transient ASR, secondary (Grades 11–12) content | Later phases; not in the primary pilot |

## Suggestions for the current version only

**Security**
1. Turn on branch protection for `claude/main`: require PR, 1 review, CODEOWNERS review, and the `CI result` check; block force-push.
2. Enable GitHub secret scanning + push protection and Dependabot alerts (free on this public repo).
3. Keep the content-signing private key off any laptop that runs builds; sign packs only on the publishing host and keep two offline copies of the *public* DER.
4. Move the coursework `.docx`/PDF material out of this public repo; it enlarges clones and may include unpublished personal details.
5. The first field build is "offline" (no research origin). Keep it that way until the live host and consent are approved — it removes the whole network attack surface.

**Efficiency**
1. CI now skips untouched areas, caches Gradle/pip, and cancels superseded runs; most docs PRs finish in under a minute.
2. Retire the duplicate `defaultConfig` block in `app/build.gradle.kts` and the legacy demo screens once the pilot UI is frozen; both slow reviews.
3. Ship the ONNX Runtime dependency only in model builds (already gated); keep the field APK model-free until a model passes device tests.

**Practicality**
1. Bump `-PechoVersionCode` on every APK you hand out, and record the SHA-256 with `tools/release/create_pilot_manifest.py`, so support can tell builds apart.
2. Give each pilot phone a printed one-page card with the teacher instructions from `DECEMBER_PILOT_RELEASE.md` and the support contact.
3. Do a 10-minute adult rehearsal recording on each phone + mic before the first classroom lesson.

Runbook for the first recording week: [FIELD_RECORDING_RUNBOOK.md](FIELD_RECORDING_RUNBOOK.md).
