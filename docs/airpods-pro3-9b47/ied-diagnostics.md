# IED state, collection and processor diagnostics

This reference extends the [stem-input protocol](stem-input.md) with the supplied
Pro 3 / 9B47 firmware and two Probe 0.1.8 captures. It establishes a live IED
state stream, a current-state query, an optical/acceleration statistics report,
and an internal processor-ring snapshot. The Android preview exposes a
read-only view of the current state and matching incoming state messages.
Optical collection and processor snapshots remain research results.

## Evidence and provider binding

`E018` and `T018` identify the exact inputs in the
[diagnostic capture index](evidence/diagnostics/capture-index.json). Both use WX,
the LibrePods host profile, the established prime/reconnect experiment, and the
checked raw-forwarding setup. The original recordings and complete firmware are
not distributed. Selected native diagnostic messages, code evidence, hashes and
offline verifiers are in the [evidence directory](evidence/diagnostics/README.md).

| Capture | User-reported physical setup | Native result |
|---|---|---|
| E018 | Active left bud in ear; right bud on table | Fourteen automatic state messages; D9 returns `IN_EAR`; a populated optical interval |
| T018 | Active left bud; both buds on table | Automatic `TABLETOP` message; D9 returns `TABLETOP`; empty current optical interval |

These captures contain no action markers. Physical context comes from the
operator's later clarification, not a side bit or a timestamped placement event.
They cannot establish detection latency from insertion/removal or simultaneous
state observations from both buds.

Bind by the current connection, immutable provider generation, transport,
VendorID, exact descriptor, and matching location. The following numbers are
observations from these two connections, not permanent service IDs:

| Provider | Dynamic ID / generation | Location | Descriptor SHA-256 |
|---|---|---:|---|
| `ied` | 7 / 12 | 2 | `47121bd57a15da27cd92be6dd17403cdb672eaf830ea43c2b75efdac67f4a74e` |
| `analytics` | 3 / 8 | 2 | `a94deda9e75f623d47c81e3dd1628c98233c5391406b66088fa0fe115724c821` |
| `drvcomm` | 1 / 6 | 2 | `0e6ad4fb956d68bc2daab261359a41f6b0f8a0e1cbb888098273333ccdfa5afc` |

VendorID is 1452. Location 2 and WX metadata value 3 do not independently encode
physical left. All feature operations below use the existing
[WX feature framing](stem-input.md#feature-messages), report type 2. Report IDs,
internal message types, analytics families and AACP opcodes remain different
namespaces.

## Current IED state: feature GET D9

GET feature `D9` from the matched IED provider. A successful response contains
exactly two bytes: `D9 state`. The preserved report ID is part of the full reply.
Match provider identity, report ID, length and status; a nonzero status is not a
valid state value.

The firmware's enum table at RTPF `0x30e10` defines:

| Value | Name | Observed in these native captures |
|---:|---|---|
| 0 | `DISABLED` | No |
| 1 | `IN_EAR` | E018 event and GET |
| 2 | `IN_EAR_DETECT` | E018 and T018 events |
| 3 | `TABLETOP` | T018 event and GET |
| 4 | `IN_CASE_LID_CLOSED` | No |
| 5 | `IN_CASE_LID_OPEN` | No |
| 6 | `OFF_EAR` | No |
| 7 | `POCKET` | No |
| 8 | `IN_EAR_MAYBE` | E018 events |
| 9 | `IN_EAR_TWO_LEDS` | No |

The D9 getter loads algorithm byte `+8` at `0x4d88`. The shared getter writes it
to the report buffer at `+1` and returns a total length of two. This is a
classifier snapshot, not an independent physical measurement or the collection
active flag. Unknown state values should remain available as raw values.

E018 RX record 182436 returns `d9 01` at 395.522800 seconds. T018 RX 11702
returns `d9 03` at 84.350731 seconds. All times in this reference are relative
phone-monotonic packet observation times, not acoustic latency measurements.

The later [D9 setter investigation](off-ear-controls.md#ied-d9-is-state-injection-not-a-keep-awake-mode)
also establishes native SET `D9 state`. It applies a raw state's source rows
without disabling normal classification or adding a persistent override. GET
readback is not proof of sustained sensor activation, and this IED enum cannot
be substituted for Neo's mapped state when restoring an off-ear experiment.

### Reading the active provider in LibrePods

Open **Live signals → Stem sensors → In-ear detection** on a direct
Pro 3 / 9B47 connection with the expanded catalog. The viewer requires one
matching IED descriptor at the verified driver and relay location. The ear
label comes from the current primary role. A location number alone cannot
identify left or right.

With media, calls, microphone, motion and heart rate idle, tap **Read
current state** for a single feature GET. Only a matching D9 reply within
1.2 seconds can complete the pending request. A new provider or a change
of primary retires the reading. The manual result shows its age and does
not increase the input-report count. The viewer never sends a D9 setter,
starts collection or turns on driver forwarding. The existing raw stem
test is a separate action. These readings have no effect on automatic
playback, audio routing or wear detection.

On 13 December 2026 the signed Android preview read the active **right**
AirPod as `IN_EAR` (1). After both buds were placed on the table, two
separate reads of that same bud returned `IN_EAR_DETECT` (2) followed by
`TABLETOP` (3). Wearing only the left bud switched the primary from right
to left. LibrePods cleared the old result, retained 20 distinct services
and a new read returned `IN_EAR` (1) for the left bud. These are app
observations during a guided check, separate from the archived Probe runs.
The catalog label changed from WX 1 to WX 3. It does not identify the
message type of a particular feature reply.

The app neither changed forwarding settings nor requested an IED
collection. The raw stem counter stayed at zero. No spontaneous state
changes were seen in the viewer. This confirms standalone reads on this
pair. The test did not read back the firmware forwarding gate, time
physical transitions, or obtain independent readings for both ears at
the same time. A transient detecting state is insufficient to decide
whether to pause playback.

### Passive comparison with forwarding off

On 13 December 2026 the In-ear tab checked the bound driver's feature
82 with a GET. The driver returned 0 before removal and again on the
20-service catalog while both buds rested on a table. During removal
and reinsertion, the Pixel received 12 ordinary AACP 06 notifications,
including eight repeats. No WX field 7 inputs reached the viewer and it
sent zero D9 requests. This was a single pair and observation window.
An invalidated binding or a gap during a primary switch is outside its
coverage.

In a separate comparison, **Follow wear events** used 06 notifications
to trigger one read after a burst. Nine D9 requests received nine replies.
The left primary returned `IN_EAR_DETECT` on the table and a later
independent manual read confirmed that state. It then returned `IN_EAR`
on insertion while the right remained out. No unrequested detailed
report was observed. The ordinary pair statuses cover both buds, while
the detailed read is only for the current primary. A quiet sensor can
change between observations. Never infer the fine state from a repeat.

## Automatic IED state messages

The IED provider also publishes Input report 2 with this verified subtype:

| Offset | Size | Meaning |
|---:|---:|---|
| 0 | 1 | External HID report ID `02` |
| 1 | 1 | Internal message type `04` |
| 2 | 1 | Internal version `01` |
| 3 | 1 | Internal body length `10` hex, 16 bytes |
| 4 | 8 | Little-endian u64 firmware clock word |
| 12 | 8 | A second copy of the same clock word |
| 20 | 1 | Firmware state grouping |
| 21 | 1 | Full algorithm state from the same `+8` field as D9 |
| 22 | 1 | `_stateHint` from algorithm `+0x0a` |
| 23 | 5 | Zero-filled padding in this producer |

Offsets include the external report ID. Require the exact 28-byte
`02 04 01 10` form for this decoder and preserve other inputs as unknown.
The clock's physical unit, epoch and reconnect continuity have not been
established by this trace; retain its raw value and use host observation time
for capture chronology.

Grouping at byte 20 is **1 for full states 1 or 8, 3 for state 3, and 2 for
every other state**. It is not a reliable replacement for the detailed state or
a simple in/out Boolean. Hint is a separate byte, not part of the padding.

The producer at RTPF `0x428c` writes the two clock copies, grouping, state and
hint. The native publication adapter at `0x222d0` derives length as
`report[3] + 12`; another publication call explicitly passes 28 at `0x4380`.
The actual HID descriptor declares Input2 ReportSize `0x0530` bits × count 1,
plus the report ID: **167 bytes**. The descriptor shape and native producer
length differ. Do not silently pad this message to 167 bytes or generalize that
all descriptor sizes are maxima.

E018 contains five `IN_EAR_DETECT`, five `IN_EAR_MAYBE`, and four `IN_EAR`
events. T018 contains `IN_EAR_DETECT` at 32.349583 seconds and `TABLETOP` at
39.905014 seconds. Every recorded hint is zero. These messages already arrive
under the tested forwarding setup; decoding them does not require another
activation request.

### A state report is not necessarily a state transition

In the normal processing path, the worker publishes after an input when the
algorithm reports a change **or** the state hint is nonzero. The reviewed
optical path compares current and previous state. A pending hint is cleared
after processing.

The firmware also exposes native feature SET `EB value`, exactly two bytes
including the selector. The handler at `0x499c` accepts only values 0 and 1,
writes `_stateHint`, and immediately invokes the existing report producer for
either value. Therefore:

- `EB 00` can publish an unchanged state with hint 0.
- `EB 01` invokes the producer with hint 1 and leaves the hint pending for the
  normal input worker, which can invoke it again before clearing it. External
  delivery and packet count still depend on forwarding and concurrent input.
- Hint 0 alone does not prove an autonomous physical-state transition, and
  hint 1 has no established gesture or insertion/removal meaning.

Wrong length or value returns native handler status `0x2c2`. GET EB is
unsupported and returns native status `0x2c7`; there is no proved feature read
of the prior hint. These return values and SET effects are static firmware
findings, not captured EB transactions. Neither capture sends EB. This mapping
does not add an EB command to the Probe or imply a reversible hint experiment.

## Collection: IED SET E9/EA, analytics Input 0x0d

The complete native collection requests are **`E9 00`** to start a fresh
collection and **`EA 00`** to flush and stop it. They go to the IED provider;
the resulting summary comes from the separately bound analytics provider.

The inspected WX provider forwards these selectors to the native IED handler
without an HID-descriptor report-ID whitelist. The route is now supported by
native exchanges in both captures. A selector being absent from the HID
descriptor does not, by itself, prove this concrete provider rejects it; this
does not justify sending arbitrary selectors to unrelated providers.

E9 enqueues collection start on the existing algorithm object. EA enqueues
flush/stop. A SET reply therefore acknowledges its request handler, not
necessarily subsequent queue execution. The reply contains service/status,
not an echoed selector or transaction handle. Omitted status is zero under the
WX schema. Retain the acknowledgement as a candidate association and use the
native analytics summary as separate output evidence.

| Capture | E9 TX | EA TX | Native summary RX | Ordering |
|---|---:|---:|---:|---|
| E018 | 331.231856 s | 361.318230 s | 361.362362 s | Summary precedes EA acknowledgement within the same packet |
| T018 | 50.132830 s | 80.206372 s | 80.259871 s | EA acknowledgement precedes the summary in a separate packet |

The intervals are 30.086374 and 30.073542 seconds. They are host-request
intervals; no sample count or collection duration is transmitted in the result.

### Native summary layout

The analytics response is **HID report ID 0x0d**, total **85 bytes**. Its prefix
is `0d 52 00`: an 82-byte payload after the three-byte header. All numeric
fields below are little-endian IEEE-754 float32 values.

| Offsets | Values in order |
|---|---|
| 3, 7, 11, 15 | Optical A minimum, maximum, mean, population SD |
| 19, 23, 27, 31 | Optical B minimum, maximum, mean, population SD |
| 35, 39 | Acceleration axis 0 mean, population SD |
| 43, 47 | Acceleration axis 1 mean, population SD |
| 51, 55 | Acceleration axis 2 mean, population SD |
| 59, 63, 67, 71 | Per-sample clamped A/B ratio minimum, maximum, mean, population SD |
| 75–84 | Ten zero bytes in the traced producer and both captured summaries |

The optical input comes from `KadabraIEDRTP` and the calibrated Kadabra formats.
A is associated with the firmware's `LoWavelengthLED` baseline path; B with
`HiWavelengthLED`. The acceleration adapter converts three signed Q16.16 words
to floats. These mappings do not establish optical units, wavelengths in nm,
acceleration units, or physical axis orientation.

The ratio summarizes clamped per-sample divisions, including the firmware's
zero-denominator fallback. It is not the quotient of the published A/B means.
Preserve non-finite float bits if encountered; the two native summaries happen
to contain only finite floats.

Analytics report **ID 0x0d** is distinct from **family value 13 inside analytics
report 0x02**. The latter is the swipe-associated format in the earlier raw
captures. The firmware-derived broader analytics schema is retained with the
evidence; it does not turn a diagnostic report into an additional user gesture.

### B moments span collection history

A new algorithm allocation initializes B mean/M2/count, but E9/EA on the same
object preserve them. E9 restarts B minimum/maximum. Thus B's extrema and
moments can describe different collection histories. The reviewed ordinary
reset and enable paths do not clear those three moment fields either.

E018 demonstrates the consequence: B minimum −3.098700, maximum −0.939000,
mean −0.503720, and SD 9.398307. The mean is outside the current extrema.
Independent literal decoding matches the app bit-for-bit; clamping the values
would hide the actual firmware semantics. The outgoing report omits the retained
count needed to reconstruct a fresh-window B mean in general.

### Recognize an empty current optical interval

T018 returns these exact extrema: A and B minimum **24,565**, maximum **−100**;
ratio minimum **200**, maximum **−200**. They are constructor/reset seeds.
Accepted finite optical updates modify both channels' extrema before their
moments, so unchanged inverted seed pairs identify no accepted fresh optical
updates in the returned collection state.

A, ratio and all acceleration mean/SD fields are zero in that report. B mean
−1.2389912605 and SD 5.0979380608 remain nonzero from retained history. They
differ from E018's values; the two files do not establish all intervening
collections or algorithm-object history.

Display report receipt separately from current-window usability. A suitable
description is **“No accepted new optical samples in this interval.”** Do not
present reset extrema or zero moments as measured optical values. Zero
acceleration fields alone cannot establish its exact sample count: no count is
transmitted, and the SD helper returns zero for counts below two.

## State-dependent input policy

The new bounded trace connects state processing to the two IED input adapters.
The initialized policy tables are at RTPF file `0x381a0` and `0x381f0`, mapped
from RAM `0x20a001a0` and `0x20a001f0` by the image's explicit segment footer.
The [sampling proof](evidence/diagnostics/firmware/ied-sampling/FINDINGS.md)
records every row and the concrete apply/dispatch paths.

The optical adapter applies a row when its 12-byte configuration differs from
the cached row. When applied, initialized TABLETOP row 3 requests native Kadabra
report mode 0 using `50 00`. A change to native mode 0 selects the named
`kKadabraFSMEventStopScan` transition. This mode-zero path skips the optional
current/interval writes: it **does not send a zero SET52 interval**.

The same row selects accelerometer adapter mode 1 and requested interval 0.
When the requested interval changes, the adapter caches the new value and
submits the native interval update. Its callback rejects incoming reports while
its requested interval remains zero. This concerns the IED client's consumption, not proof
that the accelerometer is globally unavailable to other clients.

The ordinary initialized IN_EAR row instead selects optical report mode 1 with
interval word 31,250 and accelerometer mode 2 with interval word 20,000. Treat
these as native interval words; this pass does not assign physical time units.
Raw states `IN_EAR` and `IN_EAR_MAYBE` can select policy row 9 when the separate
DWR client mask is nonzero. D9/Input2 continue to report the raw state, so a
state value alone does not uniquely identify the active sampling policy. The
DWR acronym and any health-feature relationship remain unresolved.

**E9 opens statistics collection; it does not override source policy.** This
provides a concrete firmware mechanism consistent with the T018 empty optical
window. The capture records the resulting state and summary, not the internal
StopScan transaction or a physical power measurement. The initialized tables
live in writable RAM, and an adapter can update its cache even if a native
write fails. Runtime policy overrides, other clients, source readiness and
admission still matter. No host-side sampling override is implemented.

The [off-ear follow-up](off-ear-controls.md) reaudits T018's native Neo reports:
force/touch telemetry continues near 1 report/s after TABLETOP, with advancing
clock/counter and inactive processing state. Thus this IED input-policy result
must not be generalized to total sensor silence or global IMU shutdown.

## Driver feature GET 83

GET `83` from the matched `drvcomm` provider returns 33 bytes: report ID `83`
followed by eight little-endian u32 values. Each group describes one internal
processor communication ring.

| Offsets | Direction | Values in order |
|---|---|---|
| 1, 5, 9, 13 | RTP → RKOF | Committed write cursor, read cursor, capacity bytes, high-water bytes |
| 17, 21, 25, 29 | RKOF → RTP | Committed write cursor, read cursor, capacity bytes, high-water bytes |

| Capture / ring | Write | Read | Capacity | High-water |
|---|---:|---:|---:|---:|
| E018, RTP → RKOF | 21,644 | 21,644 | 32,740 | 1,948 |
| E018, RKOF → RTP | 436 | 436 | 1,504 | 364 |
| T018, RTP → RKOF | 24,172 | 24,172 | 32,740 | 1,948 |
| T018, RKOF → RTP | 1,124 | 1,124 | 1,504 | 364 |

The capacities match the pinned firmware initializers. The getter is non-atomic;
equal read/write values are not an atomic occupancy guarantee. A null ring
pointer can yield a zero group, and high-water reset time is not transmitted.
These values do not measure AAC buffering, acoustic latency, RF quality or
Bluetooth retransmissions.

## Ownership, cleanup and logging

E9 can reset an already active collection. No demonstrated feature GET exposes
its prior active flag; D9 does not. Repeated EA can emit old statistics. Keep
one deliberate interval on immutable provider identities, with E9 and EA each
sent at most once and no automatic retries on ambiguous replies. The current
captures establish output, not exclusive ownership of all firmware collection
state.

The established driver82 forwarding gate must remain available until the
analytics output has arrived or a bounded drain expires. On Stop, finish any
owned collection before restoring that gate. Retire queued work on provider
replacement or ambiguity; do not address cleanup to a reused numeric ID.

T018 preserves five raw cleanup SETs and five status-0 service replies: four
neorelay replies and one drvcomm reply. No final GET readback occurs. This
establishes acknowledged requests, not readback-confirmed restored values.
The Probe's terminal decoder was already stopped, so these acknowledgements
appear only in retained raw packet rows. A terminal acknowledgement decoder
must not restart setup or issue new requests.

E018 reaches the 128 MiB log cap at about 483.639 seconds, after its diagnostics
completed; its final cleanup is not observable. Its two locally counted dropped
records are not a Bluetooth-loss count or a complete count of the rejected
tail. Preserve original packets and low-rate lifecycle/marker records, reduce
redundant high-rate JSON, and reserve bounded space for diagnostic completion
and cleanup evidence.

## Firmware provenance and remaining work

The supplied RTPF image is 238,176 bytes, SHA-256
`5b244ab9ee55aa262be4f65dce41fe345fd2033e7ae37c35677e62fb9cce4dbb`.
RKOF is 2,546,848 bytes, SHA-256
`576004812545fab41dfe354e5fa24f9196e2bd751102c84ccb2b0d8e595d77dd`.
Code addresses above are raw file offsets in these exact images.

The RTPF `fwsg` footer at file `0x3a240` explicitly maps initialized DATA RAM
`[0x20a00000, 0x20a021ec)` to file `[0x38000, 0x3a1ec)`. Its memory extent
continues to `0x20a56bf0`, but the remainder is not file-backed. The independent
[mapping verifier](evidence/diagnostics/firmware/data-mapping/verify_mapping.py)
enforces that distinction; the footer is an image declaration, not observation
of a live loader or live RAM.

Remaining useful tests are marked wear-state transitions and active-bud handover,
physical unit/clock calibration, and bounded observation of other passive IED
subtypes. Native hint writes and input-policy changes remain static findings
unless separately captured. The two current captures contain no `comm` input
reports or analytics families 6/7/14; their absence does not prove those paths
are unavailable.

One additional static candidate is an IED Input2 producer with prefix
`02 0c 01 11`, total 29 bytes: internal type 12, version 1, an eight-byte clock
word and a 17-byte algorithm payload. Its concrete serialization and publication
path are in the [hint/subtype proof](evidence/diagnostics/firmware/ied-hints/FINDINGS.md).
No physical interpretation, activation command, or native delivery of this
subtype is established; retain it as an opaque subtype if it appears.
