"""Export pyannote/segmentation-3.0 as the Echo sound-mode model (<ASSETS>/pilot/sound.onnx + sound.json).

    python ml/export/export_sound_pyannote.py --out "$ASSETS/pilot"                          # ungated ONNX mirror
    python ml/export/export_sound_pyannote.py --out "$ASSETS/pilot" --source hf-checkpoint   # gated original

Model: pyannote/segmentation-3.0 (MIT). SincNet + BiLSTM; per ~17 ms frame a 7-class powerset over three
*local* speakers: [non-speech, s1, s2, s3, s1+s2, s1+s3, s2+s3]. Trained on 10 s chunks; here it runs on 4 s.

Exported graph (one file, opset of the backbone, default 17):

    input_values [1, 64000] float32 (phone-standardised)
      -> Reshape [1, 1, 64000]
      -> pyannote segmentation backbone            -> frame scores [1, F, 7]  (F = 234 for 4 s)
      -> SoundHead (below)                         -> logits [1, 4] in SOUND_LABELS order

SoundHead (decision constants in THRESHOLDS, written to the manifest, all DRAFT):
  p = softmax(frame scores)                          (works for log-softmax or raw logits)
  per frame: P(no speech) = p0; P(one speaker) = p1+p2+p3; P(overlap) = p4+p5+p6
  per frame (soft 0.5 decision): is_speech = sigmoid((P(one)+P(overlap) - 0.5) / 0.05),
                                  is_overlap = sigmoid((P(overlap) - 0.5) / 0.05)
  window: speech = mean(is_speech); overlap = mean(is_overlap); confidence = mean over frames of max state prob
  memberships in [0, 1] (soft steps, sigmoid((x - threshold) / softness)):
      single      = step(speech >= single_min_speech) * step(overlap <= single_max_overlap) * step(conf)
      overlapping = step(overlap >= overlap_min) * step(conf)
      no_voice    = step(speech <= no_voice_max_speech) * step(conf)
  logits = gain * [single, overlapping, no_voice, indeterminate_level]
With gain 6 and indeterminate_level 0.5 the phone's softmax score reaches 0.75 only when one membership is
>= ~0.7, i.e. the window is clearly on one side of the thresholds; ambiguous windows come out as
`indeterminate` (or below 0.75, which the phone also records as indeterminate).

Only fractions over the 4 s window leave the graph: no speaker identities, embeddings or timelines.

Construction: the backbone is an ONNX graph in both modes (the mirror file as published, or a torch.onnx export
of the gated PyTorch checkpoint). The reshape and the head are separate tiny graphs (head exported from torch
at the backbone's opset) joined with onnx.compose.merge_models. This leaves the backbone's nodes untouched,
avoids re-exporting an LSTM we cannot test here, and the merged result is checked numerically against
"backbone in onnxruntime + head in torch" before anything is written.
"""
import argparse
import math
from pathlib import Path
import shutil
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import pilot_common as pc  # noqa: E402

MIRROR_REPO = "onnx-community/pyannote-segmentation-3.0"
MIRROR_FILE = "onnx/model.onnx"
CHECKPOINT_REPO = "pyannote/segmentation-3.0"
CHECKPOINT_FILE = "pytorch_model.bin"
POWERSET = ("non-speech", "s1", "s2", "s3", "s1+s2", "s1+s3", "s2+s3")
# Rows: powerset class; columns: (no speech, one speaker, overlap).
POWERSET_TO_STATE = [[1, 0, 0], [0, 1, 0], [0, 1, 0], [0, 1, 0], [0, 0, 1], [0, 0, 1], [0, 0, 1]]

THRESHOLDS = {
    "status": "DRAFT: set by reasoning on synthetic frame patterns; not validated on classroom audio",
    "frame_threshold": 0.5,
    "frame_softness": 0.05,
    "no_voice_max_speech_fraction": 0.10,
    "single_min_speech_fraction": 0.50,
    "single_max_overlap_fraction": 0.05,
    "overlap_min_fraction": 0.20,
    "min_mean_frame_confidence": 0.60,
    "softness_speech_fraction": 0.04,
    "softness_overlap_fraction": 0.015,
    "softness_confidence": 0.05,
    "gain": 6.0,
    "indeterminate_level": 0.5,
    "phone_accept_score": pc.ACCEPT_SCORE,
    "notes": ("Fractions are fractions of the ~234 frames in the 4 s window after a soft 0.5 frame decision. Overlap = two local "
              "speakers at once per pyannote's powerset; crowd noise/choral speech may land in any class. "
              "phone_accept_score is fixed in LessonAnalysis.kt and is not read from this file."),
}

MIT_TEXT = """MIT License

Copyright (c) 2019- CNRS

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
"""


def fail(message):
    raise SystemExit(f"ERROR: {message}")


def build_head(torch, thresholds):
    t = dict(thresholds)

    class SoundHead(torch.nn.Module):
        def __init__(self):
            super().__init__()
            self.register_buffer("to_state", torch.tensor(POWERSET_TO_STATE, dtype=torch.float32))

        def forward(self, frame_scores):  # [1, F, 7]
            p = torch.softmax(frame_scores, dim=-1)
            q = torch.matmul(p, self.to_state)                       # [1, F, 3] (none, one, overlap)
            # Soft per-frame decisions ("frame is speech/overlap if its probability > 0.5"), so diffuse
            # low probabilities on every frame do not add up to a large window fraction.
            speech_frames = torch.sigmoid((q[:, :, 1] + q[:, :, 2] - t["frame_threshold"]) / t["frame_softness"])
            overlap_frames = torch.sigmoid((q[:, :, 2] - t["frame_threshold"]) / t["frame_softness"])
            speech = speech_frames.mean(dim=1, keepdim=True)          # [1, 1]
            overlap = overlap_frames.mean(dim=1, keepdim=True)        # [1, 1]
            confidence = torch.amax(q, dim=-1).mean(dim=1, keepdim=True)  # [1, 1]
            clear = torch.sigmoid((confidence - t["min_mean_frame_confidence"]) / t["softness_confidence"])
            single = (torch.sigmoid((speech - t["single_min_speech_fraction"]) / t["softness_speech_fraction"])
                      * torch.sigmoid((t["single_max_overlap_fraction"] - overlap) / t["softness_overlap_fraction"])
                      * clear)
            overlapping = torch.sigmoid((overlap - t["overlap_min_fraction"]) / t["softness_overlap_fraction"]) * clear
            no_voice = torch.sigmoid((t["no_voice_max_speech_fraction"] - speech) / t["softness_speech_fraction"]) * clear
            indeterminate = torch.ones_like(single) * t["indeterminate_level"]
            return t["gain"] * torch.cat([single, overlapping, no_voice, indeterminate], dim=1)

    return SoundHead().eval()


def synthetic_frames(torch, none, one, overlap, confidence, frames=234):
    """Frame log-probs whose dominant state follows the given shares, with the given per-frame confidence."""
    counts = [round(none * frames), round(one * frames)]
    counts.append(frames - sum(counts))
    states = [0] * counts[0] + [1] * counts[1] + [2] * counts[2]
    target = {0: 0, 1: 1, 2: 4}  # state -> representative powerset class
    rows = []
    for state in states:
        row = [1e-6] * 7
        for other in (0, 1, 2):
            row[target[other]] = confidence if other == state else (1 - confidence) / 2
        rows.append(row)
    return torch.tensor(rows, dtype=torch.float32).clamp_min(1e-6).log()[None]


def calibration_table(torch, head):
    """Shows how the DRAFT thresholds behave and fails if the design is self-inconsistent."""
    cases = [  # name, (none, one, overlap) dominant-frame shares, confidence, expected accepted label or None
        ("teacher talking, clear", (0.10, 0.88, 0.02), 0.95, "single_voice"),
        ("talk with pauses", (0.30, 0.68, 0.02), 0.90, "single_voice"),
        ("sparse speech", (0.65, 0.35, 0.00), 0.90, None),
        ("silence / room tone", (0.97, 0.03, 0.00), 0.95, "no_voice"),
        ("heavy overlap", (0.05, 0.55, 0.40), 0.80, "overlapping_voices"),
        ("some overlap", (0.10, 0.80, 0.10), 0.85, None),
        ("unsure frames", (0.30, 0.60, 0.10), 0.50, None),
    ]
    print("\nDRAFT threshold behaviour on synthetic frame patterns (gain=%.1f, indeterminate=%.2f):"
          % (THRESHOLDS["gain"], THRESHOLDS["indeterminate_level"]))
    print(f"  {'case':<26} {'speech':>6} {'overlap':>7} {'conf':>5}  {'top label':<18} {'score':>5}  phone")
    problems = []
    for name, (none, one, overlap), confidence, expected in cases:
        frames = synthetic_frames(torch, none, one, overlap, confidence)
        with torch.no_grad():
            logits = head(frames)[0].double()
            probs = torch.softmax(frames, -1)[0]
        state = probs @ torch.tensor(POWERSET_TO_STATE, dtype=probs.dtype)
        cut, soft = THRESHOLDS["frame_threshold"], THRESHOLDS["frame_softness"]
        speech = float(torch.sigmoid((state[:, 1:].sum(-1) - cut) / soft).mean())
        ov = float(torch.sigmoid((state[:, 2] - cut) / soft).mean())
        conf = float(state.max(-1).values.mean())
        index = int(logits.argmax())
        score = float(1 / torch.exp(logits - logits[index]).sum())
        label = pc.SOUND_LABELS[index]
        accepted = label if score >= pc.ACCEPT_SCORE else None
        phone = label if accepted else "indeterminate (abstain)"
        print(f"  {name:<26} {speech:6.2f} {ov:7.2f} {conf:5.2f}  {label:<18} {score:5.2f}  {phone}")
        if expected and accepted != expected:
            problems.append(f"{name}: expected accepted {expected}, got {label} {score:.2f}")
        if not expected and accepted not in (None, "indeterminate"):
            problems.append(f"{name}: ambiguous case accepted as {accepted} ({score:.2f})")
    if problems:
        fail("threshold design is inconsistent:\n  " + "\n  ".join(problems))


def fetch_backbone(args, work):
    """Returns (path to backbone .onnx, source description dict, torch reference model or None)."""
    from huggingface_hub import hf_hub_download
    from huggingface_hub.utils import GatedRepoError, RepositoryNotFoundError

    cache = str(args.cache / "huggingface")
    if args.source == "onnx-mirror":
        try:
            path = hf_hub_download(args.mirror_repo, args.mirror_file, revision=args.revision, cache_dir=cache)
        except RepositoryNotFoundError:
            fail(f"{args.mirror_repo} not found. Check the repo id, or use --source hf-checkpoint.")
        source = {"kind": "onnx-mirror", "repo": args.mirror_repo, "file": args.mirror_file,
                  "revision": pc.hf_snapshot_commit(path), "original": CHECKPOINT_REPO,
                  "note": "Community ONNX conversion of the original weights (torch.onnx.export)."}
        return Path(path), source, None

    token = args.hf_token or None
    try:
        path = hf_hub_download(args.checkpoint_repo, CHECKPOINT_FILE, revision=args.revision, cache_dir=cache,
                               token=token)
    except GatedRepoError:
        fail(f"{args.checkpoint_repo} is gated. Open https://huggingface.co/{args.checkpoint_repo}, accept the "
             "conditions with your account, then run `hf auth login` (or pass --hf-token / set HF_TOKEN).")
    except RepositoryNotFoundError:
        fail(f"{args.checkpoint_repo} not reachable: log in (`hf auth login`) after accepting its conditions.")
    try:
        import torch
        from pyannote.audio import Model
    except ImportError as error:
        fail(f"--source hf-checkpoint needs pyannote.audio ({error}). "
             "pip install -r ml/export/requirements-export-checkpoint.txt (separate venv recommended).")
    # Trusted file from the official repo. torch >= 2.6 defaults torch.load(weights_only=True), which refuses
    # the pyannote/Lightning metadata in this checkpoint, so load it with weights_only=False.
    original_load = torch.load

    def trusted_load(*a, **k):
        k["weights_only"] = False
        return original_load(*a, **k)

    torch.load = trusted_load
    try:
        model = Model.from_pretrained(path)
    finally:
        torch.load = original_load
    if model is None:
        fail("pyannote.audio could not load the checkpoint")
    model = model.eval()
    backbone = work / "backbone.onnx"
    dummy = torch.zeros(1, 1, pc.WINDOW_SAMPLES)
    kwargs = dict(opset_version=args.opset, input_names=["input_values"], output_names=["logits"],
                  do_constant_folding=True)
    with torch.no_grad():
        try:
            torch.onnx.export(model, (dummy,), str(backbone), dynamo=False, **kwargs)
        except TypeError:  # torch < 2.5 has no `dynamo` argument
            torch.onnx.export(model, (dummy,), str(backbone), **kwargs)
    source = {"kind": "hf-checkpoint", "repo": args.checkpoint_repo, "file": CHECKPOINT_FILE,
              "revision": pc.hf_snapshot_commit(path), "note": "Exported locally with torch.onnx.export."}
    return backbone, source, model


def inspect_backbone(onnx, ort, path, reference_model):
    import numpy as np

    model = onnx.load(str(path))
    initializers = {init.name for init in model.graph.initializer}
    inputs = [value.name for value in model.graph.input if value.name not in initializers]
    if len(inputs) != 1:
        fail(f"backbone must have one input, has {inputs}")
    if not model.graph.output:
        fail("backbone has no outputs")
    output = model.graph.output[0].name
    ops = [node.op_type for node in model.graph.node]
    early = ops[:12]
    has_norm = "InstanceNormalization" in early
    print(f"Backbone: input '{inputs[0]}', first output '{output}', {len(ops)} nodes, opsets "
          f"{[(o.domain or 'ai.onnx', o.version) for o in model.opset_import]}, IR {model.ir_version}")
    print(f"Front-end: first ops {early[:6]}; waveform InstanceNormalization present: {has_norm}")
    if not has_norm:
        print("WARNING: no InstanceNormalization near the input. pyannote's SincNet starts with "
              "InstanceNorm1d(1, affine=True); if it is missing, input scale matters (phone input has variance 1).")
    session = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    signals = pc.test_signals()
    frames = None
    for name, samples in signals:
        values = pc.phone_standardize(samples)[:, None, :]
        result = session.run(None, {inputs[0]: values})[0]
        if result.ndim != 3 or result.shape[0] != 1 or result.shape[2] != 7:
            fail(f"backbone output for {name} has shape {result.shape}; expected [1, frames, 7] powerset scores")
        if not np.isfinite(result).all():
            fail(f"backbone output for {name} is not finite")
        frames = result.shape[1]
        if reference_model is not None:
            import torch
            with torch.no_grad():
                expected = reference_model(torch.from_numpy(values)).numpy()
            delta = float(np.abs(expected - result).max())
            if delta > 1e-3:
                fail(f"backbone ONNX differs from PyTorch on {name}: max |delta| = {delta:.2e}")
    print(f"Backbone runs on 4 s: {frames} frames ({4000 / frames:.1f} ms per frame)"
          + ("; matches PyTorch within 1e-3" if reference_model is not None else ""))
    if frames < 50:
        fail(f"only {frames} frames for 4 s; unexpected for segmentation-3.0")
    return model, inputs[0], output


def compose(onnx, torch, backbone, backbone_input, backbone_output, head, work):
    from onnx import TensorProto, compose as onnx_compose, helper, version_converter

    opset = next((o.version for o in backbone.opset_import if o.domain in ("", "ai.onnx")), None)
    if opset is None:
        fail("backbone has no ai.onnx opset import")
    if opset > 20 or opset < 11:
        print(f"Converting backbone from opset {opset} to 17")
        backbone = version_converter.convert_version(backbone, 17)
        opset = 17
    if opset > pc.MAX_OPSET:
        fail(f"opset {opset} > {pc.MAX_OPSET}")
    head_path = work / "head.onnx"
    dummy = torch.zeros(1, 234, 7)
    kwargs = dict(opset_version=opset, input_names=["frame_scores"], output_names=["logits"],
                  dynamic_axes={"frame_scores": {1: "frames"}}, do_constant_folding=True)
    with torch.no_grad():
        try:
            torch.onnx.export(head, (dummy,), str(head_path), dynamo=False, **kwargs)
        except TypeError:
            torch.onnx.export(head, (dummy,), str(head_path), **kwargs)
    head_model = onnx.load(str(head_path))
    domains = {o.domain or "": o.version for o in head_model.opset_import}
    if domains.get("", opset) != opset:
        fail(f"head exported at opset {domains} but backbone is {opset}")

    # Assemble by hand instead of onnx.compose.merge_models: add_prefix does not rename edges that the
    # backbone's If-subgraphs read from the outer scope, which breaks the graph. The backbone keeps its own
    # names; only its graph input is rewired, and every head name gets a "head/" prefix (no subgraphs there).
    def rename_refs(graph, old, new):
        for node in graph.node:
            for index, name in enumerate(node.input):
                if name == old:
                    node.input[index] = new
            for attribute in node.attribute:
                if attribute.HasField("g"):
                    rename_refs(attribute.g, old, new)
                for sub in attribute.graphs:
                    rename_refs(sub, old, new)

    seg = onnx.ModelProto()
    seg.CopyFrom(backbone)
    rename_refs(seg.graph, backbone_input, "echo/waveform")
    # The backbone's own output may be called "logits" too: give it an internal name before wiring the head.
    frame_scores = "echo/frame_scores"
    for node in seg.graph.node:
        for index, name in enumerate(node.output):
            if name == backbone_output:
                node.output[index] = frame_scores
    rename_refs(seg.graph, backbone_output, frame_scores)
    for info in seg.graph.value_info:
        if info.name == backbone_output:
            info.name = frame_scores
    head_p = onnx_compose.add_prefix(head_model, "head/")
    if any(attribute.HasField("g") or len(attribute.graphs) for node in head_p.graph.node for attribute in node.attribute):
        fail("head graph unexpectedly contains subgraphs")
    rename_refs(head_p.graph, "head/frame_scores", frame_scores)

    taken = {n for node in seg.graph.node for n in list(node.input) + list(node.output)}
    taken |= {i.name for i in seg.graph.initializer}
    clash = taken & ({n for node in head_p.graph.node for n in node.output} | {i.name for i in head_p.graph.initializer})
    if clash:
        fail(f"name clash between backbone and head: {sorted(clash)[:5]}")

    shape = helper.make_tensor("echo/pre_shape", TensorProto.INT64, [3], [1, 1, pc.WINDOW_SAMPLES])
    nodes = [helper.make_node("Reshape", [pc.INPUT_NAME, "echo/pre_shape"], ["echo/waveform"], name="echo/pre_reshape")]
    nodes += list(seg.graph.node) + list(head_p.graph.node)
    nodes.append(helper.make_node("Identity", ["head/logits"], ["logits"], name="echo/output"))
    initializers = [shape] + list(seg.graph.initializer) + list(head_p.graph.initializer)
    graph = helper.make_graph(
        nodes, "echo_sound_pyannote_seg30",
        [helper.make_tensor_value_info(pc.INPUT_NAME, TensorProto.FLOAT, [1, pc.WINDOW_SAMPLES])],
        [helper.make_tensor_value_info("logits", TensorProto.FLOAT, [1, 4])],
        initializer=initializers)
    graph.value_info.extend(seg.graph.value_info)
    graph.value_info.extend(head_p.graph.value_info)
    ir_version = max(backbone.ir_version, head_model.ir_version, 7)
    if ir_version > pc.MAX_IR_VERSION:
        fail(f"IR version {ir_version} > {pc.MAX_IR_VERSION}")
    opsets = {}
    for model in (seg, head_p):
        for entry in model.opset_import:
            domain = "" if entry.domain == "ai.onnx" else entry.domain
            opsets[domain] = max(opsets.get(domain, 0), entry.version)
    merged = helper.make_model(graph, opset_imports=[helper.make_opsetid(d, v) for d, v in opsets.items()])
    merged.ir_version = ir_version
    merged.producer_name = "echo-ml-export"
    merged.producer_version = pc.EXPORT_TOOL_VERSION
    merged.doc_string = ("pyannote/segmentation-3.0 (MIT) + Echo sound-mode head. input_values [1,64000] "
                         "standardised -> logits [1,4] " + ",".join(pc.SOUND_LABELS))
    onnx.checker.check_model(merged)
    return merged


def compare(ort, torch, merged_path, backbone_path, backbone_input, head):
    import numpy as np

    options = ort.SessionOptions()
    options.intra_op_num_threads = pc.PHONE_INTRA_OP_THREADS
    options.inter_op_num_threads = pc.PHONE_INTER_OP_THREADS
    merged = ort.InferenceSession(str(merged_path), options, providers=["CPUExecutionProvider"])
    inputs = merged.get_inputs()
    if [i.name for i in inputs] != [pc.INPUT_NAME] or list(inputs[0].shape) != [1, pc.WINDOW_SAMPLES]:
        fail(f"merged input is {[(i.name, i.shape) for i in inputs]}")
    backbone = ort.InferenceSession(str(backbone_path), providers=["CPUExecutionProvider"])
    print("\nGenerated signals through the exported sound.onnx (synthetic voices are not speech):")
    worst = 0.0
    for name, samples in pc.test_signals():
        values = pc.phone_standardize(samples)
        logits = merged.run(None, {pc.INPUT_NAME: values})[0]
        if logits.shape != (1, 4) or logits.dtype != np.float32 or not np.isfinite(logits).all():
            fail(f"merged output for {name}: {logits.dtype} {logits.shape}")
        frames = backbone.run(None, {backbone_input: values[:, None, :]})[0]
        with torch.no_grad():
            expected = head(torch.from_numpy(frames)).numpy()
        worst = max(worst, float(np.abs(expected - logits).max()))
        index, score = pc.phone_decision(logits[0])
        flags = pc.phone_window_flags(samples)
        print(f"  {name:<26} {pc.SOUND_LABELS[index]:<18} {score:.3f}"
              f"{'   (phone skips: quiet input)' if flags['quiet'] else ''}")
    if worst > 1e-3:
        fail(f"merged graph differs from backbone+head reference by {worst:.2e}")
    print(f"Merged graph matches backbone (onnxruntime) + head (torch): max |delta logits| = {worst:.1e}")


def write_licences(out, source):
    licences = out / "licences"
    licences.mkdir(exist_ok=True)
    path = licences / "pyannote-segmentation-3.0.LICENSE.txt"
    path.write_text(
        "Component: pyannote/segmentation-3.0 speaker segmentation model (used for Echo sound mode)\n"
        f"Obtained from: https://huggingface.co/{source['repo']} ({source['file']}, revision {source['revision']})\n"
        "Original: https://huggingface.co/pyannote/segmentation-3.0 (model card licence: MIT)\n"
        "Modifications: converted to ONNX; wrapped with an Echo head that reduces frame outputs to 4 window "
        "scores.\n"
        "Citation: A. Plaquet and H. Bredin, \"Powerset multi-class cross entropy loss for neural speaker "
        "diarization\", Proc. INTERSPEECH 2023. H. Bredin, \"pyannote.audio 2.1 speaker diarization pipeline: "
        "principle, benchmark, and recipe\", Proc. INTERSPEECH 2023.\n"
        "Copyright line: taken from the pyannote.audio source headers (the model card gives no copyright line).\n"
        "\n" + MIT_TEXT, encoding="utf-8")
    return [str(path.relative_to(out))]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", type=Path, required=True, help="<ASSETS>/pilot (outside the repo)")
    parser.add_argument("--source", choices=("onnx-mirror", "hf-checkpoint"), default="onnx-mirror")
    parser.add_argument("--mirror-repo", default=MIRROR_REPO)
    parser.add_argument("--mirror-file", default=MIRROR_FILE,
                        help="Use the float file; quantized variants are not parity-checked here")
    parser.add_argument("--checkpoint-repo", default=CHECKPOINT_REPO)
    parser.add_argument("--revision", default="main", help="HF branch/tag/commit; the manifest records the commit")
    parser.add_argument("--hf-token", default=None, help="Only for --source hf-checkpoint; else uses HF login/HF_TOKEN")
    parser.add_argument("--cache", type=Path, default=pc.DEFAULT_CACHE, help="Download cache (outside the repo)")
    parser.add_argument("--opset", type=int, default=17, help="Opset for the checkpoint export (<= 20)")
    parser.add_argument("--force", action="store_true", help="Overwrite an existing sound.onnx/sound.json")
    args = parser.parse_args()

    out = pc.refuse_inside_repo(args.out, "--out")
    args.cache = pc.refuse_inside_repo(args.cache, "--cache")
    if out.name != "pilot":
        print(f"NOTE: --out is {out}; the app reads <ASSETS>/pilot/, so this should normally end in /pilot")
    if not args.force and ((out / "sound.onnx").exists() or (out / "sound.json").exists()):
        fail(f"{out}/sound.onnx or sound.json exists; pass --force to replace")
    try:
        import numpy  # noqa: F401
        import onnx
        import onnxruntime as ort
        import torch
        import huggingface_hub  # noqa: F401
    except ImportError as error:
        fail(f"missing package ({error}). pip install -r ml/export/requirements-export.txt")
    out.mkdir(parents=True, exist_ok=True)
    args.cache.mkdir(parents=True, exist_ok=True)

    head = build_head(torch, THRESHOLDS)
    calibration_table(torch, head)
    with tempfile.TemporaryDirectory(prefix="echo-sound-", dir=str(args.cache)) as work:
        work = Path(work)
        backbone_path, source, reference = fetch_backbone(args, work)
        backbone, backbone_input, backbone_output = inspect_backbone(onnx, ort, backbone_path, reference)
        merged = compose(onnx, torch, backbone, backbone_input, backbone_output, head, work)
        merged_path = work / "sound.onnx"
        onnx.save(merged, str(merged_path))
        compare(ort, torch, merged_path, backbone_path, backbone_input, head)
        ir_version, opsets = pc.onnx_header(merged_path)
        if opsets.get("ai.onnx", 99) > pc.MAX_OPSET or ir_version > pc.MAX_IR_VERSION:
            fail(f"result has IR {ir_version}, opsets {opsets}")
        target = out / "sound.onnx"
        shutil.copyfile(merged_path, out / "sound.onnx.tmp")
        (out / "sound.onnx.tmp").replace(target)
    digest = pc.sha256_file(target)
    licence_files = write_licences(out, source)
    manifest = {
        "schema": pc.SCHEMA,
        "window_samples": pc.WINDOW_SAMPLES,
        "sha256": digest,
        "labels": list(pc.SOUND_LABELS),
        "purpose": "pilot-unvalidated",
        "source": {**source, "model": "pyannote/segmentation-3.0", "powerset_classes": list(POWERSET)},
        "licence": "MIT",
        "licence_files": licence_files,
        "export_tool_version": pc.EXPORT_TOOL_VERSION,
        "export_environment": {"torch": torch.__version__, "onnx": onnx.__version__,
                               "onnxruntime": ort.__version__, "opset": opsets.get("ai.onnx"), "ir": ir_version},
        "precision": "float32",
        "input": {"name": pc.INPUT_NAME, "shape": [1, pc.WINDOW_SAMPLES], "rate": pc.RATE,
                  "preprocessing": "phone per-window standardisation (WindowModels.kt); model starts with "
                                   "InstanceNorm1d so input scale does not matter"},
        "thresholds": THRESHOLDS,
    }
    pc.write_json(out / "sound.json", manifest)
    print(f"\nWrote {target} ({target.stat().st_size / 1e6:.1f} MB, sha256 {digest})")
    print(f"Wrote {out / 'sound.json'} and {', '.join(licence_files)}")
    print("Next: python ml/export/verify_pilot_models.py", out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
