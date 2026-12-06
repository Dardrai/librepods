# LibrePods for Android

**[Download Android APK](https://github.com/Ripthulhu/librepods/releases/latest/download/LibrePods.apk)**

[Latest published release, notes, checksums and encoder source](https://github.com/Ripthulhu/librepods/releases/latest)

This fork uses the Android rewrite. Apple is the default design and Material is
available in Settings. For development builds and hardware test history, see
[Pixel fork on the Android rewrite](PIXEL-REWRITE.md).

## Installation

### Install the APK

LibrePods requires Android 13 or later. Update an existing fork install in
place to keep its app settings. Android requires the same signing certificate
and an equal or higher version code. Use the signed release APK for updates to
a signed fork installation.

Pair directly with Android, or use the [Pico dongle guide](DONGLE.md) for a
compatible USB or Bluetooth dongle.

### Direct Bluetooth compatibility

The rootless compatibility check accepts these configurations:

- Android 17 or later.
- OnePlus, Oppo and Realme on Android 16 or later.
- Google Pixel on Android 16 with a build ID beginning `CP1A`. Keep Android and
  Google Play system updates current so the Bluetooth stack has its fixes.

These are app compatibility checks. Individual models, OS builds and AirPods
firmware can still behave differently. The fork's recent direct Bluetooth
testing has focused on Pixel 10 Pro XL and AirPods Pro 3.

Older Bluetooth stacks may need root and an Xposed framework for the
[Fluoride connection workaround](https://issuetracker.google.com/issues/371713238).
Shizuku can grant access to the app's selected Bluetooth operations on compatible
stacks. Loading a hook into Bluetooth is a separate root/Xposed setup. Android 17
also has an optional [native Device ID module](tools/bluetooth-identity-module/README.md)
for Apple identity experiments.

### Bluetooth access with root or Shizuku

1. Open LibrePods and allow Nearby devices. Allow notifications for background
   status and display over other apps for nearby pairing and the Dynamic Island.
2. Open **Settings → Bluetooth access**. Use the app's root option on rooted
   phones, or start Shizuku using wireless debugging and authorize LibrePods
   there. Start Shizuku again if it stops after a reboot. KernelSU users need
   **SU compatibility** enabled and LibrePods allowed under Superuser.
3. For a new pair, open the case close to the phone. Follow the pairing card
   until the case light flashes white, then tap **Connect**. Authorized root or
   Shizuku can confirm the selected pairing. Android's confirmation dialog is
   the fallback.
4. For an already paired set connected elsewhere, tap **Connect** on the
   nearby island to take it over. Opening the case shows nearby status and
   leaves audio ownership with the current host.

LibrePods uses Android's Bluetooth audio route for ordinary playback. The
root or Shizuku grant helps with selected-pair consent, profile reconnects,
app-owned playback controls, and volume recovery. The root helper is scoped to
LibrePods and shuts down after its last client leaves.

### Link NTPods on a PC

Use **Settings → PC connection → Link PC** in LibrePods and **Settings →
Phone connection** in [NTPods](https://github.com/Ripthulhu/ntpods). Pair the phone
and PC in Bluetooth settings first. Select the same AirPods pair in both apps
and enter NTPods' linking code on Android. Recent versions show an eight-digit
code. Older versions can use the full linking code.

The native Android route works with root or Shizuku. Keep **Act as an Apple
device** off for the Shizuku route. With Apple identity enabled, Android needs
the app's root helper and a supported profile-management backend. Pause the
source, then choose **Move audio to this phone** or **Move audio to PC**.
Each transfer verifies release on the source and routing on the destination.
Start playback from the destination yourself.

When the PC is offline, choose **Phone** or connect from the AirPods device card.
If Android already has the audio route, LibrePods can reattach its controls.
The link also supports limited preference sync and experimental opt-in mobile
call takeover. See the [companion protocol and pilot limits](COMPANION-PROTOCOL.md)
for prerequisites and the published test evidence.

### As a system app (root module)

The inherited upstream root module grants system Bluetooth permissions for
battery reporting and some system UI integrations. It is separate from the
app's root helper and Android 17 Device ID module. See the
[upstream background](../docs/UPSTREAM.md) for the original installation notes.

## AirPods controls

- **Listening modes and Quick Settings.** The AirPods tile opens the slider and
  your selected live toggles. Configure them in **Settings → Quick Settings**.
  The Apple theme uses glass on supported Android versions. The slider remains
  legible when system blur is unavailable. Adjusting the on-screen slider
  leaves the Dynamic Island quiet. Stem-initiated mode changes can still show it.
- **Battery, ear detection and Conversation Awareness.** Availability depends
  on the AirPods and connection. The island can show battery reports from a
  case opening before the phone connects. Changes made automatically by
  Conversation Awareness stay quiet in the island.
- **Headphone Accommodations and hearing settings.** Custom Transparency, Loud
  Sound Reduction, Hearing Aid and Media Assist have separate model and
  current-session checks. An accepted write alone cannot establish that the
  earbuds processed the audio. See [Android ATT access](PROTOCOL.md#android-att-access)
  and [Headphone Accommodations](PROTOCOL.md#headphone-accommodations).
- **Recorder and calls.** Recorder retains its experimental high-quality
  microphone test. Standard calls use Android's Bluetooth route by default.
  Supported rooted Android 17 setups may offer the opt-in **High-Quality Calls**
  control. See the [call-routing preview and validation limits](HQ-COMMUNICATION.md).
- **Off listening mode.** Enable **Allow Off** in the AirPods settings first
  if Off does not appear on supported firmware. If Android still displays an
  old Bluetooth name after LibrePods confirms a rename, re-pairing can
  refresh Android's cached name.

### AirPods firmware updates

Open **AirPods settings → Firmware update → Check for firmware updates** to check Apple's
catalog for your model. Installing an update requires AirPods Pro 3 paired directly to a
phone that supports the Bluetooth control connection. The updater itself does not require root.

LibrePods can also check in the background while your AirPods are connected. Tap the
notification to open their firmware page. You can manage these alerts in
**Settings → Firmware update notifications**.

Each check reads Apple's production catalog and selects the newest release for that model.
Later Pro 3 releases can use the same updater while their packages use the supported format
and report the catalog build on the components they update. LibrePods checks that the build
inside the download matches the catalog.

1. Pause playback, connect the case to power, put both buds inside and keep the lid open. Choose **Install**
   to update eligible components. If both buds are current and the case is behind, choose
   **Update charging case only**. The buds relay the case update over Bluetooth.
2. A case-only update checks the connection to Apple's signing server before the transfer.
   When LibrePods prompts you to close the lid, close it once and leave the powered case
   near the phone. Leave the lid as it is during transfer or reconnection.
3. After the case responds to the install request, leave it powered with both buds inside
   and the lid closed. After about 15 minutes, reopen the lid, reconnect and choose
   **Read installed versions**. The case is confirmed when it reports the target build.
   If it still reports the earlier build, leave it charging and check again later.

LibrePods downloads the stock package from Apple after you choose to install it, verifies
the catalog checksum and serves the requested data from memory. If the case requests a
personalized signing ticket, LibrePods sends its signing information to Apple. A transfer
can continue when you leave the Version screen or when the other bud becomes primary.

In an Android test, both buds went from 8B34 to 9B47. A separate A3122 case-only run
transferred the firmware in about 21 minutes. The case went from 8B41 to 9B47,
which it reported on the first recheck about 11 minutes after accepting the install.

### Native AAC-ELD, Game Mode and spatial audio

Native AAC-ELD/PCM32 and Game Mode are experimental on supported rooted Pixel
Bluetooth builds. AAC-ELD requires the [Xposed hook and codec opt-in](AAC-ELD-XPOSED.md).
To use Game Mode, connect the AirPods directly, start media playback, and open
**AirPods settings → Audio → Game Mode**. The **Receiver target** is a buffer
request. The supported range is 15–60 ms, with 60 ms as the default. The
GitHub build uses the tested Game Mode settings on the supported Pixel 10
Pro XL Bluetooth stack. AirPods Pro 3 running 9B47 can use short motion
reports when head tracking is enabled. See [target validation and recovery](GAME-MODE.md).

After installing an APK that changes the native Bluetooth hook or its tuning,
restart Bluetooth and reconnect the AirPods. Android can keep the earlier hook
loaded across an app update, causing Game Mode to fail before the target
request. Features hooked into `system_server` require a phone restart.

On supported rooted Android 17 builds, AirPods Pro 3 can use native spatial
audio and calibrated head tracking with compatible media. The APK contains the
calibrated motion service and an ARM64 client for the
[separate Pixel Dolby decoder](app/src/main/cpp/spatial/README.md). Install that
decoder to use its route. A companion app signed with the same key can request
calibrated motion while Spatial Audio and Head Tracking are enabled.

### Troubleshooting

- If direct rootless connection fails, check Android updates and the Shizuku
  grant. Pair normally in Android Bluetooth settings if the pop-up is unavailable.
- If an Xposed feature is missing, check LibrePods' scope in LSPosed or Vector
  and confirm the Bluetooth hook has loaded. Restart Bluetooth after changing
  the hook and restart the phone for changes to system-server hooks.
- For Game Mode, start audio through the selected AirPods and end any active
  microphone session. After an update, reload the hook as described above.
  The **Waiting for audio timing** state means the app still needs an eligible
  timing report. Lower targets can be less stable on the same connection.

## Development builds

From `android/`, run:

```sh
./gradlew :app:verifyPixel
```

Use JDK 21 to launch Gradle. The checked-in daemon configuration selects JDK
25. Match the [Android CI toolchain](../.github/workflows/ci-android.yml), which
installs Android API 37, Build-Tools 36.0.0 and NDK 30.0.14904198. On Windows,
use `gradlew.bat`. The verification task runs app and core unit tests, Android
lint, Detekt and both APK builds.

`./gradlew :app:collectReleaseArtifacts` copies the APKs to `release/` at the
repository root. The default preview name and Android version code are defined
in [version.properties](version.properties), shared by Gradle and CI. The
release task uses the fork key configured in untracked `android/local.properties`
via `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS` and
`RELEASE_KEY_PASSWORD`. A build without that configuration produces an unsigned
release APK.

The [Android workflow](https://github.com/Ripthulhu/librepods/actions/workflows/ci-android.yml)
publishes `apk-debug` artifacts on successful builds. Trusted builds from the
fork's `main` or release tags on `main` history use the established signing key.
Pull requests and other untrusted refs use a development certificate. A manual
signed build requires the current `main` commit.

Successful pushes to `main` publish signed preview releases with unique
`v<app-version>-<commit>` tags. For an explicit tag, dispatch the workflow on
`main` with `publish_release` and `release_tag`, or push a `v*` or `pixel-*`
tag from `main` history. Publishing requires matching
`android/release-notes/<app-version>.md` and the existing GitHub signing
secrets, including `RELEASE_KEYSTORE_FILE` for the base64-encoded keystore.

Debug and Release compile the optimized, pinned AAC-ELD/PCM32 encoder from
source. CI verifies the packaged build contract and notices. Released APKs
include the codec notices and are accompanied by `aac-eld-source.tar.gz`,
`aac-eld-source.json` and `SHA256SUMS`. See the
[encoder license boundary](tools/native-owned-fdk-tests/README.md#build-and-license-boundary).
GitHub Releases is this fork's Android distribution channel.

### Static analysis

- `./gradlew :core:detektMain :app:detektMain` runs Detekt on production code.
  Rules are in `config/detekt/detekt.yml` and reports are under
  `<module>/build/reports/detekt/`.
- `./gradlew :core:lintDebug :app:lintDebug` runs Android lint. Reports are
  written to `<module>/build/reports/lint-results-debug.*`.

The existing baselines are `<module>/detekt-baseline-debug.xml` and
`<module>/lint-baseline.xml`. Fix new findings. Regenerate the baselines after
fixing an existing entry and verify that the fixed entry disappears. Record
deliberate baseline changes for tool upgrades or imported code separately.

```sh
./gradlew :core:detektBaselineMain :app:detektBaselineMain
./gradlew :core:updateLintBaseline :app:updateLintBaseline
```

Detailed packet, call and sensor logging is opt-in. A targeted debug build can
enable the relevant tag with `adb shell setprop log.tag.LibrePodsCallAudio DEBUG`
and restore it to `INFO` afterward. Native hook tracing requires an explicit
CMake build with `-DLIBREPODS_NATIVE_TRACE=ON`.

## Screenshots

<details>
<summary>Upstream screenshots and demo</summary>

These screenshots show upstream builds. Use the setup and feature notes above
for this fork's current availability.

|                                                                                 |                                            |                                                                      |
| ------------------------------------------------------------------------------- | ------------------------------------------ | -------------------------------------------------------------------- |
| ![Settings 1](./imgs/settings-1.png)                                            | ![Settings 2](./imgs/settings-2.png)       | ![Head Tracking and Gestures](./imgs/head-tracking-and-gestures.png) |
| ![Long Press Configuration](./imgs/long-press.png)                              | ![Customizations 1](./imgs/customizations-1.png)                                | ![accessibility](./imgs/accessibility.png) |
| ![transparency](./imgs/transparency.png)                                        | ![hearing-aid](./imgs/hearing-aid.png)     | ![hearing-test](./imgs/hearing-test.png)   |
| ![hearing-aid-adjustments](./imgs/hearing-aid-adjustments.png)                  | ![Battery Notification and QS Tile for NC Mode](./imgs/notification-and-qs.png) | ![Widget](./imgs/widget.png)               |

[Upstream demo video](https://github.com/user-attachments/assets/43911243-0576-4093-8c55-89c1db5ea533)

</details>
