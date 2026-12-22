# Echo repository index

Read this instead of searching. It says which file owns what, so you can open one or two files rather than sweep the tree. Rules are in [AGENTS.md](../AGENTS.md), current state in [STATUS.md](STATUS.md), next work in [ANDROID_WEB_PLAN.md](ANDROID_WEB_PLAN.md).

```sh
python3 tools/index/repo_index.py outline PilotViewModel   # declarations with line numbers, any .kt or .py file
python3 tools/index/repo_index.py check                    # run after adding, renaming or deleting a file
```

## How the two halves connect

```
Phone (edge/android)                                     Render web service (server/pilot)
MainActivity → PilotApp → PilotViewModel → PilotStore    pilot_backend/urls.py → research/*.py → PostgreSQL
  PracticeLibrary.sync     ── GET  /api/v1/pilot/practices ──────▶ content_views.practice_pack (signed pack)
  ResearchQueue.enroll     ── POST /api/v1/research/enroll ──────▶ views.enroll    → services.enroll
  ResearchQueue.send       ── POST /api/v1/research/summaries ───▶ views.ingest    → services.accept → reports
  ResearchQueue.withdraw   ── POST /api/v1/research/withdraw ────▶ views.withdraw  → services.withdraw
  Analytics (opt-in)       ── PostHog EU ── embedded dashboard ──▶ /team/report/
```

The phone has a server address only when built with `-PechoPilotEnvironment=live -PechoResearchOrigin=https://HOST`. Render deploys `claude/main` automatically.

## Where to go for a task

| Task | Open first | Tests |
|---|---|---|
| Enrollment, sync, retry or withdrawal on the phone | `ResearchQueue.kt`, `ResearchTransfer.kt`; screen: `ResearchSettings` in `PilotApp.kt` | `ResearchQueueTest.kt` |
| Weekly summary fields | `ResearchProjection.buildV3` in `ResearchQueue.kt` **and** `services.validate` in `services.py` (they must match exactly) | `ResearchQueueTest.kt`, `test_december.py`, `test_live_pilot.py` |
| Enrollment codes, tokens, expiry on the server | `services.py`, `issue_enrollment.py`, `rotate_enrollment.py`, `withdraw_enrollment.py` | `research/tests.py` |
| Practice cards: review, publish, sign | `content_views.py`, `content.py` | `test_december.py` |
| Practice cards on the phone | `PracticePack.kt`; choosing a card: `LessonReview.kt`, `LessonReviewFlow.kt` | `DecemberPilotTest.kt`, `LessonReviewFlowTest.kt` |
| Recording, microphone, interruptions | `RecordingService.kt`, `MicrophoneInput.kt`; screen: `PilotCaptureUi.kt` | `PilotStoreTest.kt`, `RecordingWaveformTest.kt` |
| Stored data, expiry, deletion, encryption | `PilotData.kt` (`PilotStore`), `AndroidPrivateFiles.kt`, `AuthenticatedEnvelope.kt` | `PilotStoreTest.kt`, `AuthenticatedEnvelopeTest.kt` |
| PIN lock | `PinLock.kt`, `PilotSecurityUi.kt` | `PinAndPlaybackTest.kt` |
| On-device models | `LessonAnalysis.kt`, `SoundAccounting.kt`, `SoundEstimate.kt`, `WindowModels.kt`; export: `ml/export/` | `SoundAccountingTest.kt`, `SoundEstimateTest.kt`, `StageTimeTest.kt` |
| Usage analytics | `Analytics.kt`, `AnalyticsBackend.kt`, `create_posthog_dashboard.py`, `posthog_embed.py` | `test_posthog_dashboard.py`, `test_reports.py` |
| Team and school reports, CSV | `reports.py`, `schools.py`, `operations.py` | `test_reports.py` |
| User-visible text | `EnglishStrings.kt`, `AmharicStrings.kt`, `Strings.kt` (keys); older inline text uses `tr(locale, en, am)` from `PilotLanguage.kt` | `StringsTest.kt`, `PilotLanguageTest.kt` |
| Build flags, release gates, signing | `edge/android/app/build.gradle.kts` | release commands in `FIELD_RECORDING_RUNBOOK.md` |
| Server settings, security headers, hosting | `settings.py`, `middleware.py`, `render.yaml` | `test_live_pilot.py`, `test_vercel.py` |

## Android: `edge/android/app/src/main/java/org/ethioware/echo/`

The real app is `MainActivity.kt` plus `pilot/`. **Everything else there (`EchoApp.kt`, `EchoViewModel.kt`, `SyntheticDemoActivity.kt`, `data/`, `domain/`, `ui/screens/`, `ui/components/`) is the old synthetic demo**; skip it unless the task names it. `ui/i18n/` and `ui/theme/` are shared.

| File in `pilot/` | Owns |
|---|---|
| `PilotApp.kt` | Navigation, four tabs, PIN gate, all Settings pages, shared widgets (`PilotCard`, `Page`, `OptionList`) |
| `PilotViewModel.kt` | All screen state and actions; `task {}` runs storage work and turns any exception into one storage error |
| `PilotCaptureUi.kt` | Welcome, Home, microphone controls, active recording |
| `PilotReviewUi.kt` | History, lesson detail, sound estimate card, Reflection tab |
| `LessonReviewFlow.kt` | Guided review after saving: language, goal, card, rating |
| `LessonReview.kt` | Review, suggestion and rating data |
| `PilotSecurityUi.kt` | PIN screens, analytics consent, rename and stop dialogs, `TimelinePlayer` |
| `PinLock.kt` | PIN hash and throttle; `AudioTimeline` |
| `PilotData.kt` | `ClassProfile`, `LocalLesson`, `PilotStore` (every read, write, expiry and delete) |
| `AndroidPrivateFiles.kt` | Keystore-backed files, `PilotRuntime.store`, `ExpiryJob` |
| `AuthenticatedEnvelope.kt` | AES-GCM envelope format |
| `RecordingService.kt` | Foreground capture, encoding, pause and resume, low-input and clipping warnings |
| `MicrophoneInput.kt`, `RecordingWaveform.kt` | Input routing; live level display |
| `CombinedRecording.kt`, `CombinedRecordingUi.kt` | Joining recordings |
| `PracticePack.kt` | Pack signature check, card choice, download (`PracticeLibrary`) |
| `Coaching.kt`, `CardLocalization.kt`, `ReflectionComposer.kt` | Built-in goals and older card text; weekly summary text |
| `ResearchQueue.kt` | Summary payloads v1–v3, encrypted outbox, enrollment, withdrawal states |
| `ResearchTransfer.kt` | HTTPS client and sync jobs |
| `LessonAnalysis.kt` | Decode, 4-second windows, model run, analysis job |
| `SoundAccounting.kt`, `SoundEstimate.kt`, `LocalAnalysis.kt` | Time accounting and failure codes; teacher wording; signal-only check |
| `AnalysisJob.kt` | Unused: not in the manifest and nothing calls it |
| `Analytics.kt` | Allowlisted events and properties |
| `PilotLanguage.kt`, `WeeklyReminder.kt` | `tr()` and `pilotCopy()`; weekend reminder |

Build variants, chosen in Gradle: `WindowModels.kt` in `withPilotModels/` or `withoutPilotModels/`; `AnalyticsBackend.kt` in `withAnalytics/` or `withoutAnalytics/`.

Background job IDs: 3101 expiry · 3102 sync every 6 h · 3104 sync now · 3105 analysis while charging · 3106 analysis while idle · 3103 retired.

| Gradle property | Effect |
|---|---|
| `echoPilotEnvironment` | `offline` (default), `synthetic` or `live` |
| `echoResearchOrigin` | HTTPS server address; `live` only |
| `echoFieldRelease` | Requires the signed pack; hides the demo |
| `echoPilotAssets` | Folder outside the repo holding `pilot/` assets |
| `echoPilotModelRuntime`, `echoDecemberRelease` | Package ONNX Runtime; require both models |
| `echoPosthogKey` (or env `ECHO_POSTHOG_KEY`), `echoPosthogHost` | Compile analytics in; the pilot project is EU |
| `echoVersionCode`, `echoVersionName` | Raise the code for every APK handed out |

Signing comes only from env: `ECHO_KEYSTORE_PATH`, `ECHO_KEYSTORE_PASSWORD`, `ECHO_KEY_ALIAS`, `ECHO_KEY_PASSWORD`.

## Server: `server/pilot/`

| File | Owns |
|---|---|
| `pilot_backend/urls.py` | Every route |
| `pilot_backend/settings.py` | Environments, approval gates, security settings (all env vars start `ECHO_`) |
| `pilot_backend/posthog_embed.py` | Validates the dashboard link |
| `pilot_backend/vercel_config.py`, `research/vercel_views.py`, `bootstrap_vercel.py`, `vercel.json` | Vercel rehearsal; to be removed (plan stage 2) |
| `pilot_backend/wsgi.py`, `pilot_backend/asgi.py`, `manage.py` | Entry points |
| `research/models.py` | `Grant`, `Summary`, `School`, `RosterEntry`, `PracticeRevision`, `PracticePack`, `OperationsDay` and others |
| `research/services.py` | Enroll, validate, accept, withdraw, rate limits, purge, aggregates |
| `research/views.py` | JSON API wrapper (size, type and rate limits), login, health, public pages |
| `research/content.py`, `research/content_views.py` | Card validation and signing; review and publish workflow |
| `research/december_practice_drafts.json` | The five December card drafts |
| `research/reports.py`, `research/schools.py`, `research/operations.py`, `research/outcomes.py` | Reports and CSV; school views and observations; counters; usefulness result |
| `research/navigation.py`, `research/middleware.py` | Staff menu by role; content security policy |
| `research/templates/research/`, `research/static/research/` | Pages and `pilot.css` |

| Route | Who |
|---|---|
| `/healthz`, `/readyz`, `/`, `/teacher-setup/`, `/api/v1/pilot/practices` | Public |
| `/api/v1/research/{enroll,summaries,withdraw}` | One-time code or bearer token; JSON up to 4 KiB |
| `/pilot/`, `/team/practices/`, `/team/report/`, `/team/operations/`, `/research/`, `/research/secondary/` | Staff, by role |
| `/schools/…` | School administrators and observers |

| Command (`research/management/commands/`) | Use |
|---|---|
| `pilot_school.py`, `pilot_account.py` | Schools and pseudonyms; staff accounts and roles |
| `issue_enrollment.py`, `rotate_enrollment.py`, `withdraw_enrollment.py` | One-time code; lost response; withdrawal without the phone |
| `submit_december_drafts.py` | Load the card drafts |
| `purge_research.py`, `research_status.py`, `backup_access.py` | Expiry (every 15 min); check it is on time; accounts-only backup |
| `export_pilot_operations.py`, `research_outcome.py`, `create_researcher.py` | Daily counts to PostHog; outcome; research viewer account |

## Everything else that ships or checks

| Path | What |
|---|---|
| `render.yaml` | Live Render service, database, purge and readiness jobs. Never rename its resources |
| `.github/workflows/ci.yml` | Checks changed areas only; required result is `CI result` |
| `tools/release/verify_practice_pack.py`, `tools/release/create_pilot_manifest.py` | Check a pack as the phone will; record an APK's hash |
| `tools/launch/run_launch_checks.sh` | All release checks, logs in `.launch-logs/` |
| `tools/analytics/create_posthog_dashboard.py` | Build and share the PostHog dashboard |
| `tools/ci/secret_guard.sh` | Secret scan, same as CI |
| `tools/index/repo_index.py` | This index's checker and the outline command |
| `tools/check-hosting/check_hosting.py`, `tools/demo/generate_mock_data.py`, `tools/synthetic-lessons/synth_timeline.py` | Host evidence check; demo data; synthetic timelines |
| `ml/export/export_sound_pyannote.py`, `ml/export/export_language_voxlingua.py`, `ml/export/quantize_language.py`, `ml/export/verify_pilot_models.py`, `ml/export/pilot_common.py` | Build and check the phone models (pins: `requirements-export.txt`, `requirements-export-checkpoint.txt`) |
| `ml/eval/december_pilot.py`, `ml/eval/sound_baseline.py`, `ml/eval/sound_smoothing.py` | Score models on labelled windows |
| `indicators-core/python/` | Reference indicator maths, not called by the app |
| `server/api/`, `server/domain/`, `server/templates/` | Old synthetic demo server, separate from `server/pilot/` |
| `infra/in-country/django/` | Templates for a future Ethiopian host |

## Which documents to trust

| Need | Current |
|---|---|
| Status, plan, test cases | `STATUS.md`, `ANDROID_WEB_PLAN.md`, `IMPLEMENTATION_AND_SYNC_TEST_PLAN.md` (cases R1–R7, H1–H5, C1–C2, A1–A3, M1) |
| Lead decisions D1–D8 | `FINAL_IMPLEMENTATION_PLAN.md` §1 |
| Operating Render; field phones | `RENDER_LIVE_PILOT.md`; `FIELD_RECORDING_RUNBOOK.md` |
| Architecture decisions | `019-offline-recorded-reflection-pilot.md`, `020-provider-independent-pilot-infrastructure.md` |
| Release evidence, analytics, models | `DECEMBER_PILOT_RELEASE.md`, `ANALYTICS.md`, `PILOT_MODELS.md` |
| Security | `SECURITY.md`, `docs/security/ARCHITECTURE.md` |

**Out of date, history only:** ADRs 014–018, `DIMTS_ARCHITECTURE_CONTEXT.md`, `CODEBASE_STRUCTURE.md`, `docs/archive/`, the `UNDERGRAD_*`, `PEDAGOGY_*` and `DECEMBER_PILOT_IMPLEMENTATION_PLAN.md` plans, `TEAM_WEEK_CONTEXT_2026-11-09.md`, and the "Updated 2026-10" sections of the READMEs. `RENDER_LIVE_PILOT.md` and `render.yaml` cite a team context document that is not in the repository.

**Do not open unless asked (large, or not code):** `architecture-revision.md` (935 KB), `SKILL.md`, root `.docx` files, `DART Eamples/`, `docs/ECHO Android App Design/` (PNG screens), `docs/research/papers/`, `docs/competition/`, `server/pilot/uv.lock`, `artifacts/`, any `build/` or `.venv/`.
