"""Check <ASSETS>/pilot/{sound,language}.{onnx,json} exactly as the Android app will load them.

Needs only the Python standard library, numpy and onnxruntime (no torch, no onnx package).

    python ml/export/verify_pilot_models.py "$ASSETS/pilot"
    python ml/export/verify_pilot_models.py "$ASSETS/pilot" --wav dev-fixture-16k-mono.wav

What it does, per model:
  1. Manifest checks identical to WindowModels.kt manifest(): schema == 1, window_samples == 64000,
     sha256 is 64 lowercase hex, 2..256 distinct string labels, language has `am` and `en`,
     sound labels are exactly {single_voice, overlapping_voices, no_voice, indeterminate}.
  2. SHA-256 of the .onnx equals the manifest (the phone refuses the model otherwise).
  3. ONNX header: IR version and ai.onnx opset loadable by onnxruntime-android 1.22.0.
  4. Copies the .onnx ALONE into an empty temp dir and loads it from there, like the phone's cache copy
     (catches external-data weights), with intra-op 2 / inter-op 1 threads like the phone.
  5. Input `input_values` float [1, 64000]; first output float32 [1, len(labels)], finite.
  6. Runs generated signals (and optional WAV windows) through the phone's standardisation and the
     phone's window gating (quiet / clipped / sound-mode / language), printing label, score, acceptance.
  7. Reports mean/max latency per window, model file sizes, load times and peak RSS.

Exit status: 0 = contract OK, 1 = contract mismatch, 2 = usage/input error.
Labels on generated signals are informative only; they are not a quality test.
"""
import argparse
import json
import os
from pathlib import Path
import platform
import shutil
import statistics
import sys
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
import pilot_common as pc  # noqa: E402

KINDS = ("sound", "language")
EXPECTED_EXTRA_KEYS = ("purpose", "source", "licence", "export_tool_version", "thresholds")


def peak_rss_mb():
    try:
        import resource
    except ImportError:  # Windows
        return None
    peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    # macOS reports bytes, Linux kilobytes.
    return peak / (1024 * 1024) if platform.system() == "Darwin" else peak / 1024


def resolve_pilot_dir(path):
    path = Path(path).expanduser()
    if (path / "pilot").is_dir() and not any((path / f"{kind}.json").exists() for kind in KINDS):
        path = path / "pilot"
    if not path.is_dir():
        raise SystemExit(2)
    return path


class Report:
    def __init__(self):
        self.errors = []
        self.warnings = []

    def error(self, message):
        self.errors.append(message)
        print(f"  FAIL  {message}")

    def warn(self, message):
        self.warnings.append(message)
        print(f"  WARN  {message}")

    @staticmethod
    def ok(message):
        print(f"  ok    {message}")


def check_manifest(kind, text, report):
    """Mirror of WindowModels.kt manifest(). Returns (sha256, labels) or None."""
    try:
        manifest = json.loads(text)
    except ValueError as error:
        report.error(f"{kind}.json is not valid JSON: {error}")
        return None
    if not isinstance(manifest, dict):
        report.error(f"{kind}.json must be a JSON object")
        return None

    def strict_int(key):
        value = manifest.get(key)
        return value if isinstance(value, int) and not isinstance(value, bool) else None

    ok = True
    if strict_int("schema") != pc.SCHEMA:
        report.error(f"{kind}.json schema must be the integer {pc.SCHEMA}, got {manifest.get('schema')!r}")
        ok = False
    if strict_int("window_samples") != pc.WINDOW_SAMPLES:
        report.error(f"{kind}.json window_samples must be {pc.WINDOW_SAMPLES}, got {manifest.get('window_samples')!r}")
        ok = False
    digest = manifest.get("sha256")
    if not isinstance(digest, str) or not pc.SHA_RE.fullmatch(digest):
        report.error(f"{kind}.json sha256 must be 64 lowercase hex characters, got {digest!r}")
        ok = False
    labels = manifest.get("labels")
    if not isinstance(labels, list) or not all(isinstance(label, str) for label in labels):
        report.error(f"{kind}.json labels must be a list of strings")
        return None
    if not 2 <= len(labels) <= 256 or len(set(labels)) != len(labels):
        report.error(f"{kind}.json needs 2..256 distinct labels, got {labels}")
        ok = False
    if kind == "language":
        if not {"am", "en"} <= set(labels):
            report.error(f"language labels must include 'am' and 'en', got {labels}")
            ok = False
        unexpected = [label for label in labels if label not in pc.LANGUAGE_LABELS]
        if unexpected:
            report.warn(f"language labels outside {pc.LANGUAGE_LABELS}: {unexpected} "
                        "(the phone pools them as non-target languages)")
        if "other" not in labels:
            report.warn("language labels have no 'other': softmax over am/en alone overstates confidence")
    elif set(labels) != set(pc.SOUND_LABELS) or len(labels) != len(pc.SOUND_LABELS):
        report.error(f"sound labels must be exactly {set(pc.SOUND_LABELS)}, got {labels}")
        ok = False
    for key in EXPECTED_EXTRA_KEYS:
        if key not in manifest:
            report.warn(f"{kind}.json has no '{key}' key (not read by the phone, expected for the pilot record)")
    if manifest.get("purpose") not in (None, "pilot-unvalidated"):
        report.warn(f"{kind}.json purpose is {manifest.get('purpose')!r}")
    if not ok:
        return None
    report.ok(f"{kind}.json matches the WindowModels.kt manifest checks; labels = {labels}")
    return digest, labels, manifest


def dims_compatible(shape, expected):
    if shape is None or len(shape) != len(expected):
        return False
    return all(not isinstance(dim, int) or dim == want for dim, want in zip(shape, expected))


def open_model(kind, pilot, threads, report, workdir):
    import onnxruntime as ort

    json_path, onnx_path = pilot / f"{kind}.json", pilot / f"{kind}.onnx"
    if not json_path.exists() and not onnx_path.exists():
        return "missing"
    if not json_path.exists():
        report.error(f"{kind}.onnx exists without {kind}.json (the phone would not load it)")
        return None
    if not onnx_path.exists():
        report.error(f"{kind}.json exists without {kind}.onnx (the phone would report model_unavailable)")
        return None
    parsed = check_manifest(kind, json_path.read_text(encoding="utf-8"), report)
    if parsed is None:
        return None
    digest, labels, manifest = parsed
    actual = pc.sha256_file(onnx_path)
    if actual != digest:
        report.error(f"{kind}.onnx SHA-256 {actual} != manifest {digest}")
        return None
    report.ok(f"{kind}.onnx SHA-256 matches ({actual[:16]}...)")
    size_mb = onnx_path.stat().st_size / 1e6
    try:
        ir_version, opsets = pc.onnx_header(onnx_path)
    except Exception as error:  # noqa: BLE001 - any parse failure is a contract failure
        report.error(f"{kind}.onnx is not a readable ONNX ModelProto: {error}")
        return None
    main_opset = opsets.get("ai.onnx")
    if main_opset is None or main_opset > pc.MAX_OPSET:
        report.error(f"{kind}.onnx ai.onnx opset {main_opset} (onnxruntime-android 1.22.0: keep <= {pc.MAX_OPSET})")
    if ir_version is None or ir_version > pc.MAX_IR_VERSION:
        report.error(f"{kind}.onnx IR version {ir_version} (keep <= {pc.MAX_IR_VERSION} for onnxruntime 1.22)")
    others = {domain: version for domain, version in opsets.items() if domain != "ai.onnx"}
    if others:
        report.warn(f"{kind}.onnx uses extra operator domains {others}; onnxruntime-android full build is required")
    report.ok(f"{kind}.onnx size {size_mb:.1f} MB, IR {ir_version}, opsets {opsets}")

    # The phone copies only <kind>.onnx into its cache dir and loads it from there.
    isolated = Path(tempfile.mkdtemp(prefix=f"pilot-{kind}-", dir=workdir)) / f"pilot-{kind}.onnx"
    shutil.copyfile(onnx_path, isolated)
    options = ort.SessionOptions()
    options.intra_op_num_threads = threads
    options.inter_op_num_threads = pc.PHONE_INTER_OP_THREADS
    start = time.perf_counter()
    try:
        session = ort.InferenceSession(str(isolated), options, providers=["CPUExecutionProvider"])
    except Exception as error:  # noqa: BLE001
        report.error(f"{kind}.onnx does not load on its own (external data or unsupported op?): {error}")
        return None
    load_ms = (time.perf_counter() - start) * 1000

    inputs = session.get_inputs()
    if len(inputs) != 1 or inputs[0].name != pc.INPUT_NAME:
        report.error(f"{kind}.onnx must have exactly one input '{pc.INPUT_NAME}', has {[i.name for i in inputs]}")
        return None
    if inputs[0].type != "tensor(float)" or not dims_compatible(inputs[0].shape, (1, pc.WINDOW_SAMPLES)):
        report.error(f"{kind}.onnx input is {inputs[0].type} {inputs[0].shape}, expected tensor(float) [1, 64000]")
        return None
    first = session.get_outputs()[0]
    if first.type != "tensor(float)":
        report.error(f"{kind}.onnx first output '{first.name}' is {first.type}; Kotlin casts it to float[][]")
        return None
    if first.shape is not None and not dims_compatible(first.shape, (1, len(labels))):
        report.error(f"{kind}.onnx first output shape {first.shape}, expected [1, {len(labels)}]")
        return None
    report.ok(f"{kind}.onnx I/O: {inputs[0].name} {inputs[0].shape} -> {first.name} {first.shape}; "
              f"load {load_ms:.0f} ms; peak RSS so far {peak_rss_mb() or float('nan'):.0f} MB")
    return {"kind": kind, "session": session, "labels": labels, "manifest": manifest, "size_mb": size_mb,
            "load_ms": load_ms, "times": [], "output": first.name}


def predict(model, samples, report):
    """WindowModels.kt predict(): standardise, run, check [1, N] finite float32, softmax score."""
    import numpy as np

    values = pc.phone_standardize(samples)
    start = time.perf_counter()
    outputs = model["session"].run(None, {pc.INPUT_NAME: values})
    model["times"].append((time.perf_counter() - start) * 1000)
    logits = outputs[0]
    labels = model["labels"]
    if not isinstance(logits, np.ndarray) or logits.dtype != np.float32 or logits.shape != (1, len(labels)):
        report.error(f"{model['kind']} output is {getattr(logits, 'dtype', type(logits))} "
                     f"{getattr(logits, 'shape', None)}; the phone needs float32 [1, {len(labels)}] (returns null)")
        return None
    if not np.isfinite(logits).all():
        report.error(f"{model['kind']} output has non-finite logits {logits}; the phone returns null for this window")
        return None
    index, score = pc.phone_decision(logits[0])
    return labels[index], score


def run_window(name, samples, sound, language, report, totals=None):
    """LessonAnalysis.kt consume() for one full window, plus raw model outputs for information."""
    flags = pc.phone_window_flags(samples)
    sound_guess = predict(sound, samples, report) if sound else None
    if flags["acceptable"] and sound_guess:
        label, score = sound_guess
        mode = label if label in pc.SOUND_LABELS and score >= pc.ACCEPT_SCORE else "indeterminate"
    else:
        mode = "indeterminate"
    phone_runs_language = flags["acceptable"] and mode != "no_voice"
    language_guess = predict(language, samples, report) if language else None
    accepted = None
    if phone_runs_language and language_guess and language_guess[1] >= pc.ACCEPT_SCORE:
        accepted = language_guess[0]
    if totals is not None:
        totals["sound"][mode] = totals["sound"].get(mode, 0) + len(samples)
        if accepted:
            totals["language"][accepted] = totals["language"].get(accepted, 0) + len(samples)
    gate = "quiet->skip" if flags["quiet"] else ("clipped->skip" if not flags["acceptable"] else "usable")
    sound_text = f"{sound_guess[0]:<18} {sound_guess[1]:.3f}" if sound_guess else f"{'-':<18} {'-':>5}"
    lang_text = f"{language_guess[0]:<6} {language_guess[1]:.3f}" if language_guess else f"{'-':<6} {'-':>5}"
    lang_note = ("accepted" if accepted else "abstain") if phone_runs_language else "phone skips"
    print(f"  {name:<28} {gate:<13} {sound_text}  -> mode {mode:<18} | {lang_text} {lang_note}")
    return sound_guess, mode, language_guess


def latency_line(model):
    times = model["times"]
    if not times:
        return f"{model['kind']}: no runs"
    warm = times[1:] or times
    return (f"{model['kind']}: {model['size_mb']:.1f} MB, load {model['load_ms']:.0f} ms, "
            f"{len(times)} windows, mean {statistics.mean(warm):.1f} ms/window (excl. first), "
            f"max {max(times):.1f} ms, first {times[0]:.1f} ms")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("pilot", type=Path, help="<ASSETS>/pilot (or <ASSETS>, containing pilot/)")
    parser.add_argument("--wav", type=Path, action="append", default=[],
                        help="16 kHz mono 16-bit WAV to cut into 4 s windows (repeatable). Never copied anywhere.")
    parser.add_argument("--max-windows", type=int, default=200, help="Per WAV file (default 200 = 13 min)")
    parser.add_argument("--threads", type=int, default=pc.PHONE_INTRA_OP_THREADS,
                        help="Intra-op threads (phone uses 2)")
    parser.add_argument("--allow-missing", action="store_true",
                        help="Do not fail when a model pair is absent (a December build needs both)")
    args = parser.parse_args()

    try:
        import numpy  # noqa: F401
        import onnxruntime as ort
    except ImportError as error:
        print(f"ERROR: needs numpy and onnxruntime: {error}. pip install -r ml/export/requirements-export.txt")
        return 2
    try:
        pilot = resolve_pilot_dir(args.pilot)
    except SystemExit:
        print(f"ERROR: {args.pilot} is not a directory")
        return 2
    for wav in args.wav:
        if not wav.is_file():
            print(f"ERROR: --wav {wav} does not exist")
            return 2

    print(f"Pilot assets: {pilot}")
    print(f"onnxruntime {ort.__version__} (phone: onnxruntime-android 1.22.0), python {platform.python_version()}, "
          f"{platform.system()} {platform.machine()}, intra-op threads {args.threads}")
    if not ort.__version__.startswith("1.22."):
        print("  note  desktop onnxruntime is not 1.22.x; op support and numerics may differ slightly from the phone")
    report = Report()
    models = {}
    with tempfile.TemporaryDirectory(prefix="echo-verify-") as workdir:
        for kind in KINDS:
            print(f"\n[{kind}]")
            opened = open_model(kind, pilot, args.threads, report, workdir)
            if opened == "missing":
                message = f"{kind}.onnx/{kind}.json not present (phone: model off, analysis says model 'none')"
                if args.allow_missing:
                    report.warn(message)
                else:
                    report.error(message + "; a December build requires both models (use --allow-missing to skip)")
                continue
            if opened is not None:
                models[kind] = opened
        sound, language = models.get("sound"), models.get("language")

        if models:
            print("\n[generated signals]  (synthetic voices are not speech: labels here are informative only)")
            print(f"  {'window':<28} {'phone gate':<13} {'sound label':<18} {'score':>5}  -> {'phone mode':<23} | "
                  "language score  phone")
            for name, samples in pc.test_signals():
                sound_guess, _, _ = run_window(name, samples, sound, language, report)
                if sound_guess and name.startswith(("tone", "white_noise")) and \
                        sound_guess[0] in ("single_voice", "overlapping_voices") and sound_guess[1] >= pc.ACCEPT_SCORE:
                    report.warn(f"sound model calls '{name}' {sound_guess[0]} with score {sound_guess[1]:.2f}")

            for wav in args.wav:
                windows, tail = pc.read_wav_windows(wav, args.max_windows)
                print(f"\n[{wav.name}] {len(windows)} full 4 s windows"
                      + (f"; {tail} tail samples ignored (the phone marks a partial window unusable)" if tail else ""))
                totals = {"sound": {}, "language": {}}
                for offset, samples in windows:
                    run_window(f"t={offset / pc.RATE:7.1f}s", samples, sound, language, report, totals)
                seconds = {key: round(value / pc.RATE, 1) for key, value in totals["sound"].items()}
                print(f"  sound-mode seconds: {seconds}")
                if language:
                    accepted = {key: round(value / pc.RATE, 1) for key, value in totals["language"].items()}
                    print(f"  accepted language seconds: {accepted}; phone lesson estimate: "
                          f"{pc.phone_language_estimate(totals['language'])}")

        print("\n[performance on this machine]  (relative signal only: measure the APK on the lowest-memory phone)")
        for model in models.values():
            print(f"  {latency_line(model)}")
        rss = peak_rss_mb()
        print(f"  peak RSS of this process: {rss:.0f} MB" if rss is not None else "  peak RSS: unavailable")

    print()
    for warning in report.warnings:
        print(f"WARNING: {warning}")
    if report.errors:
        print(f"CONTRACT MISMATCH: {len(report.errors)} problem(s). Do not ship these assets.")
        return 1
    print("CONTRACT OK" + ("" if len(models) == 2 else f" for {sorted(models)} only"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
