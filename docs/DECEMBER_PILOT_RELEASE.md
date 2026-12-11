# December pilot release and evidence

The teacher APK launches `MainActivity → PilotApp`. The Python service runs from `server/pilot/manage.py`. The synthetic demonstration is a separate activity. Follow the [deployment runbook](DECEMBER_PILOT_DEPLOYMENT.md) to build, sign, deploy and verify the field candidate.

## Prepare the approved build

1. Run the Django migrations against the authorized service and create individual accounts. Assign `research.add_practicerevision`, `research.review_pedagogy`, `research.review_amharic`, `research.publish_practice`, and `research.view_pilot_operations` to the people performing those duties. School administrators and observers are assigned on the individual `School` row. Give each authorized teacher a `RosterEntry` with a school-specific alias. Authorized users enter through `/pilot/`.
2. Run `manage.py submit_december_drafts AUTHOR`. Review the bilingual texts, scope and exceptions at `/team/practices/`. Register each educator and fluent Amharic review. Approve and publish the all-subject general practice first, then the goal-specific practices. The publish action checks fallback coverage for Grades 1–4 in Reading, Mathematics and Other. A withdrawal can take effect even when it temporarily leaves a coverage gap.
3. Provision a P-256 ECDSA key for pack signing. Set `ECHO_CONTENT_SIGNING_KEY` to the restricted PEM path on the publishing service. Export the public key with `openssl pkey -in PRIVATE.pem -pubout -outform DER -out practice-key.der`. Place the DER public key and the published response from `/api/v1/pilot/practices` in the build assets directory as `pilot/practice-key.der` and `pilot/practice-pack.json`. The server signs the exact UTF-8 payload in the envelope. Android verifies the signature, scope, version and translations before activation. A newer signed withdrawal supersedes the bundle and cache. Retain the signed initial and final packs with the release evidence.
4. Place the independently approved model artifacts in the same assets directory. For language identification, provide `pilot/language.onnx` and `pilot/language.json`. For sound-mode classification, provide `pilot/sound.onnx` and `pilot/sound.json`. Each manifest specifies `schema: 1`, `window_samples: 64000`, the ONNX file's lowercase SHA-256, and output-order `labels`. Input is mono 16 kHz, one four-second window, standardized per window. The ONNX input `input_values` has shape `[1, 64000]` and the first output is a float32 tensor of shape `[1, number of labels]` containing logits. Required labels are `am` and `en` for language and `single_voice`, `overlapping_voices`, `no_voice`, and `indeterminate` for sound mode. Include other-language labels to measure false acceptance. Android keeps analysis results and candidate scores local.
5. Build from `edge/android` using the pinned Android SDK. The development APK can run without assets. The following checks for all required asset files before assembling a December candidate.

   ```sh
   ./gradlew :app:assembleRelease \
     -PechoDecemberRelease=true \
     -PechoPilotModelRuntime=true \
     -PechoPilotAssets=/absolute/approved-assets \
     -PechoPilotEnvironment=live \
     -PechoResearchOrigin=https://approved-service.example
   ```

   Sign the APK through the approved release process. Record its SHA-256, migration head, pack version and both model hashes. Verify the pack and each model on a fresh airplane-mode install. Confirm that withdrawing a card on the server removes it from active suggestions on the next app-open sync. A cached historical rating still points to its original card revision.

### Model and thresholds

Meta's MMS LID 126 is a comparison candidate with `amh` and `eng` labels, a one-billion-parameter architecture, and a CC BY-NC 4.0 license. Use [the ONNX exporter](../ml/lid/export_mms_onnx.py) on a licensed local checkpoint. Exporting a full-size model does not establish mobile fit. The actual candidate must have documented conversion parity, acceptable latency and memory, and redistribution rights for the intended pilot. [Publisher model card](https://huggingface.co/facebook/mms-lid-126) · [Published label map](https://huggingface.co/facebook/mms-lid-126/blob/main/config.json)

Quantize the exported language model to INT8 before packaging it with [the quantizer](../ml/lid/quantize_onnx.py):

```sh
python ml/lid/quantize_onnx.py EXPORT_DIR INT8_DIR --windows PARITY_WAV_DIR --report REPORT.json
```

It quantizes only the transformer `MatMul`/`Gemm` weights (dynamic, per-channel INT8). The convolutional feature encoder stays float32. It folds any external weight files into a single asset, as Android requires. It then runs the float32 and INT8 models on the same standardized four-second windows. If the INT8 model changes the accepted label or abstention on more than 2% of windows (`--min-agreement`), it writes nothing and exits non-zero. Parity windows are 16 kHz mono 16-bit WAV files, at least 100 windows. Use consented development fixtures or approved research audio, and run the tool inside the research workspace. Keep the report outside the assets directory, because everything in that directory is packaged. The new manifest records `precision: int8-dynamic` and the float model's hash as `source_sha256`. The model hash changes, so existing lessons are re-analysed with the new model. Quantization cuts the weights to about a quarter of their float size, but a one-billion-parameter model is still about 1 GB in INT8. Mobile fit is decided on the target phone with the `EchoTiming` log and peak PSS, not by quantization alone.

The current development rules reject incomplete windows, windows with at least 1% clipped samples, and windows with at least 95% near-zero samples. Decoded quiet, indeterminate sound and missing capture have distinct fields. Model labels below 0.75 abstain. Mixed requires at least one accepted four-second window for each target language and at least a 20% share for each. Freeze or revise these engineering defaults after multilingual development-fixture tests, before collecting pilot audio. Record the model labels and scores on a consented fixture with clean Amharic, English, both, another language, quiet, noise and clipped audio. On the actual lowest-memory pilot phone, capture time-to-result, peak PSS, the available RAM and OS build, and the behavior when starting a second recording while analysis waits.

## Verify school scope and consent

Issue an enrollment through `manage.py issue_enrollment --schema-version 3`. Add `--school-roster-entry ID` only when the evidence explicitly permits the assigned school to receive teacher-linked summaries. The app discloses school access for linked grants. Submitted weekly payloads include a subject and Monday date, saved/attempted seconds with a timed-lesson denominator, lesson ratings as counts, and confirmed language as counts. Retries keep the original UUID and revision. Explicitly resubmitting a corrected week updates the same record, and its expiry never moves later. Exclusion, deletion and withdrawal use the existing enrollment-level retraction. Roster observations have separate authorization and 30-day expiry. An operator can deactivate a roster entry to hide school views immediately. Data subject access and deletion for school records is handled through the school custodian.

Use the staged HTTPS origin for verification. Exercise an anonymous request, two authenticated schools, a scoped observer, a revoked bearer token and a duplicate JSON submission. Confirm the school sees its own teacher alias and authorized numeric summaries. Annotation and audio transfer are governed by the separate decision below.

For approved operations analytics, preview a closed day's events with `manage.py export_pilot_operations --date YYYY-MM-DD`. The allowlist consists of daily counts of accepted, retried and failed summary requests. There is no client SDK. Preview contains no grant, free text, classroom, user, audio or model data. For an authorized test project, set `ECHO_POSTHOG_APPROVED=yes`, `ECHO_POSTHOG_ORIGIN` and `ECHO_POSTHOG_PROJECT_TOKEN` privately, then add `--send`. Compare what arrives against the preview and verify provider retention and IP processing settings before enabling any scheduled delivery. [PostHog capture API](https://posthog.com/docs/api)

## Annotation and reporting

Before enrollment, the advisor records the chosen consented route, custodian, access list, expiry, withdrawal process and deletion evidence. Until that decision and a rehearsal are recorded, use ordinary 30-day expiry and keep research playback on the teacher's phone. The service accepts summaries only.

The custodian uses a frozen seed to sample representative timed excerpts, keeping random and deliberately difficult samples separate. Use random pseudonymous excerpt IDs. Give both fluent annotators the same blinded audio and time scale. They label Amharic, English, other, unclear and no voice, mark code-switch boundaries, and label the four sound modes and unusable spans. Record original independent labels before adjudication. Join adjudicated windows to prediction windows in the approved workspace by lesson alias, sample offset and model version. Keep any school/teacher/device breakdowns restricted to authorized readers.

Run `python3 ml/eval/december_pilot.py ALIGNED_WINDOWS.jsonl --seed FROZEN_SEED` in that workspace. Each JSON line contains `lesson`, `teacher`, `offset_samples`, `model_version`, `seconds`, `eligible`, and `sample` (`random` or `difficult`). For both `language` and `sound`, supply fields ending in `_a`, `_b`, `_ref`, and `_prediction`. Use `abstain` for unavailable predictions. For mixed-lesson scoring include `mixed_reference` and `lesson_prediction` consistently for all windows in that lesson. The report includes agreement, confusion, coverage, diagnostic false acceptance, sound-share error and teacher-clustered intervals. Collect operational denominators and rating outcomes independently. The proposed cutoffs in the plan still require advisor approval. To score other sound systems on the same eligible windows, add `--compare FILE` once per prediction file: [sound_baseline.py](../ml/eval/sound_baseline.py) produces a teacher-held-out loudness baseline and a most-frequent-class row, and [sound_smoothing.py](../ml/eval/sound_smoothing.py) applies temporal smoothing to the phone's full per-lesson window sequence or to the baseline. Each system appears under `sound_alternatives`. Fix the smoothing settings on development lessons before held-out scoring.

## December 4 decision record

| Evidence case | Owner from the plan | Status |
|---|---|---|
| Real Android save, playback, language prediction and rating on all representative phones and mics | Yoseph and Hanna | Device evidence pending |
| Clean and degraded fixture outputs, lowest-memory latency and peak RAM | Yordanos, Anteneh and Yoseph | Approved model artifacts and device evidence pending |
| Interrupted capture, restart, resource pressure and deletion | Yoseph and Hanna | Device evidence pending |
| Dec 4–6 reflection, notifications, second class, TalkBack and large text | Selwa and Hanna | Device evidence pending |
| Bilingual review, signature, withdrawal, school isolation, idempotent upload and revoked consent | Amensisa and Hanna | Automated synthetic coverage and PostHog token smoke test complete. Staged HTTPS and Django exporter rehearsal pending |
| School permissions, approved audio custody rehearsal, version freeze and advisor decision | Anteneh and advisor | Pending |

For each case attach the tester, date, phone/OS/mic, expected and actual result, build hash, and a privacy-safe artifact. Record chosen retention route, decision and date, version approvals, unresolved defects, support owner and first Sunday follow-up. No school enrollment is recorded by this implementation.

### Teacher instructions

**English.** Choose your class and test the microphone. Record a lesson, then tap **Stop and save**. Open the saved lesson and listen privately before confirming the language. Choose the teaching goal, read the suggested practice, and save a relevance rating. You can return to an unfinished review from Reflection. On Sunday, open Reflection and rate the weekly suggestion separately. Ask your pilot contact for help with the phone, microphone, or research enrollment.

**አማርኛ።** ክፍልዎን ይምረጡና ማይክሮፎኑን ይፈትሹ። ትምህርቱን ከቀረጹ በኋላ **አቁምና አስቀምጥ** የሚለውን ይጫኑ። የተቀመጠውን ቅጂ ከፍተው በግል ያዳምጡ፣ ከዚያም ቋንቋውን ያረጋግጡ። የማስተማር ግብዎን ይምረጡ፣ የቀረበውን ልምምድ ያንብቡና የተስማሚነት ደረጃ ያስቀምጡ። ያልተጠናቀቀ ምልከታ ለመጨረስ ወደ ምልከታ ገጽ ይመለሱ። እሁድ የምልከታ ገጹን ከፍተው የሳምንቱን ምክር በተለየ ደረጃ ይገምግሙ። ስልክ፣ ማይክሮፎን ወይም የጥናት ምዝገባ ላይ እገዛ ከፈለጉ የሙከራውን አስተባባሪ ያነጋግሩ።
