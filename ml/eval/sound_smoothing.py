"""Temporal smoothing of per-window sound labels, borrowed from DART's minimum-duration idea.

The phone labels each four-second window on its own. This post-processor uses neighbouring windows in
three optional passes, applied in this order:

  --fill-gap N        a run of at most N low-confidence ('indeterminate') usable windows between two
                      windows with the same label takes that label
  --radius R          each confident window takes the majority label of confident windows within R
                      windows either side; ties keep its own label
  --min-run L=SEC     a run of label L shorter than SEC seconds, between two runs that share another
                      label, takes that label (repeat for each label)

Rejected (unusable) windows are never relabelled and are never evidence. Smoothing never crosses a
capture gap. Choose settings on development lessons and freeze them before held-out scoring.

Input: JSON lines (lesson, offset_samples, samples, usable, sound_prediction or sound_mode, optional
system) and/or phone analysis exports via --phone LESSON=PATH. Smooth the full window sequence of each
lesson, not only the annotated sample; then pass the output to december_pilot.py --compare.
"""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import sys

RATE = 16_000
MODES = ("single_voice", "overlapping_voices", "no_voice")
SOUND = MODES + ("indeterminate",)


def normalize(row, system=None):
    label = row.get("sound_prediction", row.get("sound_mode"))
    if label not in SOUND or type(row.get("usable")) is not bool:
        raise ValueError(f"Invalid window {row.get('lesson')}@{row.get('offset_samples')}")
    if not row["usable"]:
        label = "indeterminate"
    return {"lesson": row["lesson"], "offset_samples": int(row["offset_samples"]), "samples": int(row["samples"]),
            "usable": row["usable"], "system": row.get("system", system or "phone"), "sound_prediction": label}


def phone_rows(lesson, path):
    """Rows from one LessonAnalysis export; its 'windows' array covers the whole lesson."""
    data = json.loads(Path(path).read_text())
    system = f"phone:{data.get('sound_model') or 'unknown'}"
    return [normalize({**window, "lesson": lesson}, system) for window in data["windows"]]


def segments(rows):
    """Split one lesson's ordered windows at every discontinuity in the sample timeline."""
    current = []
    for row in rows:
        if current and row["offset_samples"] != current[-1]["offset_samples"] + current[-1]["samples"]:
            yield current
            current = []
        current.append(row)
    if current:
        yield current


def confident(row, labels):
    return row["usable"] and labels[row["index"]] in MODES


def fill_gaps(windows, labels, max_gap):
    i = 0
    while i < len(windows):
        if windows[i]["usable"] and labels[i] == "indeterminate":
            j = i
            while j < len(windows) and windows[j]["usable"] and labels[j] == "indeterminate":
                j += 1
            if (j - i <= max_gap and i > 0 and j < len(windows) and confident(windows[i - 1], labels)
                    and confident(windows[j], labels) and labels[i - 1] == labels[j]):
                labels[i:j] = [labels[j]] * (j - i)
            i = j
        else:
            i += 1


def majority(windows, labels, radius):
    original = list(labels)
    for i, row in enumerate(windows):
        if not confident(row, original):
            continue
        votes = Counter(original[k] for k in range(max(0, i - radius), min(len(windows), i + radius + 1))
                        if confident(windows[k], original))
        best, count = votes.most_common(1)[0]
        if count > votes[original[i]]:
            labels[i] = best


def runs(windows, labels):
    start = 0
    for i in range(1, len(windows) + 1):
        if i == len(windows) or labels[i] != labels[start] or windows[i]["usable"] != windows[start]["usable"]:
            yield start, i
            start = i


def minimum_runs(windows, labels, minimum):
    spans = list(runs(windows, labels))
    for position, (start, stop) in enumerate(spans):
        label = labels[start]
        if label not in minimum or not windows[start]["usable"] or position in (0, len(spans) - 1):
            continue
        seconds = sum(w["samples"] for w in windows[start:stop]) / RATE
        before, after = spans[position - 1], spans[position + 1]
        neighbour = labels[before[0]]
        if (seconds < minimum[label] and neighbour in MODES and neighbour == labels[after[0]]
                and windows[before[0]]["usable"] and windows[after[0]]["usable"]):
            labels[start:stop] = [neighbour] * (stop - start)


def smooth(rows, fill_gap=0, radius=0, min_run=None, suffix="+smoothed"):
    minimum = dict(min_run or {})
    if fill_gap < 0 or radius < 0 or any(label not in MODES or value < 0 for label, value in minimum.items()):
        raise ValueError("Smoothing settings must be nonnegative and use the three sound modes")
    config = {"fill_gap": fill_gap, "radius": radius, "min_run": dict(sorted(minimum.items()))}
    grouped = defaultdict(list)
    for row in rows:
        grouped[row["system"], row["lesson"]].append(row)
    output = []
    for key in sorted(grouped, key=str):
        ordered = sorted(grouped[key], key=lambda r: r["offset_samples"])
        offsets = [r["offset_samples"] for r in ordered]
        if len(set(offsets)) != len(offsets):
            raise ValueError(f"Duplicate window in {key}")
        for windows in segments(ordered):
            labels = [w["sound_prediction"] for w in windows]
            for index, window in enumerate(windows):
                window["index"] = index
            if fill_gap:
                fill_gaps(windows, labels, fill_gap)
            if radius:
                majority(windows, labels, radius)
            if minimum:
                minimum_runs(windows, labels, minimum)
            for window, label in zip(windows, labels):
                output.append({**{k: v for k, v in window.items() if k != "index"}, "system": window["system"] + suffix,
                               "raw_prediction": window["sound_prediction"], "sound_prediction": label,
                               "smoothing": config})
    return output


def parse_min_run(values):
    result = {}
    for value in values or []:
        label, _, seconds = value.partition("=")
        if label in result:
            raise ValueError(f"Repeated --min-run for {label}")
        result[label] = float(seconds)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("predictions", type=Path, nargs="*", help="JSON lines of window predictions")
    parser.add_argument("--phone", action="append", default=[], metavar="LESSON=PATH",
                        help="a LessonAnalysis export for one pseudonymous lesson")
    parser.add_argument("--fill-gap", type=int, default=0)
    parser.add_argument("--radius", type=int, default=0)
    parser.add_argument("--min-run", action="append", metavar="LABEL=SECONDS")
    parser.add_argument("--suffix", default="+smoothed", help="appended to each system name")
    args = parser.parse_args()
    try:
        rows = [normalize(json.loads(line)) for path in args.predictions
                for line in path.read_text().splitlines() if line.strip()]
        for item in args.phone:
            lesson, _, path = item.partition("=")
            rows += phone_rows(lesson, path)
        if not rows:
            parser.error("Give prediction files or --phone exports")
        for row in smooth(rows, args.fill_gap, args.radius, parse_min_run(args.min_run), args.suffix):
            print(json.dumps(row, allow_nan=False))
    except (OSError, ValueError, KeyError) as err:
        parser.exit(1, f"Smoothing failed: {err}\n")


if __name__ == "__main__":
    main()
