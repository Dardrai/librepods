# AirPods Pro 2 packet examples

These are captures from AirPods Pro 2 (USB-C) on firmware 7A305. The setup
messages were observed with PacketLogger on an Intel Mac running macOS
Sequoia 15.0.1. All packet bytes below are hexadecimal.

For implementation, use the [Android protocol reference](../android/PROTOCOL.md),
[opcode index](opcodes.md) and [control identifiers](control_commands.md).
The examples show a single host and firmware combination. Discover the
available controls and sensor services on each connection.

## Handshake

The host opens Classic Bluetooth L2CAP PSM `0x1001` (4097) and requests service 4.

```text
00 00 04 00 01 00 02 00 00 00 00 00 00 00 00 00
```

After acceptance, this Mac announced its capabilities with opcode `0x004D`.
The captured mask is specific to this setup.

```text
04 00 04 00 4D 00 FF 00 00 00 00 00 00 00
```

## Requesting notifications

The first subscription came from the Mac. The second mask also elicited
reports on this pair. Neither mask identifies which controls a model implements.

```text
04 00 04 00 0F 00 FF FF FE FF
04 00 04 00 0F 00 FF FF FF FF
```

## Battery

Opcode `0x0004` carries a count followed by that many five-byte records.
Validate the length before decoding. In this example, the count is three.

```text
04 00 04 00 04 00 03
02 01 64 02 01
04 01 63 01 01
08 01 11 02 01
```

| Component | Level | Status |
| --- | --- | --- |
| `02` right | `64` = 100% | `02` discharging or idle |
| `04` left | `63` = 99% | `01` charging |
| `08` case | `11` = 17% | `02` discharging or idle |

Both the second and fifth bytes of each record are `01` here. Keep unknown
status values distinct from a zero charge. For newer charging behavior, see
[case and charging](protocol/case.md).

## Ear detection

```text
04 00 04 00 06 00 [primary] [secondary]
```

Each slot reports `00` in ear, `01` out of ear or `02` in case.
A primary change can reverse the slot order. Use the current
[role report](../android/PROTOCOL.md#primary-bud-and-coordinated-handover)
before labeling either slot left or right.

## Controls

These examples share the same envelope. Read the control identifier
after opcode `0x0009` before interpreting the value.

```text
04 00 04 00 09 00 [control] [value] 00 00 00
```

| Control | Value on this pair |
| --- | --- |
| `0D` current listening mode | `01` Off, `02` ANC, `03` Transparency, `04` Adaptive |
| `1A` modes in the press-and-hold cycle | Combine bits `01` Off, `02` ANC, `04` Transparency, `08` Adaptive |
| `28` Conversation Awareness preference | `01` enabled, `02` disabled |
| `2E` Adaptive Audio strength | 0–100 decimal |

For example, `1A 06` puts ANC and Transparency in the rotation.
`0D 03` switches directly to Transparency. See [press and hold](../android/PROTOCOL.md#press-and-hold)
for the current validation rules.

## Conversation Awareness

```text
04 00 04 00 4B 00 02 00 01 [stage]
```

The activity stage changes during speech. It does not report whether the
feature is enabled. See [stage handling](../android/PROTOCOL.md#conversation-awareness)
for how Android decides when to pause, lower volume and restore it.

## Device information and rename

The [information report](device-info.md) contains serial numbers. Remove
those before sharing a capture. A rename message carries a little-endian
16-bit length in UTF-8 bytes.

```text
04 00 04 00 1A 00 01 [length lo] [length hi] [UTF-8 name]
```

Confirm the name with a new report as described under
[device name](../android/PROTOCOL.md#device-name).

## Other channels

A case-sound write in this capture began with `12 3A 00 01 00 08` followed
by `00` for On or `01` for Off. The first three bytes belong to ATT and include
a connection-specific handle. [Discover the handle](../android/PROTOCOL.md#android-att-access)
before use. The [hearing records](protocol/hearing.md) guide covers the
separate accommodations and transparency formats.

## Head tracking

The captured start and stop messages used opcode `0x0017`.

```text
04 00 04 00 17 00 00 00 10 00 10 00 08 A1 02 42 0B 08 0E 10 02 1A 05 01 40 9C 00 00
04 00 04 00 17 00 00 00 10 00 11 00 08 7E 10 02 42 0B 08 4E 10 02 1A 05 01 00 00 00 00
```

Identify the motion report variant before reading offsets. See the
[sensor protocol](../android/SENSOR-PROTOCOL.md) for framing, signed
quaternion components and session lifetime.
