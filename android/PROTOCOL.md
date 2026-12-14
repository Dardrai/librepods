# Android protocol reference

LibrePods uses several independent Bluetooth channels. Start with the one that
carried the message. An opcode, control ID, sensor report ID and firmware event
can have the same number and mean different things.

| If you need to… | Start here |
| --- | --- |
| Identify a packet | [AACP opcode index](../docs/opcodes.md) · [Control IDs](../docs/control_commands.md) · [Frame validation](#connection-state-and-parsing) |
| Track the active host or earbud | [Routing](#host-list-and-audio-ownership) · [Primary bud and handover](#primary-bud-and-coordinated-handover) |
| Send an edit and verify it | [Settings](#automatic-settings-and-live-edits) · [Boolean encodings](#boolean-control-values) · [Rename](#device-name) · [Dongle](#dongle-settings) |
| Handle gestures, calls or speech | [Holds and calls](#press-and-hold) · [Idle controls](#stem-controls-without-media-playback) · [Conversation Awareness](#conversation-awareness) |
| Read or restore a hearing profile | [Classic ATT](#android-att-access) · [Hearing modes](#independent-hearing-modes) · [Accommodations](#headphone-accommodations) · [Backup](#hearing-profile-backup) |
| Inspect sensors and fit | [Clock and motion](#host-clock-and-sensors) · [Stem detection](#stem-sensor-readings) · [Ambient noise](#spl0-ambient-noise) · [Seal check](#acoustic-seal-check-on-pro-3) |
| Diagnose playback | [Game Mode](GAME-MODE.md) · [Pixel AAC-ELD](AAC-ELD-XPOSED.md) · [Microphone](HQ-COMMUNICATION.md) · [Receiver reports](#receiver-reports-on-airpods-pro-3) |
| Inspect or update the case | [Battery](#charging-case-ble-battery-fallback) · [Temporary full charge](#temporary-full-charge) · [Case version](#pro-3-case-firmware-version) · [Firmware families and signing](../docs/protocol/case.md#firmware-families) |

This guide describes Android's acceptance rules. **On wire** means a capture
contained the bytes. **Confirmed** requires the feature's own matching reply
or readback. A local send establishes neither. Listening results describe
particular runs. The [Pro 3 / 9B47 research index](../docs/airpods-pro3-9b47/README.md)
separates captures from firmware findings. Earlier shared contracts draw on
[NTPods at 58ad399](https://github.com/Ripthulhu/ntpods/tree/58ad3998f18e89ea1ed611b9a2e8aec11b7382bf).

## Connection state and parsing

### Framing

On Classic Bluetooth PSM `0x1001`, ordinary service-4 AACP data starts with
`04 00 04 00`, followed by a **16-bit little-endian opcode** and the payload.
Throughout this guide, `09/24` means opcode `0x0009` with control ID `0x24`.
Hex byte strings are in wire order. Offsets start at zero. Lengths refer to
the entire frame unless a body or field is specified.

| Example | Interpretation |
| --- | --- |
| `04 00 04 00 01 00 08` | Capabilities request |
| `04 00 04 00 02 00` + count + entries | Capabilities report. IDs `03–08` and `30` have four-byte LE values. Other recognized IDs have one byte. |
| `04 00 04 00 09 00` + control ID + four bytes | Control value. Decode by ID. |
| `04 00 04 00 4B 00 02 00 01 02` | Conversation activity, stage 2 |
| `04 00 04 00 45 00` | Minimal Fast Connect Complete. No payload. See [discovery limits](../docs/protocol/sensors.md#discovery). |

Reject high-byte aliases, unknown entry widths, duplicate IDs, wrong counts,
truncation and trailing bytes. Keep raw capability values. Some fields use `02`
affirmatively. Reject malformed reports before applying their values.
Typed hearing records can lose edit eligibility after a malformed report.

### Connection lifetime

1. Bind the control socket to the device and a new session. Ordinary startup
   opens service 4, announces source features and any optional Mac profile,
   requests notifications and capabilities, configures holds, sends the
   country code, then requests pairing data and sensor descriptors.
   A second pass is allowed if the connection remains unaccepted.
   [Protected reads](#android-att-access) need peer readiness too.
2. Accept reports only from that current socket. A replacement retires
   capability and hearing snapshots, pending work and live activity. Never
   publish a late reply into a replacement session, even for the same pair.
3. Handle an exact six-byte outer type-2/service-4 close before dispatching
   data. Its final word is opaque. Retire the session. Only an accepted
   settings socket can send the type-3 success response. Close on failure
   or after a 250 ms fallback. Skip gesture restoration during peer closure.

Closing AACP alone can leave the Classic link, A2DP and HFP connected.
An AVDTP Suspend, a primary-bud change and a full Bluetooth disconnect
have different effects. See [AACPManager](core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/AACPManager.kt)
and the [service-close analysis](../docs/airpods-pro3-9b47/evidence/audio-service-periodic-20261212/implementation-contract/FINDINGS.md).

### Host list and audio ownership

| Opcode | Required evidence |
| --- | --- |
| `0x002E` connected hosts | Exactly `9 + 8 × count` bytes. Normal address order. Reject duplicate entries. |
| `0x000E` audio source | Exactly 13 bytes. Recognized source type and reversed six-byte address. |
| `0x0011` routing relay | Exact declared body length, sender in the current host list and complete dictionary. |

All-zero and all-FF addresses are invalid in the host list and for non-idle
sources. Keep peer addresses and names out of routine routing logs.
Only the recognized `Hijackv2` and `ReverseBannerTapped` dictionaries can
request that LibrePods relinquish ownership.

For the nearby banner, the declared length includes the leading `01` byte.
The OPACK dictionary must consume the remainder. `E0+n` introduces a dictionary,
`40+n` a short string, `01` true, `30`/`31` an int8/int16 and `A0+n` a back
reference. `SmartRoutingKeyShowNearbyUI = true` emits `ShowNearbyUi` with
optional `btName`. This affects the banner only. Matching text fragments
have no effect on routing.

### Host identity experiments

Two independent Debug options default to Off. Both startup passes use the
same snapshot from the start of the connection.

| Next-connection option | AACP change |
| --- | --- |
| Advertise hearing support | Add bit `0x0200` to source features `0x004D`. The usual `00D7` becomes `02D7`, sent little-endian. |
| Announce Mac source | Send opcode `0x0024` with payload `02 00 01 00 10`. |

Neither changes SDP identity, restarts Bluetooth or establishes audible
processing. The Mac announcement and [call setting `09/24`](#native-call-controls)
share a number in separate namespaces.

### Primary bud and coordinated handover

A `0x08` report has four body bytes. The first selects the primary (`01` left,
`02` right). The second is unknown. Tahoe labels bytes 2 and 3 Secondary
Connected and Quickdisconnect Enabled. Keep the raw values. `0x06` reports wear
in **primary, secondary** order. Only a valid role can map it to physical ears.
An unknown selector cannot flip that mapping.

A first valid role labels the connection. A later primary change retires
sensor bindings and pending gesture actions, even if the socket survives.
A role report alone requests no pause, codec reset or controller operation.

In Tahoe's coordinated swap, `0x47` stalls non-media L2CAP queues and requests
LMP Halt. Completion sends `0x48` with a u32 LE status. `0x49` releases queues
and requests LMP Resume, then completion sends empty `0x4A`. Android must have
controller support and actual completion before acknowledging success.
A Pixel 7 Pro handover went silent while encoded audio continued with no
swap exchange. A later paced run stayed audible across docking and retained
5,352 consecutive audio units without reconfiguration. Neither run establishes
a missing swap acknowledgement as the cause. See [AAC-ELD](AAC-ELD-XPOSED.md).

## Automatic settings and live edits

Opening a screen subscribes to state. It never reapplies saved edits. Check
the captured socket, session and Bluetooth connection before sending. A lost
or replaced owner cancels queued scalar, Game Mode and typed actions. Values
still visible during a refresh confer no permission to edit.

| Operation | Ordering and confirmation |
| --- | --- |
| Listening mode | One ordered writer. Send immediately. Leaving Adaptive drops unsent strength changes. |
| Other scalar changes | One in flight and one replaceable choice per control, paced at 150 ms. Local acceptance records intent. |
| Hearing modes and Loud Sound Reduction | Wait for scalar edits to finish. Recheck ownership after acquiring the lock. Reject duplicate requests. |
| Complete record edits | Keep one in-flight write and compose new edits into one latest target. Pace at 150 ms. Matching device readback advances the baseline. |

An identical poll leaves a draft alone. A foreign record or owner retires it.
Busy state defers the next full-record send. Cancelling a gesture drops the
unsent tail. A cached match cannot turn a failed write into success.
[UI lifecycle](UI-RENDERING.md) and [companion preferences](COMPANION-PROTOCOL.md)
remain separate from the device transaction.

### Boolean control values

| Control | Enabled | Disabled |
| --- | --- | --- |
| Conversation Awareness (`09/28`), Allow Off, Personalized Volume, EN 352 Protection (`09/37`) | `01` | `02` |
| Automatic Ear Detection (`09/0A`) | `02` | `01` |
| Diagnostic Button Send (`09/05`) | Nonzero, LibrePods sends `01` | `00` |

Ordinary Booleans require zero padding. Invalid reports preserve the current
value and pending request. A contradictory Ear Detection report cannot
confirm a request. Pending intent expires if no matching report arrives.
The Ear Detection polarity comes from Apple's setter and NTPods.

Conversation Awareness, Ear Detection, Personalized Volume and EN 352 can
display accepted intent across an AACP reload on the same Bluetooth link.
A fresh report or Bluetooth reconnect ends that fallback. Turning off ear
detection or auto-pause releases any pause held for the pair. A subsequent
insertion can resume only a pause observed on the same connection.

### Device name

**Done** sends `0x001A` once with `01`, a u16 LE byte count and the UTF-8
name. Reject blank names, controls, invalid Unicode and more than 64 bytes.
Bind the edit to the current metadata and owner. Wait 300 ms for a matching
[Information report](../docs/device-info.md). If missing, allow one
control-only refresh and a 2.5 s report deadline. Keep the draft on failure.
Two Pixel readbacks matched after 490 and 455 ms without reconnecting audio.

### Dongle settings

The [USB dongle](DONGLE.md) manages its own Game Mode. Hearing actions need
report-2 capability `0x20` and one client/session-bound
[settings lease](https://github.com/Ripthulhu/airpods-dongle/blob/main/docs/CONTROL-EXTENSIONS.md#settings-workflow-lease)
through baseline reads, edits, verification and cleanup. An expired lease
ends the action. Wait for failed RPC cancellation before cleanup or release.
A completed local write still needs device readback.

## Press and Hold

| Control | Meaning and evidence |
| --- | --- |
| `09/39` | Shared per-host gesture delegation. Bit `08` delegates both holds. LibrePods then dispatches the saved action for the physical bud. |
| `09/16` | Tahoe packs right into bits 0–7 and left into 8–15. `01` is Assistant and `05` Noise Control. `0x0501` means right Assistant, left Noise Control. |
| `09/1A` | Shared Noise Control cycle. Off `01`, ANC `02`, Transparency `04`, Adaptive `08`. Select at least two supported modes. `0B` skips Transparency. |
| `09/23` | Swipe duration. `00` Default, `01` Longer, `02` Longest. |

Respect the model's Adaptive support and Allow Off prerequisite. A cycle edit
needs a complete mask. The host can remember a selection when an echo is
missing. Across 45 Tahoe captures, all 16 hold-action and 32 cycle-mask
writes went **to** the earbuds. They establish no readback method.
A Pixel user verified the `0B` cycle without an echo. See the [control
catalog](../docs/control_commands.md) for action bits and packet examples.

### Native call controls

Control `09/24` uses the low nibble as a version. Require a fresh supported
version-0 report for the legacy writer. `00 03` means double press to end,
`00 02` single press to end. Both allow zero padding to four bytes.
Keep the full newer report (for example `01 23 02 00` on Tahoe) and disable
that writer. iOS 26.1 handles end-call bits 8–11 and mute bits 16–19 separately.

The Android 17 stock Phone check on Pro 3 / 9A348 confirmed end-call.
A single press failed to mute the uplink. LibrePods leaves mute to the
calling app. No verified Android handler for Software Mute (`09/27`) exists.
A call edit never delegates gestures via `09/39`. See
[Apple's host-side mute description](https://developer.apple.com/videos/play/wwdc2023/10233/).

## Stem controls without media playback

Ordinary `0x19` events are classified gestures. They can start paused media
or control an app even when audio is routed elsewhere. Raw sensor forwarding
and Fast Connect are unnecessary. Off-ear firmware behavior is a
[separate investigation](../docs/airpods-pro3-9b47/off-ear-controls.md).

- Require a bonded, connected, registered device, a live service, a positive
  session and the same connected control socket, past the pending state.
  A fresh `OWNS_CONNECTION = false` blocks dispatch. Ringing, calls and audio
  modes other than `MODE_NORMAL` suspend host actions.
- Check settings, foreground app and ownership at configuration and execution.
  On a primary change or `0x47`/`0x48`, retire prior events. A fresh role or
  `0x49`/`0x4A` allows reconfiguration. Ignore events until ready.
- On supported Pro 3 scrolling sessions, clear Button Send when rearming.
  Enter scrolling by clearing the delegation mask, then sending `09/05 = 1`.
  Restore `09/05 = 0` before the ordinary mask on exit. Compose native defaults
  for the other bud while a family is delegated. Camera and scroll actions
  also need the selected foreground app and an available accessibility action.

See the [session owner](core/src/main/kotlin/me/kavishdevar/librepods/core/devices/StemGestureSession.kt),
[service tests](app/src/test/kotlin/me/kavishdevar/librepods/services/StemControlsServiceTest.kt)
and [gesture setup](../docs/stem-controls.md).

### Android assistant dispatch

A bounded single-use request retains the original app rule and rechecks
settings, ownership and the assistant selection. Respect None. An activity
assistant gets explicit `ACTION_ASSIST`. For a selected voice service the
bridge waits until it is visible and on top, then calls `Activity.showAssist()`.
An accepted handoff gives no guarantee of visible UI or original-screen
context. See [Digital assistant](../docs/stem-controls.md#digital-assistant).

## Conversation Awareness

The preference is `09/28`. The **activity** frame is exactly
`04 00 04 00 4B 00 02 00 01 ss`. All 139 activity reports in 57 Tahoe
captures matched. A stage cannot set the preference. A valid report received
during a setting write takes precedence over local intent.

| Stage `ss` | Android action |
| --- | --- |
| `01` | Begin reduction for active media on this pair, or pause if Pause Music is selected. |
| `02` / `03` | Lower further / return to the initial reduction in an existing speech session. Keep the same baseline. |
| `04` or `06–09` | Start one 300 ms hold. Further terminal reports cannot extend it. A new phrase reuses the pending pause or volume baseline. |
| Other, including `05` | Leave the speech session unchanged. |

Deliver events in order from the live socket independently of the UI snapshot.
A recorded stage 2 lasted 26.5 s, so a short gap is insufficient to end speech.
Fades use up to ten writes 50 ms apart. Only explicit zero can mute audible
media. Restore only volume still owned by that session. Resume only after
observing inactive playback on that connection. External Play, a call, route
change, handoff or socket retirement cancels pending Play.

The banner waits up to 150 ms to correlate an unrequested Transparency change
with speech. Suppress that announcement and one corresponding return within
two seconds of speech ending. A matching local request wins. This display
delay never defers ducking. [Context flags](../docs/protocol/sensors.md#multimodal-context)
are observation only.

## Android ATT access

[ATTManager](core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/att/ATTManager.kt)
opens authenticated, encrypted Classic L2CAP PSM `0x001F` independently of AACP
and audio. Android's public `createL2capChannel` selects LE. LibrePods uses
the secure Classic socket helper. Use the negotiated L2CAP MTUs and discover
handles on **each** bearer. Do not send LE Exchange MTU.

| Characteristic | UUID | Accepted value |
| --- | --- | --- |
| Hearing Aid fitting (AHPS) | `A4120005-95C5-4D6F-9098-0F0B41457E0A` | 104-byte record |
| Custom Transparency (CT) | `D5621CC1-F7AB-45DB-9403-9EAF744D5390` | 104-byte record |
| Loud Sound Reduction | `A48FEC08-3921-43DB-82AA-AFBCE8EBB4FB` | Exactly one byte, `00` or `01` |

Only one request may be outstanding. Reject malformed or full-MTU responses.
Long values are unsupported. For writes, use `12` with response `13` if
advertised, otherwise `52` only where Write Without Response is advertised.
Loud Sound Reduction advertised properties `06`. A fresh readback confirms
the setting. The two directions passed on Pixel 10 Pro XL.

### Bounded ATT loading recovery, 2026-10-26

Wait for both a complete host initialization pass and fresh evidence on
the same control socket. Accept an 18-byte service-4 ConnectResponse with
status zero and version 1.2 or 1.3, or validated capabilities. A later
nonzero repeat cannot revoke success. A Pixel trace showed a failed AHPS
read **before** handshake acceptance. A fixed startup sleep cannot prove
readiness.

- After 12 s without acceptance, mark settings unavailable. A later valid
  response can start one load on the current owner. Defer while calls,
  mic use, recording or other settings work occupy the route.
- Each admitted characteristic read has a 15 s bound. Transport loss, EOF
  or a timeout permits a new bearer and fresh discovery. Allow up to three
  bearer attempts per owner, with at least five seconds between transient
  failure and the next initial load. Cancellation cannot reset that deadline.
- Rejection, malformed results or an uncertain write block automatic retries
  for that session. Never replay a write. Retiring ATT leaves AACP and audio
  available.

### Indications during reads

A complete Handle Value Indication (`1D`) within the MTU requires confirmation
(`1E`) even for an unknown handle. Discard its value and keep waiting for the
pending response. Previously, two Pixel traces showed a channel close about
5 ms after such indications. A separate link timeout had no indication.
See [Bluetooth ATT, section 3.4.7](https://www.bluetooth.com/wp-content/uploads/Files/Specification/HTML/Core-54/out/en/host/attribute-protocol--att-.html).

### Pro 3 HFP battery negotiation

Three Pixel RFCOMM sessions received `AT+IPHONEACCEV=1,1,96` with no line
terminator and closed about ten seconds later. The SDK 37 workaround applies
only to the synchronous battery-capable XAPL negotiation for `004C/2027`.
It changes that peer's exact `+XAPL=iPhone,2` to `+XAPL=iPhone,0`. AACP
battery reporting stays enabled. Fresh negotiation on the Pixel 10 Pro XL
removed the unterminated command and held HFP for over five minutes through
a call. Other disconnects need independent evidence.

## Independent hearing modes

| State | Where to read it |
| --- | --- |
| Enrollment and Hearing Aid | `09/2C`, enrollment first, enable second. `02 00 00 00` alone denotes inactive and unenrolled. |
| Shared assistance | `09/33`. Keep enabled while either Hearing Aid or Media Assist is on. |
| Media Assist | Shared gate and complete `0x53` processing record (PME). An explicit shared Off overrides legacy destination flags. |
| Custom Transparency | Its own ATT record. Enable only with both clinical modes confirmed off. |

Unknown state cannot establish Off. Enabling requires current enrollment,
fresh fitting data and inactive CT. Hearing Aid selects Transparency.
Media Assist preserves the listening mode and changes both PME flags
together. Preserve enrollment and curves. Verify each changed field by a
fresh report and the original fitting by reread on enable. See the
[record layouts and confirmation rules](../docs/protocol/hearing.md#mode-transactions).

## Headphone Accommodations

Legacy Phone and Media settings reuse the full 140-byte `0x53` record.
They require both clinical modes confirmed off. Legacy writes and clinical
Media Assist use different enrollment and confirmation rules. Named presets
also affect CT. A matching PME reply alone cannot verify the entire edit.
See [PME fields and presets](../docs/protocol/hearing.md#headphone-accommodations).

### Pixel 7 Pro AAC-ELD accommodations check, 2026-10-25

The listener heard no difference between master Off and On or between
Audiogram and Brightness / Strong on 48 kHz, 256 kb/s AAC-ELD. CT was
off at baseline and restoration. Both stock and Apple-vendor sessions
returned complete records, while other stock sessions received ATT `0x0E`
(Unlikely Error). Those captures isolate neither the permission rule nor
the processing path. [Readback and listening evidence](../docs/protocol/hearing.md#what-the-checks-established)
describes the other hosts.

## Hearing profile backup

The [backup format and restore checks](../docs/protocol/hearing.md#backup-and-restore)
cover a single enrolled Pro 3 / 9B47 pair. The app preserves a plain 413-byte
original in private no-backup storage. A failed restore can leave partial
changes. Reconnect and compare before another write.

## SPL0 ambient noise

The 57-byte WX report contains eight band powers and separate room estimates.
Use [the SPL0 layout and classifier](../docs/protocol/hearing.md#spl0-ambient-noise)
for a silent room check. Expired data means unknown. Neither the room
measurement nor the internal playback indicator calibrates per-ear output.

## Saved hearing diagnostics and calibration estimates

`A4120002` reads [saved hardware diagnostics](../docs/protocol/hearing.md#saved-diagnostics).
Only Pro 3 on 9B47 uses local history for the calibration estimate. The
follow-up to Pixel229 adds parsers for Pro 2 component flags and AirPods 4
ANC values. Tests used simulated ATT replies for those models. Availability
on the devices remains unverified. Reading these records starts no
self-check and leaves the fitting unchanged.

## Acoustic seal check on Pro 3

[Setup opcode `0x21`](../docs/protocol/hearing.md#acoustic-seal-check)
returns independent per-ear fit scores. The private playback check needs
an external verified stimulus. Standard builds include no audio asset.

## Host clock and sensors

After fresh hearing-capable identification, submit one `0x001B` clock per
control connection. Use a single sample for every field. The dongle uses the
same clock before automatic health reads.

| Frame offset | Encoding |
| --- | --- |
| 0 | `04 00 04 00 1B 00` |
| 6 | Unix seconds, u32 LE |
| 10 | Microseconds, u32 LE below 1,000,000 |
| 14 | UTF-8 byte count, u16 LE |
| 16 | Whole-second RFC3339 text with UTC `+00:00` and no NUL |

Reject clocks outside the supported range. This wall clock is independent
of RTP sample timestamps. For `0x17`, inspect the selector before assuming
WX. Ordinary AirPods 3 use RemoteHID. The Pro 3 path uses SensorDataWX.
See [motion framing](SENSOR-PROTOCOL.md) and [sensor timing](../docs/protocol/sensors.md#motion-and-heart-rate).

### Stem sensor readings

For Pro 3 / 9B47, identify matching `drvcomm` and `neorelay` descriptors on the same location.
Five services can be a valid catalog. Twenty services can arrive before an
explicit request. Neither count activates raw reports. See [discovery,
primary changes and forwarding](../docs/protocol/sensors.md).

### Multimodal Context and sensor streaming frequency

`0x52` carries opaque length-prefixed context. `0x55` reports a versioned
sensor streaming setting. Treat both as observations. [Captured layouts](../docs/protocol/sensors.md#multimodal-context)
explain the known shapes and limits.

## Temporary full charge

On direct Pro 3 / 9B47 with a fresh enabled `09/3B`, Charge to Full Now
sends the clock, clears the current prediction and requests a four-hour
exception. The normal preference stays unchanged. A completed send cannot
confirm charging. See [wire order and receipt](../docs/protocol/case.md#temporary-full-charge).

## Charging-case BLE battery fallback

Accept only a unique match to a saved bonded pair. Prefer fresh connected
readings. A case advertisement can supply missing levels for up to 90 seconds
without granting any ownership or connection rights. See the [case record
layout and synthetic example](../docs/protocol/case.md#battery-advertisements).

### Pro 3 case firmware version

CaseInfo `0x23` uses a 25-byte v3 body. A fresh case reply or a UARP active
version from A3122 establishes the installed build. A firmware offer does
not. See [case versions and transfer order](../docs/protocol/case.md#versions-and-updates).

For Pro 2, AirPods 4 and AirPods 5, use the matching case's active UARP
version after reconnect. The updater checks the connected family, Apple
catalog and endpoint model before serving an image. The [firmware family
table](../docs/protocol/case.md#firmware-families) distinguishes the two
signing layouts and the cases with packaged images.

## Receiver reports on AirPods Pro 3

Audio diagnostics can retain MTIC summaries over UARP (`0x4F`). A receiver
record can arrive **after** playback stops. Compare whole listening runs on
the same control connection, primary and route. An unmatched report cannot
identify a particular glitch. See the [decoder, session matching and
examples](../docs/protocol/telemetry.md).

Keep receiver target, fresh DelayReport, host send spacing and acoustic
latency separate. Direct [Game Mode](GAME-MODE.md) needs a verified native
route and fresh timing evidence after a target write. A steady sequence
of outgoing packets alone cannot establish clean playback.

The [firmware correction carrier](../docs/airpods-pro3-9b47/audio-utp-carrier-and-completion.md)
uses outer type 4, logical service 16 (UTP), kind 3, channel 6, selector 5,
with prefix `04 00 10 00 03 00 06 05` and 16 bytes of payload. Its final
destination is unresolved. A local credit return can follow send failure.
Do not infer a service-4 `0x0010` relay or a required Android acknowledgement.
Likewise, internal ST5, events `5`/`9` and policy message `0x10c` have their
own firmware namespaces.
