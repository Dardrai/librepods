# AAC-ELD recovery follow-up

This change follows the Pixel218 fixes for bounded PCM catch-up. It addresses
two receiver-transition defects, improves the evidence retained after an audio
anomaly, and separates an optional RTP experiment from ordinary PCM catch-up.
It does not establish that the user's intermittent crackles have one cause.
The reported fault occurs with AAC-ELD both with and without Game Mode.

The code is based on Pixel218, commit
`f5d37325d246e31be07d5f112e8ee0b4d25bf168`. Pixel219 includes this follow-up
and the subsequent Ponytail audit fixes. Android CI checks the complete app
and produces the signed update; long-session device acceptance remains pending.

## Delay reports keep their actual receipt time

The Pixel17 and legacy native adapters previously forwarded a DelayReport to the
stock Bluetooth callback before assigning its receipt timestamp. If that
callback took time, a report received before an AACP target write could be
published with a timestamp after the write. A new serial plus that later time
could incorrectly satisfy the controller's post-write freshness check.

Both adapters now sample receipt time on hook entry. The later route/SCO
observation keeps its separate timestamp. An unavailable or backwards receipt
clock cannot provide fresh timing. Ownership and revision checks remain in
place; the legacy adapter also checks the report serial so an older outer
callback cannot overwrite a report delivered reentrantly.

The native regressions simulate the stock callback taking 20 ms across a target
write. They require the receipt to remain before the write and the observation
to be after it. They also cover nested reports and invalid clocks. These tests
fail against the previous adapter implementations.

This fixes the evidence used to confirm a transition. A fresh report still does
not establish settled buffer occupancy or acoustic latency.

## Zero clock work does not spend the finite-work budget

The 15 ms policy deliberately retains normal source cadence when a fresh valid
report is above target. Previously, it calculated a hypothetical correction and
applied the 500 ms work cap before returning that zero-work result. A high valid
report could therefore fail activation and initiate restoration even though the
policy requested no clock adjustment.

The zero-work decision now follows report/target validation and precedes the
finite-work limit. Freshness, ownership, active-route and native prerequisites
are unchanged. Other targets and explicit 150 ms restoration still reject
clock work above 500 ms. Tests cover a 526.0 ms report, the largest valid wire
value, invalid wire values, and the unchanged boundaries on the other paths.
The engine test checks that a cached high report cannot activate, a fresh one
at 15 ms causes no clock work or automatic restore, and explicit Off still
restores normally.

The 20–60 ms profiles continue to derive finite clock work from a fresh report.
Changing that policy globally would need a separate comparison; it is not part
of this fix.

## Recent callback evidence survives pause and resume

Lifetime counters and maxima cannot show whether a particular click coincided
with an incomplete read, a full slow read, catch-up expiry or a rejected packet.
The encoder now retains 32 recent anomalous callback spans. Each records:

- Start/end boot-clock time and encoder generation.
- Accepted-packet range, raw AU counters and sample-timestamp boundaries.
- Ordinary and optional read counts, requested/returned byte totals, and retained
  PCM/staged-AU bytes before and after the span.
- Maximum callback gap, due lag, PCM-read duration and callback work duration.
- The maximum callback-entry host packet queue and the source-clock mode.
- Flags for underflow, optional-read deferral, work-budget deferral, catch-up
  expiry, queue refusal, host discard, slow read, long work, late callback,
  deadline rebase, encoder failure, empty output or invalid supplied clock.

A read or callback taking at least 10 ms is recorded even if the PCM read was
complete. A callback is marked late when its input-timestamp gap exceeds 20 ms
or its media-deadline lag exceeds 10 ms. These are diagnostic thresholds; they
do not change scheduling or imply that a particular event was audible.

Consecutive callbacks with identical flags, generation and clock mode can
coalesce. Their read/byte counts are summed, timings and entry queues retain
maxima, and before/after fields bound the run. A normal callback separates runs.
Invalid/backwards time, a generation change, or a gap longer than one second
also prevents coalescing. The oldest span is replaced when the ring is full,
and the dump reports how many spans were overwritten. This is bounded evidence,
not an exhaustive recording of an entire listening session.

The recorder uses the existing encoder mutex and timing samples. It performs
no allocation, logging, additional clock reads or additional lock acquisition
in the audio callback. Init, feeding reset and cleanup do not clear its history.
The dump copies a coherent snapshot, releases the encoder lock, then formats it.
It retains no audio, peer identifiers or native pointers.

Empty output is flagged at the encoder result itself. The consecutive-empty
streak is not an event counter: a successful AU followed by an empty one can
leave that streak unchanged. The audit regression covers this mixed callback
so its empty result remains visible in the history.

Read `Recent callback anomalies` in the Apple AAC-ELD section of the Bluetooth
dump. Times use CLOCK_BOOTTIME microseconds where the host supplies that clock.
The queue field is a host packet-queue snapshot, not FMQ occupancy or earbud
headroom. The existing native recovery snapshot supplies separate FMQ evidence;
its independently loaded fields must not be joined to a historical event as if
they were sampled together. Diagnostic dumps can still wait behind encoder
work, so avoid continuous full dumps while measuring playback.

## Natural RTP correction requires evidence of producer shortage

The optional RTP trial formerly authorized a correction from elapsed encoder
output time and final media-channel quiet. Its existing regression deliberately
combined a nine-value outer skip with catch-up of retained PCM after a delayed
callback. That mixes receiver position advancement with delivery of the old
audio whose timing is being recovered.

Natural correction now additionally requires an observed ordinary incomplete
read, no retained partial PCM or staged AU before the successful read, the
first AU of the callback, no known recovery/deferred debt, and a callback within
the ordinary deadline tolerance. A complete slow read alone is insufficient:
this layer cannot distinguish a producer wait from lock contention.

The final decision also checks actual current callback entry and work against
the supplied boot-clock tick. Entry more than 2 ms late, unavailable/backwards
timing, or work consuming a normal 10 ms source slot rejects correction. A
previous zero read cannot authorize it after a slow successful read or encode.
That case retains ordinary PCM catch-up without also advancing receiver
accounting for the delayed audio.

The explicit A/B/C induced-gap arms bypass natural admission only when a
completed sample is within their 87–93 ms window. A sample outside that window
expires the arm and returns to the persistent natural policy. With that policy
off it requests no correction; with it on, all natural checks apply. Synthetic
tests preserve valid A/B/C comparisons and eligible zero-read starvation while
covering slow current work and partial PCM completing after the trial window.
They run with and without the optional native PCM reader. The dump records
natural candidates, suppressions and the last rejection reason. Normal release
builds still compile the trial out.

## Packet analysis covers Apple's grouped audio

The reviewed December Tahoe capture contains 2,098 RTP packets and 5,205 AUs,
all fitting a repeated four-byte header before each AU. Its selected Game Mode
window requests 60 ms and carries two 10 ms AUs per packet. It does not validate
15 ms acoustic latency or hours-long listening.

The [capture tools](tools/pixel-rtp-trial/README.md) now analyze one, two or three
AUs, preserve raw twelve-bit counters, and separately calculate the receiver's
eleven-bit continuity. They distinguish malformed framing from unavailable
captured bytes and compare both timestamp conventions using the prior packet's
grouping. The controlled single-AU trial assessor rejects known incompatible
grouping and observed inner/timestamp breaks instead of passing on outer RTP
continuity alone. Filtered evidence remains explicitly unknown.

An observed contradiction takes precedence over an unknown field: a captured
timestamp mismatch cannot be hidden by a missing AU counter, and available
fixed header tags are checked even when the remaining header is filtered.
Compatible observations of the same packet transition are merged without
treating payload completeness as a second physical event. Conflicting observed
values remain visible rather than being replaced by whichever row arrived last.

Only synthetic header/length fixtures are committed. The private capture and
its coded audio are not part of the repository. Neither this analysis nor the
receiver's support for both timestamp profiles justifies changing the runtime
wire format, sample-timestamp policy, encoder rate control or packet grouping.

## Validation and device comparison

All 30 native-eld CTest entries and the separate Pixel17 game-host test passed
locally with GNU 14, AddressSanitizer and UndefinedBehaviorSanitizer. Leak
checking was disabled because this execution environment runs under ptrace;
address/undefined-behavior checks and fixture allocation-balance assertions
remained active. All 31 capture-analysis Python tests also passed. The new
diagnostic dump's format strings passed a native syntax/format check.

The portable native suites cover receipt ordering, nested callbacks, invalid
clocks, bounded/coalesced event history, ordinary versus optional read context,
partial PCM conservation, trial admission and existing S16/Q31 behavior. The
Python suite covers packet framing, capture truncation, counter wrapping,
grouping transitions and controlled-trial rejection. The audit regressions add
mixed empty output, slow-current-work and expired-arm cases, independent observed
contradictions, partial-header tags, and compatible/conflicting duplicate
observations. Android/Kotlin tests and the complete APK verification gate run
in CI before release.

After that build, repeat long AAC-ELD playback with Game Mode off, then a fixed
15 ms target and pause/resume. Mark the time of any audible event and distinguish
a single click from sustained breakup. Compare its history with source/transport
evidence from the same generation. Continuous host counters cannot prove that
the receiver accepted or rendered every AU. The new history helps classify
events; it cannot recover audio that was already missing at the renderer.
