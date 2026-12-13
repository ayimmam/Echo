"""Optional INT8 step for the VoxLingua107 ECAPA language model, reusing ml/lid/quantize_onnx.py unchanged.

ml/lid/quantize_onnx.py was written for MMS (a transformer): it quantizes only MatMul/Gemm. ECAPA-TDNN is
almost entirely Conv1d, so with those op types nothing meaningful shrinks (~85 MB stays ~85 MB). This wrapper runs
the same tool, with the same parity gate (writes nothing and exits non-zero if INT8 changes the accepted label
or abstention on more than 2 % of windows), but lets you add Conv:

    python ml/export/quantize_language.py "$ASSETS" "$HOME/echo-int8" --windows PARITY_WAV_DIR \
        --report "$HOME/echo-int8-report.json"

Defaults: --ops Conv,MatMul,Gemm, --weight-type quint8, per-tensor. (onnxruntime's CPU ConvInteger kernel has
historically supported only uint8 weights and per-tensor zero points; int8/per-channel may fail to load. A
load failure is caught by the gate and nothing is written.) Dynamic ConvInteger can be SLOWER than float on some
phone CPUs: compare the EchoTiming log on the lowest-memory phone before choosing INT8.

Needs >= 100 four-second windows of 16 kHz mono 16-bit WAV (consented dev fixtures or approved research audio,
inside the research workspace). If you have no such audio, ship the float model.
On success, copy <OUT>/pilot/language.onnx and language.json over <ASSETS>/pilot/ and re-run
verify_pilot_models.py. If it fails or is slower on the phone, keep the float model.
"""
import argparse
from pathlib import Path
import sys

LID = Path(__file__).resolve().parents[1] / "lid"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("source", help="<ASSETS> directory containing pilot/language.onnx (float32)")
    parser.add_argument("output", help="New directory for the INT8 artifact (must not exist; outside the repo)")
    parser.add_argument("--ops", default="Conv,MatMul,Gemm", help="ONNX op types to quantize")
    parser.add_argument("--weight-type", choices=("quint8", "qint8"), default="quint8")
    parser.add_argument("--per-channel", action="store_true", help="Per-channel weights (may not load for Conv)")
    args, passthrough = parser.parse_known_args()

    if sys.version_info < (3, 11):
        raise SystemExit("ERROR: ml/lid/quantize_onnx.py needs Python >= 3.11 (hashlib.file_digest)")
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import pilot_common as pc
    pc.refuse_inside_repo(args.output, "output")
    sys.path.insert(0, str(LID))
    try:
        import quantize_onnx
        import onnxruntime.quantization as quantization
    except ImportError as error:
        raise SystemExit(f"ERROR: {error}. pip install -r ml/export/requirements-export.txt")

    ops = [op.strip() for op in args.ops.split(",") if op.strip()]
    weight_type = quantization.QuantType.QUInt8 if args.weight_type == "quint8" else quantization.QuantType.QInt8
    quantize_onnx.OPS = ops  # read by quantize_onnx.main() and recorded in its report
    original = quantization.quantize_dynamic

    def quantize_dynamic(*positional, **keywords):
        keywords["weight_type"] = weight_type
        keywords["per_channel"] = args.per_channel
        return original(*positional, **keywords)

    # quantize_onnx.main() does `from onnxruntime.quantization import quantize_dynamic` at call time.
    quantization.quantize_dynamic = quantize_dynamic
    print(f"Quantizing {ops} with {args.weight_type} weights, per_channel={args.per_channel}")
    sys.argv = [str(LID / "quantize_onnx.py"), args.source, args.output, *passthrough]
    try:
        return quantize_onnx.main()
    finally:
        quantization.quantize_dynamic = original


if __name__ == "__main__":
    sys.exit(main())
