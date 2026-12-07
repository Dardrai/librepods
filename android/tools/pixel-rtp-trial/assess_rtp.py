"""Time a single intentional sender stall against separately captured Pixel HCI headers."""
import argparse
import csv
import json
import re
import subprocess
from decimal import Decimal
from pathlib import Path


LINE = re.compile(r"^\s*(?:Shared encoder:|Clock: phase=|Feeding continuity \(us\):|Feeding: resets|RTP trial:|RTP wire|RTP boundary|RTP send timing:|Delay Reporting:)")


def snapshot(device):
    shell = "date +%s.%N; cat /proc/uptime; date +%s.%N; pidof com.google.android.bluetooth; dumpsys bluetooth_manager"
    dump = subprocess.check_output(["adb", "-s", device, "shell", shell], text=True, timeout=16)
    start, uptime, end, pid, *lines = dump.splitlines()
    micros = lambda x: int(Decimal(x) * 1000000)
    boot = micros(uptime.split()[0])
    return {"pid": int(pid), "epoch_offset_min_us": micros(start) - boot - 10000,
            "epoch_offset_max_us": micros(end) - boot,  # uptime rounds down to centiseconds
            "lines": [line.strip() for line in lines if LINE.match(line)]}


def fields(snap, prefix):
    matches = [line for line in snap["lines"] if line.startswith(prefix)]
    if len(matches) != 1:
        raise ValueError(f"Expected one '{prefix}' line, saw {len(matches)}")
    return {key: int(value) for key, value in re.findall(r"(\w+)=(-?\d+)\b", matches[0])}


def trial_policy(native):
    return native.get("arm_policy", native.get("arm_enabled", native["enabled"]))


def read_wire(path):
    with path.open(encoding="utf-8", newline="") as src:
        return [{k: int(v) if v else None for k, v in row.items()} for row in csv.DictReader(src, delimiter="\t")]


def single_au_layout(row):
    """Keep old/filtered captures unknown; reject observed non-single or malformed layouts."""
    for prefix in ("previous_", ""):
        if row.get(prefix + "au_valid") == 0 or row.get(prefix + "au_single") == 0:
            return False
        count = row.get(prefix + "au_count")
        if count is not None and count != 1:
            return False
    if row.get("au_internal_gaps", 0):
        return False
    if all(row.get(prefix + "au_valid") == 1 and row.get(prefix + "au_count") == 1
           for prefix in ("previous_", "")):
        return True
    return None


def single_au_progression(row):
    checks = ((row.get("au_step"), 1), (row.get("timestamp_step"), 480))
    if any(value is not None and value != expected for value, expected in checks):
        return False
    return True if all(value is not None for value, _ in checks) else None


def edge_identity(row):
    return tuple(row[key] for key in ("utc_us", "acl", "cid", "previous_seq", "sequence"))


def follow_on(hit, wire):
    start = hit["utc_us"]
    end = start + 1000000
    previous = hit
    count = 0
    longest = None
    status, reason = "inconclusive", "Capture ended before a full second"
    stream = sorted((r for r in wire if r["acl"] == hit["acl"] and r["cid"] == hit["cid"]
                     and r["utc_us"] > start), key=edge_identity)
    for index, r in enumerate(stream):
        t = r["utc_us"]
        if index + 1 < len(stream) and edge_identity(r) == edge_identity(stream[index + 1]):
            reason = "Capture has conflicting observations of the same packet pair"
            break
        if (r["snoop_drops"] != 0 or t - r["gap_us"] != previous["utc_us"]
                or r["previous_seq"] != previous["sequence"]):
            reason = "Capture lost records or does not join the preceding packet"
            break
        # A second observed sender stall is a gap above the same 30 ms trial threshold.
        if min(t, end) - previous["utc_us"] > 30000:
            status, reason = "interrupted", "Another sender gap exceeded 30 ms"
            break
        if r["gap_us"] > 30000:
            reason = "Long gap straddles the end of the observation"
            break
        if r["skipped"] or r["sequence"] != (previous["sequence"] + 1) % 65536:
            if t <= end:
                status, reason = "interrupted", "RTP sequence broke within the following second"
            else:
                reason = "Sequence discontinuity on the packet spanning the end of the observation"
            break
        if single_au_layout(r) is False:
            reason = "Capture shows a malformed or non-single-AU packet in the trial window"
            break
        if single_au_progression(r) is False:
            if t <= end:
                status, reason = "interrupted", "AU or sample-tick progression broke within the following second"
            else:
                reason = "AU or timestamp discontinuity on the packet spanning the end of the observation"
            break
        if t <= end:
            count += 1
            longest = max(longest or 0, r["gap_us"])
        previous = r
        if t >= end:
            status, reason = "verified", "Consecutive HCI headers span the following second"
            break
    return {"follow_on_status": status, "follow_on_reason": reason,
            "follow_on_observed_us": min(end, previous["utc_us"]) - start,
            "subsequent_consecutive_packets_in_1s": count, "post_gap_longest_observed_us": longest}


def passed(result):
    return (result.get("wire_sequence_matches") is True and result.get("follow_on_status") == "verified"
            and result.get("wire_gap_in_window") is not False
            and result.get("inner_and_timestamp_verified_on_wire") is not False
            and result.get("single_au_layout_verified_on_wire") is not False
            and result.get("native_boundary_matches") is not False)


def boundary_match(after, native, hit):
    if not trial_policy(native) or not any(line.startswith("RTP boundary:") for line in after["lines"]):
        return None
    boundary = fields(after, "RTP boundary:")
    if (not all(k in boundary for k in ("prev_stock", "prev_sent", "prev_au", "prev_ts"))
            or boundary["skip_ts"] != native["timestamp"] or boundary["skip_au"] != native["au"]):
        return None
    return ((boundary["skip_stock"] - boundary["prev_stock"]) % 65536 == 1
            and (boundary["skip_au"] - boundary["prev_au"]) % 4096 == 1
            and (boundary["skip_ts"] - boundary["prev_ts"]) % (1 << 32) == 480
            and boundary["last_skip"] == native["requested"]
            and boundary["skip_sent"] == hit["sequence"] and boundary["prev_sent"] == hit["previous_seq"])


def assess(before, after, wire):
    e0, e1 = (fields(s, "Shared encoder:") for s in (before, after))
    t0, t1 = (fields(s, "RTP trial:") for s in (before, after))
    f0, f1 = (fields(s, "Feeding:") for s in (before, after))
    if (before["pid"] != after["pid"] or e0["generation"] != e1["generation"]
            or e0["active"] != 1 or e1["active"] != 1 or e0["failed"] or e1["failed"]
            or e0["bitrate"] != e1["bitrate"] or e1["packets"] <= e0["packets"]
            or f0["resets_since_init"] != f1["resets_since_init"]):
        raise ValueError("Bluetooth owner, active stream, codec bitrate or feeding session changed")
    if t1["fired"] != t0["fired"] + 1 or not t1["end_us"]:
        raise ValueError("Expected exactly one completed native trial between snapshots")
    gap = t1["gap_us"]
    nominal = t1.get("nominal_gap_us", gap)
    if "nominal_gap_us" in t1 and abs(gap - nominal) > 3000:
        raise ValueError("The controlled source gap missed its nominal timing window")
    expected = nominal // 10000
    requested = {0: 0, 1: expected, 2: expected - 1}.get(trial_policy(t1))
    if not (30000 < gap <= 500000 and expected == t1["candidate"]
            and t1["requested"] == requested):
        raise ValueError("Native counters disagree with the one-AU overwait rule")
    # Intersect bracketed clock offsets; disjoint anchors indicate a wall clock step.
    low = max(before["epoch_offset_min_us"], after["epoch_offset_min_us"]) + t1["end_us"]
    high = min(before["epoch_offset_max_us"], after["epoch_offset_max_us"]) + t1["end_us"]
    if low > high:
        raise ValueError("Device wall/boot clock brackets disagree")
    # Require unique matching timestamp & long-gap event before checking the outer sequence.
    # Never choose a different link merely because its skipped sequence agrees.
    candidates = [r for r in wire if low <= r["utc_us"] <= high + 200000 and r["gap_us"] > 30000
                  and r["rtp_high16"] == (t1["timestamp"] >> 16)
                  and r.get("timestamp") in (None, t1["timestamp"]) and r.get("au") in (None, t1["au"])]
    if len(candidates) != 1:
        raise ValueError(f"Found {len(candidates)} matching HCI gaps; refusing ambiguous or missing wire evidence")
    hit = candidates[0]
    if sum(edge_identity(r) == edge_identity(hit) for r in wire) > 1:
        raise ValueError("Conflicting capture observations of the matching HCI packet pair")
    return {"pid": before["pid"], "generation": e1["generation"], "bitrate": e1["bitrate"],
            "native": t1, "wire": hit, "wire_sequence_matches": hit["skipped"] == t1["requested"]
            and hit["snoop_drops"] == 0, "wire_gap_in_window":
            abs(hit["gap_us"] - nominal) <= 3000 if "nominal_gap_us" in t1 else None,
            "inner_and_timestamp_verified_on_wire": single_au_progression(hit),
            "single_au_layout_verified_on_wire": single_au_layout(hit),
            "native_boundary_matches": boundary_match(after, t1, hit),
            **follow_on(hit, wire),
            "new_underflows": e1["underflows"] - e0["underflows"],
            "new_host_discards": e1["host_discards"] - e0["host_discards"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subs = parser.add_subparsers(dest="action", required=True)
    take = subs.add_parser("snapshot")
    take.add_argument("--device", required=True)
    take.add_argument("--out", type=Path, required=True)
    check = subs.add_parser("check")
    check.add_argument("before", type=Path)
    check.add_argument("after", type=Path)
    check.add_argument("wire", type=Path)
    compare = subs.add_parser("compare")
    compare.add_argument("first", type=Path, help="First trial's check JSON")
    compare.add_argument("second", type=Path, help="Second trial's check JSON")
    args = parser.parse_args()
    if args.action == "snapshot":
        data = snapshot(args.device)
        with args.out.open("x", encoding="utf-8") as dest:
            json.dump(data, dest, indent=2)
        print(args.out)
        return 0
    if args.action == "compare":
        a, b = [json.loads(p.read_text(encoding="utf-8-sig")) for p in (args.first, args.second)]
        if any("follow_on_status" not in item for item in (a, b)):
            parser.error("Missing follow-on evidence. Reassess the original captures with "
                         "'assess_rtp.py check <sample>/before.json <sample>/after.json <sample>/wire.tsv', "
                         "save the JSON output for each arm, and compare those results.")
        if not all(passed(item) for item in (a, b)):
            parser.error("Both arms need a matching sequence, a gap in range and a verified following second")
        policies = {trial_policy(a["native"]), trial_policy(b["native"])}
        if a["bitrate"] != b["bitrate"] or len(policies) != 2 or not policies <= {0, 1, 2}:
            parser.error("Both arms need equal bitrate and distinct trial policies")
        if policies == {1, 2} and a["native"]["candidate"] != b["native"]["candidate"]:
            parser.error("The B/C comparison needs the same measured source-gap packet count")
        wait_diff = abs(a["native"]["gap_us"] - b["native"]["gap_us"])
        wire_diff = abs(a["wire"]["gap_us"] - b["wire"]["gap_us"])
        same_stream = all(a[k] == b[k] for k in ("pid", "generation")) and all(
            a["wire"][k] == b["wire"][k] for k in ("acl", "cid"))
        within_callback = max(wait_diff, wire_diff) <= 10000 and same_stream
        matched = max(wait_diff, wire_diff) <= 2000 and same_stream
        print(json.dumps({"same_stream": same_stream, "source_gap_difference_us": wait_diff,
                          "hci_gap_difference_us": wire_diff, "matched_within_one_callback": within_callback,
                          "matched_for_listening": matched}, indent=2))
        return 0 if matched else 1
    try:
        result = assess(json.loads(args.before.read_text()), json.loads(args.after.read_text()), read_wire(args.wire))
    except (ValueError, KeyError, OSError) as error:
        result = {"follow_on_status": "inconclusive", "follow_on_reason": str(error)}
    print(json.dumps(result, indent=2))
    return 0 if passed(result) else 1


if __name__ == "__main__":
    raise SystemExit(main())
