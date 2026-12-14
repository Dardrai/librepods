# SPDX-License-Identifier: MIT
import csv
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest

from route import summary

OUTPUT = """Output thread 0xabcdef, name PRIVATE, type 7 (SPATIALIZER):
  Standby: no
  Sample rate: 48000 Hz
  HAL frame count: 480
  HAL format: 0x3 (AUDIO_FORMAT_PCM_32_BIT)
  HAL buffer size: 3840 bytes
  Channel count: 2
  Channel mask: 0x00000003 (front-left, front-right)
  Processing format: 0x3 (AUDIO_FORMAT_PCM_32_BIT)
  Output devices: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP) address PRIVATE
  Master volume: 1.000000
  Master mute: off
  Frames written: 3840
    Track detail PRIVATE
"""


class MixerSummary(unittest.TestCase):
    def test_recognizes_only_the_bluetooth_output(self):
        speaker = OUTPUT.replace("BLUETOOTH_A2DP", "SPEAKER")
        report = summary((speaker + OUTPUT + "Input thread PRIVATE\n  Frames written: 9999").splitlines())
        self.assertEqual(report["status"], "format_matches")
        self.assertEqual(len(report["a2dp_outputs"]), 1)
        self.assertEqual(report["a2dp_outputs"][0]["frames_written"], 3840)
        self.assertNotIn("PRIVATE", json.dumps(report))

    def test_missing_and_nonmatching_routes(self):
        for text, expected in (
            ("Permission denied", "no_a2dp_observed"),
            (OUTPUT.replace("Standby: no", "Standby: yes"), "idle_or_ambiguous"),
            (OUTPUT + OUTPUT, "idle_or_ambiguous"),
            (OUTPUT.replace(") address", "), (AUDIO_DEVICE_OUT_SPEAKER) address"), "idle_or_ambiguous"),
            (OUTPUT.replace("Sample rate", "Missing"), "format_incomplete"),
            (OUTPUT.replace("PCM_32_BIT", "PCM_16_BIT"), "format_differs"),
        ):
            self.assertEqual(summary(text.splitlines())["status"], expected)


BUILD = Path(os.environ.get("HEARING_CHECK_BUILD", Path(__file__).resolve().parent / "build" / "host"))
HOST = BUILD / "hearing_audio_check"


@unittest.skipUnless(sys.platform == "linux" and HOST.is_file(), "build and run host tests in Linux or WSL")
class DigitalCheck(unittest.TestCase):
    def test_custom_levels(self):
        result = subprocess.run([HOST, "--levels"], text=True, capture_output=True,
                                input="1000,-40\n6000,-110\n", check=True)
        rows = list(csv.DictReader(result.stdout.splitlines()))
        self.assertEqual([r["ear"] for r in rows], ["L", "R", "L", "R"])
        self.assertTrue(all(r["nonzero_centers"] == "3" for r in rows[:2]))
        self.assertTrue(all(r["s16_nonzero"] == "0" for r in rows[2:]))

    def test_rejects_bad_level_grids(self):
        for flags in ([], ["--precision"]):
            for text in ("", "750,-10", "500,nan", "250,inf", "8000,2", "1000,-40,extra"):
                result = subprocess.run([HOST, *flags, "--levels"], input=text, capture_output=True, text=True)
                self.assertEqual(result.returncode, 2)
        for invalid in (["--unknown"], ["--precision", "--precision"], ["--levels", "--precision"],
                        ["--precision", "--levels", "--extra"]):
            result = subprocess.run([HOST, *invalid], input="", capture_output=True, text=True)
            self.assertEqual(result.returncode, 2)
            self.assertEqual(result.stdout, "")

    def test_precision_is_explicit_and_preserves_the_csv_contract(self):
        def measure(*flags):
            result = subprocess.run([HOST, *flags, "--levels"], text=True, capture_output=True,
                                    input="2000,-40\n6000,-110\n", check=True)
            return list(csv.DictReader(result.stdout.splitlines()))

        ordinary, trial = measure(), measure("--precision")
        self.assertEqual(measure(), ordinary)
        self.assertEqual(list(ordinary[0]), list(trial[0]))
        for runs in (ordinary, trial):
            self.assertEqual([(r["hz"], r["ear"]) for r in runs],
                             [("2000", "L"), ("2000", "R"), ("6000", "L"), ("6000", "R")])
        for row in ordinary[2:]:
            self.assertEqual(row["silent"], "1")
        for row in trial[2:]:
            self.assertEqual(row["s16_nonzero"], "0")
            self.assertEqual(row["nonzero_centers"], "3")
            self.assertLess(abs(float(row["coherent_gain_db"])), 1.0)
            self.assertGreater(float(row["snr_db"]), 18)
            self.assertLess(float(row["other_db_re_input"]), -40)
            self.assertLess(float(row["gap_db_re_input"]), -25)

    def test_gain_alone_misses_quiet_waveform_loss(self):
        for flags, healthy in [([], False), (["--precision"], True)]:
            result = subprocess.run([HOST, *flags, "--levels"], text=True, capture_output=True,
                                    input="6000,-106\n", check=True)
            rows = list(csv.DictReader(result.stdout.splitlines()))
            self.assertEqual([row["ear"] for row in rows], ["L", "R"])
            for row in rows:
                self.assertLess(abs(float(row["rms_gain_db"])), .3)
                self.assertEqual(float(row["snr_db"]) > 23, healthy)


@unittest.skipUnless(sys.platform == "linux" and (BUILD / "seal_observer_test").is_file(),
                     "build the synthetic signal observer test for Linux or WSL")
class SignalObserver(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        result = subprocess.run([BUILD / "seal_observer_test"], capture_output=True, text=True, check=True)
        cls.rows = [json.loads(line) for line in result.stdout.splitlines()]

    def test_shifted_trains_and_non_integral_cycle_count(self):
        self.assertEqual(len(self.rows), 13)
        for i, onset, peak in [(0, 5039, -96), (1, 3689, -99), (2, 6950, -93),
                               (3, -800, -90), (9, 14900, -98)]:
            row = self.rows[i]
            self.assertLessEqual(abs(row["onset_frame"] - onset), 480)
            for pulse in row["input"]["pulses"]:
                self.assertAlmostEqual(pulse["tone_peak_dbfs"], peak, delta=.01)
                self.assertIsNone(pulse["opposite_rms_dbfs"])
                self.assertIsNone(pulse["gap_rms_dbfs"])

    def test_incomplete_windows_are_distinct_from_silence(self):
        for i in [4, 11]:
            row = self.rows[i]["input"]
            self.assertEqual(row["incomplete_centers"], 1)
            self.assertIsNone(row["pulses"][2])
            self.assertEqual(row["zero_centers"], 0)
        self.assertEqual(self.rows[5]["input"]["zero_centers"], 1)
        self.assertEqual(self.rows[5]["decoded"]["zero_centers"], 1)
        self.assertEqual(self.rows[10]["input"]["zero_centers"], 3)

    def test_muted_packets_and_reversed_channels(self):
        for i in [6, 8]:
            self.assertEqual(self.rows[i]["input"]["zero_centers"], 0)
            self.assertEqual(self.rows[i]["decoded"]["zero_centers"], 3)
            self.assertIsNone(self.rows[i]["decoded"]["pulses"][0]["vs_input_db"])
        self.assertEqual(self.rows[7]["input"]["opposite_nonzero_centers"], 3)
        self.assertEqual(self.rows[7]["input"]["zero_centers"], 3)
        for pulse in self.rows[12]["decoded"]["pulses"]:
            self.assertLess(abs(pulse["vs_input_db"]), 1.0)


if __name__ == "__main__":
    unittest.main()
