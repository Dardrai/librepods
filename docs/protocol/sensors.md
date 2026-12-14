# Pro 3 sensors and service discovery

[Android protocol reference](../../android/PROTOCOL.md) · [Motion wire formats](../../android/SENSOR-PROTOCOL.md) · [9B47 stem input](../airpods-pro3-9b47/stem-input.md)

Use ordinary `0x19` for [classified Android actions](../../android/PROTOCOL.md#stem-controls-without-media-playback).
The WX catalog lists sensor providers. A catalog, an acknowledged feature
change and a flowing stream of input reports are separate observations.

## Discovery

**Live signals → Stem sensors** counts distinct service addresses on the
current connection. An ordinary Pixel connection can advertise five services
in groups of one, two and two. A 13-list replay across nine Pixel captures
found nine type 1 and four type 3 catalogs. Both can carry descriptors.
Require matching `drvcomm` and `neorelay` identities, the same location
and the reviewed HID descriptors. A location does not identify an ear.

A primary change invalidates both bindings and readings even when addresses
repeat. Swap start (`47`/`48`) blocks stem requests until completion
(`49`/`4A`) or a valid changed role (`08`). With the viewer open and audio
idle, request a fresh catalog once after 500 ms if the providers have not
already arrived. **Reconnect controls** repeats ordinary setup without
Fast Connect. A failed settings restore requires a full reconnect.

### Optional connection sequence

On a direct Pro 3 / 9B47 connection, the standard retry and Fast Connect
trial reopen only the controls. Both require idle sensors, calls and mic.
Playback can be paused or steady from the same phone, with matching
Android route, AirPods media source and active local player. The raw
test and ordinary post-swap control reconnect still require paused audio.

| Step | Operation |
| --- | --- |
| 1 | Retire the existing control socket. Wait one second. Open the temporary socket and require positive service-4 acceptance. Capabilities alone are insufficient. |
| 2 | About 250 ms after acceptance, leave the setup slot empty for standard retry. For the approved Fast Connect trial send exactly `04 00 04 00 45 00` once. |
| 3 | Hold for one second, close only that socket, wait a **separate** second and open a fresh control socket. Require fresh acceptance. |
| 4 | After about 250 ms announce D7. At 200 ms intervals request notifications, capabilities, then all WX descriptors. Do not send `45` again. |
| 5 | Wait for the first descriptor burst plus 1.2 s, or 45 s if none arrives. Resume ordinary clock, host options, hold settings and remaining initialization. Continue accepting late descriptors. |

These delays are host policy. The [Probe comparison](../airpods-pro3-9b47/capture-findings.md#progress-from-five-services-to-raw-input)
observed first descriptors 48 ms to 34.3 s after the query. Four primed
runs yielded 20 services. An ordinary control reconnect yielded five.
Fast Connect has **no verified undo** and cannot guarantee a larger catalog.
The sequence leaves raw forwarding off.

### Fresh Classic connections

**Automatic stem discovery** defaults off per pair. Enabling it sends
nothing immediately. Following an observed Classic disconnect, LibrePods
uses the last known supported identity and consumes the opportunity at
the first control attachment. Conflicting metadata cancels it. Busy audio,
calls, microphone, active sensors, incompatible setup or failure can consume
the opportunity without sending. Neither a BLE disconnect nor a control
reopen qualifies. A missed disconnect or process restart falls back to
ordinary setup. Turning the option off prevents future automatic sends.

**Check on next Bluetooth connection** arms a one-shot diagnostic on that
pair for two minutes. It has the same idle requirement, consumes failed
attempts and cannot survive process death. Closing audio profiles alone
can leave Classic connected.

| Pixel / 9B47 observation | Result |
| --- | --- |
| Full Classic reconnect without priming, then an idle primary change | Five services persisted on two links. |
| Primed retry during music on an existing link | Five remained after 45 s. A later primary change with music paused exposed 20 without another host request. Both swap directions worked in separate runs. |
| Fresh idle Classic link, one-shot setup | Fast Connect at 259 ms. First 20 descriptors 635–713 ms after replacement acceptance, before the WX request at 864 ms. A second 20 arrived at 928–1,016 ms. |
| Fresh idle link, automatic option only | Fast Connect at 258 ms. First 20 descriptors at 361–473 ms, then the same 20 after the 874 ms query. Primary stayed right. No raw forwarding. |

Count unique services across bursts. If five remain after a primed retry
and a current `08` role is available, the guide can suggest pausing,
docking only the indicated primary for ten seconds and wearing it again.
The first fresh-link test bound driver 1 and relay 9 at location 1. Never
hardcode these IDs.

The [firmware evidence](../airpods-pro3-9b47/host-features.md#opcode-0x45-minimal-frame-and-measured-boundaries)
suggests a later provider snapshot can sample a changed peer budget.
A descriptor query enumerates eligible services. The recordings do not
reveal the live budget, category mask or exact snapshot time.
LibrePods leaves the persistent `stdymode` feature untouched. Its read
handler returns an error, input 9 can predate a queued change and a change
can propagate to the other bud.

## Forwarding and input

Check the full u16 LE WX body length. Repeated field-7 inputs can accompany
a single SET or GET reply (field 9 or 11). One 169-byte capture contained
four inputs and the driver `82 01` GET result. Only the matching feature
reply can confirm an operation.

The [15-second test](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/StemProbe.kt) requires
fresh firmware identity, an idle route and the verified provider pair.
Read original settings, confirm edits by readback and enable driver
feature `82` last. Attempt to restore changed settings on exit. Allow
one attempt per connection. A Pixel run received 1,902 reports and
verified restoration. Losing the connection or changing providers can
prevent that check.

[StemReports](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/StemReports.kt) accepts reviewed
type-3 relay input. The viewer keeps up to 120 readings per signed series
while open. A gap represents missing data. For classified events, accept
only 20-byte `D1` records from the bound relay. Ignore native `01` copies
and adjacent duplicates. Byte 10 gives press/release (1/2). With no edge,
byte 11 gives single, double, hold, triple, swipe up or swipe down (1–6).
Double and triple await live confirmation. The last 12 events are local
diagnostics and never dispatch controls.

## In-ear detection

Ordinary `06` wear reports describe both buds in primary/secondary order.
Count repeats even without changes. A [D9 classifier read](../airpods-pro3-9b47/ied-diagnostics.md#reading-the-active-provider-in-librepods)
samples the **current primary**. A primary change clears that reading.
The Pixel checks distinguished In ear, Checking for ear contact and On a
surface with raw forwarding off.

**Live signals → In-ear** starts passive. Count field-7 records, those
addressed to the bound provider and those matching the verified 28-byte
format separately. WX types 1 and 3 qualify. Feature replies cannot
increase spontaneous-input counts. **Check forwarding** performs a single
driver-feature `82` GET without writing.

**Follow wear events** groups ordinary reports after 300 ms of quiet.
An idle viewer can request D9 at most once per second. Events expire
after two seconds. There is no periodic poll or retry without a new event.
Label replies separately. A mode change resets the observation. Closing
the tab, backgrounding or losing the connection cancels follow mode.
The Pixel saw ordinary wear notices without spontaneous detailed inputs.

## Motion and heart rate

Ordinary AirPods 3 (A2564/A2565) use RemoteHID `0x00000800` with a matching
XML declaration. Pro 3 uses SensorDataWX. Packed WX log types 5 and 7
require the current motion provider and a validated 56-byte layout. Type
7 needs one packed stream entry. This form has a device timestamp and no
counter. Duplicate, missing and backwards timestamps cannot increase the
fresh rate. A static pose can still be fresh. Reset the measurement window
on primary changes.

Pro 3 calibration follows pair, firmware, physical primary and the opaque
second role byte. Secondary Connected and Quickdisconnect changes alone
can reuse the mounting basis. Live motion still checks the entire role
and session. Conflicting prior profiles require recalibration.

For heart rate, discovered RTBuddy bindings take precedence over legacy
IDs 19, 20 and 84. A new descriptor generation retires old bindings.
After withdrawal, suppress legacy fallback until a new sensor/control
session. Activation service IDs are distinct from report IDs.

## Multimodal Context

| Opcode | Observed shape | Interpretation |
| --- | --- | --- |
| `0x52` | u16 LE length plus opaque bytes. The viewer recognizes `03 00 02 01 xx` with `xx` = 0 or 1. | Tahoe forwards context to accessory observers. The flag's meaning is unresolved. |
| `0x55` | Version 1, length 1 as u16 LE and a byte. `01 01 00 19` idle, `01 01 00 32` during playback. | Sensor Streaming Config. Tahoe's `BTAccessoryManagerGetSensorStreamingFrequency` reads that byte. The values 25/50 do not establish measured Hz. |

Keep unknown shapes opaque. Neither message changes playback, sensor
subscriptions, receiver buffers or RTP timing. Adaptive Volume is `0x4C`.
Display the reported setting, requested interval, received rate and fresh
poses separately.

The [Context timeline](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/ContextTimeline.kt)
groups speech stages, wear, role, mode, the preference and manual markers.
A primary change clears the preceding stage. CSV includes elapsed times
and numeric values for up to 128 events.

Across 57 Tahoe captures, 139 conversation reports and 30 matching context
messages appeared. Nine flag-0 messages followed stage 8 by 1–30 ms.
Ten flag-1 messages followed stage 9 by 91,447–92,040 ms. In a separate
Pixel check, Transparency followed five stage-1 starts within 2–7 ms.
Ducking was audible. No recognized flag, stage 8 or stage 9 appeared
in about 225 s. This leaves the delayed stage-9 association untested there.
