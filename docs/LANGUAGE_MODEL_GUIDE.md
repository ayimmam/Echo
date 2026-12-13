# Training and deploying Echo’s spoken-language model

**Engineering guide · 9 December 2026.** Use this guide to build the spoken-language component. For the sound classifier, pedagogical indicators, worked summary-card example and end-to-end evaluation, see the [classroom audio and feedback guide](CLASSROOM_AUDIO_FEEDBACK_GUIDE.md). Field deployment requires the model evidence and device checks in [ADR-018](adr/018-measurement-evidence-and-sharing.md) and the [December release record](DECEMBER_PILOT_RELEASE.md). Confirm entries marked **[VERIFY]** against the exact dataset release, checkpoint or build.

## 1. Prediction contract

The language model predicts a language and confidence for each eligible four-second window of decoded audio. The analysis worker pools accepted durations into a provisional lesson estimate (`am`, `en`, `both` or `uncertain`). A missing language model produces an unavailable estimate. The teacher can listen and confirm or change the language. Practice selection uses that confirmation alongside the chosen teaching goal. [Lesson analysis](../edge/android/app/src/main/java/org/ethioware/echo/pilot/LessonAnalysis.kt) · [Practice selection](../edge/android/app/src/main/java/org/ethioware/echo/pilot/PracticePack.kt)

| Item | Contract (unchanged by this guide) |
|---|---|
| Input | `input_values`, float32 `[1, 64000]`: 4 s of 16 kHz mono, standardized per window (mean 0, variance 1, with the epsilon in `WindowModels.kt`) |
| Output | First output, float32 `[1, N]` logits in the order of `labels` in `language.json` |
| Required labels | `am`, `en`. Add an `other` class (or explicit other languages) so false acceptance can be measured |
| Acceptance | Softmax score ≥ 0.75, otherwise the window abstains |
| Runs on | Windows that the sound model did not call `no_voice` and that pass the clipping and quiet rules |

Guardrails that apply to every step below:

- **Language ID, not speech recognition.** The model must not transcribe or produce text, speaker identity or pupil-level output.
- **Pilot audio stays in Ethiopia.** It stays on the phone or in the approved research workspace. Per [DIMTS_ARCHITECTURE_CONTEXT.md §7.2](DIMTS_ARCHITECTURE_CONTEXT.md), cloud training such as ModelArts uses **public data only**. No pilot audio, features, posteriors, logs or classroom-trained weights go to that tier.
- **Consent must cover model training.** Training or distilling on pilot recordings needs consent and an approval that cover that use. The current recording consent does not automatically cover it. Check [ADR-017](adr/017-research-data-access-and-publication.md) and the research data management plan.
- **Record model rights and provenance.** The MMS-LID-126 model card lists CC BY-NC 4.0. A student distilled from them, and any pilot redistribution, needs a legal reading before release **[VERIFY]**. If that is unclear, train the teacher from a permissively licensed encoder instead (§4.2).

## 2. Label set

The pilot classroom languages are Amharic, English, Afaan Oromo and Sidaamu Afoo ([ADR-019](adr/019-offline-recorded-reflection-pilot.md)). The card only needs Amharic vs English, but the model must not confidently call Afaan Oromo or Sidaamu speech "Amharic".

Recommended output labels: `am`, `en`, `om`, `sid`, `other`.

- Train `om` and `sid` as real classes where data exists. Otherwise fold them into `other`.
- The app only counts `am` and `en`. Any other accepted label already lowers the `am + en ≥ 80%` share in `LessonAnalysis`, and the lesson becomes `uncertain` if the target share falls below that cutoff.
- `no_voice` belongs to the sound model, not this one. Don't add it here.

## 3. Datasets

Train on a mix of public corpora for coverage and consented in-domain classroom audio for the real conditions. Public corpora alone will overstate accuracy, because classroom audio has reverberation, children's voices, Ethiopian-accented English and code-switching.

### 3.1 Public speech

| Dataset | Languages relevant to Echo | Use | Licence / access |
|---|---|---|---|
| **FLEURS** (Google) | Amharic, Afaan Oromo, Somali, English, plus ~100 others for `other` | Clean read speech; the core of the public mix | CC BY 4.0 **[VERIFY]** |
| [VoxLingua107](https://huggingface.co/datasets/TalTechNLP/voxlingua107_wds) | Amharic, English and many `other` languages | Varied YouTube speech for robustness experiments | CC BY 4.0 **[VERIFY]** |
| **Mozilla Common Voice** | English (verify accent coverage in the selected release); check the current release for Amharic, Afaan Oromo, Tigrinya and Somali | Many speakers, phone-quality microphones | CC0 **[VERIFY language list per release]** |
| **ALFFA Amharic** (getalp/ALFFA_PUBLIC) | Amharic read speech (~20 h) | More Amharic speakers | **[VERIFY licence]** |
| Sidaamu Afoo | Little or no public speech is known **[VERIFY]** | Needs in-domain or community-recorded data with consent; until then fold into `other` and say so in the evaluation | — |

### 3.2 Noise and rooms (augmentation)

| Dataset | Use | Licence |
|---|---|---|
| **MUSAN** | Babble, music and noise; classroom chatter stand-in | CC BY 4.0 **[VERIFY]** |
| **OpenSLR SLR28** (RIRS_NOISES) | Room impulse responses for reverberant classrooms | Apache 2.0 **[VERIFY]** |
| Locally recorded empty-classroom noise | Hawassa rooms, rain on roofs, corridor noise, with no speech | Your own, recorded without people |

### 3.3 In-domain (the data that decides the pilot)

- **Source:** consented pilot lessons and consented fixture recordings (clean Amharic, English, both, other language, quiet, noise and clipped audio), exactly as listed in [DECEMBER_PILOT_RELEASE.md](DECEMBER_PILOT_RELEASE.md).
- **Labelling:** two annotators label each window independently (`language_a`, `language_b`) and agree a reference (`language_ref`). [december_pilot.py](../ml/eval/december_pilot.py) already reads this format and reports agreement (kappa).
- **Sampling:** a random sample plus a deliberately difficult sample (code-switching, noise). The `sample` field supports both.
- **Splits:** split by **teacher and school**, never by window. Windows from one lesson or teacher must never appear in both train and test. Hold out at least one school entirely for the final test.
- **Location:** the research workspace in Ethiopia only, with the manifests kept under `ml/data/manifests/` (paths and hashes only, never audio).

### 3.4 Volumes to aim for

| Split | Target |
|---|---|
| Public train | ≥ 30 h per target language (`am`, `en`), ≥ 10 h each for `om` and `other` |
| In-domain train | Collect approved classroom windows across teachers and devices. Compare development performance as labelled hours increase. |
| In-domain dev | ≥ 1,000 labelled windows across ≥ 4 teachers (for threshold calibration) |
| In-domain test | ≥ 1,000 labelled windows from held-out teachers or schools, never used for any decision before the final run |

### 3.5 Use the DART example to test the sound-to-language handoff

The SBCUSD example pairs a 6:21.96 MP3 with a DART JS-1.2 Beta report showing **100.0% Single Voice**. The report has no language annotation. Leave the language reference unset until someone independently labels the audio. The English filename and chart labels describe the artifact. Assigning English to every window from either would introduce false supervision. [Source MP3](../DART%20Eamples/The%20First%20Day%20of%20High%20School%20Establishing%20Classroom%20Expectations%20and%20Building%20Relationships%20-%20SBCUSD.mp3) · [DART report](../DART%20Eamples/DART%20for%20The%20First%20Day%20of%20High%20School%20Establishing%20Classroom%20Expectations%20and%20Building%20Relationships%20-%20SBCUSD.mp3.pdf) · [Guide to reading the charts](CLASSROOM_AUDIO_FEEDBACK_GUIDE.md#reading-the-supplied-dart-report)

1. **Check the window boundaries.** Decode the 48 kHz stereo MP3 to signed 16-bit mono PCM at 16 kHz. The direct decode yields 95 complete windows plus a 1.96-second tail. All 95 pass the clipping and near-zero checks. At offset 6,080,000 samples (6:20), keep the tail in the decoded duration and skip inference. Repeat the count separately on the simulated phone codec path.
2. **Check the handoff.** For each usable window, log the *local* sound decision in the evaluation workspace. An accepted `no_voice` skips LID. Other sound decisions, including `indeterminate`, permit LID under the current rules. Track the number of usable windows, calls to LID, accepted target and non-target seconds, and abstentions. The PDF cannot tell you how many windows the local models will accept.
3. **Create a reference only where justified.** If permitted for annotation, sample four-second windows and have two fluent listeners independently mark `am`, `en`, `other`, `unclear` or `no_voice` before viewing either model’s output. Include the 4:32–4:36 level dip as a separately identified difficult example. Score a lesson-language estimate only if there is an independent lesson-level reference. Keep this demonstration outside training and threshold tuning. Use separately labelled Amharic, English, mixed and non-target recordings to measure multilingual performance.

## 4. Training the teacher model

The teacher is a large, accurate model that runs only on a workstation or server. It is never shipped to phones.

### 4.1 Data pipeline (shared by teacher and student)

Put this in `ml/features/` so the teacher, student and evaluation all use identical code.

1. **Decode and resample** to 16 kHz mono 16-bit.
2. **Simulate the phone path.** Encode to AAC-LC at 32 kbit/s and decode again, as [RecordingService.kt](../edge/android/app/src/main/java/org/ethioware/echo/pilot/RecordingService.kt) does. The app analyses decoded AAC, so training on raw WAV gives a train/serve mismatch.
3. **Cut** into 4 s windows (64,000 samples). Drop windows the app would reject: ≥ 1% clipped samples or ≥ 95% near-zero samples, the same rules as `LessonAnalysis`.
4. **Augment** (training only), each applied with some probability:
   - Reverberation from SLR28 or measured classroom responses.
   - Additive MUSAN or classroom noise at 0–20 dB SNR.
   - Gain changes of ±12 dB and occasional mild clipping.
   - Speed perturbation 0.9–1.1×.
   - Code-switch mixes: splice 1–2 s of `am` and `en` into one window, labelled with the majority language, or excluded if near 50/50.
5. **Standardize** per window with exactly the arithmetic in `WindowModels.kt` and `quantize_onnx.py`.

### 4.2 Teacher choices

| Option | Pros | Cons |
|---|---|---|
| Fine-tune **MMS-LID-126** (`facebook/mms-lid-126`, 1B params) | Already knows `amh` and `eng`; strongest start | CC BY-NC 4.0 licence; 1B parameters needs a large GPU |
| Fine-tune **MMS-300m** or **XLS-R 300m** with a new head | Smaller; check its licence separately **[VERIFY]** | Must learn language ID from scratch on your labels |

Recipe (Hugging Face `AutoModelForAudioClassification`; put the code in `ml/teacher/`):

- Replace the head with your 5 labels. For MMS-LID-126 you can instead keep the 126-way head and map logits afterwards (§5.2).
- Freeze the convolutional feature encoder. Train the transformer and head with AdamW, learning rate 1e-5 to 3e-5, warmup 10%, 5–15 epochs, batch ~32 windows (use gradient accumulation if needed).
- Balance classes per batch, so English doesn't dominate.
- Select checkpoints by **macro F1 on the in-domain dev set**, not on public data.
- **Calibrate.** Fit a calibration temperature on development logits. Report observed correctness and sample count near the 0.75 threshold, including by language. Divide exported logits by the fitted temperature. [Guo et al. on calibration](https://proceedings.mlr.press/v70/guo17a)
- Export with [export_mms_onnx.py](../ml/lid/export_mms_onnx.py) to get a float baseline for comparison.

Compare the teacher to a supervised student on in-domain development data. Inspect errors shared by both before adding distillation. Keep the locked test set for a final comparison after model and threshold selection.

## 5. Distilling a phone-sized student

The goal is a student under 5M parameters and under 10 MB as INT8, running at well under 100 ms per 4 s window on the lowest pilot phone. The repo already has folders for three candidates in `ml/student/`:

| Student | Shape | Notes |
|---|---|---|
| `tcn_int8` | Temporal convolution network over log-mel | **Start here.** Benchmark the convolution-only candidate on the lowest-spec phone. |
| `crnn_fp16gru` | Conv front end + small GRU | Good at code-switching over time; GRU quantizes less well, so keep it float16 |
| `conformer_tiny` | 4–6 small conformer blocks | Compare accuracy and device cost if the TCN misses targets |

### 5.1 Student input: keep the app contract

Keep the student's input as the same standardized `[1, 64000]` waveform, and compute log-mel features **inside the ONNX graph**. Then no app code changes. Use fixed (non-trained) 1-D convolutions for the STFT and a matrix multiply for the mel filterbank. Avoid ONNX `STFT`/`DFT` ops, which some mobile runtimes and MindSpore Lite converters handle poorly **[VERIFY per runtime]**.

Suggested features: 25 ms window, 10 ms hop, 64 mel bins, log with a small floor. With 400-sample frames, a 160-sample hop and no padding, this gives 398 frames per four-second window. Keep the feature code in `ml/features/` and add parity fixtures under `ml/features/parity/`, as the architecture doc asks.

### 5.2 Distillation steps (put the code in `ml/distill/`)

1. **Precompute teacher outputs offline.** Run the calibrated teacher once over every training window and store the logits next to the window manifest. Keep the manifest to identifiers, hashes and approved local references. Treat stored logits as restricted derived data.
   - If the teacher has 126 MMS labels, read the checkpoint’s ordered label map. At the distillation temperature, sum the teacher probabilities belonging to each student class, including the residual mass for `other`. Use a compatible shared label set for the KL term. A class the teacher cannot identify needs human supervision or a teacher trained on that class. [MMS label map](https://huggingface.co/facebook/mms-lid-126/blob/main/config.json)
2. **Use unlabelled in-domain audio too, if consent allows.** Consented but unlabelled classroom windows get teacher pseudo-labels. Keep only windows where the teacher's top score is ≥ 0.9. Compare against the labelled-only baseline on held-out teachers to measure any benefit.
3. **Loss:**

   `L = α · CE(student, hard_label) + (1 − α) · T² · KL(softmax(teacher/T) ‖ softmax(student/T))`

   Start with α = 0.3 and T = 3. For pseudo-labelled windows use only the KL term (α = 0).
4. **Augment only the student's input.** The teacher's logits come from the clean window; the student sees the augmented one. Use only label-preserving transforms with cached teacher targets. Recompute targets for spliced or language-changing mixtures.
5. **Train** for 30–60 epochs, AdamW, learning rate 1e-3 with cosine decay. Select by in-domain dev macro F1 and `other` false-acceptance rate.
6. **Calibrate the student** on the dev set using the trained student logits. Keep this fitted inference temperature separate from the training temperature in the KL loss. Fold only the inference temperature into the exported logits.
7. **Quantize.**
   - For a TCN or conformer student, use **static** INT8 quantization (activations and weights) with ~500 calibration windows from the dev set. This works better than dynamic quantization for convolution-heavy models. Better still, use quantization-aware training for the last 5 epochs if post-training INT8 loses more than 1 point of F1.
   - [quantize_onnx.py](../ml/lid/quantize_onnx.py) currently does **dynamic** `MatMul`-only quantization, which suits a wav2vec2-style teacher. Extend it with a `--static` mode (`onnxruntime.quantization.quantize_static` with a calibration data reader) for the student. Keep the same parity gate.
8. **Export** to ONNX opset 17 with the contract in §1. Check it loads in ONNX Runtime 1.22 (the app's version) and passes the parity gate.

## 6. Optional: MindSpore Lite for the Huawei track

The architecture doc names MindSpore Lite as the first on-device runtime candidate, and it is required for a later HarmonyOS client. Convert the same student:

```sh
converter_lite --fmk=ONNX --modelFile=language.onnx --outputFile=language   # produces language.ms
```

Then repeat the parity check between the ONNX and `.ms` outputs on the same windows. Integrating it means adding a second `WindowModel` implementation next to [WindowModels.kt](../edge/android/app/src/withPilotModels/java/org/ethioware/echo/pilot/WindowModels.kt). Keep ONNX Runtime as the fallback, the "escape hatch" in §7.1 of the architecture doc. Check the converter flags and AAR version at build time **[VERIFY]**.

## 7. Evaluation and acceptance gates

Run every candidate (teacher, float student, INT8 student) through the same evaluation. The thresholds below are **candidate LID engineering targets**. The December plan also proposes 80% accepted coverage for wider indicator release. Agree on one set of criteria, denominators and supported classes for each intended use before opening the locked test set. [Pilot evaluation protocol](DECEMBER_PILOT_IMPLEMENTATION_PLAN.md)

| Gate | Measured by | Proposed threshold |
|---|---|---|
| Accuracy on accepted windows | `language_accepted_only.macro_f1_supported` in `december_pilot.py` | ≥ 0.90 |
| Coverage | `language_coverage` (windows not abstaining) | ≥ 0.60 for this experiment (the wider-release proposal uses ≥ 0.80) |
| Other-language false acceptance | `other_false_acceptance` | ≤ 5% of `other` windows accepted as `am`/`en` |
| Lesson-level mixed detection | `mixed_lesson_counts` | No lesson labelled single-language when the reference says both, on the test set |
| Uncertainty | `teacher_cluster_bootstrap_macro_f1_95` | Lower bound ≥ 0.80 |
| Quantization parity | `quantize_onnx.py` report | ≥ 98% accepted-label agreement |
| Speed | `EchoTiming` log, `language_model.mean_ms` | ≤ 100 ms per window on the lowest-spec pilot phone |
| Whole lesson | `EchoTiming` `realtime_factor` | ≤ 0.1 (a 40-minute lesson analysed in ≤ 4 minutes) |
| Memory | `adb shell dumpsys meminfo org.ethioware.echo` during analysis | Peak PSS increase ≤ 150 MB |
| Size | `language.onnx` | ≤ 15 MB |

Also report results separately by school, by teacher, and for English spoken by Amharic-first speakers. An aggregate score can hide a subgroup the model fails on.

## 8. Integrating a model into the current app

The model-enabled Android build loads assets that meet the §1 contract. Use the following layout to test the language estimator and its downstream review flow.

1. **Prepare the assets folder** outside the repo:

   ```text
   ASSETS_DIR/pilot/language.onnx
   ASSETS_DIR/pilot/language.json
   ASSETS_DIR/pilot/sound.onnx        (sound-mode model, same contract)
   ASSETS_DIR/pilot/sound.json
   ASSETS_DIR/pilot/practice-pack.json
   ASSETS_DIR/pilot/practice-key.der
   ```

   `language.json`:

   ```json
   {
     "schema": 1,
     "window_samples": 64000,
     "sha256": "<lowercase SHA-256 of language.onnx>",
     "labels": ["am", "en", "om", "sid", "other"],
     "precision": "int8-static",
     "source_sha256": "<hash of the float model>"
   }
   ```

   `schema`, `window_samples`, `sha256` and `labels` are checked by the app. The other fields are provenance for the release record.

2. **Build with the model runtime.** From `edge/android`:

   ```sh
   ./gradlew :app:assembleDebug -PechoPilotModelRuntime=true -PechoPilotAssets=/absolute/path/ASSETS_DIR
   ```

   For a release candidate, add `-PechoDecemberRelease=true`. The build then fails if any of the six required assets is missing.

3. **What happens on the phone:**
   - `openWindowModel` copies the model out of the APK, checks the SHA-256 against the manifest and opens an ONNX Runtime session with 2 threads.
   - `LessonAnalysisJob` runs after a lesson is saved, while no recording is active.
   - The job version includes both model hashes. Installing a new model therefore re-analyses existing lessons automatically.

4. **If you change thresholds or pooling** in `LessonAnalysis.kt` / `SoundAccounting.kt` (the 0.75 acceptance, the 80% share, the 20% minimum for `both`), bump `ANALYSIS_RULES` in `SoundAccounting.kt` (currently `december-audio-v2`). Saved results then carry the new rules version and are recomputed.

5. **If you must change the input contract** (for example, features computed in Kotlin instead of in the graph):
   - Bump `schema` to 2 in the manifest check in `WindowModels.kt`.
   - Implement the features in Kotlin with parity fixtures against the Python code.
   - Keep schema 1 support until no build uses it.

   Prefer to avoid this (§5.1).

6. **Verify on the device:**
   - Unit tests: `./gradlew :app:testDebugUnitTest`.
   - Fresh airplane-mode install; record the consented fixture lessons listed in the release doc.
   - `adb logcat -s EchoTiming` for per-model timing and the real-time factor.
   - `adb shell dumpsys meminfo org.ethioware.echo` during analysis for peak memory.
   - Start a second recording while analysis is pending; analysis must yield to the recorder.

7. **Record provenance** in the release notes: APK SHA-256, model hashes and `source_sha256`, rules version, dataset manifest hashes, evaluation report and quantization report.

## 9. Order of work

1. Build the shared data pipeline (§4.1) and the evaluation harness around `december_pilot.py`.
2. Once training or evaluation access is approved for the intended use, collect and double-label the in-domain dev and test sets (§3.3). This is the slowest step; start it first.
3. Fine-tune and calibrate the teacher on training and development data. Freeze the student, thresholds and pooling rules before the final held-out evaluation.
4. Train the TCN student by distillation (§5.2); quantize; run the parity gate.
5. Measure on the lowest-spec pilot phone; iterate on student size if speed or memory fails.
6. Integrate (§8), record provenance, and take it through the ADR-018 release gates.

## 10. Primary references

- The FLEURS dataset card lists the available languages and corpus conditions. [Google FLEURS](https://huggingface.co/datasets/google/fleurs)
- The MMS model card documents its intended task, label coverage and checkpoint licence. [Meta MMS-LID-126](https://huggingface.co/facebook/mms-lid-126)
- The original distillation paper defines training on softened class probabilities. [Hinton, Vinyals and Dean, 2015](https://arxiv.org/abs/1503.02531)
- The ONNX Runtime guide covers static and dynamic quantization, calibration and accuracy debugging. [ONNX Runtime quantization](https://onnxruntime.ai/docs/performance/model-optimizations/quantization.html)
