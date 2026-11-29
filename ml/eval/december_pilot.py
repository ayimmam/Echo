"""Score aligned, pseudonymous pilot windows inside the approved research workspace."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import random
from statistics import mean

LANGUAGE = ("am", "en", "other", "unclear", "no_voice")
SOUND = ("single_voice", "overlapping_voices", "no_voice", "indeterminate")
TARGET_LANGUAGES = ("am", "en")
ABSTAIN = "abstain"


def divide(numerator, denominator):
    return numerator / denominator if denominator else None


def confusion(pairs):
    table = defaultdict(Counter)
    for reference, predicted in pairs:
        table[reference][predicted] += 1
    return {label: dict(sorted(row.items())) for label, row in sorted(table.items())}


def classification(pairs, targets):
    table = confusion(pairs)
    result = {}
    for label in targets:
        true_positive = table.get(label, {}).get(label, 0)
        predicted = sum(row.get(label, 0) for row in table.values())
        actual = sum(table.get(label, {}).values())
        result[label] = {
            "support": actual, "misses": actual - true_positive, "false_alarms": predicted - true_positive,
            "precision": divide(true_positive, predicted), "recall": divide(true_positive, actual),
            "f1": divide(2 * true_positive, predicted + actual),
        }
    scores = [row["f1"] for row in result.values() if row["support"]]
    return {"classes": result, "confusion": table, "macro_f1_supported": mean(scores) if scores else None}


def agreement(pairs):
    first = Counter(left for left, _ in pairs)
    second = Counter(right for _, right in pairs)
    n = len(pairs)
    raw = divide(sum(left == right for left, right in pairs), n)
    expected = divide(sum(count * second[label] for label, count in first.items()), n ** 2)
    return {
        "windows": n, "raw": raw, "kappa": divide(raw - expected, 1 - expected) if n else None,
        "annotator_a": dict(first), "annotator_b": dict(second), "pairs": confusion(pairs),
    }


def report(windows, bootstrap, seed):
    usable = [row for row in windows if row["eligible"]]
    accepted = [row for row in usable if row["language_prediction"] in TARGET_LANGUAGES]
    other = [row for row in usable if row["language_ref"] == "other"]
    lesson_rows = defaultdict(list)
    by_teacher = defaultdict(list)
    for row in usable:
        lesson_rows[row["lesson"]].append(row)
        by_teacher[row["teacher"]].append(row)
    share_errors = defaultdict(list)
    mixed = Counter()
    for rows in lesson_rows.values():
        matched = [row for row in rows if row["sound_prediction"] in SOUND]
        seconds = sum(row["seconds"] for row in matched)
        for mode in SOUND:
            if seconds:
                actual = sum(row["seconds"] for row in matched if row["sound_ref"] == mode)
                predicted = sum(row["seconds"] for row in matched if row["sound_prediction"] == mode)
                share_errors[mode].append(abs(actual - predicted) / seconds * 100)
        if all("mixed_reference" in row and "lesson_prediction" in row for row in rows):
            gold = {row["mixed_reference"] for row in rows}
            prediction = {row["lesson_prediction"] for row in rows}
            if len(gold) != 1 or len(prediction) != 1:
                raise ValueError("Conflicting lesson-level labels")
            mixed[str(gold.pop()).lower(), prediction.pop()] += 1

    pairs = [(row["language_ref"], row["language_prediction"]) for row in usable]
    sound_pairs = [(row["sound_ref"], row["sound_prediction"]) for row in usable]
    rng = random.Random(seed)
    teachers = sorted(by_teacher)
    intervals = {}
    for name, classes in (("language", TARGET_LANGUAGES), ("sound", SOUND)):
        scores = []
        for _ in range(bootstrap if len(teachers) >= 2 else 0):
            sampled = rng.choices(teachers, k=len(teachers))
            pairs_for_sample = [
                (row[f"{name}_ref"], row[f"{name}_prediction"])
                for teacher in sampled for row in by_teacher[teacher]
            ]
            score = classification(pairs_for_sample, classes)["macro_f1_supported"]
            if score is not None:
                scores.append(score)
        scores.sort()
        intervals[name] = [scores[int((len(scores) - 1) * p)] for p in (.025, .975)] if scores else None
    return {
        "windows": len(windows), "eligible_windows": len(usable), "teacher_clusters": len(teachers),
        "reference_agreement": {
            name: agreement([(row[f"{name}_a"], row[f"{name}_b"]) for row in windows])
            for name in ("language", "sound")
        },
        "language": classification(pairs, TARGET_LANGUAGES),
        "language_accepted_only": classification([
            (row["language_ref"], row["language_prediction"]) for row in accepted
        ], TARGET_LANGUAGES),
        "language_accepted": len(accepted), "language_abstentions": len(usable) - len(accepted),
        "language_coverage": divide(len(accepted), len(usable)),
        "other_false_acceptance": {"accepted": sum(row["language_prediction"] in TARGET_LANGUAGES for row in other),
                                   "eligible": len(other)},
        "mixed_lesson_counts": confusion(pair for pair, count in mixed.items() for _ in range(count)),
        "sound": classification(sound_pairs, SOUND),
        "sound_analyzable_seconds": sum(row["seconds"] for row in usable if row["sound_prediction"] in SOUND),
        "saved_seconds_in_sample": sum(row["seconds"] for row in windows),
        "sound_share_error_pp": {mode: {"lessons": len(share_errors[mode]),
                                       "mae": mean(share_errors[mode]) if share_errors[mode] else None} for mode in SOUND},
        "teacher_cluster_bootstrap_macro_f1_95": intervals,
    }


def load(path):
    rows = [json.loads(line) for line in path.read_text().splitlines() if line.strip()]
    keys = set()
    for row in rows:
        key = (row["lesson"], row["offset_samples"], row["model_version"])
        if key in keys or row["seconds"] <= 0 or row["offset_samples"] < 0 or type(row["eligible"]) is not bool:
            raise ValueError("Duplicate or invalid aligned window")
        keys.add(key)
        for name, labels in (("language", LANGUAGE), ("sound", SOUND)):
            if any(row[f"{name}_{field}"] not in labels for field in ("a", "b", "ref")):
                raise ValueError("Invalid reference label")
            prediction = row[f"{name}_prediction"]
            if prediction not in ((TARGET_LANGUAGES if name == "language" else SOUND) + (ABSTAIN,)):
                raise ValueError("Invalid prediction label")
        if row["sample"] not in {"random", "difficult"}:
            raise ValueError("Specify random or difficult")
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("aligned_windows", type=Path)
    parser.add_argument("--seed", type=int, required=True)
    parser.add_argument("--resamples", type=int, default=1000)
    args = parser.parse_args()
    if args.resamples < 0:
        parser.error("--resamples must be nonnegative")
    rows = load(args.aligned_windows)
    print(json.dumps({
        group: report([row for row in rows if row["sample"] == group], args.resamples, args.seed)
        for group in ("random", "difficult")
    }, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
