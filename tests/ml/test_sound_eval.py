"""Loudness baseline, temporal smoothing and their comparison in the pilot report. Synthetic audio only."""
from array import array
import json
import math
from pathlib import Path
import random
import shutil
import subprocess
import sys
import tempfile
import unittest
import wave

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "ml" / "eval"))
import december_pilot  # noqa: E402
import sound_baseline as baseline  # noqa: E402
from sound_smoothing import smooth  # noqa: E402

W = baseline.WINDOW_SAMPLES


def tone(amplitude, samples=W, frequency=220):
    return array("h", (round(amplitude * math.sin(2 * math.pi * frequency * n / baseline.RATE)) for n in range(samples)))


def window(index, label, usable=True, offset=None, system="phone"):
    return {"lesson": "L1", "offset_samples": index * W if offset is None else offset, "samples": W,
            "usable": usable, "system": system, "sound_prediction": label}


def labels(rows):
    return [row["sound_prediction"] for row in sorted(rows, key=lambda r: r["offset_samples"])]


class LoudnessFeatures(unittest.TestCase):
    def test_tone_level_and_quality_gate(self):
        pcm = tone(8000) + array("h", [0]) * W + array("h", [32767]) * W
        audio = baseline.LessonAudio(pcm)
        loud = audio.features(0, W)
        expected = 20 * math.log10(8000 / math.sqrt(2) / 32768)
        self.assertTrue(loud["usable"])
        self.assertAlmostEqual(loud["features"][0], expected, places=1)
        self.assertLess(loud["features"][1], 0.1)  # a steady tone barely varies frame to frame
        self.assertFalse(audio.features(W, W)["usable"])  # near-zero input
        self.assertFalse(audio.features(2 * W, W)["usable"])  # clipped input
        self.assertFalse(audio.features(0, W // 2)["usable"])  # partial window
        with self.assertRaises(ValueError):
            audio.features(2 * W, W + 1)

    def test_unaligned_offsets_match_block_path(self):
        audio = baseline.LessonAudio(tone(3000, 3 * W))
        aligned = audio.features(W, W)["features"]
        shifted = audio.features(W + 1, W)["features"]
        self.assertAlmostEqual(aligned[0], shifted[0], places=1)

    def test_session_normalization_is_relative(self):
        quiet, loud = tone(500, 10 * W), tone(10000, 10 * W)
        audio = baseline.LessonAudio(quiet + loud)
        low, high = audio.features(2 * W, W)["features"], audio.features(15 * W, W)["features"]
        self.assertLess(low[2], 0)
        self.assertGreater(high[2], 0)
        self.assertAlmostEqual(low[2], -high[2], places=3)


class Classifier(unittest.TestCase):
    def synthetic(self):
        rng = random.Random(4)
        aligned, features = [], {}
        centres = {"single_voice": (0.0, 0.8), "overlapping_voices": (0.5, 0.2), "no_voice": (-1.5, 0.3)}
        for teacher in ("t1", "t2", "t3"):
            for i in range(60):
                label = list(centres)[i % 3]
                mean, spread = centres[label]
                key = (f"{teacher}-lesson", i * W)
                aligned.append({"lesson": key[0], "teacher": teacher, "offset_samples": key[1], "eligible": i != 59,
                                "sound_ref": label})
                vector = [mean * 10 - 30 + rng.gauss(0, 1), spread * 8 + rng.gauss(0, .5),
                          mean + rng.gauss(0, .1), spread + rng.gauss(0, .05), mean + rng.gauss(0, .1), spread]
                features[key] = {"lesson": key[0], "offset_samples": key[1], "samples": W, "usable": i != 58,
                                 "features_version": baseline.FEATURES_VERSION, "features": vector}
        return aligned, features

    def test_teacher_held_out_predictions_cover_every_eligible_window(self):
        aligned, features = self.synthetic()
        output = baseline.crossval(aligned, features, threshold=0.75)
        eligible = {(r["lesson"], r["offset_samples"]) for r in aligned if r["eligible"]}
        for system in ("loudness_baseline", "most_frequent_class"):
            self.assertEqual({(r["lesson"], r["offset_samples"]) for r in output if r["system"] == system}, eligible)
        predicted = {(r["lesson"], r["offset_samples"]): r["sound_prediction"] for r in output
                     if r["system"] == "loudness_baseline"}
        refs = {(r["lesson"], r["offset_samples"]): r["sound_ref"] for r in aligned if r["eligible"]}
        self.assertEqual(predicted["t1-lesson", 58 * W], "indeterminate")  # unusable audio is never classified
        correct = sum(predicted[k] == refs[k] for k in refs if predicted[k] != "indeterminate")
        self.assertGreater(correct / len(refs), 0.9)

    def test_model_round_trip_and_threshold(self):
        aligned, features = self.synthetic()
        rows = baseline.training_rows(aligned, features)
        model = baseline.LoudnessClassifier.fit([f["features"] for _, f in rows], [r["sound_ref"] for r, _ in rows])
        restored = baseline.LoudnessClassifier.from_json(json.loads(json.dumps(model.to_json())))
        vector = rows[0][1]["features"]
        self.assertEqual(model.probabilities(vector), restored.probabilities(vector))
        self.assertEqual(model.predict(vector, 1.01)[0], "indeterminate")

    def test_needs_two_teachers(self):
        aligned, features = self.synthetic()
        with self.assertRaises(ValueError):
            baseline.crossval([r for r in aligned if r["teacher"] == "t1"], features, 0.75)


class Smoothing(unittest.TestCase):
    def test_fill_gap_bridges_short_low_confidence_runs_only(self):
        rows = [window(i, label) for i, label in enumerate(
            ["single_voice", "indeterminate", "single_voice", "indeterminate", "indeterminate", "no_voice"])]
        out = smooth(rows, fill_gap=2)
        self.assertEqual(labels(out), ["single_voice"] * 3 + ["indeterminate", "indeterminate", "no_voice"])
        self.assertTrue(all(r["system"] == "phone+smoothed" for r in out))
        self.assertEqual(labels(smooth([window(i, l) for i, l in enumerate(
            ["single_voice", "indeterminate", "indeterminate", "single_voice"])], fill_gap=1))[1], "indeterminate")

    def test_rejected_audio_is_never_relabelled_or_bridged(self):
        rows = [window(0, "single_voice"), window(1, "indeterminate", usable=False), window(2, "single_voice")]
        self.assertEqual(labels(smooth(rows, fill_gap=3, radius=2))[1], "indeterminate")
        rows = [window(0, "single_voice"), window(1, "indeterminate"), window(2, "indeterminate", usable=False),
                window(3, "single_voice")]
        self.assertEqual(labels(smooth(rows, fill_gap=3))[1], "indeterminate")

    def test_majority_removes_isolated_flips(self):
        rows = [window(i, l) for i, l in enumerate(
            ["single_voice", "single_voice", "overlapping_voices", "single_voice", "single_voice"])]
        self.assertEqual(labels(smooth(rows, radius=1)), ["single_voice"] * 5)
        tie = [window(i, l) for i, l in enumerate(["single_voice", "overlapping_voices"])]
        self.assertEqual(labels(smooth(tie, radius=1)), ["single_voice", "overlapping_voices"])

    def test_minimum_run_per_label(self):
        sequence = ["single_voice"] * 3 + ["overlapping_voices"] * 2 + ["single_voice"] * 3 + ["no_voice"] * 2 + ["single_voice"]
        out = labels(smooth([window(i, l) for i, l in enumerate(sequence)], min_run={"overlapping_voices": 12}))
        self.assertEqual(out[3:5], ["single_voice"] * 2)  # 8 s run under 12 s minimum
        self.assertEqual(out[8:10], ["no_voice"] * 2)  # no minimum set for no_voice
        edge = labels(smooth([window(0, "overlapping_voices"), window(1, "single_voice")], min_run={"overlapping_voices": 60}))
        self.assertEqual(edge[0], "overlapping_voices")  # a run at a segment edge has only one neighbour

    def test_never_crosses_capture_gaps_or_lessons(self):
        rows = [window(0, "single_voice"), window(1, "indeterminate"),
                window(0, "single_voice", offset=3 * W)]  # gap of one window before the last
        self.assertEqual(labels(smooth(rows, fill_gap=2))[1], "indeterminate")
        other = dict(window(2, "single_voice"), lesson="L2")
        out = smooth([window(0, "single_voice"), window(1, "indeterminate"), other], fill_gap=2)
        self.assertEqual([r["sound_prediction"] for r in out if r["lesson"] == "L1"], ["single_voice", "indeterminate"])

    def test_invalid_settings(self):
        with self.assertRaises(ValueError):
            smooth([window(0, "single_voice")], min_run={"indeterminate": 4})
        with self.assertRaises(ValueError):
            smooth([window(0, "single_voice"), window(0, "no_voice")])


class PilotComparison(unittest.TestCase):
    def rows(self):
        rows = []
        for i, (ref, prediction) in enumerate([("single_voice", "single_voice"), ("overlapping_voices", "single_voice"),
                                               ("no_voice", "no_voice"), ("single_voice", "indeterminate")]):
            rows.append({"lesson": "L1" if i < 2 else "L2", "teacher": "t1" if i < 2 else "t2", "offset_samples": i * W,
                         "model_version": "m", "seconds": 4.0, "eligible": True, "sample": "random",
                         "language_a": "am", "language_b": "am", "language_ref": "am", "language_prediction": "am",
                         "sound_a": ref, "sound_b": ref, "sound_ref": ref, "sound_prediction": prediction})
        return rows

    def test_identical_alternative_reproduces_main_scores(self):
        rows = self.rows()
        same = {(r["lesson"], r["offset_samples"]): r["sound_prediction"] for r in rows}
        perfect = {(r["lesson"], r["offset_samples"]): r["sound_ref"] for r in rows}
        result = december_pilot.report(rows, 0, 1, {"copy": same, "perfect": perfect})
        copy = result["sound_alternatives"]["copy"]
        self.assertEqual(copy["sound"], result["sound"])
        self.assertEqual(copy["sound_share_error_pp"], result["sound_share_error_pp"])
        self.assertEqual(result["sound_alternatives"]["perfect"]["sound"]["macro_f1_supported"], 1.0)
        self.assertNotIn("alternative_prediction", rows[0])

    def test_alternative_must_cover_every_eligible_window(self):
        rows = self.rows()
        with self.assertRaises(ValueError):
            december_pilot.report(rows, 0, 1, {"partial": {("L1", 0): "single_voice"}})


@unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg is required for the decode path")
class EndToEnd(unittest.TestCase):
    def test_cli_features_crossval_smooth_and_compare(self):
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder)
            refs, aligned, audio_map = ["single_voice", "no_voice"] * 3, [], {}
            for teacher in ("t1", "t2"):
                pcm = array("h")
                for i, ref in enumerate(refs):
                    pcm += tone(9000 if ref == "single_voice" else 300)
                    aligned.append({"lesson": f"{teacher}-L", "teacher": teacher, "offset_samples": i * W,
                                    "model_version": "m", "seconds": 4.0, "eligible": True, "sample": "random",
                                    "language_a": "am", "language_b": "am", "language_ref": "am",
                                    "language_prediction": "am", "sound_a": ref, "sound_b": ref, "sound_ref": ref,
                                    "sound_prediction": "single_voice"})
                path = folder / f"{teacher}.wav"
                with wave.open(str(path), "wb") as out:
                    out.setnchannels(1)
                    out.setsampwidth(2)
                    out.setframerate(baseline.RATE)
                    out.writeframes(pcm.tobytes())
                audio_map[f"{teacher}-L"] = str(path)
            (folder / "aligned.jsonl").write_text("".join(json.dumps(r) + "\n" for r in aligned))
            (folder / "audio.json").write_text(json.dumps(audio_map))

            def run(script, *args):
                return subprocess.run([sys.executable, str(ROOT / "ml" / "eval" / script), *map(str, args)],
                                      check=True, capture_output=True, text=True).stdout

            (folder / "features.jsonl").write_text(run("sound_baseline.py", "features", folder / "aligned.jsonl",
                                                       "--audio-map", folder / "audio.json"))
            (folder / "baseline.jsonl").write_text(run("sound_baseline.py", "crossval", folder / "aligned.jsonl",
                                                       "--features", folder / "features.jsonl"))
            (folder / "smoothed.jsonl").write_text(run("sound_smoothing.py", folder / "baseline.jsonl", "--fill-gap", "1"))
            report = json.loads(run("december_pilot.py", folder / "aligned.jsonl", "--seed", 1, "--resamples", 0,
                                    "--compare", folder / "baseline.jsonl", "--compare", folder / "smoothed.jsonl"))
            systems = report["random"]["sound_alternatives"]
            self.assertEqual(set(systems), {"loudness_baseline", "most_frequent_class",
                                            "loudness_baseline+smoothed", "most_frequent_class+smoothed"})
            self.assertEqual(systems["loudness_baseline"]["sound"]["macro_f1_supported"], 1.0)


if __name__ == "__main__":
    unittest.main()
