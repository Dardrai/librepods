"""Capture and trigger one scoped RTP trial on an already-playing Pixel."""
import argparse
import json
import subprocess
import sys
import time
from decimal import Decimal
from pathlib import Path

from assess_rtp import assess, fields, passed, read_wire, snapshot, trial_policy


def save(path, data):
    with path.open("x", encoding="utf-8") as dest:
        json.dump(data, dest, indent=2)


def arm_property(snap):
    return "log.tag.LibrePodsRtpArm" if "arm_enabled" in fields(snap, "RTP trial:") else "log.tag.LibrePodsRtpTrial"


def restore_legacy_policy(device, prop, command, before):
    if prop != "log.tag.LibrePodsRtpTrial":
        return
    shell = ["adb", "-s", device, "shell"]
    current = subprocess.check_output([*shell, "getprop", prop], timeout=5, text=True).strip()
    if current == command:
        policy = "on" if fields(before, "RTP trial:")["enabled"] else "off"
        subprocess.run([*shell, "setprop", prop, policy], check=True, timeout=5)


def check_stream(first, second):
    e0, e1 = (fields(s, "Shared encoder:") for s in (first, second))
    b0, b1 = (fields(s, "RTP boundary:") for s in (first, second))
    f0, f1 = (fields(s, "Feeding:") for s in (first, second))
    if not all(e["active"] == 1 and not e["failed"] and e["packets"] > 0 for e in (e0, e1)):
        raise ValueError("The direct AAC-ELD encoder is not streaming")
    if (first["pid"] != second["pid"] or e0["generation"] != e1["generation"]
            or e0["bitrate"] != e1["bitrate"] or e1["packets"] <= e0["packets"]
            or f0["resets_since_init"] != f1["resets_since_init"]):
        raise ValueError("Encoder owner changed or no new packets arrived")
    if (not all(b["ready"] == 1 and b["eligible"] > 0 and b["cid"] and b["media"] for b in (b0, b1))
            or b1["eligible"] <= b0["eligible"] or b0["cid"] != b1["cid"] or b0["media"] != b1["media"]):
        raise ValueError("RTP boundary is not steadily accepting packets on one media stream")
    for snap in (first, second):
        if (fields(snap, "RTP trial:")["control"] != 1 or fields(snap, "Feeding:")["primer_remaining"]
                or fields(snap, "Clock:")["phase"] in (2, 3)
                or not fields(snap, "Feeding continuity (us):")["last_media"]):
            raise ValueError("Trial control is unavailable or the source is priming, clocking or idle")
    return second["pid"], e1["generation"]


def run(device, dest, arm):
    wire = dest / "wire.tsv"
    first = snapshot(device)
    if arm == "C" and "arm_policy" not in fields(first, "RTP trial:"):
        raise ValueError("This installed build does not support arm C")
    save(dest / "warm.json", first)
    with (dest / "watch.log").open("x", encoding="utf-8") as log:
        watch = subprocess.Popen([sys.executable, str(Path(__file__).with_name("watch_rtp.py")),
                                  "--device", device, "--seconds", "12", "--out", str(wire)],
                                 stdout=log, stderr=subprocess.STDOUT)
        try:
            time.sleep(1)
            before = snapshot(device)
            save(dest / "before.json", before)
            pid, generation = check_stream(first, before)
            if watch.poll() is not None:
                raise ValueError("HCI watcher exited before the trigger")
            boot = subprocess.check_output(["adb", "-s", device, "shell", "cat", "/proc/uptime"],
                                           timeout=5, text=True).split()[0]
            deadline = int(Decimal(boot) * 1000) + 4000
            command = f"{pid}:{generation}:{deadline}:{arm}"
            prop = arm_property(before)
            save(dest / "request.json", {"property": prop, "owner_scoped_command": command})
            try:
                subprocess.run(["adb", "-s", device, "shell", "setprop", prop, command],
                               check=True, timeout=5)
                time.sleep(3)
                after = snapshot(device)
                save(dest / "after.json", after)
            finally:
                restore_legacy_policy(device, prop, command, before)
            if watch.wait(timeout=30):
                raise ValueError("No HCI packet pairs captured; see watch.log")
        finally:
            if watch.poll() is None:
                watch.terminate()
                watch.wait(timeout=5)
    result = assess(before, after, read_wire(wire))
    if trial_policy(result["native"]) != ord(arm) - ord("A"):
        raise ValueError("Completed trial used another policy")
    result["arm"] = arm
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial")
    parser.add_argument("prefix", type=Path, help="Fresh directory for this arm; parent must exist")
    parser.add_argument("arm", choices=("A", "B", "C"),
                        help="A: unadjusted, B: Tahoe skip count, C: one fewer RTP skip")
    args = parser.parse_args()
    if args.prefix.exists():
        parser.error("Choose a fresh arm directory")
    args.prefix.mkdir(exist_ok=False)
    try:
        result = run(args.serial, args.prefix, args.arm)
    except (ValueError, KeyError, OSError, subprocess.SubprocessError) as error:
        result = {"arm": args.arm, "follow_on_status": "inconclusive", "follow_on_reason": str(error)}
    save(args.prefix / "result.json", result)
    print(json.dumps(result, indent=2))
    return 0 if passed(result) else 1


if __name__ == "__main__":
    raise SystemExit(main())
