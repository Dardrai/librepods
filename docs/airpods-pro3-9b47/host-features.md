# Host features and firmware research boundaries

Research through 2026-12-09. Scope: the supplied AirPods Pro 3 9B47 images,
Apple host binaries, and the controlled Probe captures described in
[capture-findings.md](capture-findings.md). This is protocol documentation,
not a claim that LibrePods implements every feature discussed here. The exact
images and address spaces are listed under [Source identities](#source-identities).
A compact, sanitized receipt is retained in
[evidence/host-source-summary.json](evidence/host-source-summary.json). The later
[audio runtime pass](audio-runtime.md) has separate bounded proofs in
[evidence/audio](evidence/audio/).

The main results are:

- Camera capability was already advertised before the five-service catalog
  expanded to twenty. Its activation sequence remains unknown.
- Apple's `rawGesturesConfiguration` API sends delegated gesture control `0x39`;
  it is separate from physical Mando/Neo/neorelay telemetry.
- Intel code contains the camera and delegated-gesture paths. No captured
  Apple-silicon host profile has been identified in this work.
- Raw stem delivery is now observed on both reported active-bud scopes after
  reading and enabling `drvcomm` feature `0x82`. Input arrived before the final
  GET; subsequent readback confirmed the enabled flag. Descriptor publication,
  gesture forwarding and raw input forwarding are separate stages.
- Standard LE Audio, Classic HFP/eSCO codec machinery and ULLA have distinct
  implementations, identifier spaces and availability conditions.

## Evidence levels and namespaces

**Static** means that the exact image contains a traced handler, branch, schema
or caller. **Observed** means that a retained hardware capture contains the
exchange. **Unresolved** means that an external command, runtime condition,
interoperability result or physical interpretation has not been established.
A string or enum name alone does not promote a finding to an implemented feature.

| Value | Namespace | Meaning here |
|---|---|---|
| `0x02` | Outer AACP packet type | Logical service disconnect request |
| `0x0002` | Opcode inside a type-4/service-4 message | Accessory capability report |
| `0x23` | Entry ID inside that capability report | Camera capability, through the pinned host mapping |
| `0x23` | Control identifier inside opcode `0x0009` | Volume-swipe interval, a different field |
| `0x0023` | AACP opcode | Case-information report, a different message |
| `0x23` / 35 | Internal visionOS feature-dispatch selector | A ULLA prerequisite; not the AACP camera entry |
| `0x82` | `drvcomm` HID feature report ID | Raw input-forwarding gate |
| `0x82` | Internal visionOS HFP codec ID | `AAC-ELD-Stereo48K-10ms`, unrelated to that HID feature |

See [opcodes](../opcodes.md), [control commands](../control_commands.md) and
[stem input](stem-input.md) for the corresponding packet layouts.

## Camera capability: advertised, activation unresolved

The Tahoe 25G241 x86_64 `bluetoothd` image provides a complete mapping:
opcode `0x0002` → compact capability parser → normalized five-byte records →
capability-vector index `0x23` → `cameraControlCapability` and
`setCameraControlCapability:`. Capability `0x23` has a **one-byte wire value**.
The host property maps a zero wire value to property value 1 and a nonzero wire
value to property value 2. Those property enums must not replace the wire byte.

Evidence, **T241-X**: compact parser `0x1000c29fa`; width table `0x1000c499c`;
ID-`0x23` case `0x1000c30ef`; byte reader `0x1000c3145`; normalized handler
`0x10029b780`; vector setter/getter `0x1004b9914` / `0x1004ba660`; property
update beginning `0x100099b53`. Selector references were resolved against
Mach-O selector data, not inferred from nearby strings.

The observed 104-byte response has SHA-256
`297f5dc181274d7f761177e8674e84a0449cf4d1978d48a3183f81b2c54704d6`.
The width-aware decoder reaches zero-based entry 29 at whole-packet offset 80:
`23 01`. The same response was recorded in the earlier five-service
no-`0x45` comparison, subsequent twenty-service sessions, and both successful
raw captures. In Probe 0.1.4 and 0.1.5 it is RX log record **66**. This is a
newly identified meaning in an already-present advertisement, not evidence that
Prime/reconnect enabled camera support.

The packet declares 41 entries. The pinned 25G241 decoder recognizes the first
40 and stops at final ID `0x37`, offset 102; it does not invent a width for that
tail. The camera entry precedes the unresolved tail. This qualification matters
when reusing the compact parser on newer capability tables.

Still unresolved: the stock Camera application's activation transaction,
camera-specific gesture ownership mask, required session state, and working
Android camera behavior. Capability ID `0x23` is not a camera activation opcode.

The newer [camera host proof](evidence/implementation-opportunities/camera/FINDINGS.md)
traces the generic incoming `0x19` route to accessory event 9 and its subscribed
XPC recipient, and verifies that the audited reverse sender rejects event 9.
It identifies a concrete [LibrePods camera integration path](implementation-opportunities.md#4-camera-remote-can-reuse-that-owner)
without claiming the missing native Apple activation sequence.

## Classified gestures and physical telemetry are separate

### Button Send Mode: control `0x05`

In **RKOF**, `0x967e8` / `0x967fa` store the complete control value in a peer
record. `0x9464e`–`0x94654` normalize **zero to false and any nonzero word to
true**. The swipe-family consumer at `0x16bb44` checks that Boolean before
forwarding internal gesture 5/6 through the AACP event serializer.

Consequently `0x05 = 0` is off and the tested enable request is `0x05 = 1`.
Value `2` remains enabled: the ordinary `1 = enabled, 2 = disabled` convention
used by other controls does not apply. This is a word-level test even though
the tested commands use only the low byte and zero padding.

Controlled captures cleared `0x39`, then requested `0x05 = 1`, and received
classified AACP `0x0019` actions, including swipe up/down. That proves delivery
under the tested setup; it does not make those actions analog touch samples.
Where no prior `0x05` or `0x39` report was observed, cleanup cleared the probe's
request rather than claiming restoration of a known original value. The full
action mapping and capture qualifications are in [stem-input.md](stem-input.md).

### Apple's `rawGesturesConfiguration`: control `0x39`

The four examined native implementations follow the same setting-specific path:

```text
if incoming_api_value != 0:
    wire_value = incoming_api_value & ~0x8000
    send_control(0x39, wire_value)
```

| Image | Mask instruction, VM | Control-ID instruction, VM |
|---|---:|---:|
| T241-X | `0x100093f37` | `0x100093fa5` |
| T241-A | `0x10008d030` | `0x10008d098` |
| I-D | `0x10022c120` | `0x10022c188` |
| V-D | `0x100096d0c` | `0x100096d74` |

`0x8000` is host-API handling. A nonzero API value of exactly `0x8000` can reach
the sender as zero; an API value of zero skips this setting's send path. No
public sentinel enum name is established, and the bit must not be added as an
extra AACP wire-mask bit. This finding does not prohibit sending an explicit
zero wire mask through a different caller.

The API name refers to delegated/classified gesture control in this traced
path. It does not expose force, capacitive-touch or movement samples. Those
arrive through the separately configured HID providers described below.

The [firmware consumer follow-up](evidence/implementation-opportunities/gestures/FINDINGS.md)
establishes all six mask bits, per-peer ownership, native media/call dispatch
bypass and the secondary double/triple suppression caused by single-press
delegation. The separate swipe-family path remains a distinct qualification.

## Provider publication, Fast Connect and the input gate

The earlier static work identified several distinct conditions. Later captures
confirm a working combination without exposing every internal state variable.

| Stage | Static mechanism in RKOF | What hardware captures now establish |
|---|---|---|
| Provider publication | Relay constructor mask `0x03`; generic category 2 needs bit `0x04`. Category filtering can suppress the descriptor itself. | The baseline has five services; Prime/reconnect sessions expose twenty, including raw providers. The live category mask was not read. |
| Connection-derived budget | Opcode `0x45` can queue a per-peer budget update; a later sensor-session snapshot chooses mask 3 or 7 using that budget. | The minimal command followed by one control-channel reconnect is part of the successful sequence. This does not isolate it as the sole cause. |
| Raw report configuration | Neo selector/generation and neorelay mask select report production/callbacks. | GET/readback confirms the requested values. A prior 0.1.3 run configured these without obtaining raw input. |
| Input forwarding | `drvcomm` report `0x82` controls bit 0 of RAM `0x2011417c`, checked by the RTP HID input callback. | Both successful captures read zero, enabled one and received raw input roughly 50–54 ms after enable TX; a subsequent GET confirmed one. |

Publication evidence: **RKOF** constructor `0x186dcc`–`0x186dd0`, category
check `0x187aa0`–`0x187ada`, relay default `0x18acc6`–`0x18acc8`, descriptor
suppression `0x18c200`–`0x18c206`. Input gate: callback `0x11a8f0`, SET
handler `0x118b84` / `0x118c50`, GET handler `0x118d86`. The feature setter
requires exactly two report bytes, `82 <value>`; its zero/nonzero normalization
is separate from control `0x05` despite the similar Boolean rule.

Neither publication nor driver gating was established as an Intel/ARM
architecture test. The bounded host-daemon search did not identify Apple's
`drvcomm` feature-82 negotiation. The gate's provenance is the earbud firmware
plus the later direct GET/SET/input captures.

### Opcode `0x45`: minimal frame and measured boundaries

The repository calls this opcode `FAST_CONNECT_COMPLETE`. The traced receiver
at **RKOF** `0x79228`, table `0x792c2`, target `0x79840`, consumes the two
opcode bytes and no additional opcode-specific host fields. The minimal frame,
subsequently transmitted by the probe, is:

```text
04 00 04 00 45 00
```

The code does not establish that six bytes is the only accepted frame length.
There is no verified extra host payload parameter or opcode-specific completion
acknowledgement. No inverse restoring the previous Fast Connect state has been
established.

The handler first requests a connection packet-type operation through `0x5fb20`
→ `0x31240`. The independent internal `changeConnPktType` path reaches that same
wrapper at `0x732d4`. Its command ID is **internal** `0x391`, carrying a handle
and parameter from current firmware configuration, not from an invented `0x45`
payload. It must not be relabeled as an established external HCI command.

On the successful submission path, `0x7a094`–`0x7a0ae` uses connection helper
`0x7a31c` to synthesize budget **1009** for source values **2–2577 inclusive**,
and **2576** for source values **0, 1 or 2578–65535**. The queued path
`0xe34fc` → `0xe3960` → `0xa7e64` stores it. The sensor-session entry at
`0xf5b30`–`0xf5b7c` takes a fresh snapshot and uses threshold **1010** to
choose category mask 3 or 7. Other session branches can still choose mask 3.
Android-reported RX/TX socket limits have not been proven equivalent to that
internal connection-size field.

The setter itself does not refresh the active sensor snapshot. Re-requesting
all descriptors also does not install a category mask: WX field-4 translation
at `0x18684c` emits the four-byte internal discovery command, and its consumer
at `0x18843c` requires exactly four inner bytes. Appending a guessed category
byte would not follow this traced schema.

The successful captures establish availability under Prime/reconnect. They do
not prove that every AACP-only close refreshes the session, that `0x45` is always
necessary, or that its absence means a small/zero live budget. The raw experiment's
readbacks and restoration rules are documented in [stem-input.md](stem-input.md).

### Logical service disconnect is terminal

`02 00 04 00 00 00` is outer packet type 2 for logical service 4, not a type-4
message with opcode zero. The successful type-3 response is
`03 00 04 00 00 00`. **RKOF** client receiver `0x4b818` dispatches the request
at `0x4b944`, constructs the response at `0x4b974` / `0x4b986`–`0x4b996`, then
invokes disconnect and removes the logical service at `0x4b9d0`–`0x4b9e2`.
The separate server path `0x4c9b6` / `0x4ccc0` corroborates type 3.

The request's final word is not decoded as a reason code. A surviving Bluetooth
ACL/socket does not make the logical service available again. Pending type-4
requests and normal feature-restoration writes should be retired at that
boundary; any unconfirmed restoration remains unconfirmed. The observed
approximately five-minute disconnect does not establish a lease, inactivity
policy or competing-client cause. These are documented protocol requirements;
this documentation change does not add a responder to LibrePods.

## Intel, Apple silicon and runtime feature availability

The universal Tahoe binary contains both x86_64 and arm64 slices. The live Mac
capture remains an Intel-controller recording; an arm64 executable is not a
captured Apple-silicon handshake or feature mask. The camera mapping and
`rawGesturesConfiguration` sender are executable in the Intel image itself.
They cannot be classified as absent on Intel solely because a capture did not
activate them.

Other paths do have concrete platform, controller, peer and policy conditions.
The visionOS ULLA publisher below checks several of them. A copied host-profile
byte string does not establish those prerequisites. **No Apple-silicon host
profile was discovered by this session**, and no synthetic profile is promoted
as one. The D7/WX captures show that the tested Android setup can publish and
stream the raw providers without such a captured profile.

## Audio routes: keep codec and transport namespaces separate

### Standard LE Audio host implementation

In **I-A**, code sets argument 6 for the resolved `setCodecID:` selector at
`0x100055838` / `0x10005583c` and `0x1000640c0` / `0x1000640c4`. Actual callsites
also resolve to `setupCIG:completion:` at `0x100051ea8`, `connectCIS:` at
`0x1000522b4`, and `createISODataPathWithOptions:` at `0x100018474`.
Bluetooth SIG [Assigned Numbers](https://www.bluetooth.com/wp-content/uploads/Files/Specification/HTML/Assigned_Numbers/out/en/index-en.html)
identifies coding format `0x06` as LC3. This evidence is an implemented host
configuration path, not a selected-AirPods PAC record.

The iOS startup branch (`0x10005882c`–`0x10005899c`) and independent visionOS
branch (**V-A**, `0x10005c464`) require:

```text
Accessibility / LeAudio
OR
(enableHALEAudio preference in com.apple.bluetooth
 AND developer-mode sysctl succeeds
 AND returned developer-mode status == 1)
```

Otherwise the examined path logs and exits. No host setting was changed during
the audit. The supplied material contains no matching selected-AirPods
PACS/ASCS inventory, accepted LC3 configuration, established CIS or observed ISO
audio exchange. Host implementation and host startup eligibility do not prove
peripheral/controller interoperability.

### HFP/eSCO LC3 is a different finding

The **V-D** codec-name switch at `0x1005f5e1c` is called by
`RegisterScoChannel` at `0x1006080d8`:

| Internal host ID | Native name |
|---|---|
| `0x7f` | `LC3` |
| `0xff` | `LC3-Stereo` |
| `0x80` | `AAC-ELD-Stereo` |
| `0x81` | `AAC-ELD-Stereo48K` |
| `0x82` | `AAC-ELD-Stereo48K-10ms` |
| `0x100` | `AAC-ELD` |

Those IDs belong to the host's SCO path. They are neither standard LE
`Codec_ID` values nor values to transplant into the current AVDTP/RTP sender.

Separately, **RKOF** maps input codec 3 to an internal encoder descriptor with
FourCC `lc3 `, mono 32 kHz, 240 samples/frame and maximum encoded-frame value
58 bytes (`0x10f7d8`, `0x10bf5c` / `0x10bfba`). This is compatible with HFP
LC3-SWB's 7.5-ms configuration. However, the actual HFP advertisement builder
`0x54f80` omits codec 3, and confirmation path `0x54e6c` does not confirm it.
The retained Tahoe trace independently contains:

```text
AT+BAC=1,2,127,255,128,129,130,256
```

That advertisement is frame 2688 in the packaged trace, original frame 2689;
trace SHA-256 `7399ceda2b62d7224ffdc2462bd5534d1ec84afe05d5297aaa9909ec787123d2`.
It proves the list, not the codec selected for a call: a complete selection
exchange is absent. See Bluetooth SIG [HFP 1.10](https://docs.bluetooth.com/download/hfp_v1-10_showing_changes_since_hfp_v1-9/?tmstv=1765934392)
for the standard LC3-SWB comparison and the repository's existing
[call-audio documentation](../../android/HQ-COMMUNICATION.md) for implemented
behavior. The compiled encoder alone is not an Android LC3 feature.

### ULLA is a separately selected route

In **V-D**, publisher `0x1004cd5ac` checks a platform virtual method,
internal peer-feature selector `0x23`, and policy `0x1005e5f6c`. Successful
selection bypasses ordinary A2DP device publication. The policy includes band
state, location/runtime conditions and a one-bud accessibility allowance. The
selector's numerical match to AACP camera capability `0x23` has no established
meaning across these different interfaces. A supplied note maps it into another
feature bank, but that bank producer was not independently retraced here.

The ULLA constructor `0x1004ed62c` supplies device kind `0x746c6c61`.
**V-HAL** searches for that key at `0x3c9554` and prefers it at
`0x3c9740`–`0x3c974c`. The chosen profile reaches `AudioObjectSetPropertyData`
at `0x3bf9a4`, selector `0x61766370`, global scope, element zero, with
four-byte qualifier and payload. This establishes route selection into
CoreAudio, not PCM submission or a codec. The examined ULLA `readHandler`
(**V-D**, `0x1004ed8d0`) only performs optional size logging and returns.
**V-U** also depends on driver service `durant`, with missing-service/interface
failure paths.

The publisher passes **11500** for one mode and **44000** for the other to
`kBTAudioMsgPropertyLatency` (`0x1005efd64`–`0x1005efd78`, setter
`0x1003523f0`). The consumer's **units are unestablished**, and these are not
measured 11.5-ms/44-ms acoustic results. This trace also does not prove a sample
rate, bit depth, lossless format, Pixel compatibility or complete ULLA data plane.

The earbud independently has a real ULLA state machine: **RKOF** dispatcher
`0x32324`, table `0x22b2bc`, 16 states plus a `NOCHANGE` sentinel and 48
transition records. Start handler `0x33904` requires an existing UTP ACL link;
controller, peer and DSP stages are separate. A single AAC codec flag cannot
stand in for this coordinated setup.

The supplied iPhone **P-FTAB** adds a narrower lead: 82 bounded components,
including `acib` at container `0x58ccb0` and `lpbt` at `0x1104070`, contain
ULLA configuration/version/packet-size/ADMA/LMP diagnostic strings. Seven
`acib` anchors are `0x124a20`, `0x124f07`, `0x125068`, `0x12761d`, `0x127a11`,
`0x127a50`, `0x127a93`, relative to that component. No executable caller or
transaction layout was traced for those phone strings. They neither prove an
active 5 GHz route nor justify declaring ULLA exclusive to Vision Pro.

## Other retained firmware findings

These earlier results remain useful research targets. Their numerical IDs are
node-scoped properties or internal controller commands, not invented AACP
controls. Existing AAC-ELD playback/recovery documentation remains the reference
for implemented audio behavior. The [audio runtime follow-up](audio-runtime.md)
extends the clock, decoder, microphone and controller rows below; it does not
establish another playback fix.

| Finding | Proven mechanism and locators | Remaining boundary |
|---|---|---|
| Receiver concealment and gaps | **SBD1** PLC increment `0x9b0f0`–`0x9b100`; gap path `0x9b9f8`–`0x9ba18`. `AudioDecodeNode` IDs `0x25c/0x25d` are uint32 counters; `0x262/0x263` are four saturating uint16 buckets, with proxy IDs `0x19f/0x1a0/0x1b3/0x1b4`. Local state translation `0x1fa14` ties reset notification 5 to `prme → runn`. | Scalar PLC requires status 5 **and nonzero output**. The histogram instead buckets attempt runs, and its final bin includes zero or at least eight; GAP recovery guards out zero. No mapping of every AVDTP resume is established. The later [MTIC export trace](audio-transport.md) identifies a 451-byte native audio-quality record and AACP/UARP transport, but the audio row is not yet captured. See [decoder lifecycle proof](evidence/audio/diagnostics/FINDINGS.md). |
| A2DP source-clock correction | **RKOF** `0x12d128` calculates proportional/integral output; changed-target branch `0x12cfd8`–`0x12cffc` retains integral `+0x168`. Tracker start and the timing-offset hint have different reset scopes. | Stateful correction is not a demonstrated defect or an acoustic-delay measurement. A calculation-counter reset does not clear the integral, and raw zero is mapped to native actuator value 1 downstream. See [controller arithmetic proof](evidence/audio/receiver/FINDINGS.md). |
| Named jitter values | The examined `RawJBL` and `SmoothJBL` getters both forward source property `0x1b58` through the same object; **SBD1** chain `0x9a0cc` → `0x9f520` → `0x244a4` → `0x20154` → `0x22be8` → `0x1c06c`. | Names do not establish separate traces or acoustic latency. |
| Separate Opus voice encoder | **RKOF** `0x10c0d0` constructs `opus`, 16 kHz, mono, 320 samples/frame (20 ms); vtable slot `0x238c30`, `cfgopus` handler `0x12d941`. | Complete host activation, transport and teardown remain unknown; assistant association is a lead. |
| AMP microphone batching | **RKOF** kind-9 construction `0x106312`–`0x106344` supplies four units to packetizer `0x108704`. It retains partial batches, carries native AU-count metadata, and applies a separately armed timestamp offset only to later records. | A full batch represents **30 ms of source audio**, not measured microphone delay. Native-body offsets are not full-SDU parser offsets; the 180-versus-480 reconstruction question and external adjustment trigger remain unresolved. See [microphone proof](evidence/audio/microphone/FINDINGS.md). |
| Microphone processing | **SBD1** `AudioVoiceIONode` setter `0x87a80`, registration `0x890c0`, activation `0x87ff4`–`0x88230`: `UseHostDNN=0x265`, `PTCfg=0x269`, `UplinkMode=0x26a`, `UplinkCfg=0x26b`. The last setter at `0x87b3c` requires exactly 12 bytes. | Numerical processing modes and host dependencies are unmapped. Names do not prove an on-bud translation model or Android host-DNN compatibility. |
| Custom EQ staging | **RKOF** handler `0xcce64` accepts the inner `01 state low mid high` body. The preference reaches proxy `0x1cb` and DSP command `0x2fa`. **SBD1** setter `0x78a50` stages those four settings. Application runs at `0x79c88`–`0x79d4c` and reapplication at `0x7952c`–`0x79538`. | In a 9B47 B788 replay, namespace `0x23` resolves to stage 59. With state 2, the stored `htOn` preset reverses the `0x1a02` blend step from −1/256 to +1/256 relative to `anOn` and `aOff`, bypassing Custom EQ. The three biquads (`0x1a00`) and gain (`0x1a03`) stay fixed. State 1 keeps bypass selected. This is a downstream digital effect. A host EQ report alone cannot verify the effective runtime settings or acoustic level. |
| Controller RF diagnostics | **RKOF** internal `0x209/0x20b` become `0xfe09/0xfe0b`. **ACIB** handlers `0x1e8ac/0x1eb20` return 74/244 data bytes: the former clears all 108 collection-state bytes after submission; the latter snapshots thirty eight-byte records and consumes pending-count accounting. | These originate on the **earbud's own host/controller link**. A later [AACP tunnel trace](audio-transport.md) establishes a compiled bridge with a production-related gate; retail acceptance and ordinary Classic collection remain unproven. AACP `0x50` reaches default in the reviewed incoming receiver; iOS consumes separate setup-performance records. Internal `0x265` is the unrelated four-byte LSTO-frame update. See [controller response proof](evidence/audio/controller/FINDINGS.md). |
| Wear detection | **RTPF** table `0x30e10`–`0x30e34` has ten states. Later native captures establish D9 reads, 28-byte IED state inputs, and E9/EA interval summaries; see [IED and diagnostics](ied-diagnostics.md). Get/set handlers are `0x4a9c` / `0x4624`; adaptive baseline ring `0x3004` / `0x3034` uses 16 floating-point samples. | TABLETOP's initialized source policy requests Kadabra StopScan and disables the IED acceleration adapter's acceptance. E9 does not override input policy. Native interval units remain unresolved; 16 baseline samples is not a duration. The DWR client mask can select policy row 9 while raw state remains in-ear/in-ear-maybe; its acronym/health-feature relationship is unresolved. |
| Sensor quality | **RTPF** bounded PPG subsamples `0x1cdbc`–`0x1cdda` and driver diagnostics `0x20f3c`–`0x20f84` track callback/overflow/timeout-related fields. LibrePods already parses an unsigned third byte in accepted 18-byte heart reports. | The existing `confidence` name does not prove a percentage: the parser accepts values at least `0x80`. Preserve it as raw quality/status if retained; no new medical measurement is established. |
| Case ranging and low power | **NERF** `0x24058` checks cached global Find My pairing state, then per-connection encryption before ranging handling. **STFW** file `0x23f20`–`0x24234`, mapped with virtual base `0x08005000`, combines lid/update/Bluetooth/power/debounce/time conditions for low power. | A cached global pairing predicate is not proof of current-connection ownership. No complete precision-ranging protocol or fixed sleep deadline follows from these paths. |

## Source identities

The build labels below describe supplied artifacts. Hash and containment checks
establish which bytes were analyzed; they do not independently authenticate an
Apple download or replace missing IPSW/BuildManifest/cache-extraction receipts.
The case images' inclusion does not establish their runtime version during a
particular listening or sensor session.

Host addresses above are original Mach-O preferred/unslid **VM addresses** for
the named image/slice. T241 offsets must not be applied to 25G342. RKOF/RTPF/SBD1
locators are **image/file offsets**, unless explicitly marked RAM or VM. ACIB
locators use the same zero-based file convention; the audio evidence separately
checks SBD1's TEXT and initialized-data mappings where VM pointers are used.
STFW file offsets require the stated virtual base when following branches.
None of these internal memory offsets is a host packet field.

| ID | Artifact and supplied version | SHA-256 |
|---|---|---|
| T241 | `bluetoothd` — Tahoe 25G241, universal | `93f3afbf2bb7d84855ae1f2b24c9a222250f33c2808a7b80094bae15c0f62f65` |
| T241-X | `bluetoothd x86_64 slice` — Tahoe 25G241 | `d17d60c373e2ab1d52f400bce94ab4f8e4f43b376fd9cb7f3e227cf40191ffda` |
| T241-A | `bluetoothd arm64 slice` — Tahoe 25G241; universal container offset 0xb6c000 | `5bb3c156913a45425c005d7d7b16e236ca28779fb918935a31dbefc2cb195839` |
| I-D | `bluetoothd` — iOS 27.0.1 / 24A446 | `5b90a9cb1f1b79cbc195476f0eeaecf2c9ffb47a7591465d8952693767cbf377` |
| I-A | `bluetoothaudiod` — iOS 27.0.1 / 24A446 | `998c486f16e4cd02563e91c988dd069cca9945f9096662c15e5582604580f22a` |
| V-D | `bluetoothd` — visionOS 27.0.1 / 24M372 | `0e4efacb527735b59daf98812b1a7f37c6041ab6c8760ecd915bf40c68559111` |
| V-A | `bluetoothaudiod` — visionOS 27.0.1 / 24M372 | `2f5f8b1f9e4e4efe79ce63d0293c6979f3493a7221564a60b174ff0cf9a50d7a` |
| V-HAL | `VirtualAudio` — visionOS 27.0.1 / 24M372 | `cc2fbfadffd5928974259ae39815723cc6994a529ca8f8ea10e5f235ab20b74d` |
| V-U | `libULLAConcierge.dylib` — visionOS 27.0.1 / 24M372, transformed cache extraction | `0fb17b4ac5095da308792ca2b522a21d00cdf05a175dcabb77448c9227a929ae` |
| P-FTAB | `t2026phoneG2 FTAB` — supplied iPhone wireless firmware | `4a5ee9a18419eb124bce621270cfca3702dd45753888bd6e166a3155369cad49` |
| RKOF | `rkof.bin` — AirPods Pro 3 / 9B47; 2,546,848 bytes | `576004812545fab41dfe354e5fa24f9196e2bd751102c84ccb2b0d8e595d77dd` |
| ACIB | `acib.bin` — AirPods Pro 3 / 9B47; 1,066,208 bytes | `c40f76a92fb0afbdeb2a77a6526e7a087ccf8b548535df73f18799a603558047` |
| RTPF | `rtpf.bin` — AirPods Pro 3 / 9B47; 238,176 bytes | `5b244ab9ee55aa262be4f65dce41fe345fd2033e7ae37c35677e62fb9cce4dbb` |
| SBD1 | `sbd1.bin` — AirPods Pro 3 / 9B47; 1,582,080 bytes | `c8db94988a85b38004b9700ecd1c1e4042c05d25fcf9722ce34ead9727fd55bf` |
| NERF | `NERF.bin` — supplied AirPods Pro 3 / 9B47 case component; 402,712 bytes | `f0b305ad7c5f67104217a2a1165411b01af7f09f2df0f6868002741b72e8ae4b` |
| STFW | `STFW.bin` — supplied AirPods Pro 3 / 9B47 case component; 624,192 bytes | `f00db358e4d029b204b764b192a9b59f5efc1c962467eac2b74e8223bad0af42` |

The retained host follow-up report is
`Tahoe-AirPods-Host-Firmware-Review-20261208.md`; the earlier firmware report is
`AirPods-Pro3-9B47-Firmware-Findings-2026-12-08.md`. Their compact public claims
and source identities are preserved in
[host-source-summary.json](evidence/host-source-summary.json). Full proprietary
binaries and private captures are not committed. Hardware capture hashes,
record references and sanitized reproducer fixtures are maintained with
[capture-findings.md](capture-findings.md); report layouts and live negotiation
are maintained in [stem-input.md](stem-input.md).
