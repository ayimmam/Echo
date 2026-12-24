# Plan: make the Android app and the Render service work together

22 December 2026 · based on `claude/main` at `ec4317e` plus the uncommitted work in the main checkout

**Goal.** An enrolled teacher's phone sends its weekly summary to Render, the summary appears in the right reports, withdrawal removes it, new practice cards reach the phone, opt-in usage analytics reach the team dashboard, and the on-device models run without harming recording.

**Starting point, as given by the lead on 22 December.** Teachers have the app installed. Nobody is enrolled, so no summaries are being sent. Render is the only web host; Vercel is dropped. There will be one Render service and no paid test copy. Decisions are recorded at the end.

This plan sets the order of work. Test cases (R1–R7, H1–H5, C1–C2, A1–A3, M1) are defined in [IMPLEMENTATION_AND_SYNC_TEST_PLAN.md](IMPLEMENTATION_AND_SYNC_TEST_PLAN.md) and are not repeated here. Operating steps are in [RENDER_LIVE_PILOT.md](RENDER_LIVE_PILOT.md).

## What was checked on 22 December

| Check | Result |
|---|---|
| Render `/healthz`, `/readyz` | 200, `ready`. Pages answer in about half a second once the host name resolves |
| Live card pack | Version 1 with one card, `recall-an-idea`, for Grades 1–4 and all subjects. Four more drafts are in the repository |
| Render deploys | A merge to `claude/main` starts one. The live version is `ec4317e`, without the uncommitted server changes |
| Android on the current checkout | 147 unit tests pass; debug build and lint complete with no lint errors |
| Android with analytics compiled in (dummy key) and models off | Compiles; unit tests pass |
| Server on the current checkout | 61 tests run, 1 skipped, none failed; no missing migrations |
| GitHub | Branch protection, secret scanning and push protection are all off on this public repository |
| Not checked | Any phone, any signed-in page, the signing-key match, Render's plan and settings, PostHog, model accuracy |

Looking up the Render host name took 30 seconds from the main Mac with `curl`, while `dig` answered at once and other sites were normal. The cause is unknown and may be local to that network. Test it from a pilot phone in stage 0, because the app gives up on slow connections.

## Problems found in the code

These block or undermine the goal. Each was read in the source; F3 was also reproduced in a throwaway database.

| ID | Problem | Effect on a teacher |
|---|---|---|
| F1 | `PilotViewModel.task` reports every failure as "Could not access private data". Enrollment and sync use it, and the code field is cleared on tap | A wrong code or no internet looks like broken storage, and the code must be typed again |
| F2 | `ResearchProjection.buildV3` requires every lesson in the week to match the class's *current* grade, language and size. Lessons keep the values from when they were recorded | Correcting the class size midweek makes that week impossible to submit |
| F3 | Deleting or excluding **any** lesson while enrolled withdraws the whole enrollment. The withdrawn grant keeps its one-to-one link to the roster entry until it expires, so issuing a new code fails with a database error | Deleting one test recording ends sharing, and that teacher cannot rejoin with school reporting for up to 30 days |
| F4 | API and login rate limits use the connecting address. Behind Render's proxy that is probably shared | All phones share 30 requests a minute; five login attempts a minute from anyone can lock out all staff |
| F5 | The app never shows its version, build type or server | Support cannot tell which build a teacher has |
| F6 | Live enrollment uses summary format v3, but there is no v3 contract document, `/healthz` reports 2, and the release manifest lists only v1 and v2 | The phone and server can drift apart unnoticed |
| F7 | The analytics host defaults to the US region; the project is in the EU | A development build with a key sends events to the wrong region. Field builds already require an explicit host |
| F8 | The model folder is `~/echo-assets` in the launch script and `~/echo-pilot-assets` in the export guide | A release can pick up missing or old models |
| F9 | A deleted lesson cannot be restored. Its details are erased at once and only the encrypted audio stays for 15 days; withdrawing from research erases that too | A teacher who deletes a lesson by accident loses it, although the audio is still on the phone |

## Order of work

| Stage | Result | Depends on | Who |
|---|---|---|---|
| 0 | Known starting point and approvals in motion | — | Lead, testers |
| 1 | Pending work merged and deployed | 0 for deploy | Agent, lead merges |
| 2 | Vercel removed; rehearsal rules for the one live service | 1 | Agent |
| 3 | F1–F9 fixed | 1 | Agent |
| 4 | Sync proven on one test phone | 2, 3 | Lead, testers |
| 5 | More than one card live, updates proven | 4 | Content reviewers, lead |
| 6 | First teacher enrolled, then the rest | 4, approvals | Lead |
| 7 | Analytics on | 4, advisor approval | Agent, lead |
| 8 | Lightweight models on, with their cost to phones on the dashboard | 7, device results | Agent, ML, testers |

Stages 5 and 7 do not depend on each other. Stage 8 needs stage 7, because the dashboard gets its device figures through analytics. Do not hold stage 6 for 7 or 8: the app is designed to work without analytics or models.

### Stage 0 — Establish the facts

1. **Identify the installed build on each phone.** Open Settings → Privacy & data. If "Optional research contribution" is there, it is a live build; if not, it is offline and can never sync until updated. With a cable, `adb shell dumpsys package org.ethioware.echo` gives the version code.
2. **Confirm the release signing key** matches the installed app (`apksigner verify --print-certs` on the APK that was handed out). Without the same key, phones cannot be updated without losing every lesson. Stop and decide with the advisor if it does not match.
3. **Check the card key.** Run `tools/release/verify_practice_pack.py` on the live pack with the `practice-key.der` from the installed build (Render runbook, section 3).
4. **Check Render.** The web service and database must not be on the Free plan, and both scheduled jobs must have run recently.
5. **Check the network.** From a pilot phone, open `/teacher-setup/` on school Wi-Fi and on mobile data, and note the time to load.
6. **Turn on GitHub protection** for `claude/main`: pull requests, the `CI result` check, no force pushes, secret scanning and push protection. Merging deploys to production, so this matters before stage 1.
7. **Start the approvals:** the hosting decision record for Render (region, backups, deletion date), advisor sign-off, and consent wording that covers numeric summaries, school access and analytics.

*Done when* there is a table of phone, version code, live or offline, and signer match, and items 2–4 pass.

### Stage 1 — Land the pending work (done 22 December)

Merged as pull requests 28, 29 and 30. Render deployed the server change and answered `/healthz` and `/readyz` afterwards.

The files sit on `feature/teacher-day-one`, whose pull request is merged. Its content equals `claude/main`, so the changes move to new branches without conflicts.

1. **Server pull request:** `services.py`, `tests.py`, `withdraw_enrollment.py`. It has no migration and does not change the API. Merge first, then check `/healthz` and `/readyz`.
2. **Android pull request:** sync states, analytics limits, analysis scheduling, capture warnings, strings, and the matching dashboard script and documents. Splitting it further is not worthwhile because `PilotViewModel.kt` and the string files are shared.
3. **Documentation pull request:** this plan, the index and `AGENTS.md`.

CI builds only the default variant, so repeat the analytics-on, models-off test run if the Android part changes before merging.

*Done when* all three are merged, CI passes and Render serves the new commit.

### Stage 2 — One Render service

1. **Remove Vercel** (code done): its files, settings, routes, signing branch, runbook and separate dependency list are gone. `requirements.txt` is the only dependency list, and the service refuses to start on Vercel.
2. **The lead deletes the Vercel project and its database** after confirming that they hold only synthetic data.
3. **Rehearse on the live service only while nobody is enrolled.** Use a fictional school and roster entry, then remove them (Render runbook, section 1). Finish stage 4 before the first real code is issued.
4. **Never rehearse these on the live service:** test cards, wrong keys, lost replies, outages, expiry and token rotation. Cover them with automated tests and a local server with a throwaway database.
5. **Check the Python version on Render.** Nothing in the repository sets it, so Render uses its own default for the service, while CI tests on 3.12. Compare the version in the Render build log, then pin it with a `PYTHON_VERSION` setting.

With no test copy, every server merge goes straight to production. CI on PostgreSQL is the last check, so keep server changes small and additive, and know which Render deploy to roll back to before merging.

*Done when* server tests pass without Vercel code and the fault cases above have automated tests.

### Stage 3 — Fix the blockers

One pull request per row, server before phone, each with a test that fails first.

| Fix | Change | Test |
|---|---|---|
| F3 server | On withdrawal, clear the grant's `roster_entry`. A new code still needs a **new** consent reference, so recovery cannot override a withdrawal. Show the operator the real error. No migration needed | Withdraw, then issue with the same roster entry and a new reference: works. Same reference: refused |
| F3 phone | Deleting a lesson no longer ends the enrollment. Its numbers (length, confirmed language, rating) stay in that week's summary; no audio, name or note is ever sent. Excluding a lesson still removes it, and **Stop sharing and withdraw** still removes everything. **Gate:** the advisor agrees, and the consent script and the delete message both say so. Until then the current behaviour stays | Delete before and after submitting: still enrolled, totals unchanged. Withdraw afterwards: all summaries gone |
| F9 | Keep the lesson's details, encrypted, with its hidden audio, and add **Recently deleted** with a Restore button behind the PIN. Restoring is possible for 15 days or until the lesson is 30 days old, whichever comes first, because older lessons expire anyway | Delete and restore: audio, title, note and review return. Restore after 30 days: refused. Works after a restart |
| F1 | Give enrollment and sync their own results: wrong or expired code, no connection, server busy, storage problem. Keep the code in the field unless it was accepted or refused | One view-model or queue test per result; both languages |
| F2 | Use the newest lesson's stored size and language for the summary. Changing grade or subject on a class that has lessons creates a new class | Change size midweek, then submit: accepted by `services.validate` |
| F4 | Limit API calls per token or code and logins per account plus address, with a higher overall cap. Confirm how Render sets the forwarded address before trusting it | Two clients behind one address do not block each other; repeated failures still do |
| F5 | On the About page show version, version code, build type, server host and card pack version | String tests; visual check on a phone |
| F6 | Write `RESEARCH_SUMMARY_V3.md`, and add one shared example file that both the Kotlin and Django tests read. Correct `/healthz` and the manifest | Changing a field on one side fails the other side's test; CI runs both when the example changes |

Fix F7 (no default host) and F8 (one folder name) in the same period; both are one-line changes.

*Done when* F1–F6 and F9 are merged and deployed, apart from the F3 phone change if its gate is still open.

### Stage 4 — Prove sync on one test phone

Use a phone with no teacher data, a fictional school and a fictional roster entry.

1. Build a live APK for the Render service with the real public card key, signed with a separate test key. Leave analytics and models off.
2. Run R1 to R7 in order, except the fault steps listed in stage 2, which run locally. Record case, APK hash, server commit, phone, network, expected and actual counts, and delay.
3. Build the release candidate for the real service with the release key and a higher version code. Install it **over** the currently distributed version on a test phone that has recordings, and check that every lesson still plays.
4. Update teacher phones in place, one first, then the others.

*Done when* R1–R7 pass, one foreground submission is acknowledged within two minutes on a normal connection, and the in-place update loses nothing. If step 3 fails, do not touch teacher phones.

### Stage 5 — Practice cards

1. Load the drafts with `submit_december_drafts`. Independent educator and fluent-Amharic reviewers record their decisions at `/team/practices/`. The author cannot review their own card.
2. Run C1 and C2 as automated or local tests: update, withdraw, offline restart, wrong key, older pack.
3. On the live service, publish approved cards only. Each publish goes to every live phone.
4. Bundle the newest pack in the next APK so that fresh installs start with it.

*Done when* a teacher phone shows pack version 2 or later after a sync and keeps it offline, and the local withdrawal test passes.

### Stage 6 — Enroll teachers

**Gate:** stage 4 passed, the hosting decision and advisor sign-off are recorded, and the teacher's consent is signed.

1. Remove all rehearsal rows from the live database (Render runbook, section 1). From here on, no more rehearsals on the live service.
2. Create schools and pseudonyms with `pilot_school`, and staff accounts with `pilot_account`.
3. Enroll one teacher in person. Codes last 24 hours and are used once. Enrollment lasts 30 days from the day the code is issued, so issue it on the day.
4. After that teacher's first weekly review, compare the phone, `/team/report/`, the school report and both CSV files. Then enroll the others.
5. Check `/readyz`, the scheduled jobs and failed submissions daily.

*Done when* each consenting teacher shows as enrolled and each submitted week is counted once. Any wrong-school exposure, duplicate count or failed withdrawal stops enrollment.

### Stage 7 — Usage analytics

**Gate:** advisor approval and a line in the consent script.

1. Use a separate test project first. Build with its key and the EU host, and run H1 to H4, including opting out while offline.
2. Create the dashboard with `create_posthog_dashboard.py`, filtered to live builds. Put the link in the Render web service only; the scheduled jobs must not have it.
3. Release a keyed build to one phone, then to the rest.
4. Leave H5 (daily server counts to PostHog) off unless it is approved separately.

*Done when* nothing is sent before consent or after opting out, no event holds names, notes, language or ratings, and the dashboard appears for the team role only.

### Stage 8 — Lightweight models, with their cost visible

The lead has decided that the models ship. Their accuracy on Hawassa classrooms has never been measured, so the existing caveat stays on screen and the teacher's own language choice always wins.

**Make them light**

1. Start from the numbers on record: the sound model is 6 MB; the language model is 86 MB and used about 373 MB of memory on a Mac.
2. Shrink the language model with `quantize_language.py`. It needs at least 100 consented four-second windows for its parity check, and the smaller model must also be faster on the phone.
3. Load one model at a time, and analyse an even sample of windows from long lessons instead of all of them. Keep the current rules: only while charging or idle, never while recording.
4. Agree limits before measuring. Proposed for a 40-minute lesson on the lowest-memory pilot phone: at most 40 MB added to the app, 200 MB peak memory, 15 minutes of work and 3% battery.
5. If the language model misses the limits, ship the sound model alone. That needs a change to the December build gate, which now demands both.

**Show the cost on the web dashboard**

6. After each analysis send one opt-in event, `analysis_finished`, with ranges only: result (done, interrupted, out of memory, failed), lesson length, work time, peak memory, battery used while not charging, and model version. No lesson identifier and no model output. The app already measures work time; memory and battery are new.
7. Add dashboard charts for failed or interrupted analyses, work time, memory and battery, by app and model version. They appear on `/team/report/` through the existing PostHog section, for the team role only.
8. Update the consent text and `ANALYTICS.md`. Only teachers who allow analytics are counted, so show the number of phones reporting beside the charts.

**Release**

9. Verify both models with `verify_pilot_models.py`; record hashes and licences. Educator and Amharic reviewers approve the wording.
10. Run M1 on the lowest-memory phone, then release to one teacher for a few days, then to the rest.
11. Turn the models off with an ordinary update if any phone runs out of memory, loses a recording or exceeds the limits.

*Done when* the lowest-memory phone stays within the limits, no recording is lost, a missing model shows as "not checked" rather than silence, and the dashboard shows figures from a real phone.

## Release rules for every stage

- Server first, then phones. The server keeps accepting older builds.
- Higher version code, same signing key, in-place update, manifest saved outside git.
- One phone for a day before the rest.
- To stop: pause new codes and ship an offline build with a higher version code. Keep the purge job running. Roll the server back only to a version that fits the current migrations.

## Known and deferred

- **Late audio deletion stays as it is** (decision 4). A lesson deleted on day 29 keeps its hidden encrypted audio until about day 44. The consent wording should say that deleted audio may stay on the phone, encrypted, for up to 15 more days.
- Dependabot pull requests: take the small updates one at a time after stage 4. Django 6.1 is a major upgrade and should wait until the pilot ends. The `cryptography` one can be closed, since Vercel was its only user.
- Moving to an Ethiopian host stays a separate project (`infra/in-country/django/`).

## Lead decisions, 22 December

| # | Decision | Effect on this plan | Still owed |
|---|---|---|---|
| 1 | No second Render service; use the existing one | Stage 2 rules: rehearse only before the first enrollment, fault tests run locally | — |
| 2 | Deleted lessons stay in research sharing | F3 phone change in stage 3 | Advisor agreement, consent script, delete message |
| 3 | On-device models ship, if lightweight, and their cost to phones appears on the web dashboard | Stage 8 | Agreed limits; consent text for the new event |
| 4 | Do not shorten late audio deletion, so that accidental deletions can be restored | F9 adds the restore feature, which does not exist yet | Consent wording on the extra 15 days |
