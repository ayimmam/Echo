# Training Echo’s classroom audio engine and composing feedback cards

**Engineering guide · 9 December 2026.** Echo takes a lesson recorded on the teacher’s phone, estimates the sound mode in each four-second window, and summarizes the usable evidence. The design below turns that evidence and the teacher’s chosen goal into short text for the lesson summary. The phone needs two small audio classifiers and a deterministic text composer. It can produce the summary offline without transcribing the lesson.

**What exists today.** Android can decode saved audio, run supplied sound and spoken-language models, ask the teacher to confirm the lesson language, and select a practice from a signed bilingual pack. Sound proportions are research outputs. A predictor-driven summary card and the text contract in §6 are proposed extensions. The release record still lists approved model artifacts and representative-device evidence as pending. [December pilot release](DECEMBER_PILOT_RELEASE.md) · [Spoken-language training guide](LANGUAGE_MODEL_GUIDE.md)

## 1. Follow one recording through the engine

| Stage | Input → output | Implementation or design decision |
|---|---|---|
| Capture and decode | Teacher’s phone recording → time-aligned PCM | Read committed encrypted AAC-LC chunks in order. The microphone may also pick up pupils, other adults, playback and corridor noise. A teacher-worn mic can underrepresent distant voices. |
| Predict sound | Four usable seconds → one sound label and score | Compare one voice, overlapping voices, no audible voice and indeterminate. Each window receives its own decision. One lesson can contain all four. |
| Estimate lesson language | Eligible audio → window language scores → lesson estimate | A separate language identification (LID) model estimates Amharic, English, both or uncertain at lesson level. The teacher can listen and correct it. |
| Calculate indicators | Decisions and valid sample durations → counts, shares, coverage and availability | Keep evidence for each measure. Only an authorized, locally validated measure may supply a teacher-facing acoustic observation. |
| Compose the summary | Available observation + teacher’s goal and confirmed context + reviewed practice → text fields | Render an observation, its limitation, one practical action, and a follow-up question. Pin the selected card revision so a later rating refers to the text the teacher actually saw. |

The existing integration points are the analysis worker, the model adapter, the signed practice selector and the lesson review UI. The weekly composer already demonstrates how to assemble text from local facts. [LessonAnalysis.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/LessonAnalysis.kt) · [WindowModels.kt](../edge/android/app/src/withPilotModels/java/org/ethioware/echo/pilot/WindowModels.kt) · [PracticePack.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PracticePack.kt) · [PilotReviewUi.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PilotReviewUi.kt) · [ReflectionComposer.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/ReflectionComposer.kt)

## 2. Define the prediction before collecting labels

DART (Decibel Analysis for Research in Teaching) used variation in sound volume to distinguish single voice, multiple voice and no voice in college science classrooms. Its published method used half-second observations with surrounding 15-second context. Echo uses **DART-inspired categories** with a different window, population and microphone. Record performance for that task separately. [Owens et al., 2017](https://pmc.ncbi.nlm.nih.gov/articles/PMC5373389/) · [Echo research note on acoustic validity](research/TANNER_DART_EQUIP_FOLLOWUP.md)

| DART category | Echo manifest label | Proposed annotation instruction |
|---|---|---|
| Single voice | `single_voice` | One voice is audible at a time for the predominant part of the window. Two speakers taking turns can satisfy this rule. |
| Multiple voice | `overlapping_voices` | Two or more voices are audible simultaneously for the predominant part. Include simultaneous reading and cross-talk. Speaker identities are unnecessary. |
| No voice | `no_voice` | The recording is usable and no voice is audible. A fan or scraping chair can be audible. |
| Echo ambiguity class | `indeterminate` | The recording is usable but the acoustic mode cannot be resolved, or the window contains a transition with no predominant mode. |

For a first annotation trial, define “predominant” as more than half of the four seconds. Listen to mixed examples together before freezing the codebook. Keep short speech in a mostly quiet window marked as mixed/indeterminate if it meets neither voice rule. Record equipment failures and missing intervals on a separate quality track. A classifier may explicitly predict `indeterminate`. A low score also abstains. Preserve those reasons in evaluation even though Android currently pools both into the same sound bucket.

**Current input contract.** Use 16 kHz mono PCM16 decoded from the 32 kbit/s AAC-LC recording. Form contiguous, non-overlapping windows of 64,000 samples. Flush a partial window at a discontinuity or end of recording. A full window is usable when fewer than 1% of samples have absolute amplitude ≥32,760 and fewer than 95% have amplitude ≤64. Rejected decoded samples still contribute to decoded duration. A capture gap contributes zero decoded samples.

For each usable window, subtract the PCM mean and divide by `sqrt(population_variance + 1e-7 × 32768²)` before casting to float32. Both graphs accept `input_values` with shape `[1, 64000]`. The first output must contain finite float32 logits with shape `[1, N]` in manifest order. The adapter takes the highest softmax score. In the current rules, a score of exactly 0.75 is accepted. A usable window proceeds to LID unless its accepted sound mode is `no_voice`. This includes low-confidence sound and a missing sound model, so language coverage needs its own check. [Model adapter](../edge/android/app/src/withPilotModels/java/org/ethioware/echo/pilot/WindowModels.kt) · [Window and pooling rules](../edge/android/app/src/main/java/org/ethioware/echo/pilot/LessonAnalysis.kt)

### Reading the supplied DART report

The paired files let an engineer check three different things on the same recording. Start with the chart, reproduce the audio timing, then decide what the summary may say. [SBCUSD recording](../DART%20Eamples/The%20First%20Day%20of%20High%20School%20Establishing%20Classroom%20Expectations%20and%20Building%20Relationships%20-%20SBCUSD.mp3) · [Two-page DART report](../DART%20Eamples/DART%20for%20The%20First%20Day%20of%20High%20School%20Establishing%20Classroom%20Expectations%20and%20Building%20Relationships%20-%20SBCUSD.mp3.pdf) · [DART analyzer](https://sepaldart.herokuapp.com/dart_audio/new)

| Evidence | Observation on this example | How to use it in Echo |
|---|---|---|
| DART waveform, page 1 | The level rises and falls over the six-minute recording, with several deep dips. | Use the time axis to locate excerpts for listening. A dip alone cannot establish a pause for thinking or an absence of voices. |
| DART prediction overlay and summary, page 1 | JS-1.2 Beta shades the prediction trace green (S) throughout. The summary prints **100.0% Single Voice**. Multiple Voices and No Voices have empty bars. | Store the percentage with DART as its source. It describes time assigned to the mode. A confidence score, a speaker identity and a teaching activity would each require different evidence. |
| Recording scope, page 2 | DART cautions that pre-class, post-class and break noise can invalidate the percentages. The paired files provide no marked lesson boundaries. | Label this result as covering the supplied clip. For a lesson-only comparison, record confirmed start/end offsets and any excluded breaks, then analyze both systems on that same selection. |
| Echo preprocessing on the MP3 | The source is 48 kHz stereo. A direct FFmpeg decode to 16 kHz mono PCM16 yielded 6,111,360 samples (6:21.96). All 95 full windows passed §2’s quality rules. The last 31,360 samples (1.96 s) are a partial window. | Expected decoded time is 381.96 s and usable time is 380 s on this decode. Classified time requires actual Echo predictions. Measure the Android AAC path separately because encoding can affect samples near a threshold. |

To reproduce the decoded duration from the repository root, stream PCM to a byte count. With FFmpeg 9.0.2 the command returns 12,222,720 bytes. Divide by two bytes per mono sample, then by 16,000 samples per second.

```sh
ffmpeg -v error -i "DART Eamples/The First Day of High School Establishing Classroom Expectations and Building Relationships - SBCUSD.mp3" \
  -ac 1 -ar 16000 -c:a pcm_s16le -f s16le - | wc -c
```

**A repeatable listening check.** On that decode, the window from **4:32 to 4:36** had the largest fraction of near-zero samples among complete windows (59.0%, below Echo’s 95% quiet-input cutoff). Ask two annotators to listen independently and assign a sound label before showing them the green overlay. Include windows drawn at random elsewhere in the clip. Record disagreements by sample offset. This gives a concrete test of whether level dips or DART’s single-mode result bias an annotator. The platform also documents cases where sustained multi-voice activity can receive a Single Voice prediction. [DART FAQ on interpreting results](https://sepaldart.herokuapp.com/faq)

Keep this pair together as one external comparison case. Matching its printed percentage checks report handling. Evaluating sound accuracy requires independently labelled windows with overlap and no voice as well as single voice. If Echo is later run on the clip, report its three mode durations, indeterminate duration and classified coverage alongside DART’s aggregate. A discrepancy is a reason to inspect aligned audio. One aggregate supplies no window-level confusion matrix.

## 3. Build a dataset for both tasks

1. **Establish custody and intended use.** Begin with licensed public material and staged, consented fixtures. Ordinary pilot recording permits local review. Training, workstation annotation, retained logits and distillation from classroom audio need a route explicitly covering those uses, access, withdrawal and expiry. Until approved, research playback stays on the teacher’s phone. Put only public data on a cloud training tier. Keep classroom-derived artifacts, including weights and manifests, in the approved Ethiopian environment. [Release and custody procedure](DECEMBER_PILOT_RELEASE.md) · [Research access decision](adr/017-research-data-access-and-publication.md)
2. **Build sound examples independently of language.** Record authorized staged examples of one reader, alternating readers, simultaneous voices, an empty room with a fan, a class heard through an open door, and playback through a loudspeaker. Vary mic position and distance. Use public noise and room responses for training augmentation. Mixing two voices produces a useful overlap fixture, but a naturally recorded, independently labelled classroom set is needed to assess deployment. [MUSAN](https://openslr.org/17/) · [Room impulse responses](https://openslr.org/28/)
3. **Build the language set.** Use public Amharic and English plus non-target speech. Include Afaan Oromo, Sidaamu Afoo and code-switched lessons in local testing wherever authorized data exists. FLEURS supplies read speech including Amharic, English and Oromo. Document unsupported languages explicitly. Where labels allow, keep separate language identities internally so an aggregate “other” result cannot hide failures on one language. [FLEURS dataset card](https://huggingface.co/datasets/google/fleurs)
4. **Annotate the phone’s actual windows.** Give two independent, fluent annotators the same blinded audio and sample offsets. Save each sound label, language label, quality flag and any switch boundaries before adjudication. Use a separate lesson-level reference for mixed language. A teacher’s language correction is valuable context but cannot supply four-second ground truth. For pedagogical context, ask an independent observer to code class-level activity such as modelling, partner practice or individual work. Keep that reference distinct from audio labels and from teacher ratings. [Pilot evaluation protocol](DECEMBER_PILOT_IMPLEMENTATION_PLAN.md) · [EQUIP observation framework](https://www.equip.ninja/about)
5. **Split before windowing or augmentation.** Assign complete lessons and teachers to train, development and locked test sets. Hold out a school where feasible and keep public speakers, source files and their mixtures within one split. Use development data for thresholds and calibration. Draw a random evaluation sample independent of predictions, plus a separately reported difficult set for noise, playback, far-field pupils, short transitions and mixed language. Log hours, lessons, teachers and schools per split as well as class counts. If a target condition is absent from test, leave it outside the claimed scope.

A minimal training manifest identifies a pseudonymous lesson and teacher, split, sample offset and length, source revision, allowed use, quality, two original labels and an adjudicated label for each task. Use an access-controlled lookup for the underlying recording. For annotation disagreements, report per-class counts, raw agreement and Cohen’s kappa before any adjudication. Persistent disagreement on overlap is a reason to revise the codebook and relabel the development sample before investing in a bigger model.

## 4. Train, calibrate and package the models

| Experiment | Recipe | Decision |
|---|---|---|
| Sound baseline | Measure frame-level log energy on decoded, unstandardized PCM, then summarize its mean and variation over the window. Fit a small classifier on the sound labels. Also score a most-frequent-class baseline. | Quantify how far simple acoustic features go. Store preprocessing with the experiment. Per-window standardization discards absolute level, so this comparator uses the raw decode. |
| Phone sound model | Start with a small temporal convolutional network. Inside the graph, compute log-mel features with a 25 ms frame, 10 ms hop and 64 mel bands. Use temporal convolution blocks, time pooling and a four-logit head. Train by supervised cross-entropy, sampling by class and lesson. | Compare to both baselines on identical held-out windows. Inspect one-voice/overlap and no-voice/noisy-input confusions, including the effect of the close mic. |
| Phone language model | Train a separate compact classifier on the same waveform contract with at least `am` and `en` plus supported non-target speech. Compare to a licensed multilingual LID model offline. Optionally distil its probabilities into the student. MMS-LID-126 is a comparison candidate with CC BY-NC 4.0 weights. Review the intended use and redistribution of each artifact. | Measure target-language recall, non-target false acceptance and lesson-level mixed errors. A language checkpoint supplies language supervision only. [MMS model card](https://huggingface.co/facebook/mms-lid-126) · [Distillation method](https://arxiv.org/abs/1503.02531) |

**First reproducible run.** As starting settings, try AdamW at 0.001, batches of 32 windows and early stopping on development macro-F1. Save seed, split hashes, checkpoint, optimizer settings and label order. Match the AAC encode/decode path. Augment training audio with room responses, noise and realistic gain, then reapply the phone’s quality checks and normalization. Mixing another speaker changes a sound label and may change a language label. Recompute targets for that mixture or omit it. Keep unchanged fixtures for parity and a separate, naturally noisy test set.

Fit a temperature per model on development logits. Compare reliability and coverage across confidence thresholds, including the current 0.75 operating point. Put any temperature scaling inside the exported graph. Freeze thresholds and pooling before final evaluation. For a convolutional student, compare float32 with static INT8 calibrated on representative training/development inputs. Check changes in abstentions and per-class recall, especially near the threshold. The repository’s dynamic quantizer targets the language transformer’s matrix operations. A sound trainer, sound exporter and static student quantizer are implementation work. [Calibration method](https://proceedings.mlr.press/v70/guo17a) · [ONNX Runtime quantization](https://onnxruntime.ai/docs/performance/model-optimizations/quantization.html) · [Existing language quantizer](../ml/lid/quantize_onnx.py)

Package each student as a single ONNX asset and a schema-1 manifest containing `window_samples`, lowercase SHA-256 and ordered `labels`. Sound requires exactly the four labels in §2. Keep the report and calibration fixtures outside the asset directory. Enable the model runtime, include both model/manifest pairs and the signed practice pack/public key, and record the model hashes, preprocessing, rules version, pack version and APK hash. Follow the release guide for the actual Gradle flags. [Build and verification steps](DECEMBER_PILOT_RELEASE.md)

## 5. Derive indicators and decide which feedback they support

Let **D** be decoded seconds, **U** usable seconds, and **C** seconds confidently assigned to one of the three interpretable sound modes. On the current output, C is the sum of `single_voice`, `overlapping_voices` and `no_voice` sample counts divided by 16,000. Compute a mode’s share as its seconds / C. Report C / D alongside it. The difference D − C includes unusable and indeterminate time. A saved/attempted capture fraction answers a separate question about recording completeness. Use null with a reason for any zero or unknown denominator. Avoid presenting a share of classified audio as a share of the whole lesson.

| Candidate observation | Evidence needed | How it can contribute to a summary |
|---|---|---|
| Single-voice or overlap share | Released measure, supported mic/context, adequate capture and classified coverage | State the seconds or share with its denominator. A teacher who chose explanations can reflect on when several voices were audible. A single voice could be a pupil, the teacher or playback. |
| No-voice share | Accepted `no_voice` in usable audio | Offer a prompt about what the class was doing during those intervals. Silent reading and a written exercise produce similar sound. Near-zero rejected audio and missing capture provide no evidence for this prompt. |
| Lesson language | Accepted language durations and teacher confirmation | Offer the estimate for correction. Use confirmed language when matching eligible practices and UI locale when choosing card text. A language mix can be intentional. |
| Teacher talk ratio (I-1), turn density (I-5) | Separately validated adult/child roles and turn boundaries, plus eligible context and released metrics | Keep unavailable with this sound model. A four-second single-voice window can contain successive speakers. |
| Response latency, choral balance, individual responses, teacher-language shares (I-2/3/4/6) | Task-specific role, event or language-attributed timing references | Defer these indicators. In particular, a four-second window cannot establish how long a teacher waited after asking a question. |

For current language pooling, let A and E be accepted Amharic and English seconds and T be all accepted language seconds. Return uncertain if A + E < 4 or A + E < 0.8T. Return both if A and E are each ≥4 and the smaller is ≥20% of A + E. Otherwise choose the larger target. A missing language model yields an unavailable estimate. These rules can produce a language estimate from a small fraction of a recording. Display supporting coverage and preserve the teacher’s correction. [Lesson pooling](../edge/android/app/src/main/java/org/ethioware/echo/pilot/LessonAnalysis.kt) · [Indicator definitions and scope](DIMTS_ARCHITECTURE_CONTEXT.md) · [Measurement evidence contract](contracts/MEASUREMENT_EVIDENCE.md)

**Connecting indicators to suggestions.** Today, match the chosen goal, grade, subject, UI locale and confirmed lesson language in the signed pack. Prefer a specific goal, a specific language match, an untried card, then stable ID. The selector’s “tried” set comes from previously rated lesson suggestions for the class. For a proposed indicator-informed design, a released observation may cue a reviewed question, such as “What was happening when several voices were audible?” If the teacher confirms partner practice and chooses an explanations goal, offer an eligible explanations practice. If the teacher identifies a chorus or background playback, skip the partner-practice prompt. The teacher can choose a goal directly in every case. Automatic ranking by acoustic values alone would require a change to ADR-018 and independent evidence that the mapping helps teachers in the intended setting. [Practice selector](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PracticePack.kt) · [Stored selection and rating](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PilotData.kt) · [ADR-018](adr/018-measurement-evidence-and-sharing.md)

**Examples for testing the proposed mapping.** These are candidate paths through a teacher-confirmed prompt. The named actions already have draft entries in the practice catalogue. Test the question, confirmation and practice together before enabling a path.

| Released acoustic cue | What the teacher confirms | Practice to consider when eligible |
|---|---|---|
| Several voices were audible together | “Pupils were comparing answers.” The teacher chooses the explanations goal. | **Ask what helped** (`ask-for-a-reason`). Invite pupils to explain how they arrived at an answer. |
| Intervals with no audible voice | “They were working through a mathematics example independently.” The teacher chooses the understanding goal. | **Show an example, then practise** (`demonstrate-and-practice`). Offer it when pupils are ready to attempt a similar problem. |
| One voice was audible at a time | “I was explaining a picture during reading.” The teacher chooses the reading goal. | **Explain part of a picture** (`explain-a-picture`). Check that pupils can see the illustration. |
| Any of the same cues | The explanation does not fit, or the teacher skips the question. | Continue with the normal goal-based selector. Preserve the teacher’s choice. |

## 6. Produce text the summary screen can render

Use a local, versioned record with short display strings and the evidence behind them. Generate the observation and limitation from reviewed, localized templates. Resolve the practice title, instruction and applicability note from the exact signed content revision. Compose the selection reason from the inputs that actually selected it. This avoids collecting transcripts or training a text generator. The JSON below is a **proposed UI contract**. It is local to the phone and separate from any research submission.

**Card preview using the supplied report.** A reference card for *this clip* could read “DART assigned 100.0% of the analyzed clip to Single Voice.” The follow-up could ask “What was happening during the part you want to reflect on?” A pupil explaining an idea and a teacher presenting can both produce that label. Leave the practice unselected until the teacher supplies a goal. In this preview, identify the source as DART JS-1.2 Beta and leave Echo sound coverage and lesson language unavailable until measured. Keep this external reference in the development view. The example below shows the separate path for a released Echo observation. [Source report, p. 1](../DART%20Eamples/DART%20for%20The%20First%20Day%20of%20High%20School%20Establishing%20Classroom%20Expectations%20and%20Building%20Relationships%20-%20SBCUSD.mp3.pdf)

**Worked lesson.** In a synthetic 48-second recording, twelve full windows decode. One clipped and one quiet window are rejected. Of the remaining ten, six yield single voice, two overlap, one no voice, and one indeterminate. Thus U = 40 s, C = 36 s, one-voice share = 24/36 and classified coverage = 36/48. Suppose LID accepts four Amharic and two English windows and abstains on the other eligible windows. A = 16, E = 8 and T = 24 seconds gives “both.” The teacher confirms Amharic, selects explanations and uses the English UI. The illustration assumes the observation and example practice revision have both passed review. IDs for releases and versions below are illustrative.

```json
{
  "schema": 1,
  "scope": "lesson",
  "locale": "en",
  "observation": "One voice was audible at a time in 24 of the 36 seconds Echo could classify.",
  "limitation": "Echo classified 36 of 48 recorded seconds. The microphone cannot identify who was speaking.",
  "evidence": {
    "metric": "single_voice_share",
    "state": "available",
    "origin": "model",
    "release_id": "example-sound-release",
    "mode_seconds": 24,
    "classified_seconds": 36,
    "usable_seconds": 40,
    "decoded_seconds": 48
  },
  "language": {"estimated": "both", "confirmed": "am"},
  "goal": "explanations",
  "practice": {
    "id": "ask-for-a-reason",
    "revision": 1,
    "pack_version": 1,
    "title": "Ask what helped",
    "instruction": "After an answer, ask “What helped you work that out?” Give pupils time to think. Invite a second pupil to explain another way.",
    "unsuitable": "Model an example first if the material is unfamiliar.",
    "source": "https://ies.ed.gov/ncee/WWC/PracticeGuide/1/Published"
  },
  "basis": "Selected for your explanations goal and confirmed lesson language, Amharic.",
  "follow_up": "Which explanation would you ask a pupil to expand on next time?"
}
```

**How it appears in the summary.** Show the observation with its coverage, then a practice card titled **Ask what helped**. The body uses `instruction` and `unsuitable`. Put the selection reason and source below it. Offer the follow-up when the teacher reflects. For an Amharic UI, load the reviewed Amharic text for the same revision and use Amharic templates for the evidence sentences. Keep estimated, confirmed and display language as separate fields. The example instruction comes from Echo’s draft catalogue. Publication requires educator and fluent-language review. [Draft practices](../server/pilot/research/december_practice_drafts.json) · [Pedagogical source for the practice pack](https://ies.ed.gov/ncee/WWC/PracticeGuide/1/Published)

| Condition | Text and behavior |
|---|---|
| No released sound measure, unsupported context, low coverage or C = 0 | Omit the numeric observation. Set evidence state to `unavailable`, include the reason and leave the value null. Show “Choose a teaching goal for this lesson” and offer a matching approved practice. |
| Missing audio, interrupted analysis or absent model | Show recorded duration when known, offer private playback when available, and allow manual language confirmation and goal selection. |
| Pack missing, invalid, withdrawn or lacking a matching translation | Set `practice` to null and show “An approved practice is unavailable for this lesson.” Keep available recording facts visible. |
| Context changes after the card is shown | Preserve the original estimate and rated revision. Use the teacher’s correction when they request a revised suggestion. |
| Weekly summary | Combine compatible, released observations by summing numerators and denominators across eligible lessons. Show lesson counts and coverage per measure. Teacher-reported relevance and actions tried have their own denominators. |

For a first implementation, assemble this record after the local analysis and practice lookup, then pass it to the lesson review composable. Resolve a metric’s release against the exact model, rules, context and lesson revision before composing text. Recheck the signed practice revision when displaying it. Bind a rating to that revision even if the pack changes. Keep lesson evidence, notes, and generated text in local storage under the existing deletion and expiry rules. [Evidence and release decision order](contracts/MEASUREMENT_EVIDENCE.md) · [Lesson review UI](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PilotReviewUi.kt)

## 7. Verify predictions, indicator math and cards separately

| Question | Test | Evidence to save |
|---|---|---|
| Can people label the task consistently? | Double-label aligned random and difficult excerpts independently. | Agreement, kappa, confusion pairs and per-class support before adjudication. |
| How accurate are the classifiers where they run? | Compare float, exported and INT8 outputs on identical windows. Score all eligible windows as well as accepted subsets. Test each target language, non-target false acceptance, mixed lessons, overlap and background noise. | Per-class precision, recall and F1, macro-F1, coverage, threshold curves and teacher-clustered intervals. Keep a separate row for unsupported or sparse conditions. |
| Does the summary give the right number? | Compare per-lesson mode shares on common time against adjudicated labels. Replay the 48-second example, all-abstain, all-clipped, exactly-0.75, missing-chunk and zero-denominator fixtures. | Percentage-point error, classified and excluded seconds, and the exact rendered wording. The 48-second fixture must display 24/36 and 36/48 as different quantities. |
| Does the observation support the prompt? | Have observers independently code the activity. Test pairs with the same sound but different contexts, including choral reading versus unrelated cross-talk. Have local educators review each template and rule in both UI languages. | Counts of supported, misleading and inapplicable prompts, reasons and corrections by context. A disputed rule falls back to teacher choice. |
| Does the suggestion add value? | Compare the proposed indicator-informed prompt with the current goal-only flow on comparable lessons. Blind reviewers to the selection method where feasible. | Relevant / answered, answered / offered, overrides, reasons and next-week reports of trying the action. These outcomes measure fit and uptake. Learning gains require a separate outcome study. |
| Does it work on the pilot phone? | From a fresh airplane-mode install, record a full lesson, save, confirm or correct language, render a card and rate it. Start another recording while analysis waits. Test process death, deletion and a pack withdrawal. | APK/model/pack hashes, OS and mic, elapsed time, real-time factor, per-model timing, peak PSS, and whether reanalysis preserved corrections and ratings. |

Run the existing scorer in the approved workspace from the repository root. Supply the pseudonymous JSONL path and the seed frozen before test selection.

```sh
python3 ml/eval/december_pilot.py ALIGNED_WINDOWS.jsonl --seed 42
```

Each line needs `lesson`, `teacher`, `offset_samples`, `model_version`, `seconds`, `eligible`, and `sample` (`random` or `difficult`). For each of `sound` and `language`, supply `_a`, `_b`, `_ref` and `_prediction`. The scorer accepts only `am`, `en` or `abstain` as language predictions. Map accepted non-target labels to `abstain` **for target scoring only** and retain their actual durations for Android pooling. For sound evaluation, keep explicit `indeterminate` predictions and record low-confidence decisions as `abstain` where that distinction is available. The current saved window records lack a sound score or abstention reason. Capture those in the approved evaluation harness on the frozen graph. The scorer includes explicit indeterminate in matched sound time. Calculate the three-mode C / D coverage in §5 separately. [Scorer and field definitions](../ml/eval/december_pilot.py)

The December plan proposes macro-F1 ≥0.80, recall ≥0.70 per target class, accepted coverage ≥80% and sound-share error ≤10 percentage points per class as starting points for review. Agree on denominators, class support, uncertainty and the wording teachers may see **before** opening the locked test set. Freeze the chosen targets once for the release. Record any stricter language-specific engineering targets separately. Reaching an acoustic threshold alone cannot approve a pedagogical prompt. [Evaluation protocol and proposed cutoffs](DECEMBER_PILOT_IMPLEMENTATION_PLAN.md) · [Release evidence record](DECEMBER_PILOT_RELEASE.md)

## 8. Implementation order

1. Freeze the sound codebook, input contract, evaluation splits and reference procedure. Produce a small adjudicated fixture set that includes ambiguous and missing audio.
2. Run the energy baseline, supervised sound student and separate LID baseline. Deliver model cards, class-level error tables and coverage on the same splits.
3. Export and benchmark the two phone models. Replay actual AAC chunks end to end and reconcile every decoded sample with the expected mode or rejection.
4. Implement the summary record and renderer first with synthetic evidence. Test the worked example and each fallback in English and Amharic. Review the proposed observation-to-prompt mappings with local educators.
5. Keep acoustic prompts in research evaluation until the scoped evidence and release decision support them. Ship the reviewed content pack and teacher-goal workflow through the existing release process. Retain the evaluation report, codebook, release decision and exact artifact hashes together.
