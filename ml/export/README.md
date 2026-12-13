# Pilot model export (sound + language)

Builds the two on-device models the Android app loads from `<ASSETS>/pilot/` (contract: `WindowModels.kt`,
`LessonAnalysis.kt`; summary in [docs/ml/PILOT_MODELS.md](../../docs/ml/PILOT_MODELS.md)).

| File | What it writes / does |
|---|---|
| `export_sound_pyannote.py` | `sound.onnx` + `sound.json`, from `pyannote/segmentation-3.0` (MIT) + an Echo head |
| `export_language_voxlingua.py` | `language.onnx` + `language.json`, from `speechbrain/lang-id-voxlingua107-ecapa` (Apache-2.0) |
| `verify_pilot_models.py` | Loads the assets the way the phone does and fails on any contract mismatch (numpy + onnxruntime only) |
| `quantize_language.py` | Optional INT8 for the language model through `ml/lid/quantize_onnx.py`'s parity gate |
| `pilot_common.py` | Shared constants and the phone's arithmetic (standardisation, score, window gating) |

Weights, caches and audio never go in the repo. The scripts refuse an `--out`/`--cache` inside the checkout.
Downloads are cached in `~/.cache/echo-pilot-export` (override with `--cache` or `ECHO_EXPORT_CACHE`).

## Commands (macOS arm64, in order)

```sh
cd ~/Documents/Repos/Echo                       # the repo
# 1. Python 3.11 or 3.12 (not 3.13: numpy 1.26.4 has no 3.13 wheels). e.g. brew install python@3.12
python3.12 -m venv ~/.venvs/echo-export         # venv OUTSIDE the repo
source ~/.venvs/echo-export/bin/activate
python -m pip install --upgrade pip
pip install -r ml/export/requirements-export.txt

# 2. Where the APK assets live (outside the repo; may already hold pilot/practice-pack.json etc.)
export ASSETS="$HOME/echo-pilot-assets"
mkdir -p "$ASSETS/pilot"

# 3. Sound model. Default source is the ungated MIT ONNX mirror: no Hugging Face login needed.
python ml/export/export_sound_pyannote.py --out "$ASSETS/pilot"

# 4. Language model (public repo, no login needed). Add --check-wav FILE.wav for extra parity on real speech.
python ml/export/export_language_voxlingua.py --out "$ASSETS/pilot"

# 5. Verify exactly as the phone loads them. Optionally add a consented 16 kHz mono dev fixture:
python ml/export/verify_pilot_models.py "$ASSETS/pilot"
python ml/export/verify_pilot_models.py "$ASSETS/pilot" --wav /path/outside/repo/dev-fixture-16k.wav

# 6. Licences: the exporters already wrote these; check they are there (they are packaged into the APK)
ls "$ASSETS/pilot/licences"
#   pyannote-segmentation-3.0.LICENSE.txt
#   speechbrain-lang-id-voxlingua107-ecapa.NOTICE.txt
#   Apache-2.0.txt      (if missing: curl -o "$ASSETS/pilot/licences/Apache-2.0.txt" https://www.apache.org/licenses/LICENSE-2.0.txt)

# 7. Build (see docs/DECEMBER_PILOT_RELEASE.md for the full release flags)
cd edge/android && ./gradlew :app:assembleRelease -PechoDecemberRelease=true \
  -PechoPilotModelRuntime=true -PechoPilotAssets="$ASSETS" ...
```

Each exporter prints a check table and stops with `ERROR: ...` and a non-zero exit before writing anything
if a numerical check fails. Use `--force` to replace existing files. Record the two `sha256` values from the
manifests with the release evidence.

To convert a recording for `--wav`/`--check-wav`: `ffmpeg -i IN -ac 1 -ar 16000 -sample_fmt s16 OUT.wav`.
Keep audio outside the repo and the assets directory; these scripts only read it.

### If the ONNX mirror is unavailable: gated original checkpoint

```sh
python3.12 -m venv ~/.venvs/echo-export-pyannote && source ~/.venvs/echo-export-pyannote/bin/activate
pip install -r ml/export/requirements-export-checkpoint.txt
# Accept the conditions at https://huggingface.co/pyannote/segmentation-3.0 (logged in), then:
hf auth login                                  # or: export HF_TOKEN=hf_...
python ml/export/export_sound_pyannote.py --out "$ASSETS/pilot" --source hf-checkpoint --force
```

The pyannote.audio pin (3.4.0) with torch 2.8.0 was not install-tested; use a separate venv. The checkpoint is
loaded with `weights_only=False` (trusted file from the official repo; torch >= 2.6 otherwise refuses it).

### Optional: INT8 language model

`ml/lid/quantize_onnx.py` quantizes only MatMul/Gemm (it was written for a transformer). ECAPA is mostly
Conv1d, so that alone saves almost nothing. `quantize_language.py` runs the same tool and gate with Conv added:

```sh
python ml/export/quantize_language.py "$ASSETS" "$HOME/echo-int8" --windows /path/to/parity-wavs \
  --report "$HOME/echo-int8-report.json"
# Only if it exits 0 AND the phone's EchoTiming shows it is not slower:
cp "$HOME/echo-int8/pilot/language.onnx" "$HOME/echo-int8/pilot/language.json" "$ASSETS/pilot/"
python ml/export/verify_pilot_models.py "$ASSETS/pilot"
```

It needs >= 100 four-second windows of consented/approved 16 kHz WAV. If it refuses (more than 2 % of accepted
labels change), errors, or you have no parity audio, ship the float model: that is the default.

## Licence obligations

- **pyannote/segmentation-3.0: MIT.** Ship the copyright and permission notice with the app:
  `licences/pyannote-segmentation-3.0.LICENSE.txt` (written by the exporter; the copyright line comes from the
  pyannote.audio source headers because the model card has none).
- **speechbrain/lang-id-voxlingua107-ecapa: Apache-2.0.** Ship the licence text (`licences/Apache-2.0.txt`) and
  the attribution/modification notice (`licences/speechbrain-lang-id-voxlingua107-ecapa.NOTICE.txt`, which also
  credits the VoxLingua107 dataset, CC BY 4.0). We modified the model (ONNX conversion, reduced outputs); the
  notice says so, as Apache-2.0 section 4(b) requires.
- Everything in `<ASSETS>/pilot/licences/` is packaged into the APK as `assets/pilot/licences/`. The app's
  about/licences screen should list both models with these texts (not implemented by this tooling).
- The pyannote mirror's MIT terms apply to the converted weights as well; the original repo is gated (contact
  sharing), but the licence itself does not restrict redistribution.
