# Game Mode

For AirPods connected **directly to the phone**, Game Mode currently requires
an up-to-date rooted Google Pixel on Android 17 with [native AAC-ELD](AAC-ELD-XPOSED.md#what-you-need)
active. It reduces the receiver buffer and changes Bluetooth scheduling.

## Direct Bluetooth setup

1. Connect AirPods Pro 3 to a [supported Pixel with AAC-ELD](AAC-ELD-XPOSED.md).
   Restart Bluetooth after updating the native hook so Android loads the new
   version. This briefly disconnects Bluetooth accessories.
2. Play music, then open the AirPods settings in LibrePods and turn on
   **Audio → Game Mode**. Leave calls and microphone use idle.
3. Start with **60 ms**, the default for a pair without a saved choice.
   The slider saves a target between **15 and 60 ms** per pair. Smaller
   values leave less room for interruptions. If music breaks up, try
   60 ms or turn Game Mode off to restore **150 ms**.
4. To let LibrePods raise a lower setting during playback, turn on
   **Automatic buffer adjustment**. The slider becomes the minimum.
   At 60 ms there is no room for an automatic increase.

The target is the requested buffer size. A delay report is the AirPods’
estimate when they reply. Neither measures the time from a screen event
to sound at your ear. A 15 ms request can receive a 126 ms report on
a working stream. For the receiver side, see the 9B47 traces of
[buffer target updates](../docs/airpods-pro3-9b47/audio-start-and-targets.md#cached-configuration-and-active-application-are-different-observations)
and [clock state](../docs/airpods-pro3-9b47/audio-runtime.md#1-playback-target-changes-retain-clock-controller-state).

### If the switch or playback fails

| Symptom | What to check |
| --- | --- |
| Game Mode unavailable | Confirm a direct Pro 3 connection, active AAC-ELD playback and a compatible Bluetooth module. The Note8 prototype lacks the controller operations required here. |
| Waiting for timing | Wait for a fresh delay report after playback starts. AAC-ELD can play without delay reporting, but Game Mode requires it. |
| Music stays distorted after a handoff | Turn Game Mode off while the same player continues. Wait for normal buffering to complete. If playback is still distorted and **Debug → Recover AAC-ELD audio** is available, use it once. |
| Restart unconfirmed | Another player can keep Bluetooth active through a pause. A changed route, call, microphone session or Bluetooth process can also invalidate the check. Check the active player and output before trying again. |

**Recover AAC-ELD audio** briefly pauses and resumes the player. It preserves your
Game Mode selection. The app verifies a real stop and a fresh Start on the
same media channel in the same Bluetooth process. Only the player LibrePods
paused is eligible to resume. A successful restart confirms renewed sender
activity. Listen to check the sound at the earbuds.

## Returning to Game Mode

A new Bluetooth Start, attaching to an already playing stream or returning
from another host requires a normal refill first. A player pause that keeps
the same stream running does not trigger a refill on its own. Checking
availability while Game Mode is off leaves the first refill pending.

An explicit loss of audio ownership cancels queued buffer changes, even
if control returns before the next status check. LibrePods also recognizes
a handoff when a routing request and a media report identify the same
connected host during the current control session. Either can arrive first.

1. **Check the route.** Wait for at least 500 ms of streaming. Confirm the
   peer, control session, media generation and native controller hold.
   Calls and microphone activity block entry. Write 150 ms using AACP
   [JITTER_BUFFER](core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/types/ControlCommand.kt)
   (`0x0B`, four little-endian bytes).
2. **Measure and refill.** The app records the delay-report serial immediately
   before transmission. A new report must arrive on this stream after the
   write and within two seconds. AVDTP reports tenths of a millisecond.
   A reply of 210 means 21 ms, leaving 129 ms to replenish. The sender
   schedules 10 ms of samples every 9 ms for the finite correction, then
   returns to a 10 ms interval. The app waits for completion of that exact
   clock request. With the standard 10 ms timer, ten accepted packets at
   the adjusted rate move the schedule by one packet. A 129 ms refill
   therefore adds 13 packets (130 ms). A late callback or a slow PCM
   read cannot count as a correction on its own. A full buffer needs no refill.
3. **Settle and lower the target.** Wait at least another 500 ms. A recent
   positive estimate below the selected target delays the write. An expired
   report can allow an attempt, but only a new positive reply can confirm it.
   An estimate above the Game Mode target leaves the sender at normal speed.
   Slowing the sender here would drain the buffer just replenished.
4. **Restore on exit.** Turning Game Mode off requests 150 ms and restores
   the original radio settings. Only the original stream with a valid hold
   can adjust its clock. A missed receiver confirmation stays pending for
   this pair. LibrePods can retry once after local restoration on the same
   stream or retry a timed-out restore on a verified replacement stream.
   If a local check blocks the retry before anything is sent, the app
   waits for a change in eligibility on the same connection and stream.
   If the write may have reached the AirPods, the retry is spent.
   Finishing a settings refresh cannot renew that allowance. The retry
   sends only the receiver request once the radio settings are restored.
   A report after a new Start cannot confirm a write made while stopped.

Before recording or starting live microphone input, LibrePods checks
whether the playback clock has returned to its normal rate. This can
still be pending when the switch shows Off. Microphone startup does
not wait for the AirPods to confirm the buffer size.

The [native delay callback](app/src/main/cpp/eld/pixel17_game_host.cpp)
records receipt time on entry, before running the platform callback.
A report received 10 ms before the target write remains stale even if
Android takes 20 ms to publish it. Serial ordering alone cannot rule out
that race. The 500 ms cap on clock correction applies to actual work.
A high estimate on Game Mode entry calls for zero drain.

### Handling zero reports and lost audio

An explicit zero observed within the first 500 ms of a 150 ms write allows
one provisional refill under the live hold, followed by another measurement.
This also applies while switching off. A cached zero, a missing reply or a
second zero cannot authorize the refill. If the retry fails, the app releases
local resources and retains the pending restore. Manual restart can become
available after cleanup and the confirmation windows have expired.

If Android resets the encoder on the same playing channel, the old
request cannot control the new encoder. Once local cleanup finishes,
**Recover AAC-ELD audio** can request a stop and restart on that channel.
The same action is available after a handoff if a newer request failed
before changing the controller and the original channel, Bluetooth Start
and encoder still match. An idle controller is required in both cases.
The pending restore still needs a new Bluetooth Start, a fresh 150 ms
request and a reply for that request.

Native status v7 adds a count of completed Bluetooth call interruptions
on the current media channel. A call can start and finish between two app
checks while Android keeps the music channel open. When the count changes,
LibrePods discards timing from before the call and requires a fresh normal
refill before reapplying Game Mode. The listening log also starts a fresh
baseline so a mark after the call excludes packet gaps and expired audio
from before it. A manual restart spanning the call
cannot count as a verified recovery. Older Bluetooth processes can still
report a call while it is active.

Listening marks reuse the most recent sender observation. Once Game Mode
is off and cleanup has finished, the app stops polling the sender. A mark
can still have a receiver report and no recent sender sample. That leaves
the sender timing unknown.

Native status v6 and later count expired 10 ms source slots. The app records the
baseline when the normal refill completes or a positive report shows no
shortfall. Loss during the settling period counts. Three lost slots since
that baseline, or an early fresh zero on a live target change, can trigger
**one normal-buffer repair per controller hold**. This preserves the encoder,
RTP numbering and selected target. A delayed callback that catches up adds
no lost slots. Older status versions lack this counter.

Automatic adjustment responds to a different signal, a recent gap in sender
submissions. A normal-buffer repair preserves the raised target, including
an increase prompted by the same gap that triggered the repair. Measurement
starts over after a Bluetooth call, even when Android keeps the music
channel open. A gap at least as long as the
active target raises it to the larger of the current target plus 10 ms
and the rounded-up gap plus 5 ms, capped at 60 ms. After a minute
without a gap reaching the next lower step, the target can fall by 5 ms,
down to the saved minimum. Live changes
keep the current controller settings and sender clock.

## Radio policy and motion

On the supported Pixel 10 Pro XL, Game Mode sets the active connection’s
controller policy to `0xF3`, uses one AAC-ELD unit per packet, sets a
96-slot flush timeout and excludes 3 Mbit/s EDR packets. The timeout
remains 60 ms even if the receiver slider changes. Exit restores the
captured packet permissions and flush timeout. Streaming returns to `0xF6`
and Android can select idle priority `0x00` after suspension.

When the phone advertises short-motion support, compatible AirPods Pro 3
firmware (observed on 9B47) can use a directed handshake on the advertised
motion service. The default request interval is 20 ms. A handshake or
report timeout falls back to ordinary reports for that connection.

### Pixel 10 coordinated On/Off trial

These observations come from separate Pixel 10 Pro XL tests with AirPods
Pro 3. They illustrate what each measurement can establish.

| Check | Observation |
| --- | --- |
| Controller and receiver on firmware 9A348 | Controller readback went from 0 to 96 slots and back to 0. The 60 ms request received a 155 ms report, then the 150 ms request received 56 ms. The listener heard clean audio through both changes. |
| Motion on one connection at a 60 ms target | Fresh poses per second rose from 30.8 to 47.5 with `0xF3` and fell to 31.0 after restoring `0xF6`. Other runs at the normal 150 ms target reached 99.4. |
| Persistent distortion with regular packet spacing | A 150 ms write on the live stream received a fresh 39 ms report. Audio cleared without changing the encoder generation or RTP numbering. Other hitches may have different causes. |
| Timing at a 30 ms target | A gap between submissions reached 90.362 ms while encoder enqueue intervals stayed under 20.882 ms. Underrun and discard counts stayed flat. No listener timestamp was available for that burst. |

## Development and verification

- [Policy and clock math](app/src/main/kotlin/me/kavishdevar/librepods/utils/NativeGameModePolicy.kt)
  and [transition engine](app/src/main/kotlin/me/kavishdevar/librepods/utils/NativeGameModeEngine.kt)
  check ownership, report arrival, pacing and cleanup.
- [Live adjustment](app/src/main/kotlin/me/kavishdevar/librepods/utils/LiveGameBuffer.kt),
  [replacement-route recovery](app/src/main/kotlin/me/kavishdevar/librepods/utils/GameReceiverRecovery.kt)
  and [manual restart](app/src/main/kotlin/me/kavishdevar/librepods/utils/NativeAudioRestart.kt)
  cover distinct failure cases.
- The [Pixel controller](app/src/main/cpp/eld/pixel17_game_runtime.cpp) applies
  the [Bluetooth scheduling policy](app/src/main/cpp/eld/pixel17_hci.h).

To compare encoder progress with outgoing packets, use the
[RTP capture checks](tools/pixel-rtp-trial/README.md). Live inspection reads
the Pixel’s existing Bluetooth logs through root and writes packet metadata
to a new file. Treat Bluetooth logs as private. From `android/` run

```sh
python3 tools/pixel-rtp-trial/watch_rtp.py --device SERIAL --seconds 30 --out wire.tsv
./gradlew :app:testDebugUnitTest --tests '*NativeGame*'
cmake -S tools/native-pixel17-hci-tests -B build/game-tests
cmake --build build/game-tests
ctest --test-dir build/game-tests --output-on-failure
```

Standard builds omit the experimental outer RTP sequence correction. In a
private comparison, a 91.2 ms gap with ordinary numbering cut out. A 90.3 ms
repeat with eight skipped numbers sounded clean or recovered immediately.
The encoder session changed between samples. Both runs had consecutive
outgoing packets for the following second, so the trace alone cannot
establish an audible benefit.

For hardware checks, log the requested target, delay serial and arrival time,
sender loss count, pacing completion, controller readback and listener mark
separately. Exercise a short player pause, a confirmed Bluetooth stop,
a host handoff and a call as distinct cases. Recheck normal playback and
controller restoration after each one.
