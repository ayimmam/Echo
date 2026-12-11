"""Loudness-only sound baseline, scored against the phone sound model on the same windows.

DART-style comparator for the experiment in docs/CLASSROOM_AUDIO_FEEDBACK_GUIDE.md section 4. It uses
loudness alone: no spectra, no speech content. Run it inside the approved research workspace.

  features  decode each lesson once and summarize loudness for every listed window
  crossval  teacher-held-out predictions for a development estimate (plus a most-frequent-class row)
  fit       train on development windows and save the model as JSON
  predict   apply a saved model to windows; freeze it before scoring held-out data

Prediction files are JSON lines with lesson, offset_samples, samples, usable, system and sound_prediction.
Pass them to december_pilot.py --compare, and optionally through sound_smoothing.py first.
"""
import argparse
from array import array
from collections import Counter, defaultdict
import json
import math
from operator import mul
from pathlib import Path
import subprocess
import sys

RATE = 16_000
WINDOW_SAMPLES = RATE * 4
SOUND = ("single_voice", "overlapping_voices", "no_voice", "indeterminate")
FEATURES_VERSION = "loudness-baseline-v1"
# Frame energy uses 25 ms frames with a 10 ms hop, assembled from 5 ms blocks so each sample is squared once.
BLOCK = RATE // 200
FRAME_BLOCKS, HOP_BLOCKS = 5, 2
# DART-style context: half-second levels within 15 seconds either side of the window centre.
HALF_SECOND_BLOCKS = 100
CONTEXT_LEVELS = 30
FLOOR_DBFS = -100.0
FULL_SCALE_POWER = 32768.0 ** 2
FEATURE_NAMES = ("window_mean_db", "window_sd_db", "window_mean_z", "window_sd_rel", "context_mean_z", "context_sd_rel")


def dbfs(power):
    return max(FLOOR_DBFS, 10 * math.log10(power / FULL_SCALE_POWER)) if power > 0 else FLOOR_DBFS


def moments(values):
    if not values:
        return 0.0, 0.0
    centre = sum(values) / len(values)
    return centre, math.sqrt(max(0.0, sum(v * v for v in values) / len(values) - centre * centre))


def read_jsonl(path):
    return [json.loads(line) for line in Path(path).read_text().splitlines() if line.strip()]


def write_jsonl(rows, stream):
    for row in rows:
        stream.write(json.dumps(row, allow_nan=False) + "\n")


def window_samples(row):
    """Accept phone windows (samples) or aligned windows (seconds)."""
    if "samples" in row:
        return int(row["samples"])
    return round(float(row["seconds"]) * RATE)


def decode(path):
    """16 kHz mono PCM16, the phone's analysis contract. Offsets must index this decoded timeline."""
    raw = subprocess.run([
        "ffmpeg", "-nostdin", "-v", "error", "-i", str(path), "-map", "0:a:0",
        "-ac", "1", "-ar", str(RATE), "-c:a", "pcm_s16le", "-f", "s16le", "pipe:1",
    ], check=True, stdout=subprocess.PIPE).stdout
    pcm = array("h")
    pcm.frombytes(raw[: len(raw) // 2 * 2])
    if sys.byteorder != "little":
        pcm.byteswap()
    return pcm


class LessonAudio:
    """Per-block energies for one decoded lesson; windows are summarized without re-reading samples."""

    def __init__(self, pcm):
        self.pcm = pcm
        self.blocks = []
        for start in range(0, len(pcm), BLOCK):
            block = pcm[start:start + BLOCK]
            self.blocks.append((sum(map(mul, block, block)), len(block)))
        self.levels = [self._level(i, i + HALF_SECOND_BLOCKS) for i in range(0, len(self.blocks), HALF_SECOND_BLOCKS)]
        self.level_mean, self.level_sd = moments(self.levels)

    def _level(self, first, stop):
        chunk = self.blocks[first:stop]
        count = sum(n for _, n in chunk)
        return dbfs(sum(e for e, _ in chunk) / count) if count else FLOOR_DBFS

    def features(self, offset, samples):
        if offset < 0 or samples <= 0 or offset + samples > len(self.pcm):
            raise ValueError(f"Window {offset}+{samples} lies outside the decoded audio ({len(self.pcm)} samples)")
        segment = self.pcm[offset:offset + samples]
        clipped = sum(1 for value in segment if abs(value) >= 32_760)
        low = sum(1 for value in segment if abs(value) <= 64)
        # The phone's quality gate (LessonAnalysis.consume): a full window, <1% clipped, <95% near zero.
        usable = samples == WINDOW_SAMPLES and clipped * 100 < samples and low * 100 < samples * 95
        if offset % BLOCK == 0 and samples % BLOCK == 0:
            first, stop = offset // BLOCK, (offset + samples) // BLOCK
            frames = [self._level(i, i + FRAME_BLOCKS) for i in range(first, max(first + 1, stop - FRAME_BLOCKS + 1), HOP_BLOCKS)]
        else:
            frame, hop = BLOCK * FRAME_BLOCKS, BLOCK * HOP_BLOCKS
            frames = []
            for start in range(0, max(1, samples - frame + 1), hop):
                piece = segment[start:start + frame]
                frames.append(dbfs(sum(map(mul, piece, piece)) / len(piece)))
        mean_db, sd_db = moments(frames)
        centre = (offset + samples / 2) / (RATE / 2)
        first = max(0, int(centre) - CONTEXT_LEVELS // 2)
        context_mean, context_sd = moments(self.levels[first:first + CONTEXT_LEVELS])
        scale = self.level_sd if self.level_sd > 1e-10 else None
        values = [
            mean_db, sd_db,
            (mean_db - self.level_mean) / scale if scale else 0.0,
            sd_db / scale if scale else 0.0,
            (context_mean - self.level_mean) / scale if scale else 0.0,
            context_sd / scale if scale else 0.0,
        ]
        return {"usable": usable, "features": [round(v, 6) for v in values]}


def extract(windows, audio_map):
    by_lesson = defaultdict(list)
    for row in windows:
        by_lesson[row["lesson"]].append((int(row["offset_samples"]), window_samples(row)))
    missing = sorted(set(by_lesson) - set(audio_map))
    if missing:
        raise ValueError(f"No audio listed for lessons: {', '.join(map(str, missing))}")
    output = []
    for lesson in sorted(by_lesson):
        audio = LessonAudio(decode(audio_map[lesson]))
        for offset, samples in sorted(set(by_lesson[lesson])):
            output.append({"lesson": lesson, "offset_samples": offset, "samples": samples,
                           "features_version": FEATURES_VERSION, **audio.features(offset, samples)})
    return output


class LoudnessClassifier:
    """Class-weighted multinomial logistic regression on standardized loudness features."""

    def __init__(self, labels, centre, scale, weights):
        self.labels, self.centre, self.scale, self.weights = list(labels), centre, scale, weights

    @classmethod
    def fit(cls, vectors, labels, steps=300, rate=0.5, l2=1e-3):
        classes = sorted(set(labels), key=SOUND.index)
        if len(classes) < 2:
            raise ValueError("Training needs at least two reference sound labels")
        width = len(vectors[0])
        centre = [sum(v[j] for v in vectors) / len(vectors) for j in range(width)]
        scale = [math.sqrt(sum((v[j] - centre[j]) ** 2 for v in vectors) / len(vectors)) or 1.0 for j in range(width)]
        inputs = [[1.0] + [(v[j] - centre[j]) / scale[j] for j in range(width)] for v in vectors]
        counts = Counter(labels)
        sample_weight = [len(labels) / (len(classes) * counts[label]) for label in labels]
        targets = [classes.index(label) for label in labels]
        weights = [[0.0] * (width + 1) for _ in classes]
        total = sum(sample_weight)
        for _ in range(steps):
            gradient = [[0.0] * (width + 1) for _ in classes]
            for x, target, w in zip(inputs, targets, sample_weight):
                probabilities = softmax([sum(a * b for a, b in zip(row, x)) for row in weights])
                for k, p in enumerate(probabilities):
                    error = w * (p - (k == target))
                    for j, value in enumerate(x):
                        gradient[k][j] += error * value
            for k in range(len(classes)):
                for j in range(width + 1):
                    penalty = l2 * weights[k][j] if j else 0.0
                    weights[k][j] -= rate * (gradient[k][j] / total + penalty)
        return cls(classes, centre, scale, weights)

    def probabilities(self, vector):
        x = [1.0] + [(v - c) / s for v, c, s in zip(vector, self.centre, self.scale)]
        return softmax([sum(a * b for a, b in zip(row, x)) for row in self.weights])

    def predict(self, vector, threshold):
        probabilities = self.probabilities(vector)
        best = max(range(len(probabilities)), key=probabilities.__getitem__)
        # Same operating rule as the phone: a score of exactly the threshold is accepted.
        return (self.labels[best] if probabilities[best] >= threshold else "indeterminate"), probabilities[best]

    def to_json(self):
        return {"features_version": FEATURES_VERSION, "feature_names": FEATURE_NAMES, "labels": self.labels,
                "centre": self.centre, "scale": self.scale, "weights": self.weights}

    @classmethod
    def from_json(cls, data):
        if data.get("features_version") != FEATURES_VERSION:
            raise ValueError("Model was trained on a different feature version")
        return cls(data["labels"], data["centre"], data["scale"], data["weights"])


def softmax(logits):
    top = max(logits)
    exp = [math.exp(v - top) for v in logits]
    total = sum(exp)
    return [v / total for v in exp]


def index_features(rows):
    table = {}
    for row in rows:
        if row.get("features_version") != FEATURES_VERSION:
            raise ValueError("Features were computed with a different version")
        key = (row["lesson"], int(row["offset_samples"]))
        if key in table:
            raise ValueError(f"Duplicate feature window {key}")
        table[key] = row
    return table


def training_rows(aligned, features):
    """Eligible windows with a reference label and usable audio, one per (lesson, offset)."""
    seen, rows = set(), []
    for row in aligned:
        key = (row["lesson"], int(row["offset_samples"]))
        if not row["eligible"] or key in seen:
            continue
        seen.add(key)
        feature = features.get(key)
        if feature is None:
            raise ValueError(f"No features for aligned window {key}")
        if feature["usable"]:
            rows.append((row, feature))
    return rows


def prediction(feature, system, label, score=None):
    return {"lesson": feature["lesson"], "offset_samples": feature["offset_samples"], "samples": feature["samples"],
            "usable": feature["usable"], "system": system, "sound_prediction": label, "score": score}


def predict_all(model, features, system, threshold):
    output = []
    for feature in features:
        if feature["usable"]:
            label, score = model.predict(feature["features"], threshold)
            output.append(prediction(feature, system, label, round(score, 6)))
        else:
            output.append(prediction(feature, system, "indeterminate"))
    return output


def crossval(aligned, features, threshold):
    """Leave one teacher out, so no teacher's own windows inform the prediction for them."""
    rows = training_rows(aligned, features)
    teachers = sorted({row["teacher"] for row, _ in rows})
    if len(teachers) < 2:
        raise ValueError("Teacher-held-out validation needs at least two teachers")
    output = []
    for teacher in teachers:
        train = [(row, feature) for row, feature in rows if row["teacher"] != teacher]
        held = [feature for row, feature in rows if row["teacher"] == teacher]
        held_keys = {(f["lesson"], f["offset_samples"]) for f in held}
        model = LoudnessClassifier.fit([f["features"] for _, f in train], [r["sound_ref"] for r, _ in train])
        majority = Counter(r["sound_ref"] for r, _ in train).most_common(1)[0][0]
        output += predict_all(model, held, "loudness_baseline", threshold)
        output += [prediction(f, "most_frequent_class", majority) for f in held]
        # Unusable eligible windows still need a row so every system covers identical windows.
        for row in aligned:
            key = (row["lesson"], int(row["offset_samples"]))
            if row["teacher"] == teacher and row["eligible"] and key not in held_keys:
                held_keys.add(key)
                feature = features[key]
                output += [prediction(feature, name, "indeterminate") for name in ("loudness_baseline", "most_frequent_class")]
    return output


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    extract_cmd = commands.add_parser("features", help="summarize loudness for listed windows")
    extract_cmd.add_argument("windows", type=Path, help="JSON lines with lesson, offset_samples and samples or seconds")
    extract_cmd.add_argument("--audio-map", type=Path, required=True,
                             help="JSON object mapping each lesson to its access-controlled audio path")
    for name in ("crossval", "fit"):
        command = commands.add_parser(name)
        command.add_argument("aligned_windows", type=Path)
        command.add_argument("--features", type=Path, required=True)
        if name == "crossval":
            command.add_argument("--threshold", type=float, default=0.75)
    predict_cmd = commands.add_parser("predict")
    predict_cmd.add_argument("model", type=Path)
    predict_cmd.add_argument("--features", type=Path, required=True)
    predict_cmd.add_argument("--threshold", type=float, default=0.75)
    args = parser.parse_args()
    try:
        if args.command == "features":
            audio_map = json.loads(args.audio_map.read_text())
            write_jsonl(extract(read_jsonl(args.windows), audio_map), sys.stdout)
        elif args.command == "crossval":
            write_jsonl(crossval(read_jsonl(args.aligned_windows), index_features(read_jsonl(args.features)), args.threshold), sys.stdout)
        elif args.command == "fit":
            rows = training_rows(read_jsonl(args.aligned_windows), index_features(read_jsonl(args.features)))
            model = LoudnessClassifier.fit([f["features"] for _, f in rows], [r["sound_ref"] for r, _ in rows])
            json.dump(model.to_json(), sys.stdout, indent=2, allow_nan=False)
            print()
        else:
            model = LoudnessClassifier.from_json(json.loads(args.model.read_text()))
            features = list(index_features(read_jsonl(args.features)).values())
            write_jsonl(predict_all(model, features, "loudness_baseline", args.threshold), sys.stdout)
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as err:
        parser.exit(1, f"{args.command} failed: {err}\n")


if __name__ == "__main__":
    main()
