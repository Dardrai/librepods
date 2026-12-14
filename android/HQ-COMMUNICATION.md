# High-quality microphone and call routing

**High-Quality Calls is experimental and off by default.** Standard
calls use Android’s normal Bluetooth route. The experimental route sends
microphone audio from the AirPods over AACP while keeping call playback on
the stereo Bluetooth connection. A brief two-way Phone call worked on a
Pixel 10 Pro XL. Sustained calls, VoIP and uninterrupted cleanup still
need listening checks.

## Set up a call

1. Use an up-to-date rooted Google Pixel running Android 17 (SDK 37) with the
   [direct AAC-ELD route](AAC-ELD-XPOSED.md), the Bluetooth module and a
   root helper through libsu or root-mode Shizuku. A shell-only Shizuku
   grant is insufficient for call routing.
2. Connect the selected AirPods and open **Microphone Mode → High-Quality
   Calls**. Allow microphone, phone state and nearby Bluetooth access.
   Android’s microphone privacy control must also allow recording.
3. Start or answer the call in the calling app. **Ready for calls** means
   LibrePods is waiting for a supported session. **Using the AirPods
   microphone** means the route passed the app’s checks. Verify that both
   callers can hear one another.
4. To return to Android’s normal call route, turn the switch off. Let
   **Restoring call audio…** finish before trying another route.

If startup fails, check the selected output and close other microphone
sessions. A connecting headset, active hands-free audio or unsupported
Bluetooth module can block setup. Turn the setting off and on to retry
after resolving the conflict. LibrePods does not place or answer calls.

### Which path is active?

| Path | Behavior |
| --- | --- |
| Recorder | Writes a WAV file for up to 60 seconds. |
| Live microphone | Streams decoded mono PCM directly to the owning consumer without saving a file. Stops on consumer failure, queue overflow or loss of access. |
| Cellular Phone | Verifies that Android can redirect the current call and that both telephony endpoints are available. |
| Kettu or Discord | Targets a specific voice-communication recording session and app UID. A different input choice or an ambiguous session can block routing. |

During a call only the prepared call owner can open the live microphone.
[Game Mode](GAME-MODE.md) must release its changes before capture starts.
The call controller leaves the optional music-sharing path disabled
(`allowMedia = false`). Stereo call playback does not imply continuous
music playback from another app.

## Microphone clock and format

The [decoder](app/src/main/kotlin/me/kavishdevar/librepods/audio/EldDecoder.kt)
and [presentation clock](app/src/main/kotlin/me/kavishdevar/librepods/audio/AirPodsMicrophoneClock.kt)
use three different rates. Preserve their meanings when changing the
microphone path.

| Layer | Rate and unit | Meaning |
| --- | --- | --- |
| AirPods Pro 3 firmware 9B47 | 24 kHz, 180 ticks per unit | Uplink request `0x82` selects internal codec 5. Each unit spans 7.5 ms. |
| Android AAC-ELD decoder | 48 kHz mono, `F8 E6 30 00` | The configured decoder emits 480 samples per unit. |
| Live PCM | 64 kHz mono PCM16 | `480 / 0.0075 = 64,000` decoded samples per second. `DECODED_PCM_RATE` describes the presentation cadence. |
| Call policy and tracks | 48 kHz PCM16 | The uplink is mono and the downlink stereo. The source track requests and verifies `setPlaybackRate(64000)`. |

Reinterpreting those 480 samples at 24 or 48 kHz would change their duration
and pitch. The physical microphone sampling rate and bandwidth remain
unverified. In the reviewed 9B47 `rkof.bin`, the codec mapping is at
`0x10F7D8–0x10F822` and the descriptor builder at `0x10C060`. Resolving the
spectral relationship requires known-frequency sound through the actual
microphone. Synthetic injection after decoding tests only the later route.

The [live consumer](app/src/main/kotlin/me/kavishdevar/librepods/audio/LivePcmConsumer.kt)
drains immediately and can queue 16 decoded units, or 120 ms at this
cadence. This describes queue capacity. It neither adds a fixed delay nor
bounds end-to-end latency. The call PCM formats leave the separate
[stereo music encoder](AAC-ELD-XPOSED.md#stereo-quality-and-precision)
unchanged.

### Comparing packet arrivals and microphone clocks

After a direct high-quality capture on AirPods Pro 3 A3063 or A3064 with
9B47, open **Microphone Mode → Last high-quality microphone session →
Show timing details**. The app keeps one summary in memory and clears it
on a new capture, disconnect, microphone permission loss or teardown.
Opening the panel does not start recording or change the selected bud.

The [packet parser](app/src/main/kotlin/me/kavishdevar/librepods/audio/MicrophonePacket.kt)
validates an entire AACP `0x58` subtype 1 packet before releasing any
units. The [timing recorder](app/src/main/kotlin/me/kavishdevar/librepods/audio/MicrophoneTiming.kt)
measures packets dequeued by the decoder worker, including startup.
Packets discarded before dequeue are outside these statistics.

| Observation | How to interpret it |
| --- | --- |
| Longest arrival gap | Time between consecutive app receive callbacks. The displayed packet-clock and position steps belong to that same packet pair. |
| Packet clock | Little-endian unsigned 32-bit milliseconds at byte 18. Four-unit packets normally advance by 30 ms. |
| Unit positions | Starting at byte 22, each length-prefixed unit carries a preceding little-endian 32-bit position. Nominal steps are 180 ticks within and across packets. The boundary compares the previous packet’s last unit to the next packet’s first. |
| Longest decoder wait | Maximum time between receive callback and worker dequeue, including parsing and scheduling. This can occur on a different packet from the longest arrival gap. |

The [firmware trace](../docs/airpods-pro3-9b47/audio-runtime.md#native-body-layout)
shows two independent operations. The AirPods write the packet clock at
`0x108844` and can adjust subsequent positions at `0x10889A` after
completing a packet.
Signed differences handle 32-bit wrap. A boundary step can reflect clock
adjustment, so a single unusual value cannot establish packet loss.
Neither clock controls gain, PCM delivery or recovery.

For a comparison, reopen the same microphone twice under matching playback
conditions. Compare changes in arrival spacing with clock steps, queue
wait and stereo send timing. With `AirPodsMicrophone` debug logging enabled,
the session-end `bundle timing` entry separates header, within-packet and
between-packet statistics, including repeats, backwards steps and forward
totals. The older `clock` summary excludes warmup and short sessions.
Neither timing summary stores absolute clocks, identifiers or microphone
content. Other models can use different packet layouts.

## Route ownership, mute and cleanup

- **Startup.** The [call controller](app/src/main/kotlin/me/kavishdevar/librepods/audio/CommunicationAudioController.kt)
  tracks the selected pair, foreground service, current call and root
  connection. The [root route](app/src/main/java/me/kavishdevar/librepods/shizuku/RootCommunicationRoute.java)
  checks the receiving input, downlink and stereo output, including fresh
  playback-head progress. A guard worker monitors ownership and privacy
  separately from PCM delivery.
- **Hands-free profile.** Route protocol 2 temporarily suppresses automatic
  and incoming HFP connections for the selected pair before disconnecting
  its hands-free profile. The [HFP lease](app/src/main/java/me/kavishdevar/librepods/shizuku/HfpCallLease.java)
  leaves the saved Phone calls preference intact. An explicit outside
  connection retires suppression. A changed policy, lost bond or newer
  owner prevents an old session from reconnecting over it.
- **Mute.** At each mute change the uplink is zeroed and old speech is
  discarded. Unmute requires fresh frames from the current mute interval
  and playback progress past previously accepted samples. Downlink can
  continue while muted. Permission loss or microphone privacy stops AACP
  capture. The app never clears the user’s mute or privacy setting.
- **Shutdown.** The root helper stops its audio resources before releasing
  HFP. The [microphone owner](app/src/main/kotlin/me/kavishdevar/librepods/audio/AirPodsMicrophone.kt)
  checks for 500 ms of quiet after Stop on the same socket and generation.
  A verified live stop allows reuse of the stereo route. A late packet or
  uncertain stop requires recovery. HFP can remain disconnected if cleanup
  cannot establish microphone quiet. Closing a pipe alone is insufficient.

## Verification and limits

| Pixel 10 Pro XL check | What happened |
| --- | --- |
| Synthetic input | A 48 kHz mix with a checked 64 kHz source playback rate preserved 500 Hz and 6 kHz tones. A 64 kHz remote-submix request had selected an 8 kHz driver stream and lost the 6 kHz tone. Check the actual receiving route. |
| Live microphone into an app-owned receiver | About 19.5 seconds produced 1,248,704 source frames and 932,400 received frames after warmup and tail exclusions. No clipping was detected. |
| Live microphone during music | The listener heard clean music during another 19.5 seconds. The older cleanup path cycled A2DP and paused playback afterward. This was an app-owned receiver, separate from a real call. |
| Cellular Phone | Both directions were audible briefly before a consumer queue overflow. After moving control checks to a separate worker, a later run lasted 6.255 seconds without that overflow, then stopped when HFP returned. The newer suppression path still needs a sustained call check. |

For a call regression, verify the input and downlink routes, listen in
both directions, mute and unmute, then end the call. Confirm the microphone
is idle, Android’s mode is normal and the original profile policy is intact.
Test Phone and VoIP independently. Platform updates can change route
selection while the same APIs still accept a request.

Run the Android regression tests from `android/` with

```sh
./gradlew :app:testDebugUnitTest --tests '*Microphone*' --tests '*CallPcm*' \
  --tests '*Communication*' --tests '*HfpCall*'
```

## Platform references

- [AudioManager call injection/extraction and focus isolation](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/media/java/android/media/AudioManager.java).
- [AudioTrack VoIP injection mix](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/media/java/android/media/AudioTrack.java) and [AudioRecord downlink mix](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/media/java/android/media/AudioRecord.java).
- [AudioPolicy injection and permission checks](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/media/java/android/media/audiopolicy/AudioPolicy.java).
- [Explicit input-device precedence](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android17-release/services/audiopolicy/managerdefault/AudioPolicyManager.cpp) and [HAL call-mode conversion](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android17-release/services/audiopolicy/service/AudioPolicyInterfaceImpl.cpp).
- [Valid communication devices and SCO suspension](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/audio/AudioDeviceBroker.java), [forced call muting](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/audio/PlaybackActivityMonitor.java) and [focus ownership](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android17-release/services/core/java/com/android/server/audio/MediaFocusControl.java).
- [AOSP delayed profile reconnection](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/android/app/src/com/android/bluetooth/btservice/PhonePolicy.java). This source explains the six-second retry mechanism. The Pixel’s actual reconnect caller was not identified.
