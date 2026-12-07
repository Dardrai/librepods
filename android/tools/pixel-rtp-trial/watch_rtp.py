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
           "gap_us", "rtp_high16", "timestamp_step", "au_step", "snoop_drops", "timestamp", "au",
           "previous_au_count", "au_count", "previous_au_valid", "au_valid",
           "previous_au_single", "au_single", "au_complete", "au_internal_gaps",
           "receiver_au_step", "receiver_au", "timestamp_samples_match", "timestamp_media_ms_match",
           "timestamp_host_ms_match")
COMPLETE_COLUMN = COLUMNS.index("au_complete")


def au_headers(payload, declared_size):
    """Inspect repeated Apple headers without retaining the coded bytes.

    A filtered capture may still contain every header, including the last AU's
    header without its coded bytes. Keep header validity and payload completeness
    separate. None means the capture cannot establish the remaining layout.
    """
    result = {"au": None, "count": None, "valid": None, "single": None,
              "complete": int(len(payload) == declared_size), "internal_gaps": None}
    if declared_size < 4 or len(payload) > declared_size:
        result["valid"] = 0
        return result
    offset = 0
    counters = []
    while offset < declared_size:
        if declared_size - offset < 4:
            result["valid"] = 0
            return result
        # A filtered size word does not erase an already observed invalid tag.
        if ((len(payload) > offset and payload[offset] >> 4 != 11)
                or (len(payload) > offset + 2 and payload[offset + 2] >> 4 != 1)):
            result["valid"] = 0
            return result
        if len(payload) < offset + 4:
            return result
        counter, length = struct.unpack_from(">HH", payload, offset)
        size = length & 4095
        if counter >> 12 != 11 or length >> 12 != 1 or not size or offset + 4 + size > declared_size:
            result["valid"] = 0
            return result
        counters.append(counter & 4095)
        if len(counters) == 1:
            result["au"] = counters[0]
            result["single"] = int(4 + size == declared_size)
        if len(counters) > 3:
            result["valid"] = 0
            return result
        offset += 4 + size
    result.update(count=len(counters), valid=1,
                  internal_gaps=sum((b - a) & 2047 != 1 for a, b in zip(counters, counters[1:])))
    return result


def timestamp_consistency(step, gap_us, outer_step, receiver_step, previous, current):
    """Return comparison flags, not a claim about the receiver's live clock mode."""
    host_ms = int(abs(step * 1000 - gap_us) <= 2000) if step is not None else None
    coherent = (step is not None and outer_step == 1 and previous["valid"] == 1
                and current["valid"] == 1 and not previous["internal_gaps"]
                and not current["internal_gaps"] and receiver_step == previous["count"])
    if not coherent:
        return None, None, host_ms
    count = previous["count"]  # The first current AU follows all AUs in the previous packet.
    return int(step == 480 * count), int(abs(step - 10 * count) <= 2), host_ms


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
        if length != 5 + acl_bytes or acl_bytes != l2cap_bytes + 4 or len(body) < 15:
            # A fragmented/unreadable media record breaks the sequence of witnessed neighbors.
            # Filtering changes captured length, not original H4+ACL packet length.
            # A mismatched original length is not evidence of valid hidden AU bytes.
            previous.pop(stream, None)
            continue
        if l2cap_bytes < 16:
            previous.pop(stream, None)
            continue
        if body[9] != 0x80 or body[10] & 0x7f != 0x60:
            previous.pop(stream, None)
            continue
        seq, high = struct.unpack_from(">HH", body, 11)
        ticks = struct.unpack_from(">I", body, 13)[0] if len(body) >= 17 else None
        layout = au_headers(body[21:], l2cap_bytes - 12)
        au = layout["au"]
        prior = previous.get(stream)
        previous[stream] = (stamp, seq, ticks, layout, drops)
        if prior is None or stamp < prior[0]:
            continue
        old_stamp, old_seq, old_ticks, old_layout, old_drops = prior
        old_au = old_layout["au"]
        tick_step = (ticks - old_ticks) & 0xffffffff if old_ticks is not None and ticks is not None else None
        raw_step = (au - old_au) & 4095 if old_au is not None and au is not None else None
        receiver_step = raw_step & 2047 if raw_step is not None else None
        gap = stamp - old_stamp
        yield (stamp - EPOCH_US, *stream, old_seq, seq, (seq - old_seq - 1) & 65535,
               gap, high, tick_step, raw_step, drops - old_drops, ticks, au,
               old_layout["count"], layout["count"], old_layout["valid"], layout["valid"],
               old_layout["single"], layout["single"], layout["complete"], layout["internal_gaps"],
               receiver_step, au & 2047 if au is not None else None,
               *timestamp_consistency(tick_step, gap, (seq - old_seq) & 65535,
                                      receiver_step, old_layout, layout))


def merge_edges(samples, observed):
    """Coalesce compatible copies of a witnessed pair; retain conflicting copies."""
    for row in observed:
        # Time, ACL, CID and both RTP sequence numbers identify the same pair.
        copies = samples.setdefault(row[:5], [])
        for index, prior in enumerate(copies):
            if all(column == COMPLETE_COLUMN or a is None or b is None or a == b
                   for column, (a, b) in enumerate(zip(prior, row))):
                copies[index] = tuple(max(a, b) if column == COMPLETE_COLUMN
                                      else b if a is None else a
                                      for column, (a, b) in enumerate(zip(prior, row)))
                break
        else:
            copies.append(row)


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
    samples = {}
    errors = 0
    if args.file:
        for path in args.file:
            merge_edges(samples, edges(path.read_bytes()))
    else:
        deadline = time.monotonic() + args.seconds
        while time.monotonic() < deadline:
            started = time.monotonic()
            for suffix in ("", ".last"):
                name = "/data/misc/bluetooth/logs/btsnooz_hci.log" + suffix
                try:
                    data = subprocess.check_output(["adb", "-s", args.device, "exec-out",
                                                    "su", "-c", "cat " + name], timeout=4)
                    merge_edges(samples, edges(data))
                except (ValueError, subprocess.SubprocessError) as problem:
                    errors += 1
                    print(f"{name}: {problem}", file=sys.stderr)
            time.sleep(max(0, min(deadline - time.monotonic(), 1.5 - (time.monotonic() - started))))
    observed = [row for copies in samples.values() for row in copies]
    with args.out.open("x", encoding="utf-8", newline="") as out:
        writer = csv.writer(out, delimiter="\t")
        writer.writerow(COLUMNS)
        writer.writerows(sorted(observed, key=lambda row: row[:5]))
    print(f"{len(observed)} observed packet pairs, {errors} read failures; {args.out}")
    return 0 if samples else 1


if __name__ == "__main__":
    raise SystemExit(main())
