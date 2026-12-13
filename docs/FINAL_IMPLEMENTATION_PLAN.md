# Echo pilot: consolidated implementation plan

13 December 2026 · lead: Anteneh · branch `feature/pilot-launch-2026-12-14` (from `claude/main` at `f8b6371`)

This plan replaces and merges four team inputs:

| Input | Author | What it contributed |
|---|---|---|
| Echo recording and audio presentation plan | @One | Lesson timeline v1 data spine, better playback, sound band, consented annotation export (ADR-021) |
| Android implementation plan (delta from `claude/main`) | Android owner | Capture state machine, completeness labels, error copy, low-RAM risks, crypto/retention hardening, help and accessibility |
| On-device analysis plan | @Paradox0315 | Analysis gaps G1–G9, honest time accounting, model load states, dev models, summary record |
| Teacher journey patch series (6 patches) | UI | Radio lists, four tabs, guided review, lesson detail and Reflection reordering |

Where the inputs disagree, §2 records the decision. Where a decision departs from `AGENTS.md` or an earlier gate, it says so and names the paperwork still owed.

## 1. Lead decisions (13 Dec, evening)

| # | Decision | Departs from | Still owed |
|---|---|---|---|
| D1 | Teachers start **tomorrow, Mon 14 Dec**, on a **live** build | Field runbook ("first build offline"), all three plans (freeze week 1) | Advisor go/no-go, signed consent covering numeric summaries and PostHog |
| D2 | Research summaries go to the existing **Render** deployment (real data) | `TEAM_CONTEXT` §6.8: Render is synthetic-only; real data needs an in-country host | ADR (hosting deviation) + advisor sign-off; data-deletion date at pilot end; move to in-country host when approved |
| D3 | PostHog usability analytics on, project in the **EU** region; a shared PostHog dashboard is **embedded in the Echo team dashboard** of the research service | — (already allowed by rule 3: opt-in, allowlisted events) | Advisor approval and consent-script line (already listed as pending in `STATUS.md`) |
| D4 | On-device models ship **tomorrow** and teachers **see** the estimates | Echo plan gate C, Android plan Phase 6, analysis plan ("teacher UI shows only the unavailable path") | Wording reviewed by an educator and the Amharic reviewer during week 1; accuracy evidence (gate C) decides whether estimates stay visible after the pilot |
| D5 | Models: **pyannote segmentation-3.0** (MIT) for sound, **SpeechBrain VoxLingua107 ECAPA-TDNN** (Apache-2.0, includes Amharic) for language | MMS-LID-126 in `ml/lid` (CC BY-NC, ~1B params, not shippable) | Licence notices bundled with the assets; device memory check on the lowest-RAM phone tonight |
| D6 | Include all six teacher-journey patches | — | Must compile and pass the 15-minute phone check tonight; otherwise ship patches 1–3 only |
| D7 | Rule 2 unchanged: no "participation", "talk time", scores, rankings, speaker identity or ASR, in any language | — | — |
| D8 | Rule 1 unchanged: audio, notes, names and model timelines never leave the phone. Annotation export stays behind ADR-021 (gate B) | — | ADR-021, consent wording, custody route |

Hard rules that are **not** relaxed by any decision above: 1, 2, 4, 5, 6, 7, 8, 9. Rule 3 is respected as written: only `-PechoPilotEnvironment=live` embeds the Render HTTPS origin.

## 2. Where the inputs disagreed

| Topic | Inputs said | Decision |
|---|---|---|
| Sound label names | Echo plan: `quiet / one_voice / many_voices`; code: `single_voice / overlapping_voices / no_voice / indeterminate` | **Keep the code's labels** (manifest contract in `WindowModels.kt`). Teacher wording maps them to "One voice", "Several voices at once", "Quiet", "Echo is not sure" |
| Week-1 freeze | All three plans: no code change before Monday | Overridden by D1/D4/D6. The Sunday per-phone check (runbook step 3) is still mandatory on the launch APK |
| Mid-pilot update date | Echo plan 19–20 Dec; Android plan not before 26–27 Dec | **R2 on 19–20 Dec** (data spine, playback, fixes from week 1); **R3 on 26–27 Dec** (capture resilience, integrity hardening, help) |
| Rejected vs uncertain windows | Code counted both as `indeterminate` (G1) | Fixed in the launch build: rejected time (partial, clipped, quiet input, gaps) is reported separately from model uncertainty |
| Model shown to teachers | Echo plan: only after gate C | D4. The display is built to the Echo plan's rules (caveat line always shown, hide minutes when most time is "not sure", TalkBack summary, no colour-only meaning) |
| Metadata store | Spec said SQLite | Keep encrypted JSON records (no Room/SQLite; rule 8) |
| `AnalysisJob.kt` duplicate job ID 3103 (G7) | Cleanup later | Later cleanup PR, unless it is referenced anywhere (checked tonight) |
| Summary text record (analysis plan Block D) | Should, today | Moved to R2; the launch build shows the sound summary card directly from the stored analysis |

## 3. Launch build R1 (tonight → teachers Monday)

### 3.1 Contents

1. `claude/main` as of PR #17: PIN, recording names, seekable playback, stop confirmation, school/team reports, opt-in PostHog.
2. Teacher-journey patches 1–6 (four tabs, guided review, radio lists, Amharic error banners, lesson detail order).
3. Analysis honesty (analysis plan G1, G3, G4): rejected windows kept apart from model uncertainty; explicit model state (`loaded/absent/failed` + reason); failure reason codes; RULES bumped so existing test lessons are re-analysed with review, language confirmation and rating preserved.
4. Sound estimate card on the lesson page, shown only when a model result exists for the current lesson revision. Fixed caveat: *"Echo estimated this from sound only. It can be wrong. It does not show who spoke or judge your teaching."* Language estimate line stays as it is ("Echo estimated X. You confirmed Y."; the teacher's choice always wins).
5. Models in the assets folder: `sound.onnx/json` (pyannote wrapper, 4 logits) and `language.onnx/json` (VoxLingua107 wrapper, `am`/`en`/`other`), manifests with SHA-256, `purpose: pilot-unvalidated`, licences in `pilot/licences/`. Export and verification: `ml/export/README.md`.
6. Research service on Render: live origin for the phones, PostHog dashboard embedded in the team view (`ECHO_POSTHOG_DASHBOARD_URL`), enrollment for 4 schools / 8 teachers. Runbook: `docs/RENDER_LIVE_PILOT.md`.
7. PostHog: key passed at build time only (`ECHO_POSTHOG_KEY` env), host `https://eu.i.posthog.com`, never committed.

### 3.2 Build command (release machine only; nothing here goes in git)

```sh
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ECHO_POSTHOG_KEY=phc_...                       # EU project key
export ECHO_KEYSTORE_PATH=... ECHO_KEYSTORE_PASSWORD=... ECHO_KEY_ALIAS=... ECHO_KEY_PASSWORD=...
cd edge/android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease \
  -PechoPilotEnvironment=live -PechoResearchOrigin=https://<render-service>.onrender.com \
  -PechoPilotModelRuntime=true -PechoDecemberRelease=true -PechoFieldRelease=true \
  -PechoPilotAssets=$HOME/echo-assets \
  -PechoPosthogHost=https://eu.i.posthog.com \
  -PechoVersionCode=<bump> -PechoVersionName=1.1-pilot
python3 ../../tools/release/create_pilot_manifest.py --apk app/build/outputs/apk/release/app-release.apk --environment live --output <evidence dir>
```

`tools/launch/` holds the one-shot script used tonight to run the same checks and write a log.

### 3.3 Go/no-go checks for R1 (all before handing out phones)

| Check | Pass when | Who |
|---|---|---|
| JVM tests, lint, assemble with `echoPilotModelRuntime=true` **and** without | All green | Lead (script) |
| Django `check`, `makemigrations --check`, `test research` | All green | Lead (script) |
| Model verify (`ml/export/verify_pilot_models.py`) | Contract matches the phone; per-window latency and RSS recorded | Lead (script) |
| Signed pack verifies (`tools/release/verify_practice_pack.py`) | OK | Amensisa / lead |
| Render: `/healthz`, signed pack served, one synthetic enrollment + one summary reaches `/team/report/` | Seen in the report | Lead |
| PostHog: one test phone opts in, events appear in the EU project, embedded dashboard renders in `/team/report/` | Seen | Lead |
| Patch phone check (patch README, 11 steps, EN + AM, largest font) | All steps pass on the smallest phone | Yoseph, Hanna |
| Runbook Sunday per-phone check on **every** pilot phone with the launch APK | Pass; phone, OS, storage, battery recorded | Yoseph, Hanna |
| Model on the lowest-RAM phone: 10-minute recording analysed after save; app stays responsive; `EchoTiming` + peak PSS recorded; recording during analysis still works | No crash, no ANR, no dropped chunk | Yoseph, Hanna |

**Fallback, decided in advance:** if the model check fails on the lowest-RAM phone, ship R1 **without** `-PechoPilotModelRuntime` (and without `-PechoDecemberRelease`). The app works fully without models (language is teacher-confirmed, the sound card simply doesn't appear). If the patches fail the phone check, rebuild with patches 1–3 only. If Render is not reachable by 07:00, build `offline` (PostHog still works) and switch to live in R2.

### 3.4 Release rules (unchanged, repeated because they lose data if broken)

- Every later update is an **in-place update**: same signing key, higher `echoVersionCode`. Never uninstall first; uninstalling deletes the Keystore keys and every lesson.
- Back up the release keystore tonight in two places off the build laptop.
- Record APK SHA-256, version code, model SHA-256s and pack version in the release evidence folder (not git).

## 4. Week 1 (14–20 Dec): run, observe, prepare R2

- Daily: `/team/report/` (syncs, ratings) and the embedded PostHog dashboard (opens, recordings saved, review funnel, mic check failures). Support follows the runbook: failed saves, missing mic, < 1 GB free. **Never ask a teacher to send audio.**
- Collect device evidence for every phone (Android plan P1 list): start/stop latency, 45-minute screen-off, peak PSS, battery, kill/reboot, unplug, call, low storage. No audio in evidence.
- Note playback pain points and how teachers read the sound card (interview question: "What did you think the voice summary meant?"). Any sign that teachers read it as a judgement → hide the card in R2.
- Educator + fluent-Amharic review of every new string (sound card, guided review, error banners).
- Draft ADR-021 (annotation export) and the hosting ADR for D2; send both to the advisor.

## 5. R2 mid-pilot update (19–20 Dec)

In-place update, advisor OK, change list for teachers, Sunday check on every phone.

| PR | Branch | Contents | Source plan |
|---|---|---|---|
| 1 | `docs/lesson-timeline-v1` | `docs/contracts/LESSON_TIMELINE_V1.md`, golden fixtures, stdlib reader `indicators-core/python/lesson_timeline.py` | Echo plan §3 |
| 2 | `feature/lesson-manifest` | Per-chunk PCM sample counts, 4 s window index with quality codes, gaps, backfill for week-1 lessons (`backfilled: true`), AAC priming trim (fixes G8) | Echo plan §4, analysis plan G8 |
| 3 | `feature/lesson-playback` | Continuous scrubber, cached waveform, teacher marks (if decision 3 = yes), quality notes, sound band under the waveform | Echo plan §5.1–5.2 |
| 4 | `feature/analysis-path` | Pure `WindowAnalyzer` extraction (G6), PSS sampling in `EchoTiming` (G5), debug-only `EchoAnalysis` line, `purpose` gate for December release (G9, lead) | Analysis plan B1, B4, G9 |
| 5 | `feature/lesson-summary-record` | `LessonSummary` composer and record (analysis plan Block D) | Analysis plan D |
| 6 | `fix/backup-and-logs` | `dataExtractionRules` + `fullBackupContent` exclusions, R8 log stripping, notification lock-screen text | Android plan §5.1, §5.5 |

## 6. R3 update (26–27 Dec)

| Area | Contents | Source |
|---|---|---|
| Capture resilience | `CaptureState` reducer + tests, permission denied/blocked flow, encoder capability check, route check after start, unplug → Suspended → new part, call/other-app silencing → gap, storage floors (150 MB start, 50 MB stop, 1 GB warning), recording-in-progress marker + reconciliation, Complete/Partial/Unavailable labels | Android plan P2, §6.1–6.3 |
| Integrity and retention | Keystore IVs confirmed, AAD binding (lead), unreadable chunk → gap, expired/deleted while open, crypto-erase at tombstone, clock high-water mark | Android plan P3, §5, §6.4 |
| Help and accessibility | Offline Help in both languages, TalkBack walk-through, largest font on the smallest phone | Android plan P4 |
| Live outbox status UI | Pending / Sending / Synced / Action needed / Cancelled / Removal pending; HTTP mapping checked against `services.py` | Android plan P5 (now needed because R1 is live) |

## 7. Gated work (not on a date)

| Gate | Unlocks | Passes when |
|---|---|---|
| B. Annotation export | `echoAnnotationExport` flag for consenting teachers | ADR-021 merged, advisor approval, consent covers annotation audio **recorded after** consent, custody route, researcher key generated offline |
| C. Accuracy evidence | Sound and language estimates stay visible after the pilot; minutes in research summaries (needs v3 contract change) | Annotated windows meet the agreement threshold frozen at G1; per-mic-route and per-language results; lowest-RAM phone fits |
| Hosting | Move from Render to the in-country host | Host approved; data migrated or deleted; phones on R2/R3 point at the new origin |

Data engine steps (ingest, re-run, window selection, annotation, `december_pilot.py` adapter) follow the Echo plan §7 once gate B passes.

## 8. Owners

| Workstream | Owner | Reviewer |
|---|---|---|
| R1 build, Render, PostHog, release evidence | Anteneh | — |
| Device checks (R1 tonight, P1 evidence week 1) | Yoseph, Hanna | Android owner |
| Amharic and educator wording | Amensisa + reviewers, Selwa | — |
| Models, thresholds, annotation | Yordanos, Anteneh | Advisor |
| R2 Android PRs | Android owner, @Paradox0315 | Lead (storage, Gradle, manifest are CODEOWNERS paths) |
| ADR-021, hosting ADR, consent | Anteneh + advisor | — |

## 9. Risks

| Risk | Effect | Mitigation |
|---|---|---|
| Launch code is compiled for the first time tonight | Build or runtime failure on the morning | Automated checks + phone check tonight; pre-decided fallbacks in §3.3 |
| Models on a 2 GB phone | Slow analysis, memory pressure, battery | Analysis runs after save and aborts while recording; check PSS tonight; fall back to no-model build |
| Teachers read the sound card as a judgement | Breaks "not an evaluation tool" | Fixed caveat, no comparisons, hide when mostly unsure, interview question, can be hidden in R2 |
| Real data on a non-approved host (Render) | Compliance and trust | Numeric summaries only (rule 1 unchanged), HTTPS, deletion date, ADR + advisor sign-off this week |
| Render free tier sleeps or expires | Delayed or lost syncs | Paid instance + backups, or the phone's idempotent retry; see `RENDER_LIVE_PILOT.md` |
| Signing key lost or mid-pilot uninstall | Every lesson on that phone lost | Two key backups tonight; in-place updates only |
| Unvalidated model accuracy, especially in 50–70-pupil Amharic classrooms | Misleading estimates | Abstention at 0.75, "Echo is not sure" shown, teacher confirms language, annotation under gate B |

## 10. Open decisions

1. "Mark this moment" button during recording (Echo plan decision 3) — for R2.
2. Playback speed control (Echo plan decision 4) — for R2.
3. Annotation tool: Audacity label tracks vs Label Studio.
4. Freeze at G1: agreement threshold for gate C and the "mostly unsure" share (R1 uses 50% of usable time as a draft).
5. Who holds the researcher private key and the release keystore backups.
6. Storage thresholds, Suspended timeout, `FLAG_SECURE`, "Removed in N days" label, deleted lesson in a pending weekly summary (Android plan §10).
7. Data deletion date on Render after the pilot.

## 11. Launch-night results (13 Dec, MacBook Air M-series, macOS 27.2.1)

| Check | Result |
|---|---|
| Android JVM tests with and without model runtime, lint, debug assemble with models | Pass |
| Django check, migrations check, `test research`; indicators, server, demo, infrastructure suites; secret guard | Pass |
| `sound.onnx` (pyannote wrapper) | 6.0 MB, SHA-256 `06c499e1…`, contract OK, merged graph matches backbone + head to 3.6e-06, ~11 ms/window on the Mac |
| `language.onnx` (VoxLingua107 wrapper, float) | 86.1 MB, SHA-256 `a036fcba…`, contract OK, ~108 ms/window on the Mac, process peak RSS 373 MB |
| Accuracy on real classroom speech | **Not measured.** Synthetic test signals only |
| Release APK, Render deploy, PostHog dashboard, phone checks | Pending (manual steps) |
