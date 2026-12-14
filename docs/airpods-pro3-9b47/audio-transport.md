# Audio telemetry: the 9B47 MTIC route to the host

**12 December follow-up.** A wider survey located four complete 9B47 audio
reports. [Receiver timing replay](#receiver-timing-replay) compares these
reports with the packet numbers. The original single capture below remains
a negative control.

The installed AirPods Pro 3 / **9B47** audio-quality exporter packages a shared
quality snapshot as a **MTIC telemetry asset over UARP**. Its `dwn0` collection
branch supplies decoder histograms; modes `4` and `5` use alternate fields in
the same positions. The supplied **iOS 27.0.1 /
24A446** `bluetoothd` carries UARP bidirectionally over **AACP opcode `0x4f`**
and forwards it across an XPC boundary. The existing **Tahoe 25G342** capture
contains **18 complete MTIC transfers on the normal paired AACP connection**.

The particular audio-quality record is **native metric `0x11`, version `1`**,
combined metadata **`0x00110001`**, with a **451-byte payload**. That record is
**absent from the supplied capture**. The firmware producer, phone transport
and actual Mac MTIC exchange are established separately; successful delivery
of the audio-quality record on Android remains to be demonstrated.

This reference records the **9 December 2026** transport follow-up. It extends
[audio runtime](audio-runtime.md) and supplies an implementation target without
changing the app, building an APK, sending diagnostic commands or measuring new
audio behavior. The [evidence bundle](evidence/audio-transport/README.md)
contains pinned inputs, bounded code, sanitized transfer receipts and offline
verifiers. Original binaries, full telemetry payloads and private captures are
not published.

The later [source-clock correction carrier follow-up](audio-utp-carrier-and-completion.md)
traces a separate selector5/16-byte message through copied queues and the normal
channel6 drain into **UTP over AAP logical service16**. Original serialization
produces `04 00 10 00 03 00 06 05` plus the payload at the lower L2CAP input;
descriptor `13 22` remains metadata. Cold registration source selects PSM0x1001,
but peer identity, final lower headers and host delivery remain unresolved.
Local queue availability or a local send error can reach the installed
status-independent credit callback, so credit is not a delivery measurement.
This route is separate from the captured MTIC assets and service4 opcode table.

The subsequent [enablement follow-up](audio-enablement.md) resolves the remote
SDP input and ordinary stream-teardown trigger, distinguishes solicitation from
measurement, and records the unknown-record discard boundary in its pinned
historical app revision.
The **11 December 2026** [collector-mode correction](evidence/protocol-audit-20261211/mtic/FINDINGS.md)
qualifies the histogram interpretation below with exact branch/copy evidence
and an offline replay of the actual collector instructions.
The [next mode-source trace](clock-and-sensor-followup.md#3-alternate-telemetry-modes-now-have-receiver-identities)
identifies the alternate receivers as ULLA and ULLA Lite and closes the cached
mode's producer. It does not establish a reliable discriminator in a delivered
audio record.
The **12 December 2026** [Android implementation audit](evidence/audio-service-periodic-20261212/implementation-contract/FINDINGS.md)
records optional bounded retention/export already present at `f47e29a`, together
with the current parser's missing collection-provenance check.

## 1. The route and its evidence boundaries

| Stage | Established evidence | Remaining boundary |
| --- | --- | --- |
| DSP to quality snapshot | The `dwn0` branch copies four PLC and four GAP bins; modes `4`/`5` put alternate values in the same positions | The producing branch must be established before assigning histogram meanings; a reliable on-record mode discriminator is unproven |
| Quality snapshot to asset | The installed provider uses native ID `0x11`/version `1`; scheduler and UARP read callback define a 451-byte MTIC payload | The [follow-up](audio-enablement.md) traces the normal teardown trigger; live eligibility and shared-cache freshness remain unobserved |
| Earbud to Apple host | Existing Mac capture has 18 complete MTIC transfers over AACP `0x4f` | None has native type `0x00110001` |
| iPhone transport | iOS `bluetoothd` receives and sends `0x4f`, bridging UARP bytes to XPC | The MTIC decoder beyond that XPC boundary is not traced |
| LibrePods reuse | The existing session supports battery extraction and optional bounded diagnostic retention/export | Live receipt of the target row is unobserved; the current audio parser labels fields without proving the producing collection mode |

The data path supported by those pieces is:

```mermaid
flowchart TD
  A["dwn0 PLC and GAP histograms"] --> B["RKOF audio-quality snapshot"]
  G["Modes 4 and 5 alternate fields"] --> B
  B --> C["Native 0x11 / version 1 MTIC asset"]
  C --> D["UARP over AACP 0x4f"]
  D --> E["iOS bluetoothd"]
  E --> F["UARPDataOverAACP XPC event"]
```

The diagram combines static producer/host evidence with captured transport.
It does not represent a newly captured end-to-end audio-quality report.

## 2. A concrete decoder target

SBD1 proxies `0x1b3` and `0x1b4` forward to decoder properties `0x262` and
`0x263`. RKOF collector `0x135cec` reads eight bytes from each in its `dwn0`
branch. Callback `0x10a8bc` copies those two four-bin arrays into a 72-byte
native audio-quality snapshot. Its request and completion are internal events,
not commands an Android app can send directly.

Provider `0xe00c8` copies that snapshot into an intermediate report. The
installed adapter `0xe00be` removes 29 bytes of intermediate prefix and submits
a **370-byte body**, using its own registered native ID `0x11`. Parent logger
`0xd1f3c` supplies version 1 and creates a 461-byte queued native entry. The
UARP asset reader `0xd4a1c` returns bytes starting ten bytes into that entry:

```text
MTIC payload length = 370-byte body + 91-byte native prefix - 10 skipped bytes
                    = 451 bytes
Quality body offset = 91 - 10 = 81 = 0x51
```

The MTIC metadata TLV `0x20158201` carries combined type/version as big-endian
bytes **`00 11 00 01`**. The native words below are **little-endian unsigned
16-bit integers**. Container and payload endianness must be handled separately.
The histogram names in this table apply to the **`dwn0` branch**.

| Field | Offset within the decoded 451-byte payload | Representation |
| --- | --- | --- |
| Native quality body | `+0x51` | Start of the 370-byte body |
| PLC bins 0–3 | `+0x55`, `+0x57`, `+0x59`, `+0x5b` | Four `uint16le` values |
| Following PLC structure slot | `+0x5d` | Not populated by the traced DSP histogram copy |
| GAP bins 0–3 | `+0x5f`, `+0x61`, `+0x63`, `+0x65` | Four `uint16le` values |
| Following GAP structure slot | `+0x67` | Not populated by the traced DSP histogram copy |

These are offsets into **one descriptor's decoded payload**. They are not
offsets into a Bluetooth packet, the UARP range-response body or the complete
SuperBinary asset. Require the firmware/model scope, MTIC tag, native type,
version and payload length together to recognize the reviewed record family.
Those checks alone do not establish that the words are `dwn0` histograms.

### The same positions carry alternate values in modes 4 and 5

Collector `0x135cec` obtains a mode and chooses a different source for modes
`4` and `5`. Mode `4` reads a 56-byte property-`0x132` reply from graph component
`0x64756c6c` (`dull`); mode `5` reads a 20-byte reply from `0x64756c74` (`dult`).
The [installed proxy bindings](evidence/protocol-followup-20261211/mtic/FINDINGS.md)
identify `dull` as the ULLA receiver and `dult` as the ULLA Lite receiver.
Neither branch reads the `dwn0` PLC/GAP histogram properties. The callback
copies the resulting fields into the same shared quality-cache positions
without checking the mode.

Let `R[n]` denote the little-endian 32-bit word at byte offset `n` of that
mode's property reply. `low16` means truncation to the low 16 bits.

| Decoded MTIC position | Mode `4` value | Mode `5` value |
| --- | --- | --- |
| Four words at `+0x55`, `+0x57`, `+0x59`, `+0x5b` | All zero | All zero |
| `+0x5f` | `low16(R[0x20])` | `low16(R[0x04])` |
| `+0x61` | `low16(R[0x24])` | `low16(R[0x08])` |
| `+0x63` | `low16(R[0x28] + R[0x2c])` | `low16(R[0x0c] + R[0x10])` |
| `+0x65` | Literal zero | Literal zero |

The actual collector/callback replay verifies these copies and narrowing. The
common provider supplies the established payload offsets; the replay does not
execute UARP delivery. This pass does not prove a live mode-`4`/`5` MTIC offer
or resolve their complete counter semantics. It does establish that the shared
cache and copy methods do not provide one unconditional histogram schema.

Keep these words unlabeled until a trustworthy mode discriminator or other
evidence establishes `dwn0` provenance for the particular record. The fetched
mode is not copied by this snapshot callback, but this local omission does not
prove that every other field in the complete payload lacks a discriminator.
Zeros in the apparent PLC slots cannot independently prove zero concealment.

The subsequent mode-source trace follows internal audio-mode request types
`3` and `4` to cached sequence modes `4` and `5`, respectively. The accepted
setter copies the configuration before its later transition/application work,
so reading that cache alone does not establish synchronized physical state at
the sample instant. Existing stream-type and codec-related cache bytes occupy
native payload `+0x51/+0x52`; neither is yet proved to be a collector-mode tag.
Keep request type, cached sequence mode and stream type as separate namespaces.

### Interpretation once dwn0 provenance is established

The collector also reads scalar PLC/GAP counters, but the callback above does
not copy them. This proves export of the histograms, not of those scalar
counters. The adjacent fifth slots must remain unassigned; their appearance in
an older host schema is insufficient to identify their meaning or every writer.

The [previous decoder analysis](audio-runtime.md#plc-histogram-bucket-3-is-ambiguous-without-its-input)
still governs interpretation: bins represent run lengths `1`, `2–3`, `4–7`,
and `0 or 8+`. The GAP path excludes zero; the PLC path can reach the last bin
with zero attempts. The words saturate, and the traced local `prme → runn`
transition resets the statistics. These are not simple counts of lost Bluetooth
packets, and a future UI should not turn them into a loss percentage without a denominator
and a proven collection interval.

The assembler accepts event halfword `0x4153` and subtype byte `0x15` or `0x17`.
The [stream-lifecycle follow-up](audio-enablement.md#3-audio-stream-teardown-requests-the-snapshot)
traces their provenance to A2DP and HFP teardown respectively. This does not
equate every UI pause, track change or disconnect with that normal lifecycle.

**Proof:** [DSP-to-MTIC findings](evidence/audio-transport/dsp-route/FINDINGS.md),
[bounded code](evidence/audio-transport/dsp-route/bounded-proof.txt),
[layout receipt](evidence/audio-transport/dsp-route/verification.json), and the
superseding [mode-dependent field interpretation](evidence/protocol-audit-20261211/mtic/FINDINGS.md)
with [actual-instruction replay results](evidence/protocol-audit-20261211/mtic/replay-results.json).

## 3. How the host actually fetches an MTIC asset

The capture establishes L2CAP PSM **`0x1001`** for the paired AACP channel.
Its CIDs are negotiated session-local values, not constants for a new client.
The AACP envelope contains type 4, service 4, little-endian opcode `0x4f`,
a little-endian UARP byte length, then the opaque UARP message.

Inside that envelope, the UARP header has big-endian 16-bit type, body length
and sequence fields. Downstream type `0x1b` adds a big-endian endpoint number
and another complete UARP message. The observed exchange is:

| UARP type | Direction | Captured operation |
| --- | --- | --- |
| `0x05` | Accessory to host | Offer a MTIC asset, including asset ID, version, byte size and number of parts |
| `0x0d` | Host to accessory | Echo/accept the offered asset |
| `0x06` | Host to accessory | Read an asset range by ID, byte offset and requested length |
| `0x07` | Accessory to host | Return status, matching range information and bytes |
| `0x09` | Host to accessory | Complete the asset, result 1 |
| `0x0f` | Accessory to host | Acknowledge completion, result 1 |

This is an asset transfer. The host pulls ranges after an accessory offer; the
capture does not establish a command that requests a fresh PLC measurement.

The reconstructed files use a 44-byte SuperBinary header and 40-byte payload
descriptors. Each observed descriptor has model/type metadata followed by its
native payload. The verifier checks all lengths, descriptor bounds, section
overlaps, matching requests, complete coverage and completion exchanges.

### Captured inventory

There are **12 root-endpoint assets and six through downstream endpoint 2**,
with **74 range responses** covering all **5,127 asset bytes**. Every asset has
one MTIC payload with model metadata `A3064`. No physical side is inferred from
endpoint 2 alone.

| Native event type | Native payload bytes | Count |
| --- | ---: | ---: |
| `0x00010000` | 595 | 2 |
| `0x00140000` | 141 | 2 |
| `0x00160000` | 90 | 1 |
| `0x00170000` | 111 | 11 |
| `0x001e0000` | 191 | 2 |
| **Target `0x00110001`** | **451** | **0** |

The root endpoint's first asset is offered in frame 3222, accepted in 3340,
completed by the host in 3484 and acknowledged in 3500. These are frames from
the existing supplied Mac recording. They establish real transport behavior,
not iPhone runtime behavior or delivery of the missing audio row.

The same capture has no controller-tunnel selectors `8/16`, legacy analytics
selector `0x400`, or AACP opcode `0x50` on the established type-4/service-4
channel. Its normal WX traffic uses another selector entirely.

**Proof:** [capture findings](evidence/audio-transport/capture/FINDINGS.md),
[per-asset/range receipt](evidence/audio-transport/capture/mtic-evidence.json),
[metadata-only reproducer](evidence/audio-transport/capture/verify_mtic.py).

## 4. The compiled iPhone bridge

The iOS AACP receive switch passes opcode `0x4f` data through its registered
callback, a queued receive event and a device-UUID lookup. The concrete bridge
then sends XPC event **`UARPDataOverAACP`**, with fields **`kUARPDeviceUUID`** and
**`kUARPData`**. The reverse XPC handler consumes those fields and calls the
AACP `0x4f` serializer. This is a bidirectional transport, not merely a logger
string that happens to mention UARP.

The bridge is connected to the endpoint named `com.apple.BTServer.le`; reverse
path errors refer to BTLEServer. That endpoint name does not make this outer
transport BLE GATT: the observed outer transport is the paired AACP L2CAP
channel. The process which interprets MTIC beyond the XPC boundary remains
outside this trace.

The iOS transport-support predicate requires the OS feature
`BluetoothFeatures/AACPTransportForUARP` and a device-object validity/bit test:
byte `+0x4ed == 1`, then bit 3 of byte `+0x50e`. These are **object offsets**.
The wire field that populates them was not traced, so they are not documented
as a DID packet offset or a new advertised capability bit. The predicate is
shown gating the transport-change notification; this trace does not establish
that it guards every individual send or receive operation.

This evidence comes from an iOS binary. It does not depend on assuming that
the Intel Mac capture exposes every Apple-silicon feature.

**Proof:** [iOS host findings](evidence/audio-transport/host-route/FINDINGS.md)
and [bounded bridge instructions](evidence/audio-transport/host-route/bounded-proof.txt).

## 5. Runtime eligibility and older logging controls

The audio provider's eligibility callback reads global RAM byte `0x2000b393`.
Its initialized value is one, but a peer-property update can replace it. The
traced predicate accepts these exact pairs:

| Peer-structure source byte | Vendor halfword | Result |
| ---: | ---: | ---: |
| 1 | `0x004c` | 1 |
| 2 | `0x05ac` | 1 |
| Other combinations | Other values | 0 |

An existing positive classification cached in the peer record bypasses that
re-evaluation. The predicate is an **Apple-pattern peer-vendor test**. The
numeric tests and flow to the provider gate are proved. The later
[Device ID SDP trace](audio-enablement.md#2-device-id-sdp-supplies-the-peer-gate)
resolves the remote parser chain; cache reset and multipoint ownership remain
unresolved.
Consequently, a host-profile label, negotiated AACP feature mask or successful
battery-health transfer alone does not establish eligibility for this audio
provider. The live value under the user's Android connection is unknown.

### The legacy audio logger is a different representation

iOS also retains a parser for AACP `0x17`, selector `0x400`, record type 4,
subtype `0x1e`. It names PLC, GAP, malformed-packet and overwait histograms,
with five unsigned halfwords in each host structure. The intermediate 9B47
assembly buffer has matching PLC/GAP offsets, which makes this a useful
cross-check. However, the installed adapter discards the old subtype argument,
removes the prefix and selects native metric `0x11` for MTIC. The legacy layout
does not define the current asset payload.

Normal legacy log controls use selector **`0x200`** and a six-byte body
`[command, device, module, submodule, type, level]`. Command 8 is named
**Enable Limited Logging**, and command 9 **Disable Limited Logging**.
Firmware confirms that command 8, when its production-related predicate
permits this path, enters state 2 and writes **`log_stat`**; command 9 clears
state 2 to 0. The selector dispatcher also treats body byte-4 values 5 and 8
specially, so the command number alone is not a universal six-byte activation
packet. Initialization reads the setting back.
Lifecycle cleanup depends on additional conditions and an owner identity.
These controls must not be presented as automatically temporary subscriptions.

No causal link proves that command 8 activates the current MTIC audio metric.
Likewise, control ID `0x09`, sometimes named Debug Get Data, reaches the default
return path in the installed 9B47 handler. No tested “enable audio stats”
packet follows from either name.

**Proof:** [peer gate and logging state](evidence/audio-transport/normal-subscription/FINDINGS.md),
[host logging parser and command names](evidence/audio-transport/host-route/FINDINGS.md).

## 6. Controller diagnostics and PERF_STATS remain separate

The compiled firmware has a bidirectional controller-command tunnel in AACP
`0x17`, accepting selectors **8 or 16** and responding on selector **8**. Those
values differ from RemoteHID `0x800` and WX `0x100000`. The tunnel can represent
the internal controller statistics commands already identified as vendor HCI
`0xfe09` and `0xfe0b`, and their successful responses can be serialized back
onto the AACP connection.

A production-related predicate runs before request parsing and blocks the
tunnel when nonzero. Its value on the user's retail buds is unobserved, and
no override or request was attempted. This establishes a compiled bridge,
not an ordinary retail-phone statistics API. The commands retain their
[consuming read semantics](audio-runtime.md#4-controller-statistics-reads-can-clear-or-consume-state).

The phone's AACP **`0x50` / PERF_STATS** receiver instead decodes connection,
boot, A2DP setup and SCO setup records. Their payload sizes are 9, 11, 8 and
8 bytes respectively. They are not the decoder PLC histograms; timing units
and a request which triggers them were not established. The prior 9B47 incoming
default case still rules out calling a bare `0x50` request a proven getter.

**Proof:** [controller tunnel](evidence/audio-transport/controller-route/FINDINGS.md)
and [phone PERF_STATS decoder](evidence/audio-transport/host-route/FINDINGS.md).

## 7. Implementation direction

The original source observations at repository base commit
`150717eda6f5e29bbfdaef02c5042b67518174be` identified the transport needed to begin
observation:

- [`FirmwareUpdateSession.kt`](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/FirmwareUpdateSession.kt)
  handles MTIC offers, root/downstream UARP messages, range requests and transfer
  completion during a normal paired session.
- [`CaseMtic.kt`](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/CaseMtic.kt)
  validates the SuperBinary structure and consumes its sections.
- [`MticBatteryHealth.kt`](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/MticBatteryHealth.kt)
  selects known battery layouts. At that audited revision, unknown layouts were
  traversed without retaining their native payload as a new diagnostic record.

At the later audited commit `f47e29a`, the proposed diagnostic sink is already
implemented. `MticDiagnosticCollector` captures bounded copies from the existing
validated traversal, including unknown metadata/payload schemas. Capture is an
explicit opt-in; its memory archive and manual JSON export do not themselves
solicit an asset. The [paired MTIC contract](../../android/PROTOCOL.md) and
[current implementation audit](evidence/audio-service-periodic-20261212/implementation-contract/FINDINGS.md)
record the limits, omission markers and capture-token/socket/session guards.
Export completion means local validation, and timestamps are host wall-clock
observations. The source does not establish receipt of the target audio row.

### Receiver timing replay

The expanded offline survey reconstructed 556 complete MTIC transfers
from 582 offers across 57 Tahoe captures. Four A3064 records matched
9.1.47.0, native event `0x00110001` and the 451-byte layout. One preceded the
first observed accepted Start. The others arrived 201–259 ms after an
accepted Suspend. A report can describe earlier activity.

For stream 2 and codec 3 at 48 kHz with 480-sample AAC units, the five
little-endian uint16 words at payload offset `0x73` count residual timing
corrections. In the exercised forward path the receiver multiplies the
outer RTP step by the preceding packet's unit count, subtracts the inner
AAC sequence step and allows four additional units. A positive remainder
contributes one event at 10 ms per excess unit. The ranges in those steps
are 10–100, 110–200, 210–400, 410–800 and 810+ ms. Increments wrap at 65536.

The replay exercised 3,682 adjacent packet pairs with synthetic compact
frames, controlled clock and auxiliary calls, and no live DSP. In the one
nonzero interval, 48 skipped outer numbers with continuous inner numbering
and three units per packet produced `4 4 1 0 0`, matching the report.
The control with consecutive outer numbers produced all zeros. The two
other complete intervals had all-zero timing words. Equal advances in both
counters can hide lost media, and a late submission can leave both counters
continuous. Neither these counts nor the duration word measure acoustic
latency. Keep the stream and codec qualification attached to this result.

[LibrePods](../../android/PROTOCOL.md#receiver-reports-on-airpods-pro-3)
retains the other arrays as raw words because alternate collection modes
reuse those positions. No recovery action is triggered by these reports.

The first Pixel and Pico experiment should establish **whether the audio row appears
and under what connection/stream conditions**. Correlate any received row with
stream transitions and the decoder's reset semantics before treating multiple
reports as deltas. A missing row does not imply zero PLC or zero gaps. The
subsequent [enablement investigation](audio-enablement.md) identifies the SDP
gate input and ordinary stream-stop trigger. Its historical app audit explains
the need for raw retention; the current optional collector provides a bounded
way to preserve those observations. Capture configuration and omissions must
remain part of any passive-collection or solicitation result.

This gives a concrete path toward receiver-side evidence during long listening
sessions. It does not yet establish a continuous jitter feed, a measured audio
latency, or a new crackle fix.
