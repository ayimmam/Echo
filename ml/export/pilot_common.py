"""Shared constants and helpers for the pilot model export and verification scripts.

Standard library + numpy only, so verify_pilot_models.py can import it without torch.
Everything marked "phone" mirrors the Android code and must stay identical to it:

- edge/android/app/src/withPilotModels/java/org/ethioware/echo/pilot/WindowModels.kt  (manifest, standardisation, score)
- edge/android/app/src/main/java/org/ethioware/echo/pilot/LessonAnalysis.kt           (window gating, pooling)
"""
import hashlib
import json
import math
import os
from pathlib import Path
import re
import wave

EXPORT_TOOL_VERSION = "echo-ml-export 1.0.0 (2026-12-13)"

# ---- Phone contract (do not change without changing the Kotlin code) -------------------------------
RATE = 16_000                       # MicrophoneInput.kt CAPTURE_RATE
WINDOW_SAMPLES = 64_000             # LessonAnalysis.kt ANALYSIS_WINDOW_SAMPLES = CAPTURE_RATE * 4
SCHEMA = 1
ACCEPT_SCORE = 0.75                 # LessonAnalysis.kt: labels below 0.75 abstain
INPUT_NAME = "input_values"
SOUND_LABELS = ("single_voice", "overlapping_voices", "no_voice", "indeterminate")
# LessonAnalysis.kt pools *any* accepted language label: accepted `other` windows count against am/en
# (estimate is "uncertain" when am+en < 80 % of accepted samples), which is what we want.
LANGUAGE_LABELS = ("am", "en", "other")
SHA_RE = re.compile(r"[a-f0-9]{64}")
# onnxruntime-android 1.22.0 (app/build.gradle.kts). Keep exports at opset 17; refuse > 21.
MAX_OPSET = 21
MAX_IR_VERSION = 10
PHONE_INTRA_OP_THREADS = 2
PHONE_INTER_OP_THREADS = 1

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_CACHE = Path(os.environ.get("ECHO_EXPORT_CACHE", str(Path.home() / ".cache" / "echo-pilot-export")))


class ContractError(Exception):
    """The artifact does not satisfy the Android contract."""


# ---- Files ----------------------------------------------------------------------------------------
def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def refuse_inside_repo(path, what):
    """Model weights, caches and audio must never land inside the git checkout."""
    resolved = Path(path).expanduser().resolve()
    root = REPO_ROOT.resolve()
    if (root / ".git").exists() and (resolved == root or root in resolved.parents):
        raise SystemExit(f"ERROR: {what} ({resolved}) is inside the repository ({root}). "
                         "Use a directory outside the repo, e.g. ~/echo-pilot-assets/pilot.")
    return resolved


def write_json(path, data):
    path = Path(path)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def hf_snapshot_commit(path):
    """Commit hash from a huggingface_hub cache path (.../snapshots/<commit>/...), or 'unknown'."""
    parts = Path(path).parts
    if "snapshots" in parts:
        index = parts.index("snapshots")
        if index + 1 < len(parts):
            return parts[index + 1]
    return "unknown"


# ---- Phone arithmetic ------------------------------------------------------------------------------
def phone_standardize(samples):
    """Exact copy of WindowModels.kt predict():

        mean = sum(samples) / n                      (double)
        variance = sum((v - mean)^2) / n             (double)
        scale = sqrt(variance + 1e-7 * 32768^2)
        normalized[i] = ((samples[i] - mean) / scale).toFloat()

    `samples` are int16 PCM values (not divided by 32768). Returns float32 [1, n].
    """
    import numpy as np

    values = np.asarray(samples, dtype=np.int16).astype(np.float64)
    mean = values.sum() / values.size
    variance = ((values - mean) * (values - mean)).sum() / values.size
    scale = math.sqrt(variance + 1e-7 * 32768.0 * 32768.0)
    return ((values - mean) / scale).astype(np.float32)[None, :]


def phone_decision(logits):
    """WindowModels.kt: index = first argmax; score = 1 / sum(exp(l - max)) in double."""
    import numpy as np

    values = np.asarray(logits, dtype=np.float32).reshape(-1).astype(np.float64)
    index = int(np.argmax(values))  # numpy returns the first maximum, like Kotlin maxBy
    score = float(1.0 / np.exp(values - values[index]).sum())
    return index, score


def phone_window_flags(samples):
    """LessonAnalysis.kt consume(): quiet (>= 95 % of |s| <= 64), clipped (|s| >= 32760), acceptable."""
    import numpy as np

    amplitude = np.abs(np.asarray(samples, dtype=np.int16).astype(np.int32))
    fill = amplitude.size
    clipped = int((amplitude >= 32_760).sum())
    low = int((amplitude <= 64).sum())
    quiet = low * 100 >= fill * 95
    acceptable = fill == WINDOW_SAMPLES and clipped * 100 < fill and not quiet
    return {"quiet": quiet, "clipped_samples": clipped, "acceptable": acceptable}


def phone_language_estimate(language_samples):
    """LessonAnalysis.kt run(): lesson-level estimate from accepted samples per language label."""
    am = language_samples.get("am", 0)
    en = language_samples.get("en", 0)
    accepted = sum(language_samples.values())
    minimum = WINDOW_SAMPLES
    if am + en < minimum or am + en < accepted * 0.8:
        return "uncertain"
    if am >= minimum and en >= minimum and min(am, en) >= (am + en) * 0.2:
        return "both"
    return "am" if am >= en else "en"


# ---- Audio -----------------------------------------------------------------------------------------
def read_wav_windows(path, limit=None):
    """16 kHz mono 16-bit PCM WAV -> list of (offset_samples, int16[64000]) full windows, plus tail length."""
    import numpy as np

    with wave.open(str(path), "rb") as audio:
        shape = (audio.getframerate(), audio.getnchannels(), audio.getsampwidth())
        if shape != (RATE, 1, 2):
            raise SystemExit(
                f"ERROR: {path}: expected 16 kHz mono 16-bit PCM, got rate={shape[0]} channels={shape[1]} "
                f"bytes/sample={shape[2]}. Convert with:\n  ffmpeg -i IN -ac 1 -ar 16000 -sample_fmt s16 OUT.wav")
        samples = np.frombuffer(audio.readframes(audio.getnframes()), dtype="<i2")
    found = []
    for start in range(0, len(samples) - WINDOW_SAMPLES + 1, WINDOW_SAMPLES):
        found.append((start, samples[start:start + WINDOW_SAMPLES].copy()))
        if limit is not None and len(found) >= limit:
            break
    tail = len(samples) % WINDOW_SAMPLES if limit is None or len(found) < limit else 0
    return found, tail


def _speech_like(seed, f0, formant_scale, syllable_rate, length=WINDOW_SAMPLES):
    """Deterministic voiced, syllabic, formant-filtered pulse train. Not speech: a smoke signal only."""
    import numpy as np

    rng = np.random.default_rng(seed)
    vowels = [(730, 1090, 2440), (270, 2290, 3010), (300, 870, 2240), (530, 1840, 2480), (570, 840, 2410)]
    bandwidths = (90.0, 110.0, 160.0)
    out = np.zeros(length)
    syllable = int(RATE / syllable_rate)
    position = int(rng.integers(0, syllable // 3))
    while position < length:
        duration = int(syllable * rng.uniform(0.55, 0.85))
        end = min(position + duration, length)
        n = end - position
        if n > 400:
            t = np.arange(n) / RATE
            pitch = f0 * (1 + 0.08 * np.sin(2 * np.pi * rng.uniform(2, 5) * t) + rng.uniform(-0.1, 0.1))
            phase = np.cumsum(pitch / RATE)
            pulses = np.diff(np.floor(phase), prepend=0.0)  # one impulse per glottal period
            pulses += 0.02 * rng.standard_normal(n)
            spectrum = np.fft.rfft(pulses)
            freqs = np.fft.rfftfreq(n, 1 / RATE)
            formants = np.array(vowels[int(rng.integers(0, len(vowels)))]) * formant_scale
            envelope = sum(1.0 / (1.0 + ((freqs - f) / (b / 2)) ** 2) for f, b in zip(formants, bandwidths))
            envelope = envelope / (1.0 + freqs / 600.0)
            segment = np.fft.irfft(spectrum * envelope, n)
            segment *= np.hanning(n)
            out[position:end] += segment
        position = end + int(syllable * rng.uniform(0.1, 0.5))
    return out / (np.abs(out).max() + 1e-12)


def _to_int16(signal, peak_dbfs=-12.0):
    import numpy as np

    peak = np.abs(signal).max()
    if peak > 0:
        signal = signal / peak * (10 ** (peak_dbfs / 20))
    return np.clip(np.round(signal * 32767), -32768, 32767).astype(np.int16)


def test_signals():
    """Generated 4 s int16 windows. Labels on these are informative only (synthetic voices are not speech)."""
    import numpy as np

    rng = np.random.default_rng(20261214)
    t = np.arange(WINDOW_SAMPLES) / RATE
    voice_a = _speech_like(1, 120.0, 1.0, 4.0)
    voice_b = _speech_like(2, 240.0, 1.18, 5.3)
    babble = sum(_speech_like(10 + k, float(rng.uniform(100, 300)), float(rng.uniform(0.9, 1.3)),
                              float(rng.uniform(3.5, 6.0))) for k in range(8))
    return [
        ("silence", np.zeros(WINDOW_SAMPLES, dtype=np.int16)),
        ("tone_440Hz_peak_-12dBFS", _to_int16(np.sin(2 * np.pi * 440 * t))),
        ("white_noise_peak_-20dBFS", _to_int16(rng.standard_normal(WINDOW_SAMPLES), -20.0)),
        ("synthetic_voice_A", _to_int16(voice_a)),
        ("synthetic_voice_B", _to_int16(voice_b)),
        ("synthetic_A_plus_B", _to_int16(voice_a + voice_b)),
        ("synthetic_babble_8", _to_int16(babble)),
    ]


# ---- Minimal ONNX header reader (no `onnx` package needed) ----------------------------------------
def _varint(data, pos):
    result = shift = 0
    while True:
        byte = data[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return result, pos
        shift += 7


def _fields(data):
    pos = 0
    while pos < len(data):
        key, pos = _varint(data, pos)
        number, wire = key >> 3, key & 7
        if wire == 0:
            value, pos = _varint(data, pos)
        elif wire == 2:
            size, pos = _varint(data, pos)
            value = data[pos:pos + size]
            pos += size
        elif wire == 1:
            value, pos = data[pos:pos + 8], pos + 8
        elif wire == 5:
            value, pos = data[pos:pos + 4], pos + 4
        else:
            raise ValueError(f"unsupported protobuf wire type {wire}")
        yield number, value


def onnx_header(path):
    """Returns (ir_version, {domain: opset}) read from the ModelProto top-level fields."""
    data = memoryview(Path(path).read_bytes())
    ir_version, opsets = None, {}
    for number, value in _fields(data):
        if number == 1:
            ir_version = value
        elif number == 8:
            domain, version = "", None
            for sub_number, sub_value in _fields(value):
                if sub_number == 1:
                    domain = bytes(sub_value).decode("utf-8")
                elif sub_number == 2:
                    version = sub_value
            opsets[domain or "ai.onnx"] = version
    return ir_version, opsets
