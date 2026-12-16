# Hearing test digital checks

Run a synthetic three-pulse train through LibrePods' PCM32/Q31 AAC-ELD encoder and
the matching FDK decoder in memory. The executable never opens Android audio,
a microphone or Bluetooth. It can run with the AirPods disconnected. No audio
files, pairing details, profiles or calibration tables are inputs.

This measures digital changes at the encoder boundary. The installed app,
AudioTrack, the live mixer, Android volume processing, the radio, the actual
AirPods decoder and the acoustic path do not participate. Even on the Pixel,
a successful exit cannot establish a calibrated test level or audibility.

## Build locally

From this directory with CMake, Ninja and the Android NDK available, set
`ANDROID_NDK_HOME` to the NDK root. The Android command uses an explicit ABI
and static C++ runtime. The host command is for Linux or WSL.

```sh
cmake -S . -B build/arm64 -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-33 -DANDROID_STL=c++_static
cmake --build build/arm64 --target hearing_audio_check --parallel 4

cmake -S . -B build/host -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/host --target hearing_audio_check seal_observer_test --parallel 4
ctest --test-dir build/host --output-on-failure
python3 -B test_check.py
```

For an external build tree set `HEARING_CHECK_BUILD` to that directory when
running `test_check.py`. The two host executables must be present for all
checks to run.

The existing native build rules check the pinned FDK source hash. For an
offline build add `-DLIBREPODS_FDK_ARCHIVE=/absolute/path/to/pinned.zip` at
configure time. See [the common encoder test notes](../native-owned-fdk-tests/README.md)
for dependency details and distribution constraints. Keep the executable local.

## Run on a Pixel

The example uses a temporary path on a single authorized device. Set
`ANDROID_SERIAL` if several devices are connected. From a POSIX host shell
with adb available, run the following in this directory.

```sh
set -eu
remote=$(adb shell mktemp /data/local/tmp/lp-digital-XXXXXXXX | tr -d '\r')
case "$remote" in /data/local/tmp/lp-digital-????????) ;; *) exit 1 ;; esac
trap 'adb shell rm -f "$remote"' EXIT
adb push build/arm64/hearing_audio_check "$remote"
adb shell chmod 700 "$remote"
adb shell "$remote" > build/pixel-results.csv
```

The default output is 128 CSV rows plus a header. It tests all eight fitting
frequencies independently in left and right channels at eight synthetic peak
levels. To compare a smaller set, the optional `--levels` mode accepts at most
256 lines, one frequency in Hz and one digital peak in dBFS per line, separated
by a comma. The permitted frequencies are 250, 500, 1000, 2000, 3000, 4000,
6000 and 8000 Hz. The finite level range is −140 to −1 dBFS. Each input row
produces left and right rows. Run this example before exiting the same shell.

```sh
printf '1000,-40\n6000,-110\n' | adb shell -T "$remote" --levels
```

## Compare the hearing-test encoder

The default and `--levels` runs use the normal music encoder. Prefix either
mode with `--precision` for the separate Q31 hearing-test encoder. It reduces
FDK's internal minimum noise threshold for that encoder instance. The input
samples, packet limits, decoder and CSV fields stay the same. Keep the two
outputs separate.

```sh
build/host/hearing_audio_check --precision > build/precision.csv
printf '2000,-96\n6000,-110\n' | build/host/hearing_audio_check --precision --levels
```

These synthetic levels have no dB HL or SPL interpretation. Each condition
uses a fresh 48 kHz stereo encoder at 256 kb/s, 214 blocks of 480 frames and
one raw access unit per block. The test mirrors `IPhoneStimulusReference`
timing before EQ and volume. Offset the decoded signal by the reported
240 frames and compare the center 100 ms of all three pulses.

- `s16_nonzero` counts input samples that survive hypothetical nearest S16 rounding.
  The actual input is Float32 converted once to signed Q31.
- `nonzero_centers` counts pulse centers containing any decoded energy.
  `silent=1` means every decoded sample in both channels was exactly zero.
- `rms_gain_db` compares total output power with input power. `coherent_gain_db`
  measures the absolute in-phase projection. `snr_db` compares reference power
  with aligned waveform error. Noise can raise RMS even when the tone degrades.
- `other_db_re_input` and `gap_db_re_input` compare inactive-channel and
  between-pulse power with the selected input. Negative infinity denotes zero
  power. The final quiet window falls after the third pulse.

A codec error or a failed −40 dBFS positive control exits with code 1. Invalid
input exits with code 2. Discard partial output on either error. Loss at very
low levels is a measured result and does not itself fail the tool.

## Check stereo allocation

Run `hearing_audio_check --stereo` and `hearing_audio_check --precision --stereo`.
Both are included in CTest. Each run checks both channel orders at 48 kHz,
256 kb/s, 480 samples per packet. The CSV adds a separate signal-to-error
ratio for the opposite channel. A failed waveform check exits with code 1.

| Mix | Selected input | Other input |
| --- | --- | --- |
| 1 | Quiet 1, 6 or 8 kHz tone | 1,370 Hz tone, 0.25 peak |
| 2 | Quiet 6 kHz tone | 6 kHz tone, 0.25 peak |
| 3 | Quiet 6 kHz tone | Deterministic noise, 0.25 peak |
| 4 | Quiet deterministic noise | 1,370 Hz tone, 0.25 peak |
| 5 | Quiet 1, 4 or 8 kHz tone | Deterministic noise, 0.9 peak |

With one strong channel, a shared stereo scale can round all linear masking
thresholds in the quieter channel to zero. FDK then applies its log threshold
floor of 2⁻³³. The private Q31 build allows 2⁻⁴⁵ only for that channel when
its energy is still measurable and both spectra occupy fewer than half the
active bands. With broadband sound on the other channel, a quiet tone can
use a smaller correction to 2⁻⁴¹. This applies only to weak peaks in bands
ending at or below 8 kHz. Silence and diffuse quiet noise keep the usual
allocation. Both initializers share this rule at the tested preset. The
separate per-encoder PCM threshold change still requires `--precision`.

Mix 5 checks that the 1 kHz tone stays within 1 dB of its input at each of
−90, −95 and −100 dBFS. This catches reversed level steps. At −100 dBFS all
three measured centers previously went silent. The 4 kHz case checks an even
quieter tone at −110 dBFS. The 8 kHz case guards against spending too many
bits on high bands. The noise spans frequencies beyond the encoder's 20 kHz
passband, so the opposite-channel signal-to-error ratio is lower than for tones.

The 1 kHz, −90 dBFS case improved from 3.65 to 33.71 dB with a 1,370 Hz
partner. The partner can lose some accuracy with other frequency combinations.
Keep checking both channels and the gaps. A good RMS result alone can conceal
waveform error. With the other ear silent, the ordinary encoder still loses
detail at very low levels. These are digital codec measurements.

## Measure individual pulse centers

`seal_observer.h` provides a C interface for a synthetic, in-memory check.
Only feed known synthetic inputs and the matching raw AAC-ELD payloads.
A header, a skipped packet or an unmatched PCM block invalidates the pairing.
The observer has no route, microphone, volume or file access. It accumulates
numeric projections in 5 ms tiles. It neither stores nor exports PCM or packets.

1. Call `ho_create` with integer frequency in Hz, ear (0 left, 1 right) and
   the intended digital peak in dBFS. Use one observer per train. The default
   first ramp starts at frame 4800. If needed, use `ho_set_onset` before
   submitting data to set the expected start relative to the first block.
2. Call `ho_push` once for each 480-frame, interleaved stereo Q31 block at
   48 kHz paired with one corresponding raw 256 kb/s AAC-ELD payload. Use a
   single worker and stop on error. The limit is 600 blocks, or six seconds.
3. Call `ho_finish` with a 4096-byte buffer to obtain JSON. Call
   `ho_destroy` on all paths. The host `seal_observer_test` emits one report
   per synthetic case, including a partial stream, silent packets, channel
   reversal and a non-integer number of cycles.

Alignment uses input energy on both channels within ±100 ms of the hint.
The lag for this matched codec pair is 240 frames. Each center covers 50 to
150 ms after its estimated onset. Each gap covers 250 to 350 ms. Gain uses
a least-squares sine, cosine and DC fit at the expected frequency. The
input and decoded reports include per-ear absolute peaks and rail counts.
`vs_source_db` compares the measured fundamental peak with the nominal
source. `vs_input_db` compares a decoded pulse with its actual input.
`opposite_rms_db_re_active` tracks energy in the other channel. Count
`zero_centers` separately from `incomplete_centers`. A missing window gives
a null pulse object. Zero energy or an undefined logarithmic ratio gives a
null number. `at_or_below_gap_tone` counts available centers whose fitted
fundamental is no stronger than the following gap, including exact silence.
These are digital observations only.

## Read the mixer configuration separately

```sh
adb shell dumpsys media.audio_flinger | python3 -B route.py
```

The parser consumes the dump in memory and prints only aggregate A2DP fields.
It never prints thread, device, application or track identifiers. Do not retain
the raw dump. The `format_matches` result describes one non-standby A2DP thread
with the expected stereo mask, PCM32 processing and HAL output at 48 kHz, and
a 480-frame, 3,840-byte HAL buffer. Read master mute, volume, suspend state and
the write counters separately. Standby, ambiguity and missing fields leave the
route unconfirmed. This summary cannot identify the peer, negotiated codec,
effective per-stream attenuation or actual sample values.

## Private Pixel path

The Android app has a separate, opt-in measurement path. Build with
`-PpixelHearingBench=true` on a private ARM64 PCM32 build with the seal
screen available. Both app and Bluetooth process must load the same build.
With both buds on the table, open Acoustic Seal Test and select Run encoder
comparison. Do not wear the buds during this check. Ordinary builds omit
the measurement command handler and native observer.

The player requires an idle, matching A2DP route, control session and live
out-of-ear reports. It leaves stream volume, fitting and hearing-test mode
alone. It sends three fixed 48 kHz float stereo pulse trains twice each,
first with the regular encoder and then with a separate precision handle.
The first pair uses the left channel at 2 kHz and −66 dBFS peak, the second
uses the left at 2 kHz and −104.668527 dBFS, and the last uses the right
at 6 kHz and −109.75 dBFS. A quiet lead-in and tail separate the trials.

Read only the numeric records under the `LibrePodsMeter` tag. Check the
route with `route.py` during playback. Require a complete run with no
underruns, six complete JSON records and matching accepted block counts.
Check the measured input onset and all three pulse windows before using a
decoded result. A missing record, a clipped window or missing encoder
input cannot establish encoder loss. The observer decodes a copy of each
accepted AAC unit locally. It cannot verify delivery to the buds, a remote
volume acknowledgement or acoustic output.

## Silent Bluetooth volume check

The private preview also exposes a separate volume check on that screen.
Keep playback, recording, tracking and heart rate off. With both buds on
the table, choose an exact lower target or leave the field blank for one
Bluetooth unit down. The phone needs a fresh receiver-reported original
level. This check never starts an AudioTrack or changes the hearing profile.

On the supported Pixel build the Bluetooth process uses the native AVRCP
interface after Android's slider conversion. It watches transmitted
SetAbsoluteVolume commands and their replies. Each step needs an accepted
response matching the link generation, pending transaction label and byte.
A Bluetooth log or Android volume cache alone cannot establish success.
Android may reuse the same label after a reply. The observer increments
its command serial and clears the previous acknowledgement on each request.

After an exact acknowledgement the Bluetooth process waits 350 ms and
restores the original. Cancellation skips the remaining hold. A rounded
or missing reply can still trigger one compensating write if the requested
change was seen on the same owned connection. An independent volume change
or a replacement connection cancels ownership. Verify the level manually
before listening if the app reports an interruption or an unconfirmed
restore. The watchdog survives losing the UI, but cannot run after the
Bluetooth process itself stops.

Run the C++ ledger tests with CMake and CTest under
`tools/native-exact-volume-tests`. The app tests are
`ExactVolumeCheckTest`, `ExactVolumeRoundTripTest` and
`NativeGameTransportSecurityTest`. Run the latter with the feature both
enabled and disabled. A successful check establishes an AVRCP value only.

## Relative playback and the 9B47 sensor

The private Pixel build exposes **Compare levels** under Acoustic Seal
Test when both buds report in-ear wear. This is separate from the seal
stimulus, the out-of-ear codec experiment and the silent volume round
trip. It runs in ordinary playback mode. It never requests a fitting,
enables hearing-test mode or sets raw sensor forwarding.

The comparison requires an idle direct route, an unambiguous HostLibHID
descriptor, a fresh Bluetooth control link and a confirmed starting level
of 81/127 at 16/25 on this Pixel. Keep other playback, calls, recording,
motion and heart rate off. The silent sensor button and the comparison
share a limit of one timer start per control connection. The app observes
for 1.2 seconds first. An existing stream blocks Start. The old timer
interval has no verified readback. The app sends Stop on the same live
provider in cleanup and watches for late arrivals for 1.2 seconds.

After a timer acknowledgement and live baseline, the comparison holds
one 48 kHz stereo float stream. Each block lasts four seconds. The
identical left and right sine signals have a fixed −42 dBFS peak and
50 ms linear fades. Android changes the volume only in silence. The
private read-only Bluetooth observer checks fresh accepted transactions
for 46/127 and 61/127. The zero blocks bracket each tone.

| Android | Bluetooth | Block sequence |
|---|---|---|
| 9/25 | 46/127 | Quiet, 1 kHz, quiet, 4 kHz, quiet |
| 12/25 | 61/127 | Quiet, 4 kHz, quiet, 1 kHz, quiet |

Tap **Stop comparison** to interrupt. The app mutes and flushes before
attempting to restore the previous volume. A changed route, another
volume owner or process termination can prevent restoration. Check the
displayed result and volume before listening again if it was interrupted.

**Show readings** displays the completed run in memory. The columns are
block number (zero-based), frequency in Hz (zero for silence), Android
volume index, playback-head milliseconds within the block at sensor
arrival, then eight signed A codes and eight signed B codes. The 5 Hz
export ends with processed, external, weighted, transfer, flags and
smoothing. The historical column name `external` maps to input 1 byte 6
(zero-based, including the report ID). It follows playback. These are
arrival times, including transport and sensor processing delays. Missing
packets, quantization and cached values can affect comparisons. Separate
the initial hypothesis from any pattern found later. A on its own did
not reliably distinguish the two tones in the first run. B tracked
ordinary playback, but the stored hearing-test preset skips its updates.
Do not treat the values as measured dB SPL, thresholds or a gain target.

### 8 kHz comparisons on the private Pixel build

The two additional checks each have their own single timer attempt per
connection. They use **Bands · 5 Hz** and require a fresh read of zero
from the hearing-test characteristic before ordinary playback. A failed
timer exchange blocks all further attempts on that control connection.

**Test 8 kHz** brackets each four-second tone with digital silence. It
uses the original fades and the following nominal sine peaks. The
signals are generated directly at 48 kHz without peak normalization.

| Bluetooth index | Peak dBFS | Flat | Fixed EQ row 1 | Volume-dependent EQ | Observed byte 6 |
|---|---:|---:|---:|---:|---:|
| 46 | −42 | 26 | 29 | 30 | 30 |
| 46 | −48 | 20 | 23 | 24 | 24 |
| 61 | −48 | 28 | 31 | 30 | 30 |
| 61 | −42 | 34 | 37 | 36 | 36 |

On one Pixel 10 Pro XL and AirPods Pro 3 running 9B47, all 44 tone
reports from 1.6 s inclusive to 3.8 s exclusive matched the indexed
prediction. All 64 quiet controls in the same windows were zero.

**Compare playback in test mode** uses a single track at 9/25 (46/127).
It repeats quiet → 8 kHz at −60 dBFS → quiet, first normally and then
in hearing-test mode. The same samples are used in each pass. Entry
and heartbeat readbacks must confirm mode 1. The player requires fresh
SPL0 activity during the mode tone and stops before mode exit. Check
that Off and volume restoration are confirmed. The fitting is compared
in memory before and after the run. The app never writes it.

On the same setup, the two settled byte 6 sequences were both
0 → 12 → 0. All 59 B vectors in hearing-test mode were identical.
The listener described the second tone as louder. The order was fixed.
Byte 6 verifies activity at an internal signal point. Equal values
cannot establish equal acoustic output or any hearing-test calibration.

### Blind comparison in the private preview

The original fixed-order comparison keeps one playback stream open.
The blind option starts a separate track for each half so that either
half can use hearing-test mode. Both tracks reserve the same three
seconds of silence for setup, including routing and volume checks.
The ordinary half requires a fresh Off readback even if the previous
half already verified mode exit. Each half then has four seconds of quiet,
the same four-second 8 kHz tone at −60 dBFS nominal peak, then four
seconds of quiet. Both halves use 9/25 with a 46/127 confirmation.
There is a single volume restore at the end of each trial. The order
is randomized once and reversed for the second trial.

The first tone frame in each track is 336,000 at 48 kHz. A missed setup
deadline, less than one 10 ms write of headroom or an underrun makes
the blind trial incomplete. This equalizes the queued position. It
doesn't establish the time a sound reaches either ear.

The timer for each two-second gap starts when playback passes the
scheduled end of that half. Off, release and validation count against
that budget. The first gap requires at least 350 ms of idle time and
another ownership check before restarting. After the last track the
existing restoration path runs first. Only the result can be held back
to finish the gap. A late cleanup or a final wake over 50 ms late
invalidates the comparison. Cleanup is never shortened to meet a deadline.

Each trial requires a manual start. The next one requires a new control
session with the same pair. Keep the app process running between trials.
Answers and numeric rows stay in memory until discarded or the process
ends. Both orders and the readings remain hidden until both choices are
recorded. The block numbers in each trial are chronological. Blocks
0–2 are the first half and 3–5 the second. Use the revealed order to
identify the mode before comparing blocks 1 and 4.

The revealed results also show Custom EQ. The app samples existing
reports from the same control session at the beginning and end of
each trial. A pending change or missing report gives an unverified
result. Differing reports are flagged. The app never writes EQ as
part of the comparison. Matching reports describe the preference
at the two boundaries. They cannot establish continuous DSP state.

Both results identify the primary AirPod. Compare the sensor rows
within a trial if the primary changed across reconnects. A change to
the Conversation Awareness event counter, an active stage at either
boundary or lost session evidence makes the comparison inconclusive.
No Conversation Awareness preference is changed. The answer for a
missed tone keeps an inaudible interval separate from equal loudness.

The ordinary-first mode check and a blind trial share the same one-use
timer check. Reconnect before switching between them. The app shows
the setup failure reason if the player never starts. Once it starts,
only cleanup status is visible before answers are complete.
Submitting a timer request consumes the attempt even when no healthy
feed reaches the player. A busy result before submission can be retried.

Each four-second block needs readings in both settled windows,
1.6–2.7 s and 2.7–3.8 s, with the upper bounds excluded. In a blind
trial the readings must span at least 400 ms in each window. Missing
coverage in the first half stops the trial before the second half.
Partial Android writes are capped at each quiet/tone boundary so
silence cannot replace the start of the fade-in.

Accept an answer only after playback, mode exit, the timer stop,
the unchanged fitting and volume restoration are confirmed. If a
started trial is incomplete, discard both trials. Cleanup warnings
remain visible. An audible change in the noise control or the delay
between tones could give away the order. The two choices are a check
for an order effect and cannot establish a level in dB SPL.

Run `IPhoneStimulusReferenceTest`, `HostLibMeterTest`, `MeterPlanTest`, `PlaybackMeterModeTest`,
`ATTManagerTest` and the transport tests above with
the preview enabled. Recheck the transport with it disabled.

The offline iPhone fixture compares all eight test frequencies at
44.1 and 48 kHz with archived 24A446 source-node fingerprints. Each
uses the synthetic −60 dBFS three-pulse train, with host math for
imported sine and gain functions. CRC-32 covers the active Float32
channel, normalizing signed zeros, and the other channel must be silent.
The existing blind player uses a sustained stereo tone. Its results
do not establish per-ear routing or pressure for the three-pulse train.
