"""Quantize an exported language model to INT8 and gate it on parity with the float model.

Input is an artifact directory produced by export_mms_onnx.py (pilot/language.onnx + pilot/language.json).
Output is a new artifact directory with the same contract. It is written only if the quantized model agrees
with the float model on the supplied windows; otherwise the script exits non-zero and writes nothing.

Parity windows are 16 kHz mono 16-bit WAV files, cut into four-second windows. Use development fixtures or
approved research audio inside the research workspace only; this script never copies audio into the output.
"""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import statistics
import sys
import tempfile
import time
import wave

WINDOW_SAMPLES = 64_000
RATE = 16_000
ACCEPT_SCORE = 0.75  # Must match LessonAnalysis.kt.
# Only transformer matrix multiplies are quantized. wav2vec2's convolutional feature encoder stays float:
# dynamic ConvInteger is slow on mobile CPUs and costs more accuracy than it saves.
OPS = ["MatMul", "Gemm"]


def sha256(path):
    with path.open("rb") as artifact:
        return hashlib.file_digest(artifact, "sha256").hexdigest()


def windows(directory, limit):
    import numpy as np

    found = []
    for path in sorted(directory.rglob("*.wav")):
        with wave.open(str(path), "rb") as audio:
            if (audio.getframerate(), audio.getnchannels(), audio.getsampwidth()) != (RATE, 1, 2):
                raise ValueError(f"{path.name}: expected 16 kHz mono 16-bit PCM")
            samples = np.frombuffer(audio.readframes(audio.getnframes()), dtype="<i2")
        for start in range(0, len(samples) - WINDOW_SAMPLES + 1, WINDOW_SAMPLES):
            found.append(samples[start:start + WINDOW_SAMPLES])
            if len(found) == limit:
                return found
    return found


def standardize(samples):
    """Same arithmetic as WindowModels.kt predict()."""
    import numpy as np

    values = samples.astype(np.float64)
    mean = values.mean()
    scale = np.sqrt(((values - mean) ** 2).mean() + 1e-7 * 32768.0 * 32768.0)
    return ((values - mean) / scale).astype(np.float32)[None, :]


def decision(logits):
    import numpy as np

    shifted = logits - logits.max()
    index = int(shifted.argmax())
    score = float(1 / np.exp(shifted).sum())
    return index, score


def session(path, threads):
    import onnxruntime as ort

    options = ort.SessionOptions()
    options.intra_op_num_threads = threads
    options.inter_op_num_threads = 1
    return ort.InferenceSession(str(path), options, providers=["CPUExecutionProvider"])


def compare(float_path, int8_path, samples, labels, threads):
    import numpy as np

    reference, candidate = session(float_path, threads), session(int8_path, threads)
    rows = []
    timings = {"float": [], "int8": []}
    for window in samples:
        values = standardize(window)
        outputs = {}
        for name, model in (("float", reference), ("int8", candidate)):
            start = time.perf_counter()
            logits = np.asarray(model.run(None, {"input_values": values})[0], dtype=np.float64)
            timings[name].append((time.perf_counter() - start) * 1000)
            if logits.shape != (1, len(labels)) or not np.isfinite(logits).all():
                raise ValueError(f"{name} model returned invalid logits {logits.shape}")
            outputs[name] = logits[0]
        top_f, score_f = decision(outputs["float"])
        top_q, score_q = decision(outputs["int8"])
        accepted_f = labels[top_f] if score_f >= ACCEPT_SCORE else None
        accepted_q = labels[top_q] if score_q >= ACCEPT_SCORE else None
        rows.append({
            "top_match": top_f == top_q, "accepted_match": accepted_f == accepted_q,
            "score_delta": abs(score_f - score_q),
            "logit_delta": float(np.abs(outputs["float"] - outputs["int8"]).max()),
        })
    n = len(rows)
    return {
        "windows": n,
        "top_label_agreement": sum(row["top_match"] for row in rows) / n,
        "accepted_label_agreement": sum(row["accepted_match"] for row in rows) / n,
        "mean_score_delta": statistics.mean(row["score_delta"] for row in rows),
        "max_logit_delta": max(row["logit_delta"] for row in rows),
        # Desktop CPU latency is only a relative signal; measure the APK on the target phone (EchoTiming log).
        "desktop_mean_ms": {name: statistics.mean(values) for name, values in timings.items()},
    }


def has_external_data(path):
    import onnx
    from onnx.external_data_helper import uses_external_data

    model = onnx.load(str(path), load_external_data=False)
    return any(uses_external_data(tensor) for tensor in model.graph.initializer)


def single_file(source, target):
    """Android copies one asset to disk and loads it, so the artifact must not reference external data."""
    import onnx

    model = onnx.load(str(source))  # Pulls in any external tensors.
    if model.ByteSize() >= 2 ** 31:
        raise SystemExit("Quantized model is still over 2 GB; a smaller or distilled model is needed for Android")
    for tensor in model.graph.initializer:
        tensor.ClearField("external_data")
        tensor.data_location = onnx.TensorProto.DEFAULT
    onnx.save(model, str(target))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("source", type=Path, help="Artifact directory containing pilot/language.onnx")
    parser.add_argument("output", type=Path, help="New artifact directory for the INT8 model (must not exist)")
    parser.add_argument("--windows", type=Path, required=True, help="Directory of 16 kHz mono WAV parity files")
    parser.add_argument("--max-windows", type=int, default=500)
    parser.add_argument("--min-windows", type=int, default=100)
    parser.add_argument("--min-agreement", type=float, default=0.98,
                        help="Minimum share of windows whose accepted label (or abstention) is unchanged")
    parser.add_argument("--threads", type=int, default=2, help="Match the Android session (2)")
    parser.add_argument("--report", type=Path,
                        help="Also write the parity report here (keep it out of the assets directory, which is packaged)")
    args = parser.parse_args()

    from onnxruntime.quantization import QuantType, quantize_dynamic
    from onnxruntime.quantization.shape_inference import quant_pre_process

    source_model = args.source / "pilot" / "language.onnx"
    manifest = json.loads((args.source / "pilot" / "language.json").read_text())
    if manifest.get("schema") != 1 or manifest.get("window_samples") != WINDOW_SAMPLES:
        raise SystemExit("Unsupported manifest")
    if sha256(source_model) != manifest["sha256"]:
        raise SystemExit("Source model does not match its manifest hash")
    if manifest.get("precision", "float32") != "float32":
        raise SystemExit("Source model is already quantized")
    if args.output.exists():
        raise SystemExit(f"{args.output} already exists")
    samples = windows(args.windows, args.max_windows)
    if len(samples) < args.min_windows:
        raise SystemExit(f"Only {len(samples)} parity windows; need at least {args.min_windows}")

    with tempfile.TemporaryDirectory() as work:
        work = Path(work)
        prepared = work / "prepared.onnx"
        quantized = work / "language.onnx"
        # A full-size MMS export (~1B parameters) is over protobuf's 2 GB limit, so torch writes its weights as
        # external data next to the .onnx file. Keep intermediates external, then fold the INT8 result into one file.
        large = source_model.stat().st_size >= 2 ** 30 or has_external_data(source_model)
        staged = work / "staged.onnx"
        # Shape inference + graph cleanup first, as onnxruntime recommends before quantizing.
        quant_pre_process(str(source_model), str(prepared), skip_symbolic_shape=True,
                          save_as_external_data=large, all_tensors_to_one_file=True)
        quantize_dynamic(str(prepared), str(staged), op_types_to_quantize=OPS,
                         per_channel=True, weight_type=QuantType.QInt8, use_external_data_format=large)
        single_file(staged, quantized)
        parity = compare(source_model, quantized, samples, manifest["labels"], args.threads)
        report = {
            "source_sha256": manifest["sha256"],
            # Include external weight files, which a full-size export keeps next to the .onnx stub.
            "source_bytes": sum(path.stat().st_size for path in source_model.parent.glob("language.onnx*")),
            "int8_bytes": quantized.stat().st_size,
            "quantized_ops": OPS,
            "min_agreement": args.min_agreement,
            **parity,
        }
        print(json.dumps(report, indent=2))
        if parity["accepted_label_agreement"] < args.min_agreement:
            print("FAIL: quantized model changes too many accepted labels; nothing written", file=sys.stderr)
            return 1

        pilot = args.output / "pilot"
        pilot.mkdir(parents=True)
        shutil.copyfile(quantized, pilot / "language.onnx")
    (pilot / "language.json").write_text(json.dumps({
        **manifest,
        "sha256": sha256(pilot / "language.onnx"),
        "precision": "int8-dynamic",
        "source_sha256": manifest["sha256"],
    }, indent=2) + "\n")
    if args.report:
        args.report.write_text(json.dumps(report, indent=2) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
