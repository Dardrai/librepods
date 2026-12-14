# LibrePods

AirPods controls for Android and Linux. With this fork you can **update
your AirPods Pro 3 and their charging case directly from Android**,
back up your hearing settings and see what the earbuds report after playback.

**[Download LibrePods.apk](https://github.com/Ripthulhu/librepods/releases/latest/download/LibrePods.apk)**
· [Release notes and checksums](https://github.com/Ripthulhu/librepods/releases/latest)
· [Android setup](android/README.md#installation) · [Linux setup](linux/README.md)
· [Feature availability](#feature-availability)

> [!IMPORTANT]
> **The native AAC-ELD encoder and direct Game Mode currently work only on
> up-to-date Google Pixels.** You need a compatible Android 17 Bluetooth
> build, root and [Xposed setup](android/AAC-ELD-XPOSED.md#what-you-need).
> AirPods firmware updates and everyday controls have [broader Android support](android/README.md#direct-bluetooth-compatibility).

## What sets this fork apart

- **[AirPods firmware updates](android/README.md#airpods-firmware-updates).**
  LibrePods downloads the package from Apple and handles case signing.
  You can update the case on its own. On Pro 3, we [verified the new build](docs/protocol/case.md#versions-and-updates)
  on both earbuds and the case after reconnecting. No iPhone or Mac required.
- **[Battery Health](android/README.md#battery-health).** Check charge cycles,
  reported capacity in mAh, temperature history and charging time for the
  components that report them.
- **[Hearing profile backup](android/README.md#back-up-hearing-settings).**
  Save your original Pro 3 fitting locally, compare all 16 thresholds and
  the other settings, then restore and verify them after reconnecting.
- **[Per-app stem controls](docs/stem-controls.md).** Keep volume swipes in
  your music player and try scrolling with the same stem in a reading app.
  Assign single, double and triple presses separately for each ear.
- **[Game Mode](android/GAME-MODE.md) and [playback diagnostics](android/README.md#investigate-a-playback-glitch).**
  On a supported rooted Pixel, experiment with AAC-ELD and the AirPods’
  receiver buffer. Mark a hitch and compare a clean run with a faulty one
  using reports from the AirPods themselves.

## Get connected

| Setup | Where to start |
| --- | --- |
| Android 13 or later | [Install the APK](android/README.md#installation), allow Nearby devices and pair your AirPods in Bluetooth settings. [Check direct control support](android/README.md#direct-bluetooth-compatibility) for your phone. |
| Android with a Pico dongle | Choose **Settings → Pico dongle** to [manage a compatible board](android/DONGLE.md) over USB or Bluetooth. Select audio output separately. |
| Linux desktop | [Build the Qt app](linux/README.md) for tray controls and a command-line listening mode switch. |

## Feature availability

The Android column covers [Pixel229](android/release-notes/2.0.0-alpha.1-pixel229.md).
The Linux column covers the Qt desktop app built from this repository.
Features depend on the model, firmware and connection. Most recent device
testing used AirPods Pro 3 on 9B47 and a Pixel 10 Pro XL.

**✅ Working** on supported setups · **🧪 Experimental** with the requirements
shown · **🚧 In progress** outside the public APK · **—** Unavailable

### Everyday controls

| Feature | Android | Linux | What you can do |
| --- | :---: | :---: | --- |
| Charge levels and ear detection | ✅ | ✅ | See left, right and case charge. Pause music when you remove your AirPods. |
| Listening modes | ✅ | ✅ | Switch between Noise Cancellation, Transparency, Adaptive and Off. Adjust Adaptive strength. |
| [Conversation Awareness](android/README.md#conversation-awareness) | ✅ | ✅ | Lower music while speaking. Android also offers separate volume levels for the start and rest of a conversation, or a full pause. |
| Rename AirPods | ✅ | ✅ | Change the name stored on the pair. |
| Quick controls | ✅ | ✅ | Use Android Quick Settings and the battery widget, or the Linux tray and [command-line shortcuts](linux/README.md#listening-mode-shortcuts). |
| [Stem assignments](docs/stem-controls.md#everyday-assignments) | ✅ | — | Set press actions for each ear, including while music is paused. |
| Accessibility settings | ✅ | — | Adjust press speed, hold duration and volume swipe speed. Allow noise cancellation with a single AirPod. |
| Personalized Volume and sleep detection | ✅ | — | Enable automatic volume changes or pause media when you fall asleep on supported models. |
| [App rules](docs/stem-controls.md#app-rules), scrolling and camera shutter | 🧪 | — | Override controls per app. Scrolling needs Pro 3. Camera and scrolling require Accessibility access. |
| Head gestures | ✅ | — | Nod to answer a call or shake your head to decline. |
| [Two-device audio switching](android/README.md#two-device-audio-switching) | 🧪 | — | Connect two compatible hosts using Android’s optional Apple identity setting. |
| [Pico dongle controls](android/DONGLE.md) | ✅ | — | Manage the board over Bluetooth or USB. Select audio output separately. |

### Firmware, battery and hearing

| Feature | Android | Linux | Scope |
| --- | :---: | :---: | --- |
| [Firmware checks and alerts](android/README.md#airpods-firmware-updates) | ✅ | — | Check Apple’s catalog for your model. Install support varies by model. |
| [Pro 3 earbud updates](android/README.md#airpods-firmware-updates) | ✅ | — | Install over direct Bluetooth and verify the active build on both earbuds. |
| [Pro 3 case updates](docs/protocol/case.md#versions-and-updates) | 🧪 | — | Verified on hardware. The app still marks case updates experimental. |
| [Pro 2, AirPods 4 and AirPods 5 updates](docs/protocol/case.md#firmware-families) | 🚧 | — | Both variants of each model. Apple package checks passed. Live transfers still need verification. |
| [Battery Health](android/README.md#battery-health) | ✅ | — | Pro 3. Reports can arrive at different times for each component. |
| [Charge to Full Now](android/README.md#temporary-full-charge) | 🧪 | — | Request a four-hour exception to Optimized Charge Limit. The case does not confirm acceptance. |
| [Hearing Aid and Custom Transparency controls](android/README.md#hearing-settings) | ✅ | — | Available controls depend on the pair and Bluetooth access. Linux can display reported Hearing Aid status. |
| [Back up, compare and restore](android/README.md#back-up-hearing-settings) | ✅ | — | Pro 3 on 9B47 with an existing hearing profile. |
| [Audiogram import](android/README.md#preview-an-audiogram) | ✅ | — | Preview a file or enter values manually. Importing does not write to the buds. |
| [Heart rate](android/README.md#heart-rate) | ✅ | — | Pro 3. View readings, enable alerts or grant Health Connect write access. |

### Audio and diagnostics

| Feature | Android | Linux | Scope |
| --- | :---: | :---: | --- |
| [Native stereo AAC-ELD](android/AAC-ELD-XPOSED.md) | 🧪 | — | Up-to-date rooted Pixels only. The encoder is off by default and needs a separate opt-in. |
| [Game Mode over direct Bluetooth](android/GAME-MODE.md) | 🧪 | — | Requires the Pixel encoder and Pro 3. Choose a 15–60 ms receiver buffer, default 60 ms. This setting excludes the rest of the audio path. |
| [Head-tracked spatial audio](android/README.md#spatial-audio) | 🧪 | — | Needs a compatible rooted Android 17 setup and spatial content. |
| [AirPods microphone recorder](android/README.md#recorder-and-calls) | 🧪 | — | Record a WAV file in the app with a compatible microphone connection. |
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
  Pixel229 has no calibrated hearing test. The separate [Acoustic Seal Test](docs/protocol/hearing.md#acoustic-seal-check)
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
