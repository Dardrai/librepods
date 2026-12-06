# LibrePods for Android

AirPods controls with an Apple-style interface, an optional Material theme, and
Pico dongle integration. This is the Android-focused
[Ripthulhu fork](https://github.com/Ripthulhu/librepods) of
[LibrePods](https://github.com/librepods-org/librepods).

## Download

**[Download Android APK](https://github.com/Ripthulhu/librepods/releases/latest/download/LibrePods.apk)**

[Current release: notes, checksums and encoder source](https://github.com/Ripthulhu/librepods/releases/latest)

Requires Android 13 or later. Direct Bluetooth compatibility depends on the
phone's Bluetooth stack. Install a newer build signed with the same fork
certificate over your existing installation to keep its settings.

[Installation and device compatibility](android/README.md#installation)

## Connect your AirPods

| Connection | Setup |
| --- | --- |
| Phone Bluetooth | Pair directly with Android. Root or Shizuku can help with pairing and reconnecting. Supported rooted Pixel builds can also use experimental native AAC-ELD and Game Mode. See [Bluetooth access](android/README.md#bluetooth-access-with-root-or-shizuku). |
| Pico dongle | Use a compatible dongle for audio and manage its settings from LibrePods. Control access depends on the USB or Bluetooth connection and firmware. See the [dongle guide](android/DONGLE.md). |

Listening modes, battery status, ear detection and supported AirPods settings
share the same interface. Feature availability depends on the AirPods model,
firmware and selected connection. Owners of directly paired AirPods Pro 3 can
[check and install firmware updates](android/README.md#airpods-firmware-updates).

For NTPods on Windows, follow the [phone–PC connection guide](android/README.md#link-ntpods-on-a-pc).
For the inherited desktop app, see the [Linux guide](linux/README.md).

## Development

- [Build, signing and CI instructions](android/README.md#development-builds)
- [GitHub Actions and check reports](https://github.com/Ripthulhu/librepods/actions/workflows/ci-android.yml)
- [Fork history and known limitations](android/PIXEL-REWRITE.md)
- [Android protocol contracts](android/PROTOCOL.md) and [AACP opcode index](docs/opcodes.md)

Normal Android builds compile the AAC-ELD/PCM32 encoder from pinned source.
Trusted GitHub builds use the established fork signing key. Releases include
the APK, encoder source and checksums.

## Credits and licenses

Copyright (C) 2025 LibrePods contributors. LibrePods is licensed under
[GPL-3.0-or-later](LICENSE); existing third-party licenses also apply. See the
[encoder license boundary](android/tools/native-owned-fdk-tests/README.md#build-and-license-boundary).

The [earlier README and upstream background](docs/UPSTREAM.md) preserve the
original project information, supporter and contributor acknowledgments, Linux
information, license text and trademark notices. This fork is independent of
the upstream maintainers. AirPods and Apple trademarks belong to Apple Inc.;
the project is not affiliated with or endorsed by Apple.
