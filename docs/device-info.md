---
opcode: 0x001D
title: Device Information
description: Accessory information including the device name, model, serials and version strings.
---

# Device information

The accessory sends Information reports on AACP service `0x04`. The Android
parser checks the header `04 00 04 00 1D 00`, skips the first five payload
bytes, and reads 11 null-terminated UTF-8 fields in this order:

1. Name
2. Model number
3. Manufacturer
4. Accessory serial number
5. First version string
6. Second version string
7. Hardware revision
8. Updater identifier
9. Left bud serial number
10. Right bud serial number
11. Third version string

The version fields and their interpretation can vary by model. The parser
preserves the original payload, including any bytes after the known fields.

Information reports are used during connection and to confirm a
[rename](../android/PROTOCOL.md#device-name). The app can refresh its owned
control connection to obtain a fresh report. Opcode `0x0024` is a separate
[host identity message](../android/PROTOCOL.md#host-identity-experiments).

