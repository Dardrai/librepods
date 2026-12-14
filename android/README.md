# LibrePods for Android

**[Download the signed APK](https://github.com/Ripthulhu/librepods/releases/latest/download/LibrePods.apk)**
· [Release notes and checksums](https://github.com/Ripthulhu/librepods/releases/latest)

[Feature status](../README.md#feature-availability) · [Connect](#installation) · [Firmware](#airpods-firmware-updates) · [Controls](#airpods-controls) · [Battery Health](#battery-health) · [Game Mode](#native-aac-eld-game-mode-and-spatial-audio) · [Hearing](#hearing-settings) · [Diagnostics](#live-signals) · [Build](#development-builds)

**Looking for an AirPods update?** Pair directly with Android, open your
AirPods in LibrePods and choose **About → Firmware update**. On Pro 3 you
can [update both earbuds or just the case](#airpods-firmware-updates)
without borrowing an Apple device. To update the LibrePods app itself,
use the APK above.

## Installation

1. On Android 13 or later, download and open **LibrePods.apk**. If Android
   prompts you, allow installation from the app that opened the file.
2. Open LibrePods and grant **Nearby devices**. Allow notifications for
   background status. Display over other apps enables nearby pairing cards
   and the Dynamic Island.
3. Pair your AirPods in Android Bluetooth settings, then open them in
   LibrePods. You can also open the case near the phone and follow the pairing
   card. For a pair connected elsewhere, tap **Connect** to switch to this phone.

Using a Pico dongle? Choose **Settings → Pico dongle** instead. Bluetooth
controls work without root or Shizuku. USB controls may need root if Android
already owns the control interface. Choose the audio output separately.
See [Pico setup and controls](DONGLE.md).

To **update LibrePods**, install the new APK over the old one.
Android requires the same signing certificate and an equal or higher version
code. If signatures differ, check which build you have before uninstalling.
Uninstalling deletes settings and any local hearing backup.

### Direct Bluetooth compatibility

A phone can play music through its AirPods even when its Bluetooth stack
blocks the separate connection LibrePods uses for controls. The app
recognizes these builds for direct control without root. This check covers
the control connection used for settings and firmware updates. The
[native AAC-ELD encoder](#native-aac-eld-game-mode-and-spatial-audio)
has a separate, Pixel-only requirement.

| Android version | Phones |
| --- | --- |
| 17 or later | All manufacturers pass the app’s compatibility check. |
| 16 | OnePlus, Oppo and Realme, plus Google Pixels with a build ID starting with `CP1A`. |

Individual builds and AirPods firmware can still differ. Check Android and
Google Play system updates first. Older stacks may need root and an Xposed
framework for the Bluetooth connection workaround. Recent direct testing
focused on Pixel 10 Pro XL and AirPods Pro 3.

### Bluetooth access with root or Shizuku

If pairing or reconnection needs help, open **Settings → Bluetooth access**.

- On a rooted phone, choose root and grant LibrePods access. KernelSU users
  need **SU compatibility** and the LibrePods permission under Superuser.
- With Shizuku, start it using wireless debugging and authorize LibrePods.
  Start Shizuku again if it stops after a reboot.

This access helps confirm pairing, reconnect profiles, control playback
and recover volume. Features that load code into Android’s Bluetooth process
also require root and the appropriate Xposed module.

### Two-device audio switching

On supported phones, **Settings → Advanced Options → Act as an Apple device**
can let the AirPods stay connected to two hosts and switch playback between
them. The option uses the root identity module on Android 17 or later, or
the Bluetooth-scoped Xposed module on older versions. Restart Bluetooth
after a change. Other Bluetooth accessories will briefly disconnect.

This feature is experimental. If one host is a Mac or iPad, connect it
first and then connect Android. Both hosts can stay connected while one
plays audio. You do not need to link the phone to a PC app.

## AirPods controls

Available controls depend on the pair, firmware and connection. The app
opens with the Apple theme. You can switch to Material in **Settings**.

| To change | Where to look |
| --- | --- |
| Listening modes | Open the AirPods tile. Choose its toggles in **Settings → Quick Settings**. If Off is missing, check **Off Listening Mode** in the AirPods settings. |
| Battery display | The battery page marks saved readings **Last seen**. The notification and widget show live readings only. A reported 0% means empty. |
| Ear detection | Enable automatic pause to resume the same player after reinsertion. Changing the audio route or disabling ear detection cancels the pending resume. |
| Stem actions | Under **Stem controls**, choose a side and a press pattern. Use **App rules** to override it in one app. |
| [Swipe scrolling](../docs/stem-controls.md#swipe-scrolling) | On Pro 3, set **Swipe action → Scroll screen** for a reading app and keep **Volume** as the default. Requires Accessibility access and an unlocked screen. |
| [Camera shutter](../docs/stem-controls.md#camera-and-diagnostics) | Pick a trigger and enable LibrePods Accessibility. Camera control needs a recognized shutter in the foreground camera app. |
| Head Gestures | Nod to answer an incoming call or shake your head to decline it. |

[Custom stem controls](PROTOCOL.md#stem-controls-without-media-playback)
work with playback paused. Calls and confirmed playback ownership by
another host suspend them. LibrePods reapplies saved controls on reconnect
or when the other bud takes over.

See the [stem control guide](../docs/stem-controls.md) for per-app defaults,
assistant shortcuts and troubleshooting.

### Conversation Awareness

On a direct connection, enable **Audio → Conversation Awareness** and open
**While speaking**. Choose **Pause Music** to leave media volume unchanged,
or set separate levels for the start of speech and the rest of the conversation.

**Relative volume** uses your volume when you begin speaking. With it off,
both levels are limits based on Android’s maximum volume. Zero means silence.
If you adjust the volume yourself, LibrePods keeps your change.

### Battery Health

On Pro 3, open **Battery Health** to see separate sections for the left
earbud, right earbud and case. **Charge level** shows the remaining charge. **Health reports**
can include charge cycles, reported capacity in mAh, recorded temperatures
and charging time. The case can also report time spent charging wirelessly.

Check the date of the latest report. Each component reports independently.
**Not reported yet** means the app has no value for that field. LibrePods
doesn't convert a capacity reading into a battery health percentage.

### Temporary full charge

On directly connected AirPods Pro 3 running 9B47 with Optimized Charge Limit
enabled, choose **Battery Health → Charging settings → Charge to Full Now**.
This [requests a four-hour exception](PROTOCOL.md#temporary-full-charge)
and preserves the limit. The screen shows the requested expiry. Open the
case near your phone for new battery readings. The case does not confirm
whether it accepted the request.

### Heart rate

Open **Heart Rate** on a directly connected pair of AirPods Pro 3 to view
readings and choose a measurement interval. Alerts are optional. Grant
Health Connect write access if you want to save readings there.

## Native AAC-ELD, Game Mode and spatial audio

**The native AAC-ELD encoder and direct Game Mode currently work only on
up-to-date Google Pixels.** The tested setup uses a rooted Pixel 10 Pro XL
on Android 17 with current system and Google Play system updates. The
Bluetooth module must also match a supported build. Running Android 17
alone doesn't establish compatibility.

These features need [Xposed and the codec opt-in](AAC-ELD-XPOSED.md#what-you-need).
Pixel229 includes the encoder but leaves it disabled by default. The opt-in
tool needs a matching debug installation. Installing the public APK alone
won't enable AAC-ELD. If you're using [a Pico dongle](DONGLE.md), the board
encodes the audio and controls its own Game Mode.
After an update to the Bluetooth hook, restart Bluetooth and reconnect the
AirPods. Changes to `system_server` hooks require a phone restart.

1. With the microphone idle, start music through directly paired AirPods Pro 3.
   [Check that AAC-ELD is active](AAC-ELD-XPOSED.md#check-the-active-codec).
2. Open **AirPods settings → Audio → Game Mode**. Leave **Receiver target**
   at the default **60 ms** for the first check. This sets the requested
   receiver buffer. Total playback latency also includes the rest of the
   audio path.
3. Choose 15–60 ms for this pair. Lower settings can introduce glitches.
   **Automatic buffer adjustment** treats your setting as a minimum and
   can raise the request to 60 ms if the phone falls behind.

**Waiting for audio timing** means LibrePods needs a fresh report from the
current stream. If audio becomes distorted, turn Game Mode off to restore
normal buffering. If distortion persists during active AAC-ELD playback,
**Debug → Recover AAC-ELD audio** briefly restarts the stream. See
[Game Mode timing and recovery](GAME-MODE.md).

### Spatial audio

On supported rooted Android 17 builds with a working spatializer, enable
**Spatial Audio** and **Head Tracking** with compatible media. On Pro 3 running 9B47,
check **New timestamps** in the motion viewer to see how often the sensor
time advances. Repeated reports can make the input rate look higher.
The [Pixel Dolby decoder](app/src/main/cpp/spatial/README.md) is a separate
installation for that route.

### Recorder and calls

On compatible direct connections, **Microphone → Recorder** captures up
to 60 seconds of AirPods microphone audio as a WAV file. Grant microphone
access and connect the helper when prompted.

Calls use Android’s Bluetooth route by default. On up-to-date rooted Pixels
with the direct AAC-ELD setup, **Microphone Mode → High-Quality Calls** can keep
playback in stereo while the AirPods microphone is active. A short
two-way cellular call worked on the Pixel 10 Pro XL. Long calls and VoIP
still need testing. See the [call setup guide](HQ-COMMUNICATION.md).

## AirPods firmware updates

Connect the AirPods directly to Android and open **AirPods settings → About →
Firmware update → Check for firmware updates**. No additional root permission
is needed. Manage alerts under **Settings → About → Firmware update notifications**.

| Model | Pixel229 | Follow-up code |
| --- | --- | --- |
| AirPods Pro 3 | Earbuds and case verified on hardware | Same update flow |
| AirPods Pro 2 (Lightning or USB-C) | Catalog check | Earbud and case transfers, including case signing |
| AirPods 4 (standard or ANC) | Catalog check | Earbud and case transfers |
| AirPods 5 (standard or Wireless Charging Case) | Catalog check | Earbud and case transfers |

The six additional variants passed offline checks using Apple packages.
Installation, case signing where required and version readback still
need testing on those devices. Seeing a catalog entry means LibrePods
can look up a build. The install options depend on the connected model
and the versions reported by the earbuds and case.
Check the [model and case numbers](https://support.apple.com/en-us/109525)
if a component is missing.

1. Pause playback, plug the case into power, put both buds inside and start
   with the lid open. Keep the case near the phone.
2. Choose **Install**. If only the case is behind, choose **Update charging
   case only**. If LibrePods hasn't seen the case version yet, choose
   **Check and update case if needed**. Case updates are experimental.
   Close the lid when prompted and leave it closed during transfer.
3. After the case accepts the install request, leave it powered with both buds
   inside for about 15 minutes. Open the lid, reconnect and tap **Read installed
   versions**. Check each component against the target. If the case still
   reports the old build, let it charge longer and check again before retrying.

LibrePods checks Apple’s catalog for your model. Once you choose to install,
it downloads the package from Apple and verifies its checksum, build and
model identifiers. For cases that require a signing ticket, LibrePods sends
the case identifiers, nonce hash and firmware measurements to Apple.
See the [case update protocol](../docs/protocol/case.md#firmware-families)
for the model checks and remaining hardware tests.

**After Pixel229**, the experimental Pro 2 and AirPods 4 ANC code also adds
**About → Firmware update → Read saved diagnostics**. This requests
[stored results](../docs/protocol/hearing.md#saved-diagnostics) and leaves
hearing settings unchanged.

## Hearing settings

Availability of Custom Transparency, Loud Sound Reduction, Hearing Aid,
Media Assist and [Headphone Accommodations](PROTOCOL.md#headphone-accommodations)
depends on the model and [Bluetooth access](PROTOCOL.md#android-att-access)
for the current connection. Some settings may be read-only.

### Back up hearing settings

For AirPods Pro 3 running 9B47 with a saved fitting, connect directly to
this phone. Pause playback, calls, microphone use, head tracking and heart rate.

1. Choose **Hearing Aid → Back up hearing settings**. LibrePods saves the
   original once in a plain binary file in app storage. **Clearing storage
   or uninstalling LibrePods deletes it.**
2. Reconnect and choose **Compare with AirPods** to read the current settings
   without changing them.
3. If you want to restore the saved settings, review the differences first.
   Take both buds out of your ears and keep them connected outside the case.
   Choose **Restore from backup**. Reconnect and compare again afterward,
   especially if interrupted.

The [backup](PROTOCOL.md#hearing-profile-backup) covers the fitting and
adjustments, Custom Transparency, Hearing Aid, the shared assistance setting,
call and media flags, and reported curves. Check the screen for stem gain
availability. Enrollment and regional support are checks only. Hidden curves
and Apple Health history are outside the backup.

### Preview an audiogram

Open **Hearing Aid → Import audiogram**. Choose a file, enter values manually
or try the example. **Compare with AirPods** shows current values in parentheses
when available. Closing the preview discards the draft without changing
your AirPods.

**Edit AirPods hearing thresholds** is a separate live editor. Tapping
**Done** or leaving a changed field sends that edit to the buds. If a
restore needs verification, reconnect and compare before editing.

<details>
<summary>Audiogram JSON format and example</summary>

Use UTF-8 JSON up to 64 KiB. Each ear requires numeric thresholds from −10
through 90 dB HL at 250, 500, 1000, 2000, 4000 and 8000 Hz. The preview
estimates missing 3000 or 6000 Hz points by averaging the adjacent values
in that ear and marks each estimate with an asterisk.

```json
{
  "unit": "dB HL",
  "left": {"250": -5, "500": 5, "1000": 10, "2000": 15, "4000": 30, "8000": 25},
  "right": {"250": 10, "500": 15, "1000": 15, "2000": 20, "3000": 25, "4000": 35, "8000": 45}
}
```

</details>

## Live signals

On a direct connection, turn on **Settings → Advanced Options → Enable debug
mode**. Open your AirPods settings and choose **debug → Live signals**.
The following checks were developed with AirPods Pro 3 on 9B47.

| Tab | What to look for |
| --- | --- |
| Playback | Mark listening problems and compare reports from the AirPods. |
| In-ear | **Follow wear events** requests a detailed reading after insertion or removal. It stops when you leave the tab. |
| Stem sensors | See which sensors the current AirPod offered. The 15-second raw test is available only with a verified pair of sensor services. |
| Noise | Check how the room changes across eight frequency bands without playing tones. |
| Context | Compare when speech, wear and other messages arrive. The meaning of the separate Multimodal Context flag is still unknown. |

If **Stem sensors** shows five services, ordinary stem controls can still
work. The [optional discovery sequence](../docs/protocol/sensors.md#fresh-classic-connections)
has exposed 20 services on a fresh idle connection. Automatic discovery
defaults to off. Disabling it stops future attempts. There is no verified
undo command for Fast Connect itself.

### Investigate a playback glitch

1. In **Playback**, enable **Keep diagnostic records** before starting music.
2. Tap **Hitch**, **Distortion** or **Silence** when you hear it. If the run
   sounds clean, tap **Clean** before pausing.
3. Pause and wait for Bluetooth playback to stop. The AirPods can send a
   report after the music ends. Repeat with the same pair and audio route
   to compare a clean run with a faulty one.

The [comparison](../docs/protocol/telemetry.md#collect-comparable-runs) covers
whole listening sessions. A missing report tells you nothing about whether
a glitch occurred. **Listening insights** shows separate reports for noise
control, Personalized Volume and Conversation Awareness when available.

LibrePods records no sound during this check. Turning off **Keep diagnostic
records** clears the in-memory history. Review exported JSON before sharing
it because raw records can include device identifiers.

### Monitor ambient noise

The **Noise** tab starts by listening for [ambient noise reports](PROTOCOL.md#spl0-ambient-noise).
For the 20-second check, wear both buds and pause playback, calls, microphone
use, head tracking and heart rate. It temporarily enters hearing-test mode,
which may change how your surroundings sound. It plays no tones.

Allow about five seconds for the first room estimate. Stay on the screen for
the final mode and profile checks. The room estimate clears if readings stop.
The check measures room noise. The public APK has no calibrated hearing test.

## Development builds

Use JDK 21 to launch Gradle. The checked-in daemon configuration selects
JDK 25. Match [Android CI](../.github/workflows/ci-android.yml) with Android
API 37, Build-Tools 36.0.0 and NDK 30.0.14904198. From the repository root,
run the following commands. On Windows, use `gradlew.bat`.

```sh
cd android
./gradlew :app:verifyPixel
./gradlew :app:collectReleaseArtifacts
```

`verifyPixel` runs app and core unit tests, Android lint, Detekt and both APK
builds. `collectReleaseArtifacts` copies the APKs into `release/` at the
repository root. [version.properties](version.properties) supplies the app
version and version code. See [UI testing](UI-RENDERING.md) and the
[protocol reference](PROTOCOL.md) for implementation details.

### Signing and publishing

Local release APKs are unsigned unless you configure `RELEASE_STORE_FILE`,
`RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD`
in untracked `android/local.properties`. Keep your keystore and credentials
out of version control.

The [Android workflow](../.github/workflows/ci-android.yml) publishes signed
previews from `main` using version-specific notes in `android/release-notes/`.
The signed APK comes with `SHA256SUMS`, `aac-eld-source.tar.gz` and
`aac-eld-source.json`. Both build types compile the pinned encoder from
source. See [encoder licensing and notices](tools/native-owned-fdk-tests/README.md#build-and-license-boundary).

The public APK excludes the private hearing bench and the Acoustic Seal Test
sound. The seal test appears only on Android 16 or later in builds supplied
with the matching sound file.

### Focused checks

- `./gradlew :core:detektMain :app:detektMain` runs the production code checks
  defined in `config/detekt/detekt.yml`. Reports go to each module’s
  `build/reports/detekt/`.
- `./gradlew :core:lintDebug :app:lintDebug` writes Android lint reports
  to each module’s `build/reports/lint-results-debug.*`.

Review changes to the Detekt and lint baselines separately from code fixes.
Detailed packet, call and sensor logging is opt-in. Native hook tracing
requires a CMake build with `-DLIBREPODS_NATIVE_TRACE=ON`.
