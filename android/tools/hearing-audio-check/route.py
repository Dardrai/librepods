#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Read AudioFlinger text from stdin. Never echo device, process or track identifiers."""
import json
import re
import sys

# Keep only simple thread-level fields. Ignore track lists, history, devices and addresses.
FIELDS = {
    "Sample rate": ("hz", r"(\d+) Hz"),
    "HAL frame count": ("hal_frames", r"(\d+)"),
    "HAL buffer size": ("hal_bytes", r"(\d+) bytes"),
    "Channel count": ("channels", r"(\d+)"),
    "Channel mask": ("stereo_mask", r"0x0*(3) \(front-left, front-right\)"),
    "Last write occurred (msecs)": ("last_write_ms", r"(\d+)"),
    "Master volume": ("master_volume", r"(\d+(?:\.\d+)?)"),
    "Master mute": ("master_mute", r"(on|off)"),
    "Standby": ("standby", r"(yes|no)"),
    "Suspend count": ("suspended", r"(\d+)"),
    "Frames written": ("frames_written", r"(\d+)"),
}
EXPECTED = dict(hz=48000, channels=2, stereo_mask=3, hal_frames=480, hal_bytes=3840,
                hal="32_BIT", processing="32_BIT")


def outputs(lines):
    block = None
    for line in lines:
        if line.startswith("Output thread "):
            if block and block.get("a2dp"):
                yield block
            block = {}
        elif block is not None and line and line[0] != " ":
            if block.get("a2dp"):
                yield block
            block = None
        elif block is not None and line.startswith("  "):
            label, _, value = line[2:].partition(":")
            value = value.strip()
            if label == "Output devices":
                devices = re.findall(r"AUDIO_DEVICE_OUT_[A-Z0-9_]+", value)
                if any(d.startswith("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP") for d in devices):
                    block["a2dp"] = True
                    block["mixed_outputs"] = len(devices) != 1
            elif label in ("HAL format", "Processing format"):
                match = re.fullmatch(r"0x[0-9a-fA-F]+ \(AUDIO_FORMAT_PCM_(FLOAT|16_BIT|32_BIT|8_24_BIT|24_BIT_PACKED)\)", value)
                if match:
                    block[label.split()[0].lower()] = match[1]
            elif label in FIELDS:
                key, pattern = FIELDS[label]
                match = re.fullmatch(pattern, value)
                if match and len(match[1]) <= 20:
                    block[key] = (float(match[1]) if key == "master_volume" else
                                  int(match[1]) if match[1].isdigit() else match[1])
    if block and block.get("a2dp"):
        yield block


def summary(lines):
    routes = list(outputs(lines))
    active = [r for r in routes if r.get("standby") == "no"]
    if not routes:
        status = "no_a2dp_observed"
    elif len(active) != 1 or any("standby" not in r for r in routes) or active[0]["mixed_outputs"]:
        status = "idle_or_ambiguous"
    elif any(k not in active[0] for k in EXPECTED):
        status = "format_incomplete"
    elif not EXPECTED.items() <= active[0].items():
        status = "format_differs"
    else:
        status = "format_matches"
    return dict(status=status, a2dp_outputs=routes)


if __name__ == "__main__":
    print(json.dumps(summary(sys.stdin), allow_nan=False))
