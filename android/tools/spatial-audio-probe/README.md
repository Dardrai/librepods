# Native spatial audio probe

Isolated public-AAudio diagnostic for an explicitly selected Android output device.
No APK, app integration, audio recording, profile/codec selection, volume/gain
change, global audio setting, effect-control call or persistent state. Bare
invocation only prints usage and exits. Building or running `--self-check` opens
no audio stream. Requires Android API33 or newer and ARM64.

## Offline build and checks

PowerShell7, installed Android NDK and local WSL `g++`; no dependency downloads.
Use a new output directory outside this source folder.

```powershell
./build.ps1 -AndroidNdk 'C:/Users/dylan/AppData/Local/Android/Sdk/ndk/28.2.13676358' `
    -OutputDirectory '<new private output directory>'
```

Host assertions check CLI bounds and both eight-second patterns, including
silence, channel isolation, peak and fade bounds. A second host test covers
delayed startup, short writes, a smaller effective prefill buffer, route loss,
and the exact number of samples in a longer stereo run under AUTO and NEVER.
The Android binary includes the waveform/CLI assert check. `receipt.json` records source and binary hashes and explicitly
records that no audio stream was opened during the build.

## Explicit runtime modes

```text
spatial-audio-probe --self-check
spatial-audio-probe --silent <positive current output device ID>
spatial-audio-probe --silent <positive current output device ID> --baseline
spatial-audio-probe --tones <positive current output device ID>
spatial-audio-probe --tones <positive current output device ID> --baseline
spatial-audio-probe --silent-stereo <positive current output device ID> <8–600 seconds> [--baseline]
```

Resolve the intended native Bluetooth audio output ID immediately before a run;
IDs can change. Select the intended physical phone explicitly in the runner.
`--silent` writes only zero PCM samples. `--tones` is a separate listening test,
to be invoked only after the user's listening cue. It contains one second of
silence, then one second per channel in FL,FR,FC,LFE,BL,BR order, then one second of
silence. Other channels stay zero. LFE uses80Hz, the others440Hz; each tone has10ms
linear entrance/exit ramps and absolute digital peak at most0.03, about−30.5dBFS.
Existing device/media volume still determines the physical sound level.

All modes request shared output at 48 kHz with float PCM and AUTO spatialization.
The eight-second patterns use the 5.1 BACK mask `0x3f` and MEDIA/MOVIE attributes.
`--silent-stereo` writes zeros with the stereo mask `0x3` and MEDIA/MUSIC
attributes for the requested duration. In every mode, `--baseline` changes only
that stream's spatialization behavior to NEVER. No performance mode or MMAP
policy is forced, and no fallback stream is opened.

Before starting or writing, the probe requires the exact device, sample rate,
channel mask and count, float format, shared mode and requested attributes.
A mismatch closes the stream without starting. These checks repeat during the
active window so a reported route/contract change stops playback without fallback.
There can be a short device-change detection delay while a bounded write is in
flight; the tool does not control the platform's routing implementation.

Before starting, the probe nonblockingly prefills up to the output buffer capacity
using only the first second of silence. Accepted prefill counts toward the total
frame budget. Startup then waits at most three seconds in 50 ms slices for STARTED,
rechecking the selected route and format. The active window excludes startup.
The probe logs startup duration and prefill counts explicitly.

The active window starts only after STARTED and uses a monotonic deadline. It
accepts exactly 48,000 frames per requested second, including prefill. The probe
reports an error if it misses the frame target. Each write times out after at
most 50 ms or the remaining window, whichever is shorter. Partial writes
preserve the sample sequence. The stream is stopped and
closed on completion or SIGINT/SIGTERM/SIGHUP. Native open/stop/close calls do not
offer public timeouts; the runner should retain the process ID and enforce an
external bounded timeout with a forced-kill escalation if graceful shutdown stalls.
Allow the requested duration plus 12 seconds for open, startup and shutdown.
Escalate to forced termination after two more seconds if the probe stalls.
The helper logs before stop and close so a stall can be located. A timeout around
the host's ADB process alone does not guarantee the remote probe was terminated;
the runner must enforce the timeout on the phone and verify the exact probe PID
is gone. Abrupt process termination releases its audio resources.
The last queued silence can be discarded at the active-window deadline.

## Reading results

The first line of CLIENT config is the negotiated application stream format,
not the Bluetooth codec, hardware output format, or proof of a spatializer.
The probe logs app-written and endpoint-read frame counters, underrun-count delta
(`-1` means unavailable), stream state, and timestamp availability once per second
and just before stopping. There is no audio input or acoustic measurement.

With AAudio timestamp frame`P` at monotonic time`T`, current written-frame count`W`
and monotonic time`N`, the software queued-tail estimate in nanoseconds is
`T + (W-P)*1e9/48000 - N`. Raw frame/time/age values are printed alongside it.
Negative values or old timestamps indicate an estimate that should not be treated
as a valid positive queue delay. Timestamp unavailability soon after asynchronous
start is expected and does not trigger a fallback. None of these values measures
acoustic Bluetooth latency.

Pause other media before a comparison. Capture the active AudioFlinger thread
and attached effects, AudioPolicy track and profile, and the Bluetooth codec
before and after each window. AUTO permits spatialization and NEVER opts the
track out. The Bluetooth output may retain its SPATIALIZER flag and final
Downmix effect in both cases. Verify the effect chain before treating any
difference as evidence that the effect caused a stall.

Public API semantics and API32 introduction of channel-mask/spatialization calls:
[official AAudio reference](https://developer.android.com/ndk/reference/group/audio).
The local NDK header defines5.1 as the BACK variant; channel-count-only requests
can drop upper channels, so this probe always requests and verifies a position mask.
