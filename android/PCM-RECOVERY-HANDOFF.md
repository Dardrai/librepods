# AAC-ELD source feeding and Pixel PCM recovery

## Status

The portable AAC-ELD encoder supports optional nonblocking recovery. The Pixel
adapter binds it by default on the verified device and image below. Set
`log.tag.LibrePodsPcmRecovery=off` before restarting Bluetooth to run the same
build with the binding disabled.

The December 7 follow-up extends the nonblocking boundary to general catch-up,
removes the encoder lock from route-health observation, and adds native recovery
diagnostics. See [the Apple and Android source review](AAC-ELD-SOURCE-REVIEW.md)
for the public format and feeding contracts, their limits, and device checks.

The subsequent [recovery follow-up](AAC-ELD-RECOVERY-FOLLOWUP.md) fixes native
DelayReport receipt timing and retains recent callback anomalies across feeding
resets. It also narrows natural correction in the optional RTP trial and adds
multi-AU capture analysis. Pixel219 includes that work and the subsequent
Ponytail audit fixes. Android CI validates the signed release; long-session
device acceptance remains pending.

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
behavior were not independently verified in that initial portable review. The
later pinned-image integration is documented below.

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

With this capability, the encoder permits at most one ordinary PCM read in an
admitted native 10 ms slot. Additional catch-up reads use `try_read_pcm`, whether
the debt came from an incomplete read or a late callback. The ordinary-slot
fence survives duplicate callbacks, debt retirement and finite media-clock
changes. Feeding reset, flush and init clear it. A staged AU does not consume
a PCM-read slot.

Extra reads require a valid elapsed clock and less than 10 ms of callback work
so far. This check is not a bound on the first ordinary read, encoding, enqueue,
mutex acquisition, or the complete callback. A complete but slow read still
does not increment the incomplete-read `underflows` counter.

Partial PCM remains ordered. The existing four-AU callback limit, queue guard,
shortage-recovery window and lifecycle boundaries still apply. If generic
catch-up cannot find additional PCM or work budget, its first deferral starts a
separate 60 ms window. Expiry retires only that media deadline, cancels any
finite adjustment and preserves partial PCM and the ordinary-read fence. A
large ready backlog is not expired merely because it takes several four-AU
callbacks to drain. No samples are discarded to make timing appear recovered.

For a shortage, the first complete ordinary read must arrive within 60 ms
of the first missed slot to qualify for catch-up. The recovery window ends
60 ms after the last missed slot. This gives the producer time to return the
missing blocks after regular delivery resumes. A full four-unit burst with
work left can use one final 10 ms interval. Empty reads never extend the
deadline. Once it expires the sender resumes ordinary scheduling and keeps
any partial samples. The dump counts expired shortages in
`shortage_expirations` and the outstanding 10 ms units in
`shortage_expired_aus`. Flag `0x2000` marks the callback. These counts describe
scheduling debt, which can include samples the source never supplied.

The existing early-callback tolerance can finish an already admitted native
slot. It cannot consume a future 9/11 ms media deadline. Incomplete optional
reads increment `pcm_recovery_deferrals` (`recovery_deferrals` in the dump),
rather than another scheduled-read underflow. `budget_deferrals` records denied
extra work; `catch_up_expirations` records the separate generic-debt retirement.
A completed staged AU is delivered alone if the next PCM read is unavailable
or out of budget, preserving partial PCM for the following AU.

With a null capability, the prior scheduler path remains available, including
its existing multi-shortage behavior and potentially blocking extra reads.
The binding remains restricted to the verified native FMQ ABI.

## Event observation and diagnostics

Game route observation uses `encoder_health()`, a coherent generation, peer,
active and failed snapshot. A separate mutex protects only its fixed-size copy.
Observers do not acquire the encoder mutex held across PCM reads, FDK and
enqueue. Init, reset, retirement and route failure publish inactive health
before external codec/peer work, then publish the completed lifecycle state.
Checked clock commands still revalidate live ownership under the encoder mutex.
This removes a blocking dependency; it does not make the entire Game observer
or native Bluetooth event thread nonblocking.

The native dump now includes process-lifetime recovery counters: binding state,
completed optional calls, returned bytes, full/partial/data-empty outcomes, and
rejections for missing argument/ticket, lifetime contention, lifecycle/feed
changes, native mutex contention or errors, inactive session, and invalid queue.
They use lock-free atomic increments, with no logging, allocation or new read
locks. A live snapshot can cross a completion; byte and outcome fields are exact
once reads are quiescent. Session changes do not erase these counters.

`last_valid_queue` records capacity, available queue bytes and older staged bytes
immediately before a validated optional read. These fields are zero until that
path runs and persist across sessions. They use independent relaxed atomic
stores and loads: a live dump may cross observations, so the three values are
not one atomic occupancy sample. They establish the observed queue's capacity,
not continuous headroom or the current route's state after a later transition.

`Recent callback anomalies` adds a coherent, bounded history of 32 anomalous
callback spans. It records boot-clock times, encoder generation, AU/sample
positions, read counts and byte totals, retained PCM, callback-entry host queue,
and elapsed work. Consecutive callbacks with the same flags and clock mode can
coalesce; an ordinary callback or a generation change separates them. History
survives init, reset and cleanup. Overwritten spans are counted. There is no
audio, address, allocation, logging, new clock read or additional lock in the
recording path. Dump formatting happens after copying under the encoder mutex.
The history still observes the host, not receiver acceptance or acoustic output.

`catch_up_aus` counts second-or-later accepted packets in one callback; it is not
a count of native recovery calls. Use the new completed-call/outcome counters
to establish that the binding actually ran. Full-read timing and host queue
drop statistics remain necessary even when underflows and host discards are zero.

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
  hash and loaded function bytes before installing the recovery hooks.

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

The capability-bound catch-up fixtures additionally cover general lateness,
ordered partial reads, duplicate/early slots, elapsed-work limits, debt expiry,
paired-AU draining and finite-clock/paced-drain interactions. Concurrent health
tests hold PCM or lifecycle work while checking observer access; native counter
tests check concurrent increments and snapshots.

These are host tests with mocked FDK functions. They do not measure real AAC
quality, Bluetooth delivery or a 15 ms acoustic path. The repository's existing
Android CI additionally runs the owned-codec quality checks and app verification.
For the December 7 catch-up and health changes on base `3bfcee8`, all 29 native
CTest entries passed with GNU 14, AddressSanitizer and UndefinedBehaviorSanitizer
(non-PIE executables; LeakSanitizer disabled in this host environment). This
includes the five new S16/Q31 catch-up, S16/Q31 health and native-counter entries.
Android compilation, Android unit tests and real-codec quality tests for these
changes were not run locally; the required Android SDK/NDK is not installed here.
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

## Pixel217 device validation on December 7, before the catch-up changes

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
