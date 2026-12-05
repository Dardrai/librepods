"""Observe RTP sequence transitions in the Pixel's existing HCI snoop. No audio is saved."""
import argparse
import csv
import struct
import subprocess
import sys
import time
from pathlib import Path


HEADER = b"btsnoop\0" + struct.pack(">II", 1, 1002)
EPOCH_US = 0x00DCDDB30F2F8000
COLUMNS = ("utc_us", "acl", "cid", "previous_seq", "sequence", "skipped",
           "gap_us", "rtp_high16", "timestamp_step", "au_step", "snoop_drops", "timestamp", "au")


def edges(data):
    """Only report neighboring media records witnessed together in one ring snapshot."""
    if data[:16] != HEADER:
        raise ValueError("Expected an HCI H4 btsnoop file")
    previous = {}
    offset = 16
    while offset + 24 <= len(data):
        length, captured, flags, drops, stamp = struct.unpack_from(">IIIIQ", data, offset)
        offset += 24
        if captured > length:
            raise ValueError("Invalid btsnoop record size")
        if offset + captured > len(data):
            break  # The writer may be filling the last record.
        body = memoryview(data)[offset:offset + captured]
        offset += captured
        if flags & 1 or (body and body[0] != 2):
            continue
        if len(body) < 3:
            previous.clear()  # The capture does not identify which outgoing handle is missing.
            continue
        handle = struct.unpack_from("<H", body, 1)[0]
        if handle >> 12 not in (0, 2):
            continue
        if len(body) < 9:
            previous = {stream: prior for stream, prior in previous.items() if stream[0] != (handle & 0x0fff)}
            continue
        acl_bytes, l2cap_bytes, cid = struct.unpack_from("<HHH", body, 3)
        stream = (handle & 0x0fff, cid)
        if acl_bytes != l2cap_bytes + 4 or len(body) < 15:
            # A fragmented/unreadable media record breaks the sequence of witnessed neighbors.
            previous.pop(stream, None)
            continue
        if l2cap_bytes < 16:
            continue
        if body[9] != 0x80 or body[10] & 0x7f != 0x60:
            continue
        seq, high = struct.unpack_from(">HH", body, 11)
        ticks = struct.unpack_from(">I", body, 13)[0] if len(body) >= 17 else None
        au = None
        if len(body) >= 25:
            counter, size = struct.unpack_from(">HH", body, 21)
            if counter >> 12 == 11 and size >> 12 == 1 and (size & 4095) == l2cap_bytes - 16:
                au = counter & 4095
        prior = previous.get(stream)
        previous[stream] = (stamp, seq, ticks, au, drops)
        if prior is None or stamp < prior[0]:
            continue
        old_stamp, old_seq, old_ticks, old_au, old_drops = prior
        yield (stamp - EPOCH_US, *stream, old_seq, seq, (seq - old_seq - 1) & 65535,
               stamp - old_stamp, high,
               (ticks - old_ticks) & 0xffffffff if old_ticks is not None and ticks is not None else None,
               (au - old_au) & 4095 if old_au is not None and au is not None else None,
               drops - old_drops, ticks, au)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    source = p.add_mutually_exclusive_group(required=True)
    source.add_argument("--device", help="ADB serial of the target Pixel")
    source.add_argument("--file", type=Path, nargs="+", help="Inspect existing btsnoop files offline")
    p.add_argument("--seconds", type=int, default=30)
    p.add_argument("--out", type=Path, required=True, help="New TSV file for packet metadata")
    args = p.parse_args()
    if not 1 <= args.seconds <= 600:
        p.error("--seconds must be 1..600")
    samples = set()
    errors = 0
    if args.file:
        for path in args.file:
            samples.update(edges(path.read_bytes()))
    else:
        deadline = time.monotonic() + args.seconds
        while time.monotonic() < deadline:
            started = time.monotonic()
            for suffix in ("", ".last"):
                name = "/data/misc/bluetooth/logs/btsnooz_hci.log" + suffix
                try:
                    data = subprocess.check_output(["adb", "-s", args.device, "exec-out",
                                                    "su", "-c", "cat " + name], timeout=4)
                    samples.update(edges(data))
                except (ValueError, subprocess.SubprocessError) as problem:
                    errors += 1
                    print(f"{name}: {problem}", file=sys.stderr)
            time.sleep(max(0, min(deadline - time.monotonic(), 1.5 - (time.monotonic() - started))))
    with args.out.open("x", encoding="utf-8", newline="") as out:
        writer = csv.writer(out, delimiter="\t")
        writer.writerow(COLUMNS)
        writer.writerows(sorted(samples, key=lambda row: row[:5]))
    print(f"{len(samples)} observed packet pairs, {errors} read failures; {args.out}")
    return 0 if samples else 1


if __name__ == "__main__":
    raise SystemExit(main())
