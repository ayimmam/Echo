"""Export speechbrain/lang-id-voxlingua107-ecapa as the Echo language model (<ASSETS>/pilot/language.onnx + .json).

    python ml/export/export_language_voxlingua.py --out "$ASSETS/pilot"
    python ml/export/export_language_voxlingua.py --out "$ASSETS/pilot" --check-wav dev-fixture.wav  # extra parity

Model: SpeechBrain ECAPA-TDNN spoken-language ID trained on VoxLingua107 (Apache-2.0; 107 languages incl. `am`
Amharic and `en` English). One ONNX graph, raw waveform in:

    input_values [1, 64000] float32 (phone-standardised)
      -> STFT as a fixed conv1d (n_fft 400, Hamming 400, hop 160, centre zero-pad 200; = SpeechBrain STFT defaults)
      -> |X|^2 -> SpeechBrain's own Filterbank module (60 mel, 0-8000 Hz, 10*log10, amin 1e-10, top_db 80)
      -> sentence mean normalisation (InputNormalization norm_type=sentence, std_norm=False)
      -> ECAPA-TDNN embedding (256) -> classifier -> 107 log-probabilities
      -> logits [1, 3] = [log p(am), log p(en), logsumexp(log p(other 105 languages))]

torch.stft export is avoided: the STFT is a conv1d with a fixed windowed-DFT kernel, checked numerically against
SpeechBrain's compute_STFT/Fbank and the full classify_batch() before anything is written.

The phone standardises each window to variance 1. The features are log-mel energies followed by per-window mean
subtraction, so a constant gain cancels (log(a^2 P) = log P + 2 log a); only the amin/top_db floors differ.
"""
import argparse
import math
from pathlib import Path
import shutil
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import pilot_common as pc  # noqa: E402

REPO = "speechbrain/lang-id-voxlingua107-ecapa"
FILES = ["hyperparams.yaml", "embedding_model.ckpt", "classifier.ckpt", "label_encoder.txt", "README.md"]
APACHE_URL = "https://www.apache.org/licenses/LICENSE-2.0.txt"
TARGETS = ("am", "en")

FEATURE_TOL_DB = 0.05       # max |delta| between our features and SpeechBrain Fbank (dB)
LOGPROB_TOL = 2e-3          # max |delta| between our torch graph and classify_batch (log-prob)
ONNX_TOL = 2e-3             # max |delta| between ONNX and torch (reduced logits)


def fail(message):
    raise SystemExit(f"ERROR: {message}")


def load_classifier(args):
    from huggingface_hub import snapshot_download

    local = snapshot_download(REPO, revision=args.revision, cache_dir=str(args.cache / "huggingface"),
                              allow_patterns=FILES)
    local = Path(local)
    missing = [name for name in FILES[:4] if not (local / name).exists()]
    if missing:
        fail(f"download incomplete, missing {missing} in {local}")
    try:
        from speechbrain.inference.classifiers import EncoderClassifier
    except ImportError:
        try:
            from speechbrain.pretrained import EncoderClassifier  # speechbrain < 1.0
        except ImportError as error:
            fail(f"speechbrain is not installed ({error}). pip install -r ml/export/requirements-export.txt")
    savedir = args.cache / "speechbrain" / pc.hf_snapshot_commit(local)
    # Load from the local snapshot (no SpeechBrain-side downloading); the yaml's pretrained_path points at HF.
    classifier = EncoderClassifier.from_hparams(source=str(local), savedir=str(savedir),
                                                run_opts={"device": "cpu"},
                                                overrides={"pretrained_path": str(local)})
    if classifier is None:
        fail("SpeechBrain returned no model")
    classifier.mods.eval()
    return classifier, local


def label_codes(classifier):
    encoder = classifier.hparams.label_encoder
    ind2lab = getattr(encoder, "ind2lab", None)
    if not ind2lab:
        fail("label encoder has no ind2lab mapping")
    names = [ind2lab[index] for index in range(len(ind2lab))]
    codes = [str(name).split(":")[0].strip() for name in names]
    if len(set(codes)) != len(codes):
        fail(f"language codes are not unique: {codes}")
    for code in TARGETS:
        if code not in codes:
            fail(f"label '{code}' not in the model's labels {codes}")
    return names, codes


def check_feature_config(fbank):
    stft = fbank.compute_STFT
    found = {
        "sample_rate": getattr(stft, "sample_rate", None), "n_fft": getattr(stft, "n_fft", None),
        "win_length": getattr(stft, "win_length", None), "hop_length": getattr(stft, "hop_length", None),
        "center": getattr(stft, "center", None), "pad_mode": getattr(stft, "pad_mode", None),
        "normalized_stft": getattr(stft, "normalized_stft", None), "onesided": getattr(stft, "onesided", None),
    }
    expected = {"sample_rate": pc.RATE, "n_fft": 400, "win_length": 400, "hop_length": 160, "center": True,
                "pad_mode": "constant", "normalized_stft": False, "onesided": True}
    wrong = {key: (found[key], value) for key, value in expected.items() if found[key] != value}
    if wrong:
        fail(f"SpeechBrain STFT settings differ from what the conv STFT implements (found, expected): {wrong}")
    if getattr(fbank, "deltas", False) or getattr(fbank, "context", False):
        fail("Fbank uses deltas/context; this export does not implement them")
    filterbank = fbank.compute_fbanks
    print(f"Features: STFT {found}; Filterbank n_mels={getattr(filterbank, 'n_mels', '?')} "
          f"f_min={getattr(filterbank, 'f_min', '?')} f_max={getattr(filterbank, 'f_max', '?')} "
          f"log_mel={getattr(filterbank, 'log_mel', '?')} top_db={getattr(filterbank, 'top_db', '?')} "
          f"amin={getattr(filterbank, 'amin', '?')}")
    return stft


def build_graph(torch, classifier, codes):
    from speechbrain.processing.features import spectral_magnitude

    fbank = classifier.mods.compute_features
    stft = check_feature_config(fbank)
    norm = classifier.mods.mean_var_norm
    if getattr(norm, "norm_type", "sentence") != "sentence" or getattr(norm, "std_norm", False):
        fail(f"mean_var_norm is {getattr(norm, 'norm_type', '?')}/std_norm={getattr(norm, 'std_norm', '?')}; "
             "this export implements sentence mean normalisation only")
    window = getattr(stft, "window", None)
    if window is None or window.numel() != stft.win_length:
        window = torch.hamming_window(stft.win_length)
    n_fft, hop = stft.n_fft, stft.hop_length
    window = window.double()
    if stft.win_length < n_fft:  # torch.stft centres a shorter window inside n_fft
        left = (n_fft - stft.win_length) // 2
        window = torch.nn.functional.pad(window, (left, n_fft - stft.win_length - left))
    n = torch.arange(n_fft, dtype=torch.float64)
    k = torch.arange(n_fft // 2 + 1, dtype=torch.float64)
    angle = 2 * math.pi * k[:, None] * n[None, :] / n_fft
    kernel = torch.cat([window * torch.cos(angle), -window * torch.sin(angle)])[:, None, :].float()
    others = [index for index, code in enumerate(codes) if code not in TARGETS]
    am, en = codes.index("am"), codes.index("en")

    class LanguageGraph(torch.nn.Module):
        def __init__(self):
            super().__init__()
            self.register_buffer("dft", kernel)
            self.register_buffer("other_index", torch.tensor(others, dtype=torch.long))
            self.bins = n_fft // 2 + 1
            self.compute_fbanks = fbank.compute_fbanks
            self.embedding_model = classifier.mods.embedding_model
            self.classifier = classifier.mods.classifier

        def stft(self, wav):  # [B, N] -> [B, T, F, 2], same layout as SpeechBrain STFT
            padded = torch.nn.functional.pad(wav[:, None, :], (n_fft // 2, n_fft // 2))
            spec = torch.nn.functional.conv1d(padded, self.dft, stride=hop)       # [B, 2F, T]
            return torch.stack([spec[:, :self.bins], spec[:, self.bins:]], dim=-1).transpose(1, 2)

        def features(self, wav):
            return self.compute_fbanks(spectral_magnitude(self.stft(wav)))

        def log_probs(self, wav):
            feats = self.features(wav)
            feats = feats - feats.mean(dim=1, keepdim=True)
            embedding = self.embedding_model(feats)
            return self.classifier(embedding).reshape(wav.shape[0], -1)              # [B, 107] log-softmax

        def forward(self, input_values):
            logp = self.log_probs(input_values)
            rest = logp.index_select(1, self.other_index)
            peak = torch.amax(rest, dim=1, keepdim=True)
            other = peak + torch.log(torch.exp(rest - peak).sum(dim=1, keepdim=True))  # stable, always finite
            logits = torch.cat([logp[:, am:am + 1], logp[:, en:en + 1], other], dim=1)
            return torch.clamp(logits, min=-1.0e4)

    return LanguageGraph().eval()


def parity_windows(args):
    windows = [(name, samples) for name, samples in pc.test_signals()]
    for wav in args.check_wav:
        found, _ = pc.read_wav_windows(wav, args.check_windows)
        windows += [(f"{wav.name}@{offset / pc.RATE:.0f}s", samples) for offset, samples in found]
    return windows


def check_torch(torch, graph, classifier, windows):
    fbank = classifier.mods.compute_features
    worst_stft = worst_feat = worst_logp = 0.0
    disagreements = []
    with torch.no_grad():
        for name, samples in windows:
            wav = torch.from_numpy(pc.phone_standardize(samples))
            ref_stft = fbank.compute_STFT(wav)
            ours_stft = graph.stft(wav)
            if ref_stft.shape != ours_stft.shape:
                fail(f"STFT shape {tuple(ours_stft.shape)} != SpeechBrain {tuple(ref_stft.shape)}")
            scale = float(ref_stft.abs().max()) or 1.0
            worst_stft = max(worst_stft, float((ref_stft - ours_stft).abs().max()) / scale)
            worst_feat = max(worst_feat, float((fbank(wav) - graph.features(wav)).abs().max()))
            reference = classifier.classify_batch(wav)[0].reshape(1, -1)
            ours = graph.log_probs(wav)
            worst_logp = max(worst_logp, float((reference - ours).abs().max()))
            top = torch.topk(reference[0], 2).values
            if int(reference.argmax()) != int(ours.argmax()) and float(top[0] - top[1]) > 0.05:
                disagreements.append(name)
    print(f"Parity vs SpeechBrain on {len(windows)} windows: STFT rel {worst_stft:.1e}, features {worst_feat:.1e} dB, "
          f"log-probs {worst_logp:.1e}")
    if worst_stft > 1e-4:
        fail(f"conv STFT differs from SpeechBrain STFT (relative {worst_stft:.2e})")
    if worst_feat > FEATURE_TOL_DB:
        fail(f"features differ from SpeechBrain Fbank by {worst_feat:.3f} dB (> {FEATURE_TOL_DB})")
    if worst_logp > LOGPROB_TOL or disagreements:
        fail(f"graph differs from classify_batch: max {worst_logp:.2e}; top-1 disagreements {disagreements}")


def export(torch, graph, path, opset):
    dummy = torch.from_numpy(pc.phone_standardize(pc.test_signals()[3][1]))
    kwargs = dict(opset_version=opset, input_names=[pc.INPUT_NAME], output_names=["logits"],
                  do_constant_folding=True)
    with torch.no_grad():
        try:
            torch.onnx.export(graph, (dummy,), str(path), dynamo=False, **kwargs)
        except TypeError:  # torch < 2.5
            torch.onnx.export(graph, (dummy,), str(path), **kwargs)


def check_onnx(onnx, ort, torch, graph, path, windows, args):
    import numpy as np

    model = onnx.load(str(path))
    onnx.checker.check_model(model)
    from onnx.external_data_helper import uses_external_data
    if any(uses_external_data(tensor) for tensor in model.graph.initializer):
        fail("export wrote external data; Android needs one self-contained file")
    ops = sorted({node.op_type for node in model.graph.node})
    if "STFT" in ops or "DFT" in ops:
        fail(f"unexpected spectral op in graph: {ops}")
    print(f"ONNX ops: {ops}")
    options = ort.SessionOptions()
    options.intra_op_num_threads = pc.PHONE_INTRA_OP_THREADS
    options.inter_op_num_threads = pc.PHONE_INTER_OP_THREADS
    session = ort.InferenceSession(str(path), options, providers=["CPUExecutionProvider"])
    inputs = session.get_inputs()
    if [i.name for i in inputs] != [pc.INPUT_NAME] or list(inputs[0].shape) != [1, pc.WINDOW_SAMPLES]:
        fail(f"ONNX input is {[(i.name, i.shape) for i in inputs]}")
    worst = 0.0
    changed = []
    print("\nWindows through language.onnx (generated signals are not speech; labels informative only):")
    for name, samples in windows:
        values = pc.phone_standardize(samples)
        logits = session.run(None, {pc.INPUT_NAME: values})[0]
        if logits.shape != (1, 3) or logits.dtype != np.float32 or not np.isfinite(logits).all():
            fail(f"ONNX output for {name}: {logits.dtype} {logits.shape} {logits}")
        with torch.no_grad():
            expected = graph(torch.from_numpy(values)).numpy()
        worst = max(worst, float(np.abs(expected - logits).max()))
        index, score = pc.phone_decision(logits[0])
        ref_index, ref_score = pc.phone_decision(expected[0])
        accepted = index if score >= pc.ACCEPT_SCORE else None
        if accepted != (ref_index if ref_score >= pc.ACCEPT_SCORE else None) and abs(ref_score - pc.ACCEPT_SCORE) > 0.01:
            changed.append(name)
        print(f"  {name:<28} {pc.LANGUAGE_LABELS[index]:<6} {score:.3f} {'accepted' if accepted is not None else 'abstain'}")
    if worst > ONNX_TOL or changed:
        fail(f"ONNX differs from torch: max {worst:.2e}; accepted-label changes {changed}")
    print(f"ONNX matches torch graph: max |delta logits| = {worst:.1e}")
    if args.check_wav:
        scale_check(torch, graph, windows)


def scale_check(torch, graph, windows):
    """Informational: decision on phone-standardised input vs SpeechBrain-style [-1, 1] input."""
    import numpy as np

    real = [(name, samples) for name, samples in windows if "@" in name]
    same = 0
    with torch.no_grad():
        for _, samples in real:
            standard = graph(torch.from_numpy(pc.phone_standardize(samples))).numpy()[0]
            raw = graph(torch.from_numpy((samples.astype(np.float32) / 32768.0)[None, :])).numpy()[0]
            same += int(np.argmax(standard) == np.argmax(raw))
    if real:
        print(f"Scale check: top label identical for standardised vs raw [-1,1] input on {same}/{len(real)} WAV windows")


def apache_text():
    """Apache-2.0 text from the installed speechbrain distribution, else apache.org."""
    try:
        from importlib import metadata
        dist = metadata.distribution("speechbrain")
        for file in dist.files or []:
            if file.name.upper().startswith(("LICENSE", "LICENCE")):
                text = Path(dist.locate_file(file)).read_text(encoding="utf-8", errors="replace")
                if "Apache License" in text and "Version 2.0" in text:
                    return text, f"speechbrain {dist.version} distribution ({file})"
    except Exception:  # noqa: BLE001 - fall through to download
        pass
    import urllib.request
    try:
        with urllib.request.urlopen(APACHE_URL, timeout=30) as response:
            text = response.read().decode("utf-8")
        if "Apache License" in text:
            return text, APACHE_URL
    except Exception as error:  # noqa: BLE001
        print(f"WARNING: could not download {APACHE_URL}: {error}")
    return None, None


def write_licences(out, revision):
    licences = out / "licences"
    licences.mkdir(exist_ok=True)
    written = []
    text, origin = apache_text()
    if text:
        (licences / "Apache-2.0.txt").write_text(text, encoding="utf-8")
        written.append("licences/Apache-2.0.txt")
    else:
        print(f"WARNING: save {APACHE_URL} as {licences / 'Apache-2.0.txt'} by hand before building the APK")
    notice = licences / "speechbrain-lang-id-voxlingua107-ecapa.NOTICE.txt"
    notice.write_text(
        "Component: speechbrain/lang-id-voxlingua107-ecapa spoken-language identification model "
        "(used for Echo language estimates)\n"
        f"Obtained from: https://huggingface.co/{REPO} (revision {revision})\n"
        "Licence: Apache License, Version 2.0 (model card); full text in Apache-2.0.txt"
        + (f" (copied from {origin})" if origin else "") + "\n"
        "Modifications: converted to ONNX with the feature extraction inside the graph (STFT as a convolution); "
        "the 107 outputs are reduced to am, en and other (log-sum-exp of the remaining languages).\n"
        "Model: M. Ravanelli et al., \"SpeechBrain: A General-Purpose Speech Toolkit\", arXiv:2106.04624, 2021.\n"
        "Training data: J. Valk and T. Alumae, \"VoxLingua107: a Dataset for Spoken Language Recognition\", "
        "IEEE SLT 2021 (dataset licence CC BY 4.0).\n", encoding="utf-8")
    written.append(str(notice.relative_to(out)))
    return written


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", type=Path, required=True, help="<ASSETS>/pilot (outside the repo)")
    parser.add_argument("--revision", default="main", help="HF branch/tag/commit; the manifest records the commit")
    parser.add_argument("--cache", type=Path, default=pc.DEFAULT_CACHE, help="Download cache (outside the repo)")
    parser.add_argument("--opset", type=int, default=17)
    parser.add_argument("--check-wav", type=Path, action="append", default=[],
                        help="Optional 16 kHz mono WAV for extra parity windows (read only, never copied)")
    parser.add_argument("--check-windows", type=int, default=30, help="Windows per --check-wav file")
    parser.add_argument("--force", action="store_true", help="Overwrite an existing language.onnx/language.json")
    args = parser.parse_args()

    out = pc.refuse_inside_repo(args.out, "--out")
    args.cache = pc.refuse_inside_repo(args.cache, "--cache")
    if not 13 <= args.opset <= min(20, pc.MAX_OPSET):
        fail("--opset must be 13..20 (phone runtime onnxruntime 1.22.0; 17 recommended)")
    if out.name != "pilot":
        print(f"NOTE: --out is {out}; the app reads <ASSETS>/pilot/, so this should normally end in /pilot")
    if not args.force and ((out / "language.onnx").exists() or (out / "language.json").exists()):
        fail(f"{out}/language.onnx or language.json exists; pass --force to replace")
    for wav in args.check_wav:
        if not wav.is_file():
            fail(f"--check-wav {wav} not found")
    try:
        import numpy  # noqa: F401
        import onnx
        import onnxruntime as ort
        import torch
        import speechbrain
        import huggingface_hub  # noqa: F401
    except ImportError as error:
        fail(f"missing package ({error}). pip install -r ml/export/requirements-export.txt")
    out.mkdir(parents=True, exist_ok=True)
    args.cache.mkdir(parents=True, exist_ok=True)

    classifier, local = load_classifier(args)
    revision = pc.hf_snapshot_commit(local)
    names, codes = label_codes(classifier)
    print(f"Loaded {REPO} @ {revision}: {len(codes)} languages; am = '{names[codes.index('am')]}', "
          f"en = '{names[codes.index('en')]}'")
    graph = build_graph(torch, classifier, codes)
    windows = parity_windows(args)
    check_torch(torch, graph, classifier, windows)

    with tempfile.TemporaryDirectory(prefix="echo-language-", dir=str(args.cache)) as work:
        path = Path(work) / "language.onnx"
        export(torch, graph, path, args.opset)
        check_onnx(onnx, ort, torch, graph, path, windows, args)
        ir_version, opsets = pc.onnx_header(path)
        if opsets.get("ai.onnx", 99) > pc.MAX_OPSET or ir_version > pc.MAX_IR_VERSION:
            fail(f"result has IR {ir_version}, opsets {opsets}")
        target = out / "language.onnx"
        shutil.copyfile(path, out / "language.onnx.tmp")
        (out / "language.onnx.tmp").replace(target)
    digest = pc.sha256_file(target)
    licence_files = write_licences(out, revision)
    manifest = {
        "schema": pc.SCHEMA,
        "window_samples": pc.WINDOW_SAMPLES,
        "sha256": digest,
        "labels": list(pc.LANGUAGE_LABELS),
        "purpose": "pilot-unvalidated",
        "source": {"kind": "hf-checkpoint", "repo": REPO, "revision": revision,
                   "files": FILES[:4], "model_languages": len(codes),
                   "other": "log-sum-exp of the %d non-target languages" % (len(codes) - 2)},
        "licence": "Apache-2.0",
        "licence_files": licence_files,
        "export_tool_version": pc.EXPORT_TOOL_VERSION,
        "export_environment": {"torch": torch.__version__, "speechbrain": speechbrain.__version__,
                               "onnx": onnx.__version__, "onnxruntime": ort.__version__,
                               "opset": opsets.get("ai.onnx"), "ir": ir_version},
        "precision": "float32",
        "input": {"name": pc.INPUT_NAME, "shape": [1, pc.WINDOW_SAMPLES], "rate": pc.RATE,
                  "preprocessing": "phone per-window standardisation; Fbank(60 mel) + sentence mean norm in graph"},
        "thresholds": {
            "status": "DRAFT: no model-side thresholds; accuracy on Hawassa classroom Amharic/English unmeasured",
            "phone_accept_score": pc.ACCEPT_SCORE,
            "notes": "Logits are normalised log-probabilities, so the phone's softmax score is P(label). "
                     "phone_accept_score and lesson pooling (mixed needs >= 20 % share per language) are fixed in "
                     "LessonAnalysis.kt and are not read from this file.",
        },
    }
    pc.write_json(out / "language.json", manifest)
    print(f"\nWrote {target} ({target.stat().st_size / 1e6:.1f} MB, sha256 {digest})")
    print(f"Wrote {out / 'language.json'} and {', '.join(licence_files)}")
    print("Next: python ml/export/verify_pilot_models.py", out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
