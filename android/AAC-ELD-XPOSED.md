# AAC-ELD playback on Android

**Current support is limited to up-to-date, rooted Google Pixels running
Android 17.** The phone encodes music and sends it directly to the AirPods.
See [Game Mode](GAME-MODE.md) for buffering and [High-Quality Calls](HQ-COMMUNICATION.md)
for microphone routing.

## What you need

- **Pixel and Bluetooth build.** Check both Android and Google Play system
  updates. The main tested setup is a Pixel 10 Pro XL on Android 17
  (SDK 37) with AirPods Pro 3. Bluetooth can update independently, so even
  a current Pixel needs a compatible Bluetooth module. The encoder checks
  the loaded module before registering. The older Note8 experiment is
  documented below for developers.
- **Root and Xposed.** Enable the LibrePods module for Bluetooth.
- **Codec opt-in.** Debug and Release APKs contain the encoder. The
  Bluetooth process checks `aac_eld_hook` at startup, defaulting to off.
  This is separate from Apple identity (`vendor_id_hook`), the Shizuku
  grant and Android’s codec preference. For developers, the
  [opt-in tool](tools/eld-prototype-control/README.md) targets a matching,
  same-signed debug installation. It is not a switch for the public APK.
- A peer that advertises compatible Apple capabilities and accepts the
  configuration. Android must select the software Bluetooth path.

After updating the native module or changing the startup preference, pause
audio, restart Bluetooth and reconnect the AirPods. This disconnects other
Bluetooth accessories briefly. A running Bluetooth process can retain the
previous native library across an in-place app update.

## Check the active codec

| Observation | What it establishes |
| --- | --- |
| The module loaded | Bluetooth can read the module. Native codec registration still depends on the system image and the startup preference. |
| Apple AAC-ELD appears in local capabilities | Android has registered the source. A specific sink may still be incompatible. |
| AVDTP accepted SetConfiguration and Open | The receiver accepted the proposed route. Playback still requires Start and PCM input. |
| Stereo AAC-ELD is active and media counters advance | The encoder is sending audio. Check the earbuds for dropouts and distortion separately. |

If ordinary AAC or SBC works but ELD is missing, check those four stages
in order. Preserve a working standard codec when the native checks fail.
Use [Game Mode recovery](GAME-MODE.md#if-the-switch-or-playback-fails)
for an active ELD stream that becomes distorted after a pause or handoff.

<a id="peer-selectable-codec-reporting-30-october-source-only"></a>

### Peer-selectable codec reporting

Android distinguishes local capabilities from codecs selectable for the
current sink. LibrePods leaves the peer’s rate, sample-width and channel
masks empty until it accepts compatible Apple capabilities or configuration.
A rejected request preserves previously accepted state. An unrelated sink
should never acquire ELD just because the phone supports it.

## Codec and packet reference

The [wire helpers](app/src/main/cpp/eld/wire.cpp) validate the selected
configuration and construct the Apple audio-unit header. One access unit
(AU) represents one encoded frame.

| Field | Direct Pixel playback |
| --- | --- |
| A2DP identity | Vendor `0x004C`, codec `0x8001`, extended Android ID `0x8001004CFF` |
| Source PCM | Stereo, 48 kHz. The supported wide path passes signed 32-bit samples to the Q31 encoder. |
| AAC | Audio Object Type 39 (ELD), SBR off, AudioSpecificConfig `F8 E6 50 00` |
| Frame | 480 samples per channel, 10 ms, one raw AU per RTP packet in standard builds |
| Bitrate | 256 kb/s by default. Configuration accepts 128–256 kb/s in 1 kb/s steps. |
| AU size | At most `ceil(bitrate_in_bits_per_second / 800) + 1` bytes, or 321 at 256 kb/s, subject to the media MTU |
| Clocks | RTP timestamp advances by 480 per AU. The 16-bit outer RTP sequence and 12-bit inner AU sequence wrap independently. |

At 256 kb/s, the vendor-specific bytes following the codec type are

```text
4C 00 00 00 01 80 00 80 00 84 00 83 E8 00
```

Bit 7 of vendor byte 11 is the VBR flag. The wire configuration preserves
the flag while the encoder uses bounded rate control. See Apple’s
[Accessory Design Guidelines, §52.4.1.1](https://developer.apple.com/accessories/Accessory-Design-Guidelines.pdf#page=315).
The reviewed October 2026 edition describes accessory receivers with a
96–320 kb/s range and up to three AUs per packet. LibrePods implements
the narrower source range above. It cannot select a peer maximum below
128 kb/s.

Each raw AU has a four-byte prefix. With sequence `s` and encoded length
`n`, the two big-endian words are `0xB000 | (s & 0x0FFF)` and
`0x1000 | (n & 0x0FFF)`. The length excludes the prefix. Both
`B7FF → B800` and `BFFF → B000` are consecutive. The
[capture tools](tools/pixel-rtp-trial/README.md) also understand multiple
AUs in recordings from other senders.

### Start, pacing and backpressure

The [Pixel adapter](app/src/main/cpp/eld/pixel17_runtime.cpp) enables four
compact silent frames at 256 kb/s. The general encoder path uses ten when
compact priming is unavailable. The [sender](app/src/main/cpp/eld/encoder_interface.cpp)
counts only accepted primer AUs. A player pause can leave the AVDTP stream
alive, so check for an actual Start before interpreting a gap as priming.

In four five-second pause tests on an earlier Pixel build, the first music
packet reached the host controller interface 51.97–53.50 ms after accepted
Start. All four returns sounded clean. Across 9,016 packets, sequence and
timestamp progression stayed continuous despite two initial gaps of 24.81
and 26.66 ms. These measurements end at the phone’s controller interface.

After priming, a late callback can produce up to four frames to catch up.
At 12 queued buffers the sender defers work. A full transmit queue can
coexist with ongoing delivery. Compare PCM availability, encoder progress,
queue depth, submission times and returned controller credits separately.
Only expired source slots count toward [automatic buffer repair](GAME-MODE.md#handling-zero-reports-and-lost-audio).
Standard builds keep normal RTP numbering.

### PCM recovery and diagnostic counters

The [Android Bluetooth worker](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/system/btif/src/btif_a2dp_source.cc#931)
can call a [reader that waits for audio](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/6ee250c19ab8f23c9982ccab05fd3bc0b6d50af3/system/audio_hal_interface/aidl/client_interface_aidl.cc).
Those public sources explain the scheduling risk. The Pixel adapter checks
the actual native feed and memory layout before enabling extra reads.

On a supported feed the encoder makes at most one ordinary PCM read per
admitted 10 ms slot. After an incomplete read, even a single missed slot
can leave 10 ms of samples waiting upstream. Additional catch-up reads use
`try_read_pcm` on the same live queue. They return immediately on contention
and preserve partial frames in order. A duplicate callback or a 9 ms media
interval cannot create a new ordinary read slot. The encoder stops asking
for additional PCM after 10 ms of callback work. The initial read and
encoding can still take longer.

| Diagnostic | Interpretation |
| --- | --- |
| `underflows` | Incomplete ordinary PCM reads. A full but slow read can miss a deadline without increasing this count. |
| `recovery_deferrals` / `budget_deferrals` | An optional read came up short or the callback had already used its extra work budget. |
| `shortage_expirations` / `shortage_expired_aus` | Expired shortage windows and unpaid 10 ms source slots. They cannot tell whether the source ever supplied the samples. |
| `catch_up_expirations` | A separate generic catch-up window expired after the sender could no longer make progress. Ready work can span multiple four-frame callbacks. |

For a shortage the first complete ordinary read must finish within 60 ms
of the first miss. Time spent waiting for input counts toward that limit.
Before the first music packet, the sender can catch up from samples already
in the queue. An empty startup queue adds no lost music slots to the
Game Mode repair counter. Recovery ends 60 ms after the last missed slot. One
full four-unit burst with outstanding work can qualify for a final 10 ms.
Empty reads do not extend the window. Expiry retires outstanding timing
debt and keeps partial samples.

After a missed tick, a callback up to 2 ms early can still take the current
10 ms input slot. A complete read claims that slot once, even if Android
calls back again at the same time. Catch-up reads use only queued samples.
The same rule applies during 9 ms and 11 ms pacing adjustments. If a
late read also covers the next input slot, another callback can take
queued samples but cannot wait for more until the following slot.
The packet schedule keeps its original deadlines.

When a late timer callback also gets a short read, the sender cannot tell
whether the earlier slots had audio available. The next eligible callback
can send up to three extra blocks already in the queue, within 60 ms of
the first missed deadline. It keeps the next regular deadline and never
waits for extra data. A second short read, a full transmit queue or a
feeding reset ends that opportunity. Missed timer ticks alone do not count
as expired audio for Game Mode recovery.

If a buffer adjustment is requested during a partial or empty read, the
sender can retry after it accepts more audio, within the original time
limit. A late first packet and the burst that catches up afterward cannot
replace a packet already due. The sender waits for regular spacing before
starting the adjustment. A competing adjustment still blocks the request. If the read falls
short after a timing change starts, the sender cancels that change and
uses the original 10 ms input schedule to recover the missed block. It
keeps any timing correction already delivered to the AirPods.

The [event history](app/src/main/cpp/eld/encoder_events.h) keeps 32 recent
anomalous callback spans across feeding resets. Match each span to its
encoder generation, boot-clock time, packet and AU range, sample timestamps,
PCM byte counts, queue depth and work duration. Process-wide maxima alone
cannot identify which callback coincided with a click. Route observers and
the codec watchdog read a separate health snapshot during PCM reads,
encoding and queue submission. The watchdog checks every 500 ms while the
selected AAC-ELD device is streaming. A missing sample during a reset leaves
monitoring active. A switch to standard AAC requires a confirmed failure
on the same device and encoder generation.

## Stereo quality and precision

The [encoder configuration](app/src/main/cpp/eld/fdk_encoder.cpp) enables
the FDK afterburner quality pass at every rate. At 256 kb/s it requests and
checks 20 kHz bandwidth. Lower rates retain automatic bandwidth selection.
The wide path preserves low-level samples that would disappear in an early
16-bit conversion.

The [stereo threshold rule](app/src/main/cpp/eld/owned_fdk_stereo.inc)
protects weak tones when the other channel is much louder. In that case,
all linear masking thresholds in the quiet channel can round to zero even
while its spectrum contains a signal. The rule applies to long windows
in the 48 kHz, 480-sample, 256 kb/s stereo Q31 preset, when the quiet
signal occupies fewer than half the active frequency bands.

- If both signals meet that condition, the encoder can lower the
  quiet channel’s threshold floor from 2⁻³³ to 2⁻⁴⁵.
- With broadband sound on the other channel, a more conservative floor
  of 2⁻⁴¹ protects weak tones. The peak band must end at or below 8 kHz
  and its scaled energy must be at most 2⁻³³. For bands ending at or
  below 2 kHz, the energy limit is 2⁻²⁹.

These are internal codec values. The separate hearing-test precision
setting remains independent.

| Synthetic encode/decode check | Observed change |
| --- | --- |
| 17,501 Hz component, automatic to 20 kHz bandwidth | Relative level improved from about −104 to −0.023 dB. |
| Two isolated tones, afterburner enabled at fixed bandwidth | Reconstruction SNR rose from 39.38 / 40.38 to 58.85 / 54.64 dB. |
| 1 kHz at −90 dBFS with a 1,370 Hz tone at 0.25 peak in the other channel | Quiet-channel signal-to-error ratio rose from 3.65 to 33.71 dB with the stereo change. |
| 1 kHz at −100 dBFS beside seeded noise at 0.9 peak | All three previously silent pulse centers returned, with a 21.53 dB signal-to-error ratio. |
| 4 kHz at −110 dBFS beside the same noise | All three centers returned, with an 8.99 dB signal-to-error ratio. |

The partner channel can lose some precision on other mixes. Check both
channel orders, silence between tones and waveform error in addition to
RMS level. The [stereo allocation tests](tools/hearing-audio-check/README.md#check-stereo-allocation)
measure digital samples. They cannot establish acoustic calibration, hearing
thresholds or a listener’s preference.

### Pixel Headphone Accommodations check

In a controlled 48 kHz, 256 kb/s Pixel listening check, the listener
reported no difference switching Headphone Accommodations off and on, or
comparing Audiogram with Brightness at Strong. The saved tuning records
were restored and ordinary music, pause/resume and stem controls worked
afterward. A successful settings read or write does not establish that the
earbuds apply that processing on this route.

## Native integration

The [Java codec bridge](app/src/main/kotlin/me/kavishdevar/librepods/utils/KotlinModule.kt)
keeps the [extended Apple identity](app/src/main/kotlin/me/kavishdevar/librepods/utils/EldCodecIdentity.kt)
separate from the older module-local integer `0x4C8001`. The SDK 37 adapter
checks both Java arrays and the native registries before using slot 5.
Existing provider support, a foreign entry, unexpected layout or incomplete
initialization prevents registration. It excludes ELD from hardware offload
and preserves other codecs.

The [native registry](app/src/main/cpp/eld/pixel17_registry.cpp) uses the
host’s object and allocator conventions. The adapter resolves exact symbols
and checks the loaded code, object layout and software route. The separate
Note8 prototype is pinned to one LineageOS 20 / Android 13 build. Its
controller lacks the verified Game Mode restore path.

Android’s public AAC-ELD profile alone does not specify frame length. On the
Note8 the [MediaCodec probe](tools/aac-eld-probe/README.md) produced
`F8 E6 40 00` and 94 decoded buffers of 512 samples each. Changing the
configuration bytes or truncating those buffers cannot convert them into
the required 480-sample units.

### Build and checks

Both build variants enable `LIBREPODS_PRIVATE_OWNED_FDK` and
`LIBREPODS_PRIVATE_WIDE_PCM`. These legacy names select the optimized
pinned encoder and wide PCM path. The APK includes FDK, wrapper and
modification notices under `assets/aac-eld/`. CI provides matching
`aac-eld-source.tar.gz`, `aac-eld-source.json` and `SHA256SUMS`.
See the [build and license boundary](tools/native-owned-fdk-tests/README.md#build-and-license-boundary)
for source provenance and the unresolved GPL/FDK compatibility issue.
This project claims no new linking exception.

Run the portable checks from `android/`. The
[owned encoder suite](tools/native-owned-fdk-tests/README.md) separately
tests real FDK output at both PCM widths.

```sh
./gradlew :app:testDebugUnitTest --tests '*EldCodec*'
cmake -S tools/native-eld-tests -B build/eld-tests
cmake --build build/eld-tests
ctest --test-dir build/eld-tests --output-on-failure
```

## Source references

- [Android AAC-ELD support](https://developer.android.com/media/platform/supported-formats)
  and [profile 39](https://developer.android.com/reference/android/media/MediaCodecInfo.CodecProfileLevel#AACObjectELD).
- Pinned [AOSP codec factory/registry](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/tags/android-13.0.0_r1/system/stack/a2dp/a2dp_codec_config.cc),
  [vendor dispatch](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/tags/android-13.0.0_r1/system/stack/a2dp/a2dp_vendor.cc)
  and [encoder interface](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/tags/android-13.0.0_r1/system/stack/include/a2dp_codec_api.h).
- [AOSP AAC encoder wrapper](https://android.googlesource.com/platform/frameworks/av/+/refs/tags/android-13.0.0_r1/media/codec2/components/aac/C2SoftAacEnc.cpp).
- [Vector v2.2 native API layout](https://github.com/JingMatrix/Vector/blob/v2.2/native/include/core/native_api.h)
  and [API version and implementation](https://github.com/JingMatrix/Vector/blob/v2.2/native/src/core/native_api.cpp).
- [ExtA2DP at `3850ccd`](https://github.com/anonymix007/ExtA2DP/tree/3850ccd17a9d3c1b580cc28608af2170999518be)
  demonstrates an LSPosed-hosted native codec extension, but its companion
  replacement stack and Snapdragon/CLO assumptions do not establish Note8 support.
- [NTPods wire and timing reference](https://github.com/Ripthulhu/ntpods/blob/main/docs/WINDOWS-AIRPODS-AUDIO-PROTOCOL.md)
  and [Game Mode evidence](GAME-MODE.md).
