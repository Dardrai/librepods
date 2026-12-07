import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from assess_rtp import assess, follow_on, main, passed, read_wire
from test_watch_rtp import record, rows
from watch_rtp import HEADER, main as watch_main


def snap(fired, enabled, *, generation=4, policy=None, gap_us=80000, nominal=None):
    candidate = (gap_us if nominal is None else nominal) // 10000
    requested = candidate - 1 if policy == 2 else candidate * enabled
    new_fields = f" arm_policy={policy}" if policy is not None else ""
    if nominal is not None:
        new_fields += f" nominal_gap_us={nominal}"
    return {"pid": 42, "epoch_offset_min_us": 10000000, "epoch_offset_max_us": 10010000, "lines": [
        f"Shared encoder: generation={generation} active=1 failed=0 bitrate=256000 packets={1000+100*fired} underflows=0 host_discards=0",
        "Feeding: resets_since_init=2 primer_remaining=0",
        f"RTP trial: enabled={enabled} fired={fired} gap_us={gap_us} end_us=200000 candidate={candidate} requested={requested} au=22 timestamp=262300{new_fields}",
    ]}


def row(time, prev, seq, *, gap=10000, drops=0):
    return {"utc_us": time, "cid": 0x805, "acl": 11, "gap_us": gap, "rtp_high16": 4,
            "previous_seq": prev, "sequence": seq, "skipped": (seq-prev-1) & 65535,
            "snoop_drops": drops, "au_step": None, "timestamp_step": None}


def tail(packet, n=100):
    return [row(packet["utc_us"] + i * 10000, (packet["sequence"] + i - 1) & 65535,
                (packet["sequence"] + i) & 65535) for i in range(1, n + 1)]


def capture_records(captured=None):
    """One single-AU trial boundary and its following second; coded bytes are zeros."""
    boundary = 10205600
    packets = [(boundary - 80000, 1, 261820, 21), (boundary, 10, 262300, 22)]
    packets.extend((boundary + i * 10000, 10 + i, 262300 + i * 480, 22 + i)
                   for i in range(1, 101))
    return [record(*packet, captured=captured) for packet in packets]


def watch_captures(captures):
    with tempfile.TemporaryDirectory() as dest:
        paths = [Path(dest) / f"capture-{i}.btsnoop" for i in range(len(captures))]
        for path, records in zip(paths, captures):
            path.write_bytes(HEADER + b"".join(records))
        output = Path(dest) / "wire.tsv"
        argv = ["watch_rtp.py", "--file", *map(str, paths), "--out", str(output)]
        with patch.object(sys, "argv", argv), contextlib.redirect_stdout(io.StringIO()):
            if watch_main() != 0:
                raise AssertionError("Synthetic captures must produce wire metadata")
        return read_wire(output)


class EventMatch(unittest.TestCase):
    def test_observed_boundary_step_outweighs_other_unknown(self):
        packet = row(10205600, 1, 10, gap=80000)
        for au, timestamp, expected in ((None, 960, False), (2, None, False),
                                        (None, 480, None), (1, None, None),
                                        (None, None, None), (1, 480, True)):
            with self.subTest(au=au, timestamp=timestamp):
                hit = dict(packet, au_step=au, timestamp_step=timestamp)
                result = assess(snap(0, 1), snap(1, 1), [hit, *tail(hit)])
                self.assertIs(result["inner_and_timestamp_verified_on_wire"], expected)
                self.assertEqual(passed(result), expected is not False)

    def test_filtered_capture_keeps_observed_boundary_contradictions(self):
        packets = capture_records()
        packets[0] = record(10125600, 1, 261340, 21)
        packets[1] = record(10205600, 10, 262300, 22, captured=21)
        wire = rows(HEADER + b"".join(packets))
        self.assertEqual((wire[0]["previous_au_count"], wire[0]["timestamp_step"]), (1, 960))
        result = assess(snap(0, 1), snap(1, 1), wire)
        self.assertIs(result["inner_and_timestamp_verified_on_wire"], False)
        self.assertFalse(passed(result))
        for captured, tag_offset, tag in ((22, 21, 0xa0), (23, 21, 0xa0), (24, 23, 0x20)):
            with self.subTest(captured=captured):
                packets = capture_records()
                bad = bytearray(record(10205600, 10, 262300, 22, captured=captured))
                bad[24 + tag_offset] = tag
                packets[1] = bad
                wire = rows(HEADER + b"".join(packets))
                result = assess(snap(0, 1), snap(1, 1), wire)
                self.assertEqual(wire[0]["au_valid"], 0)
                self.assertIs(result["single_au_layout_verified_on_wire"], False)
                self.assertFalse(passed(result))

    def test_watch_merges_compatible_capture_coverage(self):
        full = capture_records()
        expected = rows(HEADER + b"".join(full))
        for lengths in ((25, None), (None, 25), (15, 25, None), (None, 25, 15)):
            with self.subTest(lengths=lengths):
                wire = watch_captures([capture_records(length) for length in lengths])
                self.assertEqual(wire, expected)
                self.assertTrue(passed(assess(snap(0, 1), snap(1, 1), wire)))

    def test_watch_preserves_conflicting_capture_evidence(self):
        full = capture_records()
        conflicting = capture_records()
        conflicting[1] = record(10205600, 10, 262300, 23)
        wire = watch_captures([full, conflicting])
        self.assertEqual({r["au"] for r in wire if r["utc_us"] == 10205600}, {22, 23})
        # Native AU matching must not select the good copy and hide the conflicting one.
        with self.assertRaisesRegex(ValueError, "[Cc]onflicting"):
            assess(snap(0, 1), snap(1, 1), wire)

        conflicting = capture_records()
        conflicting[-1] = record(11205600, 110, 310780, 122)
        wire = watch_captures([full, conflicting])
        # Present the good copy first at exactly one second; it cannot end validation
        # before the conflicting copy of that same packet pair is considered.
        wire.sort(key=lambda r: (r["utc_us"], r["timestamp"]))
        result = assess(snap(0, 1), snap(1, 1), wire)
        self.assertFalse(passed(result))
        self.assertIn("conflicting", result["follow_on_reason"])

    def test_control_and_adjustment(self):
        for enabled in (0, 1):
            seq = 2 + enabled*8
            packet = row(10205600, 1, seq, gap=79300)
            result = assess(snap(0, enabled), snap(1, enabled), [packet, row(10215600, seq, seq+1)])
            self.assertTrue(result["wire_sequence_matches"])
            self.assertIsNone(result["inner_and_timestamp_verified_on_wire"])
            self.assertEqual(result["subsequent_consecutive_packets_in_1s"], 1)
            self.assertEqual(result["follow_on_status"], "inconclusive")
            self.assertFalse(passed(result))

    def test_requires_full_second_on_the_same_stream(self):
        packet = row(10205600, 1, 10, gap=79300)
        ticks = tail(packet)
        for n in (0, 40, 99):
            with self.subTest(n=n):
                result = assess(snap(0, 1), snap(1, 1), [packet, *ticks[:n], dict(ticks[-1], cid=1)])
                self.assertEqual(result["follow_on_status"], "inconclusive")
                self.assertEqual(result["follow_on_observed_us"], n * 10000)
                self.assertFalse(passed(result))
        # A regular edge that crosses the deadline completes coverage, including wraps.
        packet["sequence"], packet["previous_seq"] = 65534, 65525
        ticks = tail(packet)
        ticks[-1].update(utc_us=ticks[-1]["utc_us"] + 500, gap_us=10500)
        result = assess(snap(0, 1), snap(1, 1), [packet, *ticks])
        self.assertEqual(result["subsequent_consecutive_packets_in_1s"], 99)
        self.assertEqual(result["follow_on_observed_us"], 1000000)
        self.assertTrue(passed(result))

    def test_fragmented_tail_and_drops_are_inconclusive(self):
        hit = row(10205600, 1, 10, gap=79300)
        ticks = tail(hit)
        for mutation in ({"previous_seq": 300}, {"gap_us": 9000}, {"snoop_drops": 1}):
            with self.subTest(mutation=mutation):
                rows = [*ticks[:50], dict(ticks[50], **mutation), *ticks[51:]]
                self.assertEqual(follow_on(hit, rows)["follow_on_status"], "inconclusive")
        # A gap between edges from separate ring snapshots wins over a later chain of valid packets.
        self.assertEqual(follow_on(hit, ticks[:10] + ticks[11:])["follow_on_status"], "inconclusive")
        crossed = dict(ticks[-1], utc_us=ticks[-1]["utc_us"]+80000, gap_us=90000)
        self.assertEqual(follow_on(hit, [*ticks[:-1], crossed])["follow_on_status"], "inconclusive")

    def test_witnessed_interruption(self):
        hit = row(10205600, 1, 10, gap=79300)
        ticks = tail(hit)
        for broken in (dict(ticks[50], sequence=4567, skipped=4505),
                       dict(ticks[50], gap_us=50000, utc_us=ticks[50]["utc_us"]+40000)):
            self.assertEqual(follow_on(hit, [*ticks[:50], broken])["follow_on_status"], "interrupted")

    def test_arm_policy_is_independent_and_compare_checks_recovery(self):
        results = []
        for enabled in (0, 1):
            packet = row(10205600, 1, 2+enabled*8, gap=79300)
            after = snap(1, enabled)
            after["lines"][-1] = after["lines"][-1].replace(f"enabled={enabled}", f"enabled=0 arm_enabled={enabled}")
            results.append(assess(snap(0, 0), after, [packet, *tail(packet)]))
        with tempfile.TemporaryDirectory() as dest:
            paths = [Path(dest) / name for name in ("A.json", "B.json")]
            for path, result in zip(paths, results):
                path.write_text(json.dumps(result))
            args = ["assess_rtp.py", "compare", *map(str, paths)]
            with patch.object(sys, "argv", args), contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(main(), 0)
                for status in ("interrupted", "inconclusive", None):
                    bad = dict(results[1], follow_on_status=status)
                    if status is None:
                        del bad["follow_on_status"]
                    paths[1].write_text(json.dumps(bad))
                    err = io.StringIO()
                    with contextlib.redirect_stderr(err), self.assertRaises(SystemExit):
                        main()
                    self.assertIn("assess_rtp.py check" if status is None else "verified following second", err.getvalue())

    def test_capture_hole_and_generation_change(self):
        with self.assertRaisesRegex(ValueError, "0 matching"):
            assess(snap(0, 1), snap(1, 1), [])
        with self.assertRaisesRegex(ValueError, "session changed"):
            assess(snap(0, 1), snap(1, 1, generation=5), [])

    def test_compare_clock_matched_arm_with_tahoe_arm(self):
        baseline = snap(0, 1)
        mac_wire = row(10205600, 1, 10, gap=79300)
        matched_wire = row(10205600, 1, 9, gap=79300)
        mac = assess(baseline, snap(1, 1), [mac_wire, *tail(mac_wire)])
        matched = assess(baseline, snap(1, 0, policy=2), [matched_wire, *tail(matched_wire)])
        self.assertTrue(passed(matched))
        self.assertFalse(assess(baseline, snap(1, 0, policy=2), [mac_wire])["wire_sequence_matches"])
        later = assess(baseline, snap(1, 0, policy=2, gap_us=90000), [mac_wire, *tail(mac_wire)])
        with tempfile.TemporaryDirectory() as dest:
            paths = [Path(dest) / name for name in ("B.json", "C.json")]
            paths[0].write_text(json.dumps(mac))
            paths[1].write_text(json.dumps(matched))
            args = ["assess_rtp.py", "compare", *map(str, paths)]
            with patch.object(sys, "argv", args), contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(main(), 0)
                longer_gap = dict(matched_wire, gap_us=87900)
                skewed = assess(baseline, snap(1, 0, policy=2, gap_us=89000), [longer_gap, *tail(longer_gap)])
                paths[1].write_text(json.dumps(skewed))
                with contextlib.redirect_stdout(io.StringIO()) as result:
                    self.assertEqual(main(), 1)
                values = json.loads(result.getvalue())
                self.assertTrue(values["matched_within_one_callback"])
                self.assertFalse(values["matched_for_listening"])
                paths[1].write_text(json.dumps(later))
                err = io.StringIO()
                with contextlib.redirect_stderr(err), self.assertRaises(SystemExit):
                    main()
                self.assertIn("same measured source-gap packet count", err.getvalue())

    def test_controlled_gap_does_not_change_packet_count_at_nominal_boundary(self):
        baseline = snap(0, 1)
        for policy, enabled, gap, sequence in ((1, 1, 89636, 11), (2, 0, 90333, 10)):
            packet = row(10205600, 1, sequence, gap=gap)
            after = snap(1, enabled, policy=policy, gap_us=gap, nominal=90000)
            self.assertTrue(passed(assess(baseline, after, [packet, *tail(packet)])))
            delayed_wire = dict(packet, gap_us=96000)
            self.assertFalse(passed(assess(baseline, after, [delayed_wire, *tail(delayed_wire)])))
        with self.assertRaisesRegex(ValueError, "missed its nominal timing window"):
            assess(baseline, snap(1, 0, policy=2, gap_us=80680, nominal=90000), [])

    def test_conflicting_or_dropped_wire_event(self):
        a = row(10205600, 1, 10, gap=79300, drops=1)
        b = row(10275600, 11, 12, gap=60000)
        self.assertFalse(assess(snap(0, 1), snap(1, 1), [a])["wire_sequence_matches"])
        with self.assertRaisesRegex(ValueError, "2 matching"):
            assess(snap(0, 1), snap(1, 1), [a, b])

    def test_trial_rejects_observed_multi_au_or_malformed_layout(self):
        packet = row(10205600, 1, 10, gap=79300)
        single = {"previous_au_count": 1, "au_count": 1, "previous_au_valid": 1,
                  "au_valid": 1, "previous_au_single": 1, "au_single": 1, "au_internal_gaps": 0}
        valid = dict(packet, **single)
        result = assess(snap(0, 1), snap(1, 1), [valid, *tail(valid)])
        self.assertIs(result["single_au_layout_verified_on_wire"], True)
        self.assertTrue(passed(result))
        for mutation in ({"au_count": 2}, {"au_count": 3}, {"previous_au_count": 2},
                         {"au_valid": 0}, {"previous_au_valid": 0}, {"au_internal_gaps": 1},
                         {"au_count": None, "au_valid": None, "au_single": 0}):
            with self.subTest(mutation=mutation):
                hit = dict(valid, **mutation)
                result = assess(snap(0, 1), snap(1, 1), [hit, *tail(hit)])
                self.assertIs(result["single_au_layout_verified_on_wire"], False)
                self.assertFalse(passed(result))
        # Older TSVs and filtered records remain explicitly unknown, not falsely validated.
        result = assess(snap(0, 1), snap(1, 1), [packet, *tail(packet)])
        self.assertIsNone(result["single_au_layout_verified_on_wire"])

    def test_follow_on_checks_observed_au_and_timestamp_progression(self):
        hit = row(10205600, 1, 10, gap=79300)
        ticks = tail(hit)
        for mutation in ({"au_step": 2}, {"timestamp_step": 10}, {"timestamp_step": 960}):
            with self.subTest(mutation=mutation):
                wire = [hit, *ticks[:50], dict(ticks[50], **mutation), *ticks[51:]]
                result = assess(snap(0, 1), snap(1, 1), wire)
                self.assertEqual(result["follow_on_status"], "interrupted")
                self.assertIn("AU or sample-tick", result["follow_on_reason"])
                self.assertFalse(passed(result))
        for mutation in ({"au_count": 2}, {"au_valid": 0}, {"au_single": 0}):
            with self.subTest(mutation=mutation):
                wire = [hit, *ticks[:50], dict(ticks[50], **mutation), *ticks[51:]]
                result = assess(snap(0, 1), snap(1, 1), wire)
                self.assertEqual(result["follow_on_status"], "inconclusive")
                self.assertIn("malformed or non-single-AU", result["follow_on_reason"])
                self.assertFalse(passed(result))


if __name__ == "__main__":
    unittest.main()
