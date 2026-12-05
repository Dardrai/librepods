# AACP opcodes

AACP messages on service `0x04` normally start with `04 00 04 00`, followed by
a little-endian 16-bit opcode and its payload. The [Android opcode enum](../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/types/Opcodes.kt)
also names messages for which LibrePods has no implemented feature.

| Opcode | Message | Reference |
| --- | --- | --- |
| `0x0001`, `0x0002` | Capabilities request and report | [Connection state and parsing](../android/PROTOCOL.md#connection-state-and-parsing) |
| `0x0003`, `0x0004` | Battery request and report | [Captured battery format](AAP%20Definitions.md#battery) |
| `0x0005`, `0x0006` | Ear-detection request and report | [Captured ear-detection format](AAP%20Definitions.md#ear-detection) |
| `0x0007`, `0x0008` | Primary-bud role request and report | [Primary bud and handover](../android/PROTOCOL.md#primary-bud-and-coordinated-handover) |
| `0x0009` | Control command | [Command identifiers and payloads](control_commands.md) |
| `0x000D`, `0x000E` | Audio-source request and report | [Source report validation](../android/PROTOCOL.md#connection-state-and-parsing) |
| `0x000F` | Request notifications | [Captured subscription packets](AAP%20Definitions.md#requesting-notifications) |
| `0x0010`, `0x0011` | Smart-routing relay and response | [Relay validation](../android/PROTOCOL.md#connection-state-and-parsing) |
| `0x0014` | Connection-priority list | Android opcode enum |
| `0x0017` | RTBuddy messages | [Sensor framing and report formats](../android/SENSOR-PROTOCOL.md) |
| `0x0019` | Stem press | [Press and Hold](../android/PROTOCOL.md#press-and-hold) |
| `0x001A` | Rename device | [Device name](../android/PROTOCOL.md#device-name) |
| `0x001B` | Host timestamp | [Host clock and sensors](../android/PROTOCOL.md#host-clock-and-sensors) |
| `0x001D` | Accessory information | [Device information](device-info.md) |
| `0x0022`, `0x0023` | Case information request and report | Android opcode enum |
| `0x0024` | Host device information | [Host identity experiments](../android/PROTOCOL.md#host-identity-experiments) |
| `0x0029` | Set country code | [Android ATT access](../android/PROTOCOL.md#android-att-access) |
| `0x002B` | Stream-state information | Android opcode enum |
| `0x002D`, `0x002E` | Connected-host list request and report | [Host-list validation](../android/PROTOCOL.md#connection-state-and-parsing) |
| `0x0030`, `0x0031` | Proximity key request and response | [Android parser](../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/packet/MagicKeysResponsePacket.kt) |
| `0x004B` | Conversation Awareness state | [Conversation Awareness](../android/PROTOCOL.md#conversation-awareness) |
| `0x004D` | Source feature capabilities | [Host identity experiments](../android/PROTOCOL.md#host-identity-experiments) |
| `0x004F` | UARP data | Android opcode enum |
| `0x0053` | Headphone Accommodations | [Preset and readback behavior](../android/PROTOCOL.md#headphone-accommodations) |
| `0x0058` | Microphone stream | [Call audio and microphone routing](../android/HQ-COMMUNICATION.md) |
| `0x0063` | Custom EQ | Android opcode enum |
