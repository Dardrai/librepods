# 11 December 2026 firmware corrections

This pass rechecks the supplied **AirPods Pro 3 / 9B47** firmware against the
protocol reference at repository commit
`23963b9edb260006433498cea80f08b8b966def6`. It corrects five interpretations
and links their bounded source evidence. The review covers existing captures and leaves runtime behavior unchanged.

The [evidence package](evidence/protocol-audit-20261211/README.md) contains
full-image identities, selected instruction/table checks, reproducible static
verifiers and one controlled replay of actual firmware instructions. Original
firmware and private captures are not distributed.

The subsequent [clock and sensor follow-up](clock-and-sensor-followup.md)
extends these findings with tracker/PLL limits and error paths, receiver-mode
identities and SCM timestamp provenance. The five corrections below retain
their original evidence boundary; the linked follow-up records what was
closed next.

The later [audio lifecycle pass](audio-lifecycle.md) adds state-dependent
tracker reset scopes, cancellation and completion errors, and DSP effective
state rules. These internal lifecycle findings do not add a host reset opcode.

## Corrections at a glance

| Area | Earlier wording or gap | Corrected interpretation |
| --- | --- | --- |
| Receiver target `0x0b` | First value byte is the millisecond target | The local handler reads a **little-endian u16**; **15–1000 inclusive** gates peer storage/controller propagation. The later active-target follow-up shows a separate common-tail route; canonical wire values still occupy four bytes |
| Native audio-quality metric | Matching type/version/length permits PLC/GAP histogram labels | Those labels require the **`dwn0` collector branch**. Modes 4/5 populate shared positions from other counters |
| Internal Neo classifiers | Codes 2/4 were unnamed because the raw captures lacked them | Named firmware completion paths establish **2 = DoubleClick**, **4 = TripleClick**, separately from live capture evidence |
| Neo report 01 tail | Bytes 12–19 were preserved without a source assignment | They copy the **input frame's paired words**, separately from the dispatch-clock header; their timebase remains unknown |
| Host control catalog | A listed name could appear to imply an implemented setter | Several named IDs reach the inspected 9B47 callback's return path; ID `0x42` is in the table range but also lacks a local setter |

## 1. Receiver target: wider field, exact validation, unchanged wire container

The ordinary AACP opcode-9 parser accepts a body containing opcode, control ID
and either a one-byte or four-byte value. The canonical command stays:

```text
04 00 04 00 09 00 ID V0 V1 V2 V3
```

The four-byte value is read little endian and passed unchanged into the
normalized control record. Control `0x0b` then uses a halfword load at RKOF
`0x9691a`. It checks unsigned bounds **15** and **1000** before calling its
peer-property setter. Both the property update and a subsequent internal message
preserve the halfword.

| Requested target | Canonical value bytes | Peer-property branch validation |
| ---: | --- | --- |
| 0 ms | `00 00 00 00` | Skips setter; not a default request |
| 14 ms | `0e 00 00 00` | Skips setter |
| 15 ms | `0f 00 00 00` | Reaches setter |
| 150 ms | `96 00 00 00` | Reaches setter |
| 256 ms | `00 01 00 00` | Reaches setter |
| 1000 ms | `e8 03 00 00` | Reaches setter |
| 1001 ms | `e9 03 00 00` | Skips peer setter; separate active-target tail can still run |

The [12 December active-target follow-up](audio-start-and-targets.md#1-receivebuffer-has-a-separate-active-target-route)
corrects a wider interpretation of this table: skipping this setter does not
mean the complete handler has no effect. Its common tail can reach the active
target callback, whose second check rejects below 15 but does not reject above
1000. The earlier bounded validation result remains a result about the named
peer-property branch.

Keep the upper two value bytes zero. Do not shorten the command to a two-byte
value: that would create a five-byte opcode body, which this parser rejects.
The accepted short compatibility form has just **one** value byte, not two.

This does not expand LibrePods' selected 15–60 ms range or establish that a
range-valid target becomes active, achieves that acoustic latency, or provides
stable playback. It also does not explain the reported audio distortion. The
earlier finding that a target change retains clock-controller state remains
separate and unchanged.

**Evidence:** [ReceiveBuffer ingress, validation and storage](evidence/protocol-audit-20261211/receive-buffer/FINDINGS.md).

The validation package's standard-library verifier decodes the relevant branches
and exhausts all 65,536 halfword values; exactly 986 reach the modeled setter branch. That
exhaustive check models the inspected validation, rather than executing the
entire firmware.

The [later controller follow-up](audio-ingress-and-recovery.md#4-receivebuffer-has-a-separate-controller-gap-monitor-consumer)
resolves internal operation `0x35` to controller command FC35. That branch
configures a packet-gap threshold/selector and resets its monitor history,
including on an unchanged value. The later active-target follow-up closes a
different, conditional route to the source-clock target store.

## 2. MTIC positions do not have one unconditional histogram meaning

The installed native audio-quality exporter still has ID/version
`0x00110001` and a 451-byte descriptor payload. The earlier offsets remain
correct, but the collector supplying them has different branches:

| Collector branch | Positions normally labeled PLC | Positions normally labeled GAP |
| --- | --- | --- |
| `dwn0` | Four decoder PLC histogram bins | Four decoder GAP histogram bins |
| Mode 4, component `dull` | Four zeros | Three selected/combined values from a 56-byte property reply, followed by zero |
| Mode 5, component `dult` | Four zeros | Three selected/combined values from a 20-byte property reply, followed by zero |

Modes 4/5 take 32-bit property values and narrow them to 16 bits. One field is
the low halfword of a sum. These instructions do not implement the decoder
histogram's saturation rule. The common snapshot callback copies all three
branches into the same cache positions, with no mode check in that copy.

The controlled instruction replay demonstrates this distinction. For one
mode-5 input, `0x4ffff + 0x50002` becomes `0xa0001`, and the actual halfword
store writes **1**. The four apparent PLC slots are zero even though the
branch never requested the decoder's PLC histogram.

Therefore a future decoder can recognize the record family from its metadata,
but it should preserve these words without histogram labels until it proves
the producing branch. An apparent zero cannot independently establish zero
concealment, and type/version/length cannot supply that missing provenance.

The snapshot callback does not copy the mode record it obtained. This does
not prove that no useful discriminator exists elsewhere in the whole payload.
Nor does the replay establish that normal playback selects mode 4/5 or that
either produces a live MTIC offer. The native audio-quality record itself is
still absent from the reviewed captures.

**Evidence:** [collector-mode and common-copy proof](evidence/protocol-audit-20261211/mtic/FINDINGS.md),
including exact offsets, supplied inputs, substituted environment boundaries
and the three replay results. The [transport reference](audio-transport.md)
and [implementation guidance](audio-enablement.md) now carry this qualification.
The older evidence receipts remain unchanged as the record of the `dwn0` trace.

## 3. Internal double/triple classifier names are now grounded in code

RTPF's named double-click completion path supplies **2** to the classifier
store helper; the triple-click path supplies **4**. That byte reaches the
classifier field at Neo report 01 byte **11**. This closes the naming gap
without guessing from enum order.

RKOF's separate forwarding table maps internal values 1–6 to AACP events
`05 06 08 07 03 04`. Thus internal 2/4 correspond to ordinary double/triple
events 6/7 when that forwarding path runs. Internal Neo values and AACP event
values remain different namespaces.

The original raw captures still contain no internal 2/4 samples. Decoders
should mark these names as firmware-derived, preserve unknown future values,
and retain the existing observed-name provenance for marked captures. The
trace does not bypass the classifier's wear/processing gate or establish
unconditional host delivery.

**Evidence:** [named classifier stores and conversion](evidence/protocol-audit-20261211/stem/FINDINGS.md#1-doubletriple-names-come-from-classifier-stores-not-guessed-ordering).
The updated [stem reference](stem-input.md#classified-and-physical-stem-events-neo-01--relay-d1)
lists both the meanings and their evidence levels.

## 4. The Neo tail is an input-frame value, not unexplained padding

The 20-byte Neo report 01 / relay D1 has two separately sourced eight-byte
fields:

| Report offsets | Proven source | Interpretation limit |
| --- | --- | --- |
| 2–9 | Clock read performed when the report is dispatched | Preserve the existing raw-tick guidance |
| 12–19 | Mando message words `+5/+9`, through the input frame and Neo engine, copied unchanged | Preserve as `source_frame_word`; sample-time units and relation to the header clock are unproved |

The second pair is saved at Neo engine `+0x30/+0x34`, packed after the
valid/edge/classifier bytes, and copied to report offsets 12/16. No conversion
or subtraction occurs along that copy path. The source could prove useful for
event alignment, but this pass does not establish a common epoch, synchronized
clock, reset behavior or a valid gesture-latency calculation.

**Evidence:** [input-frame-to-report copy chain](evidence/protocol-audit-20261211/stem/FINDINGS.md#2-report-01-has-two-separately-sourced-eight-byte-words).

## 5. Separate the control catalog from demonstrated local setters

The common RKOF control table covers **66 entries, IDs 1 through `0x42`**.
Its `ID - 1 <= 0x41` check must not be mistaken for a maximum ID of `0x41`.

IDs `0x1e`, `0x27`, `0x38`, `0x3f`, `0x40` and `0x41` directly select a
return epilogue in this callback. ID `0x42` selects the common context gate,
but then reaches the same return without an identifier-specific setter.

This matters especially for names such as `DisableButtonInput` and
`ExtendedHoldAndRelease`: the name alone does not establish another usable
stem action or suppression mechanism on these buds. The working `0x05` and
`0x39` delegation consumers have their own positive evidence.

The result is scoped to the inspected callback. It does not rule out upstream
forwarding, another processor, or another firmware implementation, and it
does not identify a capability bit or acknowledgement policy.

**Evidence:** [dispatch table and return paths](evidence/protocol-audit-20261211/control-dispatch/FINDINGS.md).
The [control reference](../control_commands.md#model-and-firmware-scope) now
distinguishes catalog names from receiver contracts.

## Most useful remaining research

The next audio-telemetry step is to trace a reliable discriminator or an
export-path restriction to `dwn0`, then retain an actual native audio record
with stream/connection context. Only after that can the histogram fields
support a meaningful playback diagnostic.

For stem reports, the next gaps are marked raw double/triple captures and the
producer/timebase of `source_frame_word`. Neither those fields nor the newly
named classifiers resolve the existing off-ear activation/restoration question.
The [off-ear reference](off-ear-controls.md) retains that separate boundary.
