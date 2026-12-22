# Echo improvement plan and manual sync tests

14 December 2026 · Android teacher app and Django pilot service · source review of `feature/teacher-day-one` at `67e6275`

**The audio retention change is deferred.** Prioritize verifiable withdrawal, reliable sync and analytics that stays out of recording. A better model cannot recover missing audio or correct a mistaken submission. Keep the teacher-confirmed, model-free flow as the baseline while testing capture and review on the actual phones.

This is a proposed backlog and an unexecuted test protocol. It does not establish server availability, consent, device compatibility or model accuracy. [Status](STATUS.md) describes both a live Render deployment and unresolved hosting approval. Treat approval as unresolved. Use isolated test infrastructure and fabricated records until the advisor, school permissions, hosting decision, backup/restore evidence and applicable analytics consent are documented. See [ADR 019](adr/019-offline-recorded-reflection-pilot.md), [ADR 020](adr/020-provider-independent-pilot-infrastructure.md) and [analytics setup](ANALYTICS.md).

## Implementation in this checkout

Research sharing is on after consented enrollment. Weekly submission remains explicit. **Sync now** requests the expedited job, while job 3102 remains the periodic fallback. If a phone shows that it needs research support after a verified withdrawal request, an authorized operator can use `python manage.py withdraw_enrollment` and enter the study consent reference privately. Repeat the command to verify idempotency on staging. The phone cannot infer the outcome of that separate operator action.

The default development APK includes the model runtime. The existing approved-artifact gate applies to model-enabled field candidates. Job 3105 runs while charging and job 3106 runs when Android reports device idle. Neither promises an exact night-time start. Test both constraints with approved assets and keep the teacher confirmation flow in use.

The backlog below records the original findings and proposed acceptance criteria. Device validation, the staff dashboard update, PostHog delivery and further model evaluation are still pending.

## 1. Implementation order

Each numbered item is a proposed change set. P0 blocks the affected release path. P1 covers reliability and usability before expansion. P2 is optional and requires separate evidence. Android filenames below are in the [pilot package](../edge/android/app/src/main/java/org/ethioware/echo/pilot/).

### Deferred · Enforce the original 30-day audio deadline on deletion

**Evidence.** In [PilotData.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PilotData.kt), `deleteLesson` removes metadata but sets the tombstone deadline to deletion plus 15 days. `expire` checks that exact formula. Delete on day 29 and the hidden encrypted chunks can remain until day 44, even with routine cleanup.

**Android storage** — Capture the original expiry before removing metadata. Write a versioned tombstone first with the earlier of original expiry and deletion plus 15 days. Update validation and cleanup together. Purge already hidden legacy chunks at the next cleanup when the original deadline cannot be proven. Keep reads blocked throughout, retry interrupted key/file deletion, and update privacy copy in both languages.

**Done when** fake-clock tests cover days 1, 15 and 29, old tombstones, rollback, process death between writes and a powered-off device returning after expiry. No playback through combined recordings after deletion. No remaining chunks or keys after the first eligible cleanup. See D1.

### P0.2 · Make withdrawal reliable and distinguish it from delivery errors

**Evidence.** [ResearchQueue.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/ResearchQueue.kt) treats summary 401/403 as withdrawal and clears pending withdrawal on 200/401/403/410. [Django services](../server/pilot/research/services.py) can rotate credentials. An old token failing authentication does not prove that the grant's summaries were deleted. Deleting or newly excluding a lesson also triggers whole-grant withdrawal. The sender checks consent after a response but can already hold an old row before posting.

**Android + Django** — Agree on distinct outcomes for confirmed withdrawal, invalid credentials, expired grant and retryable failure. Require an explicit withdrawal acknowledgement to claim remote deletion. Stop new submissions immediately, clear unsent content, retain only the minimum encrypted pending state within retention, and provide a staff reconciliation path for lost credentials or expiry. Never keep expired tokens. Explain the whole-grant effect before delete/exclude. Serialize senders, recheck grant and item before each request, prioritize withdrawal after any in-flight request, and preserve Django's grant lock.

**Done when** withdrawal succeeds offline then online, during an upload and after a lost acknowledgement. No later item is sent, no stale response restores a row, revoked credentials never imply confirmed deletion, and withdrawn contributions disappear from reports and fresh CSVs. See R5–R7.

### P0.3 · Isolate analytics from recording and close consent gaps

**Evidence.** [PilotViewModel.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PilotViewModel.kt) forwards `record_attempt_result` through `usability` twice in synthetic mode and once otherwise. [Analytics.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/Analytics.kt) rejects that name before its capture exception handler on keyed builds. The task handler can display a private-storage error. `recording_started` also fires before service startup succeeds. The keyed backend enables lifecycle events and replay and calls flush on opt-out. Actual SDK delivery and masking need device evidence.

**Android + analytics owner** — Keep the attempt local once, send the existing start event only on verified capture, and isolate telemetry exceptions from teacher actions. Test every call site against event-specific property/value lists. Remove rating, relevance and lesson-language values from analytics under the repository's research-value restriction. Keep completion events and revise the dashboard accordingly. Audit automatic SDK events and disable unapproved ones. Gate SDK activity on persisted opt-in, test queued events on revocation, and disable replay until masking and sensitive-screen exclusion are verified, including PIN touches and enrollment. Require an explicit approved host for keyed field builds. [Gradle](../edge/android/app/build.gradle.kts) defaults to US ingestion while the documented pilot project uses EU.

**Done when** H1–H4 pass on keyed and keyless builds, with no misleading storage errors, pre-consent telemetry, sensitive content or recording failures caused by analytics. If verification fails, distribute only keyless builds.

### P1.1 · Make submitted reviews traceable and retry promptly

[ResearchTransfer.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/ResearchTransfer.kt) schedules periodic job 3102 every six hours with network and battery constraints. Each pass handles at most three due summaries. [PilotApp.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PilotApp.kt) exposes Submit and Withdraw but does not wire `syncResearch()`. A queue message can leave teachers unsure whether to resubmit.

1. **Android** — Add a constrained one-time job on explicit submission and withdrawal. Keep periodic recovery, avoid replacing it on every launch, and share one sender with a PIN-gated Sync now action. Respect retry deadlines, drain remaining batches, defer during capture and reschedule afterwards. Handle timeouts, non-JSON failures and throttling without losing the item.
2. Show class, Monday week, recipient scope and included counts before submission. Show queued, acknowledged, rejected, pending withdrawal and action needed with last attempt and retry guidance in both languages. Replace generic storage errors and English-prefix translation with typed states. Refresh after worker completion. Suppress unchanged submissions instead of promising a new upload.
3. **Django + Android** — Test v3 stable record IDs, changed revisions, late responses, second classes and Sunday/Monday boundaries in Addis Ababa time. Keep v1/v2 first-submission semantics explicit. Verify that re-enrollment on another device cannot silently inflate reporting. Resolve replacement policy before changing identity rules.

**Done when** R1–R7 pass. Proposed target is acknowledgement within two minutes for one due foreground submission on a healthy test connection with adequate battery. Measure background latency separately.

### P1.2 · Prove audio continuity and surface unusable input early

[RecordingService.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/RecordingService.kt) already checks route, handles calls and reconnects, tracks gaps and counts quiet/clipped samples. A connected but muted transmitter can still leave the teacher with unusable audio.

**Android + field testers** — Run A1–A3 first on every handset/K9 pair. Use sustained signal windows and recovery hysteresis to warn about prolonged near-silence or overload. Tune on adult rehearsals including intentional quiet. Show input, paused reason, reconnect guidance and saved versus interrupted duration after unlock. Keep notifications generic. Never switch to the phone mic silently, infer participation or count gaps as recorded time.

**Done when** every pair passes a full lesson-length screen-off rehearsal, mute recovery and interrupted playback checks. Compare saved seconds with playable audio and v3 totals. Record device, battery cost, heat, peak memory and missing seconds. Block failing pairs.

### P1.3 · Make review and signed content dependable

**Android + content team** — Test Home → save → Review now/Later → language → goal → signed practice → relevance, then the separate weekly rating. Preserve unfinished choices across relock and restart. Show the last verified pack version, update state and retry when offline. [PracticePack.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PracticePack.kt) already chooses the newest verified local pack. Keep signature checks and monotonic updates. Explain missing coverage without showing drafts. Move touched text into both string catalogs and obtain fluent Amharic review.

**Done when** C1–C2 and U1 pass. An adult tester can resume a review unaided, distinguish the two ratings and identify what will be shared at large text with TalkBack.

### P2 · Evaluate models behind the existing build gate

**ML + Android** — The runtime defaults on in development. Provide approved assets to build a model-enabled field candidate and verify charging and idle job execution separately. Freeze artifact hashes, licenses, preprocessing and [analysis rules](../edge/android/app/src/main/java/org/ethioware/echo/pilot/LessonAnalysis.kt). Use approved local reference material through the actual AAC decode path. Separate calibration and held-out speakers, rooms and devices. Compare float and quantized builds to the model-free baseline on the lowest-memory phone.

Report per-language precision/recall, mixed and unsupported-language abstention, sound confusion by duration, rejected versus uncertain coverage, runtime/audio duration, peak memory and battery. Agree minimum quality, coverage and resource limits before evaluation. Keep teacher confirmation authoritative. Never export recordings or timelines, identify speakers, add ASR or treat overlap as participation.

**Done when** M1 passes and the research lead signs off on held-out results and device budgets. Otherwise retain the baseline.

## 2. Manual test setup

Use disposable test phones, consenting adult rehearsal speech, fictional classes, staging PostgreSQL, a test signing key pair and an isolated PostHog project. Do not install over a teacher's data. Never collect enrollment codes, tokens, private text, raw payloads, replay links or audio in tickets.

| Build | Configuration | Expected connections |
|---|---|---|
| A | offline, no key, signed bundle | Local only |
| B | live flag, isolated HTTPS staging origin, matching pack verification key, no analytics key | Signed pack and consented research only |
| C | B plus test project key and explicit matching ingestion host | B plus independently consented PostHog |
| D | offline or synthetic with test analytics key | Analytics consent test only, no research origin |

Use `-PechoPilotEnvironment=live` and `-PechoResearchOrigin=https://<staging-host>` only for B/C. The live flag selects the network path. Never point these runs at production. Supply the test key privately through `ECHO_POSTHOG_KEY`, set `-PechoPosthogHost` explicitly and unset the key for A/B. Confirm APK hash, version, phone/OS, mic, locale, timezone and build capabilities before each run.

1. Have the operator confirm `/healthz` and `/readyz` return 200, then verify a signed pack is served at `/api/v1/pilot/practices`. Prepare two test schools, separate school admins, a team user and an active fictional roster entry. Record initial report counts.
2. From `server/pilot` on staging, run `python manage.py issue_enrollment --study primary --schema-version 3 --school-roster-entry <test-entry-id>` with the test consent evidence reference. Issue another without the roster option. Codes are single-use and valid for up to 24 hours. Reserve fresh grants for destructive scenarios.
3. Use Settings → Privacy & data for enrollment, submission, withdrawal and analytics. Inspect Django through authorized test views and aggregate counters. Use PostHog's test event stream and replay viewer separately. A signed pack GET can occur without enrollment. Analytics consent never authorizes a summary.
4. For a fast lab check on a connected, authorized Android test phone with job 3102 scheduled, run `adb shell cmd jobscheduler run -f org.ethioware.echo 3102` while online and idle, then background and reopen Echo to refresh. This bypasses scheduler constraints, **not** queue retry timestamps. Also run once without forcing, leaving the phone connected with adequate battery through a scheduled cycle. Record actual delay. Use **Sync now** on the updated app to request the expedited network-constrained job. Job 3102 remains the periodic fallback.

## 3. Manual scenarios and pass criteria

Run R1 → R5 in order on B, then repeat the happy path on C with analytics declined. Use separate fixtures for fault tests. The expected results below are acceptance criteria. Record current failures against the backlog.

### Research service and reports

| ID | Actions | Expected evidence |
|---|---|---|
| R1 | On A save and review a lesson. On B before enrollment try unchecked consent, short input, a valid-length invalid code, then a valid roster code. Try reusing it on another clean test phone. | A has no research controls or traffic. Invalid attempts yield no grant activation. Exactly one enrollment succeeds at `/api/v1/research/enroll`. School visibility notice appears. No summary yet. Flag misleading storage errors. |
| R2 | On B record two lessons for one class this week. Confirm the same language twice, rate one relevant and the other otherwise. Set a weekly rating. Run a job before submitting. Go offline, select the class/week, tap **Submit selected weekly review**, restart and unlock. | Zero summaries before explicit submit. One pending item survives restart. Local playback still works. |
| R3 | Reconnect, run a due job, reopen. Compare `/api/v1/research/summaries`, `/team/report/`, `/schools/<id>/report/` and each report with `?format=csv`. | One accepted v3 record, two lessons, two answered, one relevant, language count two, separate weekly rating. Saved seconds equal the sum of per-lesson seconds rounded up. Check only authorized fields per view. No titles, notes, audio, class names or model output. |
| R4 | Submit unchanged, then add a third reviewed lesson and resubmit the same week. With a staging fault fixture lose the response after commit and retry when due. Repeat with a second class. | Unchanged data adds nothing. Changed data replaces the same record with a higher revision and three lessons. Lost acknowledgement retries as duplicate without inflating totals. The second class stays distinct. |
| R5 | With accepted data, queue another edit offline. Tap **Stop sharing and withdraw**, restart offline, reconnect and run the job. Refresh reports and download fresh CSVs. | Local sharing stops immediately. Pending edit never uploads. `/api/v1/research/withdraw` confirms withdrawal, Django removes all grant summaries and report contributions. Ordinary local recordings remain playable. Previously downloaded CSVs do not update. |
| R6 | On fresh grants separately exclude a lesson, delete one, and use Delete all. Repeat withdrawal during a delayed upload. Rotate a test token before a separate withdrawal. | Each relevant action stops whole-grant sharing. Verify server state separately. No stale upload restores data. A rotated token must trigger reconciliation if summaries remain. Confirm the support-needed state when credentials are invalid. Staging can validate the staff reconciliation command separately. |
| R7 | Use an unlinked grant, cross-school admin and signed-out browser. Test a staged 503, timeout, 429 and permanent validation rejection. Use expired fixtures and run `python manage.py purge_research` twice in a disposable DB. | No unlinked data in school reports, no other school's HTML/CSV access. Temporary errors retain one retryable item. Permanent rejection is distinct from success. Expired rows disappear from reports and cleanup is repeatable. |

### PostHog and dependent services

| ID | Actions | Expected evidence |
|---|---|---|
| H1 | Compare B and C. On C decline analytics, restart, record, review and submit research. On D allow analytics without enrollment. Check test-host traffic and events. | B has no SDK events. Declined C has no telemetry or replay and research still works. D sends only allowed analytics after consent and never contacts research. Record any SDK requests before consent separately. |
| H2 | On C allow analytics. Try a disconnected mic, then a working mic. Record 75 seconds, cancel Stop once, save, rename, open from History, play, seek and rate. | Check one successful start, `recording_stop_cancelled`, `recording_saved` with `1_10m`, `recording_renamed`, `lesson_opened`, `playback_started`, `playback_seeked` and `lesson_rated`. Flag false starts, storage errors, duplicate events or research values. Compare direct guided review with History before interpreting funnel drop-off. |
| H3 | Use distinctive fake class, title and note text. Inspect test event properties, automatic events and an available replay across setup, relock, enrollment and playback. Generate events offline, opt out offline, reconnect, restart and repeat actions. | No identifying text, images, inferable PIN touches, codes, audio, private values or logs. No new capture after opt-out. Check whether buffered events drain and block rollout on unexpected delivery. The updated build disables replay. Masking verification belongs to a separately approved replay test build. |
| H4 | Compare test project events with the team dashboard at `/team/report/`. Check project, environment, date range, timezone and `ECHO_POSTHOG_DASHBOARD_URL`. Open the school report and test an unset embed configuration. | Team embed matches the configured project after refresh. No school embed or exposed sharing URL in school HTML. Django counts remain usable without the embed. Active installs and enrolled teachers have different denominators. |
| H5 | For a completed staging day with operations activity run `python manage.py export_pilot_operations --date YYYY-MM-DD` twice. Only on an approved isolated destination test `--send` with operator-configured approval, origin and token. | Dry runs send nothing. Compare stable insert IDs and counts for `echo summary accepted`, `echo summary retried`, `echo summary failed`. Verify destination totals after retry. No teacher IDs. This separate server export requires its own approval and scheduling. |
| C1 | On B publish an approved bilingual test revision at `/team/practices/`. Resume Echo while idle, open a new review, restart offline, then withdraw the fixture on staging and resume online. | New verified revision survives offline restart. After successful refresh withdrawn content is unavailable for new suggestions. Historical ratings keep their original revision. |
| C2 | Serve older, wrong-key and malformed test packs separately, then simulate an outage. Test a lab build without any valid local pack. | Last verified pack remains usable. Without a valid pack no draft appears. Local recording and playback still work. |

### Phone-only dependencies and device checks

| ID | Actions | Expected evidence |
|---|---|---|
| A1 | Deny then grant microphone permission. Check K9 muted and unmuted. Record screen-off, unplug USB, reconnect, simulate an adult test call, then stop and play across gaps. | No silent phone fallback or call audio. Pause and resume are clear. Gaps add no saved seconds. Compare with separate explicitly selected phone-mic run. |
| A2 | On a lab phone test below 32 MB free at start, below 8 MB during capture, and disconnected for over 20 minutes. Separately interrupt the process after several committed chunks and reboot. | Start blocked or capture ends safely. Committed chunks recover without invented audio or automatic restart. Check actual playback, not just duration. |
| A3 | Record a full rehearsal with screen off and a due research job. Background for over a minute. Unlock, play, seek, switch parts, combine and delete a source. | PIN relocks without stopping capture. Job defers during recording and later drains. No deleted audio accessible through combined playback. |
| D1 | Use fake-clock storage fixtures and a test-only key/file count inspector for P0.1. Delete on day 29, advance past day 30 and run cleanup. Repeat after restart and clock rollback. | Zero affected chunks/keys. UI disappearance alone cannot establish physical cleanup. Never change a real participant phone's clock. |
| U1 | On the smallest phone repeat review now/later in English and Amharic with large text and TalkBack. Interrupt at each step. Test Sunday reminder opt-in, notification denial, reboot and opt-out. | No clipped controls, lost choices or duplicate ratings. Reminder respects permission and preference, opens behind PIN and submits nothing. |
| M1 | Compare model-free, missing/corrupt asset and valid model lab builds offline using the same approved inputs. Start another recording during deferred analysis. | Capture and review remain available. Missing/failed inference never appears as silence. Uncertain and rejected intervals stay distinct. No model timeline leaves the device. |

## 4. Evidence and release decision

For each run record **case ID · APK hash · server revision · device/OS/mic · locale · network · local timestamp · expected/actual counts · latency · pass/fail/blocked · owner**. Use only redacted evidence. Mark fault-injection, key-count, replay and scheduler checks blocked when their prerequisites are missing. Remove disposable fixtures after verification.

For implementation PRs run the [repository checks](../AGENTS.md) for affected areas only. Add Android fake-clock, queue-race and analytics contract tests, Django grant/revision/report tests and shared fabricated v3 fixtures. Update [status](STATUS.md) with measured results and outstanding approvals.

**Release decision** — Hold all field builds on a retention or core recording failure. Hold connected research on unresolved consent, hosting, withdrawal, scope or duplicate-count failures. Omit the analytics key if consent or event delivery checks fail. Session replay is disabled in this build. Keep models disabled until P2 passes. Recheck each affected path after fixes.
