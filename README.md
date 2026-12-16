# LibrePods

Control your AirPods from Android or Linux. The Android app recognizes
**AirPods 1–5, AirPods Pro 1–3, AirPods Max and Max 2**.
On [supported models](android/README.md#supported-airpods) you can
**[update earbuds and cases directly from Android](android/README.md#airpods-firmware-updates)**,
customize the stems for each app and back up your hearing settings.

**[Download LibrePods.apk](https://github.com/Ripthulhu/librepods/releases/latest/download/LibrePods.apk)**
· [Release notes and checksums](https://github.com/Ripthulhu/librepods/releases/latest)
· [Android setup](android/README.md#installation) · [Linux setup](linux/README.md)
· [Feature availability](#feature-availability)

## Can I use it without root?

**Yes. Use Android 17 or later, or one of the Android 16 builds below.** The APK
requires **Android 13 or later**. A [Bluetooth bug on older builds](android/README.md#direct-bluetooth-compatibility)
can block AirPods controls even when music plays normally.

| Your phone | What you need for AirPods controls |
| --- | --- |
| Android 17 or later | Pair in Bluetooth settings and allow Nearby devices. No root required. |
| Android 16 with OxygenOS 16, ColorOS 16 or realme UI 7 | No root required. |
| Pixel on Android 16 QPR3 (`CP1A` builds) | Install the latest Google Play system update. No root required. |
| Android 13–15 and other affected Android 16 builds | Root and the LibrePods Xposed module enabled for Bluetooth. Shizuku alone cannot fix the connection bug. |
| Android 12 or earlier | The APK requires Android 13 or newer. |

### Which features need extra access?

| Access | What you can do on supported AirPods |
| --- | --- |
| **No root or helper** | Check batteries and ear detection, change listening modes, set up Conversation Awareness, rename your AirPods, assign stem actions and [update firmware](android/README.md#airpods-firmware-updates). |
| **[Shizuku or root](android/README.md#bluetooth-access-with-root-or-shizuku)** | Assist pairing and reconnection, pause and resume the same player when you remove and reinsert a bud, and use the in-app microphone recorder. Shizuku works without root. |
| **Root** | Enable [two-device audio switching](android/README.md#two-device-audio-switching) with Apple identity. On compatible Android 17 builds, use [spatial audio and head tracking](android/README.md#spatial-audio). |
| **Up-to-date rooted Pixel only** | Try the [native AAC-ELD encoder](android/AAC-ELD-XPOSED.md#what-you-need), [Game Mode](android/GAME-MODE.md) and [High-Quality Calls](android/HQ-COMMUNICATION.md). These need a compatible Android 17 Bluetooth build, Xposed and a separate encoder opt-in. |

The `Pixel` number in a release name identifies the build. The same APK
works on other supported phones.

## What sets this fork apart

- **[AirPods firmware updates](android/README.md#airpods-firmware-updates).**
  LibrePods downloads the package from Apple and handles case signing.
  Update both earbuds or just the case, then read the installed versions
  after reconnecting. [Check your model](android/README.md#airpods-firmware-updates)
  before installing. No iPhone or Mac required.
- **[Battery Health](android/README.md#battery-health).** Check charge cycles,
  reported capacity in mAh, temperature history and charging time for the
  components that report them.
- **[Hearing profile backup](android/README.md#back-up-hearing-settings).**
  Save the original fitting locally, compare all 16 thresholds and
  the other settings, then restore and verify them after reconnecting.
- **[Per-app stem controls](docs/stem-controls.md).** Keep volume swipes in
  your music player and try scrolling with the same stem in a reading app.
  Assign single, double and triple presses separately for each ear.
- **[Game Mode](android/GAME-MODE.md) and [playback diagnostics](android/README.md#investigate-a-playback-glitch).**
  On a supported rooted Pixel, experiment with AAC-ELD and the AirPods’
  receiver buffer. Mark a hitch and compare a clean run with a faulty one
  using reports from the AirPods themselves.

## Feature availability

These tables cover [Android Pixel232](android/release-notes/2.0.0-alpha.1-pixel232.md)
and the [Linux desktop app](linux/README.md). Check the [model guide](android/README.md#supported-airpods)
for your AirPods. Firmware and permissions also affect which controls appear.

**✅ Working** on supported setups · **🧪 Experimental** with the requirements
shown · **—** Unavailable

### Everyday controls

| Feature | Android | Linux | What you can do |
| --- | :---: | :---: | --- |
| Charge levels and ear detection | ✅ | ✅ | Check battery and wear state. On Android, use Shizuku or root for automatic pause and resume. |
| Listening modes | ✅ | ✅ | Switch between Noise Cancellation, Transparency, Adaptive and Off. Adjust Adaptive strength. |
| [Conversation Awareness](android/README.md#conversation-awareness) | ✅ | ✅ | Lower music while speaking. Android also offers separate volume levels for the start and rest of a conversation, or a full pause. |
| Rename AirPods | ✅ | ✅ | Change the name stored on the pair. |
| Quick controls | ✅ | ✅ | Use Android Quick Settings and the battery widget, or the Linux tray and [command-line shortcuts](linux/README.md#listening-mode-shortcuts). |
| [Stem assignments](docs/stem-controls.md#everyday-assignments) | ✅ | — | Set press actions for each ear, including while music is paused. |
| Accessibility settings | ✅ | — | Adjust press speed, hold duration and volume swipe speed. |
| Noise cancellation with a single AirPod | ✅ | 🧪 | Linux sends the One Bud ANC command on compatible pairs. Earbud behavior still needs a listening check. |
| Personalized Volume and sleep detection | ✅ | — | Enable automatic volume changes or pause media when you fall asleep on supported models. |
| [App rules](docs/stem-controls.md#app-rules), scrolling and camera shutter | 🧪 | — | Grant Accessibility access for per-app rules, scrolling (Pro 3) and the Pixel Camera shutter. |
| Head gestures | ✅ | — | Allow Phone access, then nod to answer or shake your head to decline. |
| [Two-device audio switching](android/README.md#two-device-audio-switching) | 🧪 | — | Connect two compatible hosts with the optional Apple identity setting. Requires root. |

### Firmware, battery and hearing

| Feature | Android | Linux | Scope |
| --- | :---: | :---: | --- |
| [Firmware checks and alerts](android/README.md#airpods-firmware-updates) | ✅ | — | Check Apple’s catalog for your model. Install support varies by model. |
| [Earbud updates](android/README.md#airpods-firmware-updates) | ✅ | — | Install over Bluetooth and verify the active build on both earbuds. Verified on Pro 3. |
| [Charging case updates](docs/protocol/case.md#versions-and-updates) | 🧪 | — | Update the case separately or with the earbuds. Verified on Pro 3. |
| [Pro 2, AirPods 4 and AirPods 5 updates](docs/protocol/case.md#firmware-families) | 🧪 | — | Earbud and case updates for both variants of each model. Apple package checks passed. Live transfers still need verification. |
| [Battery Health](android/README.md#battery-health) | ✅ | — | Pro 3. Reports can arrive at different times for each component. |
| [Charge to Full Now](android/README.md#temporary-full-charge) | 🧪 | — | Request a four-hour exception to Optimized Charge Limit. The case does not confirm acceptance. |
| [Hearing Aid and Custom Transparency controls](android/README.md#hearing-settings) | ✅ | — | Available controls depend on the pair and access to protected settings. Linux can display reported Hearing Aid status. |
| [Back up, compare and restore](android/README.md#back-up-hearing-settings) | ✅ | — | Pro 3 on 9B47 with an existing hearing profile. |
| [Audiogram import](android/README.md#preview-an-audiogram) | ✅ | — | Preview a file or enter values manually. Importing does not write to the buds. |
| [Heart rate](android/README.md#heart-rate) | ✅ | — | Pro 3. View readings, enable alerts or grant Health Connect write access. |

### Audio and diagnostics

| Feature | Android | Linux | Scope |
| --- | :---: | :---: | --- |
| [Native stereo AAC-ELD](android/AAC-ELD-XPOSED.md) | 🧪 | — | Up-to-date rooted Pixels only. Off by default. The opt-in tool requires a matching debug build. |
| [Game Mode over direct Bluetooth](android/GAME-MODE.md) | 🧪 | — | Requires the Pixel encoder and Pro 3. Choose a 15–60 ms receiver buffer, default 60 ms. This setting excludes the rest of the audio path. |
| [Head-tracked spatial audio](android/README.md#spatial-audio) | 🧪 | — | Needs root, Android 17 and a working spatializer. Head tracking requires Pro 3. |
| [AirPods microphone recorder](android/README.md#recorder-and-calls) | 🧪 | — | Record a WAV file in the app with microphone permission and Shizuku or root. |
| [High-Quality Calls](android/HQ-COMMUNICATION.md) | 🧪 | — | Keep stereo playback during a call. Requires the Pixel encoder and additional call routing support. |
| [Playback reports and Listening insights](android/README.md#investigate-a-playback-glitch) | 🧪 | — | Compare receiver reports without recording audio. Inspect noise control, volume and conversation activity. |
| [Stem and in-ear sensors](android/README.md#live-signals) | 🧪 | — | Inspect detailed wear states and run a short stem sensor check on Pro 3. |
| [Ambient noise](android/README.md#monitor-ambient-noise) | 🧪 | — | Run a silent 20-second room check across eight frequency bands. |

## Work in progress

- **More models.** Verify earbud and case updates on Pro 2, AirPods 4 and
  AirPods 5 hardware. Check [saved diagnostic readings](docs/protocol/hearing.md#saved-diagnostics)
  on Pro 2 and AirPods 4 with ANC.
- **Audio reliability.** Check [recovery after pauses and handoffs](android/GAME-MODE.md)
  over longer listening sessions, and test [long calls and VoIP](android/HQ-COMMUNICATION.md).
- **Hearing test calibration.** The room check works. Matching the sound
  pressure delivered to each ear remains [an open measurement problem](docs/protocol/hearing.md#what-the-checks-established).
  Pixel230 has no calibrated hearing test. The separate [Acoustic Seal Test](docs/protocol/hearing.md#acoustic-seal-check)
  requires a sound file excluded from the public APK.

## Development

[Build the Android app](android/README.md#development-builds) ·
[Documentation index](docs/README.md) ·
[Protocol reference](android/PROTOCOL.md) ·
[AirPods Pro 3 research](docs/airpods-pro3-9b47/README.md)

## Credits and licenses

This is Ripthulhu’s independent fork of [LibrePods](https://github.com/librepods-org/librepods).
Copyright (C) 2025 LibrePods contributors. LibrePods is licensed under
[GPL-3.0-or-later](LICENSE). Third-party licenses also apply. Review the
[encoder licensing notes](android/tools/native-owned-fdk-tests/README.md#build-and-license-boundary)
before distributing a build.

Apple and AirPods are trademarks of Apple Inc. This project is independent
of Apple and has no Apple endorsement.
