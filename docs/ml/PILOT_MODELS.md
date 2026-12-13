# Pilot on-device models (December 2026): sound mode and language

Status: **pilot-unvalidated**. Both models are off-the-shelf and have not been tested on Hawassa classroom audio. All thresholds in the manifests are DRAFT. Export and verification steps: [ml/export/README.md](../../ml/export/README.md).

## Which models and why

| | Sound mode (`sound.onnx`) | Language (`language.onnx`) |
|---|---|---|
| Source | `pyannote/segmentation-3.0` (via the ungated `onnx-community/pyannote-segmentation-3.0` conversion, or the gated original) | `speechbrain/lang-id-voxlingua107-ecapa` |
| Licence | MIT | Apache-2.0 (training data VoxLingua107, CC BY 4.0) |
| Architecture | SincNet + BiLSTM, ~1.5 M params, ~17 ms frames | Fbank(60) + ECAPA-TDNN (C=1024) + classifier, ~21 M params |
| Labels | `single_voice, overlapping_voices, no_voice, indeterminate` | `am, en, other` |
| Expected file size | ~6 MB float32 | ~86 MB float32 (INT8 optional, see below) |

Why: both licences allow redistribution in the APK, unlike MMS-LID-126 (CC BY-NC 4.0). Both run on raw 16 kHz audio. segmentation-3.0 detects overlapping speech directly, through its powerset output. VoxLingua107 has both `am` and `en` and 105 other languages, which feed the `other` label.

## Contract (unchanged; enforced by `verify_pilot_models.py`)

- `<ASSETS>/pilot/{sound,language}.{onnx,json}`. Manifest: `schema: 1`, `window_samples: 64000`, `sha256` of the `.onnx`, and `labels` in output order. Extra keys (`purpose`, `source`, `licence`, `licence_files`, `export_tool_version`, `export_environment`, `precision`, `input`, `thresholds`) are ignored by the phone's parser.
- Input `input_values` is float32 `[1, 64000]`: 4 s at 16 kHz, standardised by the phone (mean 0, variance 1, floor 1e-7). The first output is float32 `[1, N]` logits. The phone takes the softmax argmax and abstains below 0.75. Opset 17, one self-contained file, onnxruntime-android 1.22.0, 2 intra-op threads.
- The phone runs the sound model only on usable windows (not quiet, under 1% clipped, full 4 s). It runs the language model only when the sound mode is not `no_voice`. Accepted `other` windows count against am/en, so a lesson then reads "uncertain".

## How the sound mapping works

The backbone gives, for each frame (234 frames per 4 s), probabilities over 7 classes: non-speech, s1, s2, s3, s1+s2, s1+s3, s2+s3. The speakers are local to the window and are summed away. Speaker identities, embeddings and timelines never leave the graph.

1. Per frame: P(no speech), P(one speaker) = s1+s2+s3, P(overlap) = the three pairs. A soft 0.5 cut turns these into "is speech" and "is overlap".
2. Per window: speech fraction, overlap fraction, and mean frame confidence (the largest of the three probabilities).
3. Soft memberships, built from sigmoid steps around DRAFT thresholds:
   - single: speech ≥ 0.50 and overlap ≤ 0.05
   - overlapping: overlap ≥ 0.20
   - no voice: speech ≤ 0.10
   - Every membership also requires mean confidence ≥ 0.60.
4. Logits are 6 × [single, overlapping, no_voice, 0.5]. A label reaches the phone's 0.75 only when its membership is ≥ ~0.7. Windows between the thresholds (sparse speech, 5–20% overlap, unsure frames) come out as `indeterminate`.

The exporter prints this behaviour on synthetic frame patterns and refuses to write if a clear case is not accepted or an ambiguous case is. Input scale: SincNet starts with `InstanceNorm1d`, so the phone's standardisation has no effect. The exporter reports whether that node is present.

The language graph puts the STFT (as a fixed convolution), the log-mel filterbank and the per-window mean normalisation inside the ONNX file. It is checked against SpeechBrain's `classify_batch`. `other` = log-sum-exp of the 105 other languages, so the phone's score is the model's probability.

## Known limits (say these when reporting results)

- **Out of domain.** Neither model saw 50–70-pupil Grade 1–4 classrooms. segmentation-3.0 was trained on meetings, broadcasts and similar data, with at most 3 local speakers per chunk and 10 s chunks (here 4 s). VoxLingua107 is YouTube speech, mostly adult and male. The model card warns about children's speech, accents and female speech.
- **Amharic accuracy is unknown.** There is no published per-language figure for `am` in our setting. Code-switching inside a 4 s window splits probability, so expect many abstentions.
- **Crowd noise vs overlapping speech.** Classroom babble, choral answers and chair or desk noise may come out as overlap, as single voice, or as indeterminate. `overlapping_voices` means only "two or more voices at once". It is never participation.
- **No validation yet.** Thresholds are DRAFT, chosen by reasoning, not on labelled audio. Generated test signals check the contract only. Do not report model labels as findings until they have been scored with `ml/eval/december_pilot.py` on consented, labelled windows.
- Desktop parity was checked only by the export scripts. The tooling author could not run them: torch export of these graphs, the mirror's opset, and the pinned versions installing together were not tested before hand-over.

## What to measure on the lowest-memory phone

Install the release APK with both models, then record one real 10–40 min lesson (or a consented fixture) and let the analysis job run. Capture:

- `EchoTiming` logcat: `load_ms`, sound and language `mean_ms`/`max_ms` per window, `rtf` (realtime factor). Rough estimate: ECAPA costs ~7.5 GMAC per window, so the language model may take on the order of 1–3 s per speech window on a low-end arm64 phone, while the sound model takes tens of ms. A 40-min lesson could need tens of minutes of background work. Decide whether that is acceptable.
- Peak PSS while the analysis job runs (`adb shell dumpsys meminfo org.ethioware.echo`, repeated). Expect very roughly 150–300 MB with the float language model. The app also copies each `.onnx` to its cache dir, needing ~90 MB of free storage.
- Phone model, Android version, total and available RAM, battery drop over the job, whether analysis survives a second recording starting, and any `model_unavailable` in the analysis output.
- If time or memory is too high, try the INT8 language model (`ml/export/quantize_language.py`). Ship it only if it passes its parity gate and is faster on this phone.
