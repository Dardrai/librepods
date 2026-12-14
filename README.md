# LibrePods

Control your AirPods from Android or Linux. See the charge of each bud and
the case, switch listening modes, and choose what happens when you speak or
take an AirPod out.

**[Download LibrePods.apk](https://github.com/Ripthulhu/librepods/releases/latest/download/LibrePods.apk)**
· [Release notes and checksums](https://github.com/Ripthulhu/librepods/releases/latest)
· [Linux setup](linux/README.md)

## Get connected

| Setup | Where to start |
| --- | --- |
| Android 13 or later | [Install the APK](android/README.md#installation), allow Nearby devices and pair your AirPods in Bluetooth settings. [Check direct control support](android/README.md#direct-bluetooth-compatibility) for your phone. |
| Android with a Pico dongle | Choose **Settings → Pico dongle** to [manage a compatible board](android/DONGLE.md) over USB or Bluetooth. Select audio output separately. |
| Linux desktop | [Build the Qt app](linux/README.md) for tray controls and a command-line listening mode switch. |

## What you can do on Android

- [Customize the Quick Settings tile and stem controls](android/README.md#airpods-controls).
  Choose whether Conversation Awareness pauses music or lowers its volume.
- [Update the earbuds and charging case](android/README.md#airpods-firmware-updates)
  on AirPods Pro 3. Support for AirPods Pro 2, AirPods 4 and AirPods 5 is experimental.
- On AirPods Pro 3, request a full charge or [back up hearing settings](android/README.md#back-up-hearing-settings).
- On supported rooted Pixels, [try Game Mode and head tracking](android/README.md#native-aac-eld-game-mode-and-spatial-audio)
  with the experimental AAC-ELD encoder.

Available controls depend on the AirPods model, firmware and connection.
Recent testing focused on AirPods Pro 3 and the Pixel 10 Pro XL.

## Development

[Build the Android app](android/README.md#development-builds) ·
[Protocol reference](android/PROTOCOL.md) ·
[AACP opcode index](docs/opcodes.md) ·
[AirPods Pro 3 research](docs/airpods-pro3-9b47/README.md)

## Credits and licenses

This is Ripthulhu’s independent fork of [LibrePods](https://github.com/librepods-org/librepods).
Copyright (C) 2025 LibrePods contributors. LibrePods is licensed under
[GPL-3.0-or-later](LICENSE). Third-party licenses also apply. Review the
[encoder licensing notes](android/tools/native-owned-fdk-tests/README.md#build-and-license-boundary)
before distributing a build.

Apple and AirPods are trademarks of Apple Inc. This project is independent
of Apple and has no Apple endorsement.
