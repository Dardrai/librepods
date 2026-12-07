# Isolated PCM recovery: implementation and Pixel integration

## Status

The portable AAC-ELD encoder supports optional nonblocking recovery. The Pixel
adapter can bind it for a controlled comparison on the image below when
`log.tag.LibrePodsPcmRecovery=on` at Bluetooth process startup. Sustained device
validation is required before enabling it by default.

The separate microphone terminology correction is complete: `DECODED_PCM_RATE`
names the current 64 kHz decoded output cadence. The numeric rates, ASC,
timestamps and resampling behavior are unchanged. See
[the microphone format notes](HQ-COMMUNICATION.md#microphone-clock-and-format).

## Reproduced defect

At the reviewed base, `f3a4dcbd9283a011c6041bd99ebae71eb886a1db`, an incomplete
PCM read preserves partial samples and records the missed deadline. A successful
read restores that deadline only when `continuity.underflow_run > 1`. Exactly one
incomplete callback therefore leaves a 10 ms source deficit even when enough PCM
has returned to repay it. Repeated isolated shortages can retain additional PCM
upstream. The portable producer model demonstrates this behavior; it does not
measure the phone's bounded FMQ or acoustic latency.

Changing that comparison to `> 0` alone permits another call to the existing
reader. That reader may wait. The
[AOSP AIDL implementation](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/6ee250c19ab8f23c9982ccab05fd3bc0b6d50af3/system/audio_hal_interface/aidl/client_interface_aidl.cc)
of `BluetoothAudioSinkClientInterface::ReadAudioData` holds its internal mutex
while checking FMQ availability, reading and polling for more data. Its public
signature has no timeout argument. The exact affected Pixel binary and its read
behavior have not been independently verified for this draft.

## Implemented boundary

The optional host capability is:

```cpp
uint32_t (*try_read_pcm)(ReadPcm source, uint8_t* out, uint32_t bytes) = nullptr;
```

The `source` argument identifies the source callback/ABI, not an individual
session. The adapter needs a verified native route and lifetime guard to consume
currently available PCM from the same active feed that callback would read.
It must return immediately, including when a required lock cannot be acquired.
A zero or partial result is valid; a returned byte count must fit the request
and contain complete interleaved PCM frames. It runs under the encoder mutex,
so it must not re-enter encoder APIs, invoke `source`, or fall back to another
potentially blocking reader. A cached FMQ from another session is not valid.

With this capability, isolated shortages become eligible for bounded recovery.
The ordinary first read retains its existing role. Additional reads attributable
to the recovered deadline use `try_read_pcm`, including debt carried into a later
callback. Partial PCM remains ordered. The existing four-AU callback limit,
queue guard, recovery-window and lifecycle boundaries still constrain recovery.
No samples are discarded to make the timing counters look recovered.
Recovery tracks the ordinary timer slot separately from the overdue media
deadline, so duplicate callbacks cannot obtain another blocking read and a late
read does not shift the next regular callback. Recovery honors the existing
early-callback tolerance only through the ordinary slot already admitted.
Incomplete recovery reads increment `pcm_recovery_deferrals` (shown as
`recovery_deferrals` in the native dump), rather than counting a second scheduled
underflow. Read-call and byte counters still include actual recovery reads.

With a null capability, the prior scheduler path remains available, including
its existing multi-shortage behavior. In particular, this draft does not claim
that legacy catch-up reads are nonblocking. The header contract and a comment
beside the Pixel `EncoderHost` construction make the missing binding explicit.

## Exact Pixel image and adapter boundary

The examined image came from the affected Pixel 10 Pro XL
(`google/mustang/mustang:17/CP4A.261105.040.A1/16581829:user/release-keys`).
Bluetooth image build ID `5394dab3fd307db356e0df848ff535d6`, SHA-256
`5d96a1d6d913265d5b918339aca2f213e0debe27ff526dab7990ed18487be754`.

- `0x751964` dispatches through `0x88ac84` to the AIDL reader at
  `0x88d05c`. It selects the client in the slot at `0xf50d88` and
  tail-calls its polling reader at `0x8cc6cc`. The latter locks the
  client at +0x08, retries its exact reader, and sleeps in between.
- Its exact reader at `0x8cc314` combines the byte queue at +0x58 with
  older PCM staged at +0x60 (byte count at +0x3c60). Start, end and flush
  share the client mutex. The adapter tries that mutex once. It mirrors
  the verified queue consumer's acquire of the writer index, wrap-aware
  copy, and release of the reader index. Invalid cursor ranges return
  directly, avoiding the native queue's error callback. Staged bytes
  take priority and output contains complete interleaved stereo frames.
- The source and client callbacks identify the feed actually used by the
  ordinary read. Route creation, replacement, cleanup and native session
  changes invalidate that ticket. The adapter checks both the exact image
  hash and loaded function bytes before installing the opt-in hooks.

## Integration checklist

Use the exact `/apex/com.android.bt/lib64/libbluetooth_jni.so` from the affected
build. Record its build ID/hash and the Android build fingerprint. The supplied
AirPods firmware describes the receiver; it cannot prove this phone-side ABI.

1. Trace the validated `btif_a2dp_source_read_callback` through the active
   software AIDL route to the FMQ reader. Establish session ownership, PCM
   width/channels and all intervening locks.
2. Locate an actual nonblocking read boundary, or implement an adapter only
   after verifying the FMQ object, its lifetime and its locking contract on that
   image. Validate the passed `source` against the admitted callback. An empty,
   retired, mismatched or contended route must return immediately without
   consuming another feed's PCM.
3. Add semantic/image guards and rejection tests matching the project's
   existing native-adapter style. A symbol name or readable pointer alone is
   insufficient evidence of private C++ layout compatibility. Do not invent a
   third timeout parameter for `ReadAudioData`.
4. Bind `EncoderHost.try_read_pcm` only after those checks succeed. Retain the
   null capability on unverified images. Add adapter tests for empty and partial
   FMQ data, lock contention, teardown, suspend/resume and owner replacement.
5. Run the existing Android verification gate, then perform the listening and
   timing comparison below on the actual phone.

The callback must not perform Binder calls, sleep, poll for future samples or
allocate a separate unbounded PCM queue. A fast first read does not prove a
second block is available. Tests of the portable callback do not establish that
a future native adapter satisfies these requirements.

## Portable validation

From the repository root, run the native suite with sanitizers:

```sh
cmake -S android/tools/native-eld-tests -B /tmp/librepods-eld-recovery \
  -DCMAKE_BUILD_TYPE=Debug \
  -DCMAKE_C_FLAGS='-fsanitize=address,undefined -fno-omit-frame-pointer' \
  -DCMAKE_CXX_FLAGS='-fsanitize=address,undefined -fno-omit-frame-pointer' \
  -DCMAKE_EXE_LINKER_FLAGS='-fsanitize=address,undefined'
cmake --build /tmp/librepods-eld-recovery --parallel 2
ctest --test-dir /tmp/librepods-eld-recovery --output-on-failure --timeout 30
```

The added `--pcm-recovery` fixture runs in both S16 and Q31 configurations and
against the existing RTP-trial build to check mode changes during recovery.
Keep the legacy catch-up/clock/pair profiles in the same run: absence of the new
capability must preserve their behavior. The FIFO regression checks sample order
and conservation together with recovered timing. Empty/partial nonblocking reads
and lifecycle/queue boundaries exercise the paths that a one-line condition
change would miss.

These are host tests with mocked FDK functions. They do not measure real AAC
quality, Bluetooth delivery or a 15 ms acoustic path. The repository's existing
Android CI additionally runs the owned-codec quality checks and app verification.
During preparation, all 23 native CTest entries passed with GNU 14,
AddressSanitizer and UndefinedBehaviorSanitizer (non-PIE executables;
LeakSanitizer disabled in this host environment). Android compilation, Android
unit tests and real-codec quality tests were not run locally; the required
Android SDK/NDK is not installed here.
For a machine with the supported SDK/NDK, use:

```sh
cd android
./gradlew --no-daemon :core:lintDebug :app:verifyPixel
```

## Device acceptance after binding

Compare the same build configuration with the new capability unbound and bound.
Record firmware, phone build, selected codec, receiver target, adaptation,
motion, packet policy and controller flush setting. For the fixed-target
comparison, retain 15 ms throughout and report any target change separately.

Use the existing compact timing observations and collect them after the
listening interval; full Bluetooth dumps during listening can perturb the
dispatch thread. Match audible events to PCM read completion, encoder enqueue,
AVDT/L2CAP and HAL entry on the same clock. Check sequence/sample continuity,
source timing after shortages, recovery burst size, callback duration and any
queue growth. Confirm that the adapter never waits on an empty second read.

Run long enough to cover the usual failure interval, then repeat pause/resume,
route replacement and cleanup. Measure acoustic delay at the start and end if
the claim is stable 15 ms latency. A receiver target, DelayReport or clean host
test is not that measurement. Catch-up also cannot repair a gap that has already
exhausted the receiver's reserve.

This draft keeps receiver targets, report-derived clock policy, controller flush
timeouts, RTP numbering and packet pairing unchanged. Those were separate
unproven hypotheses in the review and need isolated measurements before changes.

## Pixel validation on December 7

The Bluetooth process confirmed that the optional binding loaded. Both
five-minute runs used AAC-ELD stereo at 48 kHz and PCM32, with Game Mode
active at a fixed 15 ms receiver target and automatic buffer adjustment off.
The listener reported clean playback in both runs. The encoder sent 30,047
packets with recovery disabled and 30,037 with it enabled. Neither interval
had a new encoder underflow or host discard. The enabled run therefore
did not exercise a live recovery read. The Bluetooth snoop retained less
than a second of usable packet pairs per run. The counters cover the whole
interval, but they do not establish end-to-end audio latency.

After a separate five-second pause, Game Mode returned to active at 15 ms
in the same Bluetooth process. The transition added four zero reads and
two host discards, with no catch-up access units recorded.

All 24 native tests passed with ASan and UBSan, and the standalone Android
test runs passed 2,023 app tests and 405 core tests. The signed release
built successfully. The full Android gate still reports Detekt findings
and missing translations in unchanged code.
