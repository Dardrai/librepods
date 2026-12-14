# Pro 3 receiver reports and playback comparisons

[Android protocol reference](../../android/PROTOCOL.md) · [Case and UARP](case.md) · [Firmware evidence](../airpods-pro3-9b47/audio-transport.md)

MTIC assets arrive over UARP (`0x4F`). A receiver summary describes a
session and can arrive after Android stops playing. The app can compare
clean and faulty sessions. The summary alone cannot locate a single
glitch, establish its cause or measure acoustic latency.

## Collect comparable runs

1. Follow the [Live signals setup](../../android/README.md#live-signals).
   In **Playback**, enable **Keep diagnostic records** before starting music.
   Opening the view or changing the toggle does not request an asset.
2. In **Live signals → Playback**, mark a hitch, distortion or silence
   as it happens. For an uneventful run explicitly mark it clean before
   pausing. A later fault overrides a clean mark.
3. Wait for Android's Bluetooth playing-to-stopped transition before
   starting another run. A player pause can leave A2DP active.
4. Compare one marked fault and one explicitly clean run. Each needs
   one matching report. Keep control and UARP sessions, route, primary,
   model, side and role unchanged. Compare counts over the displayed
   durations. Noise control, Personalized Volume and conversation records
   are independent summaries.

### Association rules

For a single recognized stream 2, codec 3 audio row on the root, LibrePods
looks for a nearby Android A2DP playing-to-stopped interval. It requires a
witnessed start, a stable control session and primary, a complete asset and an
offer within 1 second after the observed stop. As a secondary check the raw
duration interpreted as seconds must agree within 1.5 seconds. These windows
are app heuristics. Android broadcast receipt, an accepted AVDTP Suspend and
the receiver's actual playback time are different observations. Cached or
unmatched reports remain visible without controlling playback or recovery.

The optional version 2 `marks` array retains up to 64 taps, including
unmatched taps. Each has a local `listeningId`, wall time, elapsed realtime
and an offset from the observed start. A matching `nearbyPlayback` entry
carries that ID. A clock disagreement over 250 ms invalidates timing.
The Android sender view reuses existing status receipts on a verified active
stream. It looks back up to three seconds for a host submission gap of at
least 15 ms and changes in expired 10 ms source slots. An observation older
than 500 ms cannot supply evidence for a new tap. Missing evidence is
unknown. Human reaction time can span several seconds. Neither host
submission gaps nor receiver counts establish radio delivery, acoustic
latency or the cause of an audible fault.

### Example from a direct Pixel 10 Pro XL connection

On 13 December 2026 a direct Pixel 10 Pro XL connection to Pro 3 on 9B47
produced two such reports during clean stereo AAC-ELD playback at 48 kHz.
Game Mode was reported by the listener. Both reports used stream 2 and
codec 3. All five timing correction bins were zero in both reports.

| Game Mode | Start to Suspend | Android playing interval | Offer after stop | Raw duration | Silent packets |
| --- | ---: | ---: | ---: | ---: | ---: |
| Off | 76.086 s | 76.079 s | 256 ms | 77 | 603 |
| On | 46.460 s | 46.451 s | 248 ms | 47 | 609 |

These are delayed summaries of two playback sessions. Report arrival
does not measure acoustic latency. A clean run cannot establish which
counters would identify a glitch. The MTIC asset arrives over UARP,
independently of the WX catalog reader.

## Receiver record formats

The [decoder](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/MticReceiverReport.kt)
requires an MTIC descriptor, exact model/event metadata, version 9.1.47.0,
matching embedded build and event, and the reviewed record size. For A3064
records, the connected A3063 or A3064 must report 9B47 and both side and
role must be known. An A3122 case can defer its active version reply while
sending telemetry. Both case version stamps must agree with 9B47 and any
conflicting version already reported by the case disqualifies the record.
Only show charge levels in 0–100% pairs with a valid component flag for buds.

| Model | Native event | Bytes | Report |
| --- | --- | ---: | --- |
| A3122 | `0x000f0001` | 61 | Charging session |
| A3064 | `0x00010000` | 595 | DSP and noise control |
| A3064 | `0x00100000` | 114 | Personalized Volume |
| A3064 | `0x00110001` | 451 | Receiver timing |
| A3064 | `0x00140000` | 141 | Charge management |
| A3064 | `0x00170000` | 111 | Connection events |
| A3064 | `0x00180000` | 107 | Conversation session |
| A3064 | `0x00190000` | 155 | Daily conversation summary |
| A3064 | `0x00220000` | 132 | Stem press, schema only for this build |
| A3064 | `0x00230000` | 141 | Swipe |

The five little-endian words at each of `0x55`, `0x5f`, `0x69` and `0x73`
remain in the export. [Other collector modes](../airpods-pro3-9b47/audio-transport.md#the-same-positions-carry-alternate-values-in-modes-4-and-5)
can reuse the first positions. Version 2 removes the unconditional PLC and
GAP labels. See the [timing replay](../airpods-pro3-9b47/audio-transport.md#receiver-timing-replay)
for the restricted interpretation of `0x73`.

## Capture and export

Capture defaults off. Copies stay in memory until a manual JSON export.
Unknown schemas may be retained and exported records can include identifiers.
A capture token and socket/session checks exclude retired writers. Clearing or
turning off capture discards all histories. Battery extraction from the normal
MTIC transfer runs independently.

| Diagnostic-copy limit | Bound |
| --- | ---: |
| Metadata section | 4 KiB |
| Payload | 64 KiB |
| Retained asset | 128 KiB / 64 rows |
| Archive | 1 MiB / 16 assets |
| JSON export | 4 MiB |
| Decoded summaries | 64 |
| Listening marks | 64 |

Version 2 keeps the original assets and adds `reports` with connection, route,
offer time and record index. A decoded summary can outlive its asset. Retiring
the connection marks old entries historical. Omission fields record skipped
sections or rows without changing transfer validation. Exported completion
indicates local validation before the accessory acknowledges completion.
Wall timestamps come from the host.

See [archive limits](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/MticDiagnostics.kt) and
[playback association](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/MticPlayback.kt).
