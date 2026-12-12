# Game Mode

LibrePods can control the [Pico dongle's Game Mode](DONGLE.md). Direct
Bluetooth Game Mode is experimental on supported rooted Pixel builds with the
[native AAC-ELD hook](AAC-ELD-XPOSED.md). The Note8 prototype lacks the controller
flush operation and confirmed restoration required for the native switch.

## Direct Bluetooth setup

Start playing through the AirPods and enable **Game Mode** under **Audio**
in their settings. The receiver target ranges from 15 to 60 ms. Standard
builds default to 60 ms and keep an explicit setting saved for each pair.
A receiver target, an AVDTP delay report and acoustic end-to-end
latency are distinct measurements. The app confirms the current route and
a fresh post-request report before declaring Game Mode active.

Each receiver write uses the stream identity and delay-report serial from
the last native check before transmission. The report must have a newer
serial and arrive after the write on that same stream. A pause can keep the
Bluetooth channel open while replacing the encoder or starting a new stream.
The first report after that Start cannot confirm a 150 ms restore sent while
stopped. If that restore remains unconfirmed, LibrePods keeps it pending for
the same AirPods and retries on a verified playing route. Only the original
active stream can use the original controller hold for clock adjustment.

During healthy playback, changing the receiver target keeps the current
Bluetooth connection, controller settings and sender clock. On supported
Pixels, **Automatic buffer adjustment** uses the slider as a minimum. It may
raise the target up to 60 ms after a measured gap submitting AAC-ELD packets
to the Bluetooth controller and lower it by 5 ms after each minute of steady
sending. The requested target and timing feedback are shown below the setting.
The phone can measure packet submissions, while the AirPods' playback after a
hitch still needs a listening check.

### Returning to Game Mode

On the direct Pixel path, a fresh Bluetooth Start, a late attachment to a
playing stream, or a return from another host calls for normal buffering
first. A player pause that leaves the same stream running does not by itself
trigger a refill. A remote media takeover needs a routing request and a
matching media report for a connected host in the current control session.
The two reports can arrive in either order. Calls and microphone use block
Game Mode work.

1. Wait for the current stream to run for at least 500 ms. Verify the
   controller hold and request 150 ms on this stream. A previous stream's
   report cannot authorize a clock change.
2. Measure the shortfall using the fresh reply. For example, a 21 ms reply
   calls for 129 ms of refill. The encoder schedules 10 ms of audio every
   9 ms for the finite correction, then returns to 10 ms. The app waits for
   completion from the matching clock request. A full buffer needs no refill.
3. Allow at least 500 ms to settle and check timing again before writing the
   selected Game Mode target. Wait for its own fresh positive reply. A high
   estimate does not slow the sender to drain the recovered buffer.

A fresh zero within the first 500 ms after a normal-buffer write permits
one provisional refill and a second measurement on the same live stream.
The same rule applies when turning Game Mode off under a valid hold. A
cached zero, a missing reply or a second zero cannot authorize that refill.
If the retry fails, the app releases local resources and keeps the outstanding
restore for the same AirPods. **Restart Audio** remains a manual fallback
after local cleanup finishes.

The v6 native status adds a count of expired 10 ms source slots. During
Game Mode, three lost slots since the current baseline or a fresh zero on
a live target change can trigger one normal-buffer repair per controller
hold. Late work that catches up does not count as lost audio. Older status
versions provide no loss count. This recovery uses the live stream and
leaves the encoder, RTP numbering and the user's selected target intact.
The handoff and timing tests exercise the sequence in software. Listening
on the Pixel is still needed to check the audible result.

### Radio policy and motion

On the supported Pixel 10 Pro XL, Game Mode also selects the Bluetooth
controller's low-latency policy (`0xF3`) for the active AirPods connection.
From Pixel189 the GitHub build uses the settings tested on Pixel188. The
sender uses one AAC-ELD frame per packet. Game Mode sets a 96-slot (60 ms)
controller flush timeout and excludes 3 Mbit/s EDR packets. On exit it
restores the packet permissions and flush timeout captured on that connection.
When the Pixel publishes its short-motion capability, AirPods Pro 3 on 9B47 and
later releases can try the directed motion handshake on the announced motion
service. If the handshake or reports time out, LibrePods uses ordinary reports
for that connection. The default requested interval is 20 ms.

Turning Game Mode off during playback restores Android's streaming policy
(`0xF6`). When playback suspends, Android can put the connection back at
idle priority (`0x00`). The receiver target is set separately. In a
same-connection test at 60 ms, AirPods Pro 3 delivered 47.5 fresh head poses
per second with `0xF3`, compared with 30.8 before the switch and 31.0 after
restoring `0xF6`.

On Pixel188 the controller confirmed the switch on entry, on exit during
music, and after pausing and resuming the same 60 ms session. The three
Game Mode windows measured 48.6, 47.4 and 46.4 fresh poses per second.
Ordinary playback at the restored 150 ms receiver target measured 99.4
fresh poses per second. All four windows had continuous audio packet and
AAC frame numbering.

Restart Bluetooth after installing a build that changes the native hook or
its tuning. Android can keep the earlier hook loaded in the Bluetooth process
after an in-place update. On the Pixel 10 Pro XL, Pixel183 initially failed
before sending the receiver target while the previous hook was loaded. After
the restart, the AirPods Pro 3 reconnected and Game Mode stayed active at the
15 ms target during AAC-ELD playback. The last observed delay report was
126 ms. This was a startup and playback check. The lower targets still need
long listening runs across pause/resume, calls and reconnects.

LibrePods keeps pending receiver restoration by AirPods pair. The restore
uses the original pair's verified route and accepts only a fresh timing report.
If the same stream keeps playing after a missed restore confirmation, LibrePods
retries once after restoring the local Bluetooth settings. After a restore
on a replacement route times out, LibrePods can retry once on that verified
stream without requiring a toggle.

## SDK37 Pixel validation stage

The entries in this section record specific builds, firmware and
measurements, including the early On/Off trial on AirPods Pro 3 firmware 9A348.

### November 5 packet-policy port

The native prepare/restore transaction now includes the dongle's packet-type
policy. It captures the selected Classic ACL's controller-confirmed normal mask
from Connection Packet Type Changed (`1D`), then ORs `2204` to exclude only the
3-Mbit EDR packet types. These permission bits have negative polarity. The saved
macOS transition `CC18 -> EE1C` is an example, not a universal normal baseline.
Other BR/EDR permissions, including 2-Mbit EDR, remain as captured.

The validated native InterfaceImpl command builder retains platform ownership of
its command and status callbacks. The observer copies bounded scalar events
before forwarding the borrowed native view exactly once. Command Status for
`040F` is admission only: the matching same-incarnation `1D` event must report
the exact requested mask before prepare can hold. Cleanup restores that ACL's
captured mask and waits for the matching event before restoring flush timeout.
No baseline means no packet-policy write. A timeout keeps the physical command
fence and restoration obligation; a late event can wake bounded cleanup. A
competing packet-policy command fails closed rather than confirming another
owner's operation. An unresolved conflict requires a Bluetooth restart.

Host tests cover controller errors, wrong masks, timeout/late completion,
same-handle reconnection, owner loss, lease expiry and exact restoration. The
packet callback guard admits both the retained Android 17 image and the Pixel's
current const-reference event callback, with mutation checks. This does not
by itself extend the older flush/host/encoder ABI guards. The subsequent Pixel98
update admits the current firmware's command-completion and main-thread wrapper,
media-state readers, codec lookup and virtual consumers. It selects the verified
80-byte configuration stride and 632-byte codec object together; the older
64-byte/552-byte layout remains supported. New trailing configuration bytes are
preserved without interpreting them. The current hardware-codec manager replaces
the older provider query, retaining software-only admission. No new acoustic
latency result is claimed for this port. Version2 native
snapshots include packet baseline, current mask and pending restoration; the app
continues to read version1 snapshots from previously installed backends.

Pixel98 was installed on the current Pixel 10 Pro XL firmware. After a
Bluetooth-only restart, all six native codec registries committed and published
the codec identity; the diagnostic query reported native Game Mode support with
no pending controller restoration. All 80 native sanitizer checks, 113 Android
ELD/Game Mode tests and 12 shipped-image contract suites passed across the old
and current Bluetooth images. Playback, negotiated ELD and a complete Game Mode
On/Off cycle still need verification on this firmware; backend activation alone
does not establish those results.

Pixel98's local private APK paired a baseline-preserving native library with
the app's fixed-96-slot policy. The app rejected the native hold and restored
it before sending the receiver target. Pixel99 corrects that packaging mismatch:
that preview built the app with `-PprivateGameKeepFlushBaseline=true` alongside
the native library built with `ELD_KEEP_GAME_FLUSH_BASELINE=ON`; its local
packager checked both values before replacing the library. The November 6
protocol merge made baseline preservation the default for Debug and Release
at the time. Pixel189 uses the tested 96-slot timeout on the supported stack.
The historical build field name remains for compatibility. Do not bypass
hold verification to mask an app/backend mismatch.

Normal APK builds now compile the full AAC-ELD/PCM32 backend from source in both
variants, with the native build optimized as Release. CI verifies the packaged
backend, source bundle and notices alongside the existing signing certificate;
Pixel installation uses that same APK without an older-library overlay. The
runtime opt-in, exact phone-image guards and Game Mode admission checks remain.

Pixel99 passed all 69 Game Mode Android tests and was installed. Pixel98's
failure capture independently confirmed active, non-failed 48kHz/256kbps ELD
encoding and a valid 150ms DelayReport; the refusal was after native preparation,
not codec negotiation. Pixel99 then reached app `active=true`, issue `NONE`,
with an owned native hold, error0, confirmed `CC18 -> EE1C` packet policy and
completed clock request1 (phase4, interval normalized to10). The corrected Off
restoration check remains pending; this is not an acoustic latency measurement.

### November 5 timing recovery and playback investigation

The listener subsequently reported short glitches and pitch fluctuations in both
Game Mode and normal playback. These remain unresolved. One current session
negotiated reporting but never received an initial DelayReport. Pixel102 permits
owned preparation only for that entirely unreported state; invalid received
reports, wrong owners, SCO and missing negotiated reporting still refuse entry.
The target write still needs the complete native hold, and activation or any
clock adjustment still requires a fresh post-write report. Missing post-write
timing times out and restores instead of claiming Game Mode is active.

On-device target checks also refused proofs 560–603 ms old despite matching
ownership. Pixel103 gives both explicit control broadcasts foreground delivery
priority. The 100 ms write fence and signature, UID, nonce and lease checks remain
unchanged. All 74 Game Mode tests passed, including three timing-recovery cases.
This control-path change is not yet a verified cure for audible glitches.

Before a Bluetooth-only restart, the inactive mode had no current timing report.
An explicit 150 ms receiver request obtained an 80 ms report, without a clock
adjustment. After restarting Bluetooth, a new normal session independently
reported 150 ms and no clock operation. Its first 26 s sample had no underruns,
discards or clock rebases and an 11.5 ms maximum callback gap. An earlier 26 s sample
also had no new underruns or discards; the prior92ms maximum was cumulative.
These windows do not establish an audible improvement or the source of the
reported instability. Controller history also contained A2DP Choppy reports;
those do not by themselves identify encoder, radio or receiver-buffer causality.
After roughly three minutes of normal playback following that restart, the
listener reported that it sounded good at that moment. The capture still had no
underruns, discards or rebases and a maximum callback gap of 11.764 ms. A controlled
Game Mode entry/exit comparison is separate from this normal-playback result;
the restart changed process and connection state as well as loading Pixel103.

The subsequent Pixel103 comparison passed: the listener reported smooth active
Game Mode and smooth normal playback after Off. Entry accepted clock request1
on its first attempt and completed the 92 ms slow-clock budget. Exit briefly
refused a late clock opportunity, accepted the next real-AU opportunity, and
completed request2's 72 ms fast-clock budget. Both returned to interval10.
Final native state was Complete/error0, no hold or pending restoration, original
packet mask `CC18` restored from `EE1C`, and original flush timeout0 restored.
The encoder's three underruns and two host discards predated entry and did not
increase during the captured On/Off comparison. This establishes one successful
cycle, not long-run stability or a uniquely isolated pre-restart glitch cause.

### Reading a continuous glitch on the Pixel

While the fault is audible, read the Apple AAC-ELD section of
`adb shell dumpsys bluetooth_manager` before pausing. The
`Feeding continuity (us)` line gives the largest gap between accepted music
AUs and its end time, the last incomplete PCM read and the current and longest
run of those reads. Times use the phone's boot clock. Init, feeding reset and
flush clear these readings. The first accepted music AU establishes the
baseline after the silence primer. A normal packet cadence later in playback
can therefore be compared with an earlier supply gap in the same session.

The Tahoe 25G241 sender handles a prolonged audio-pipe wait by advancing the
outer RTP sequence while the inner Apple AU sequence stays continuous. In a
three-AU capture, 14 logged waits accounted for 56 skipped RTP numbers and
zero skipped AU numbers. On the Pixel the Bluetooth stack writes the outer
sequence after the encoder returns the packet. LibrePods continues to use its
verified 48 kHz media timestamps.

The private Pixel build (`-PpixelRtpTrial=true`) can apply this correction at
the final AVDT media write on the tested SDK 37 Bluetooth module. The Pixel
sends one 10 ms AU per RTP packet. For an admitted music supply gap over 30 ms
and up to 500 ms, it skips one outer sequence number per complete 10 ms of the gap.
Natural correction now requires an observed ordinary incomplete PCM read,
no retained partial PCM or staged AU, no recovery/deferred catch-up debt, and
the first AU of an on-time callback (within the existing 2 ms tolerance).
A delayed callback with queued PCM is insufficient evidence of missing producer
audio. The final decision also rejects correction when current read/encode work
has consumed a normal 10 ms slot, even after an earlier shortage. The explicit
A/B/C induced-gap experiments bypass natural admission only for a completed
sample inside their controlled timing window.
The media timestamp and encoded AU stay intact. A full transmit queue resets
the gap measurement because buffered audio can still be leaving the phone.
Packet numbering keeps its accumulated offset across codec reconfiguration on
the same media channel. A new channel starts with its own sequence.

Set `log.tag.LibrePodsRtpTrial` to `on` or `off` to control recovery during
playback. The setting clears on reboot. The A/B tool uses a separate expiring
command, `log.tag.LibrePodsRtpArm`, for one packet on the current encoder.
In the Bluetooth dump, `enabled` shows the natural-gap setting and
`arm_policy` records the last completed sample: 0 is A (unadjusted),
1 is B (Tahoe skip count), and 2 is C (one fewer skip). The 9B47
receiver counts the ordinary next RTP number as one interval in addition
to the skips. Replaying a single-AU 90 ms source gap advanced the receiver
by 10 ms with A, 100 ms with B, and 90 ms with C, in both timestamp modes.
The same relationship held at 40, 80, 150 and 500 ms, including AU
rollover. C is a one-shot comparison. Natural recovery keeps the Tahoe
policy pending listening results. Compare B and C only when both trials
measured the same source-gap packet count.

On the Pixel172 receiver-advance build, B and C ran on the same 256 kbps
AAC-ELD encoder and media channel with a constant 157 ms DelayReport.
The host HCI gaps were 81.337 ms and 81.134 ms. B skipped eight outer
numbers. C skipped seven. The change in HCI phase relative to the 10 ms
RTP sequence grid was −9.947 ms for B and +0.153 ms for C, using the
median over 50 consecutive records on each side. Each trial had 100
consecutive packets in the following second, with no new encoder
underruns or host discards. The listener reported clean recovery in both.
This confirms the host-side difference and one clean comparison. It
does not establish an audible advantage or verify a low Game Mode target.

With Game Mode active at the configured 30 ms target, the same stream and
140 ms DelayReport were held across three clean recoveries. C, B and the C
repeat had HCI gaps of 90.057, 89.619 and 80.877 ms, and skipped eight,
eight and seven RTP numbers respectively. All had 99 consecutive packets
in the next second and zero new encoder underruns or host discards.
The first two fell on opposite sides of the 90 ms source cutoff and sent
the same number of skips. The repeat differed from B by 8.742 ms on the
wire, close to the effect of one packet. The listener reported clean
recovery for all three. This does not isolate a listening difference.

The revised one-shot test aims at a fixed 90 ms source gap by releasing
the hold from 85 ms onward. Within 3 ms of 90 ms, B requests nine skips
and C requests eight, independent of which side of 90 ms the measured
gap landed on. A completed sample outside that window expires the arm and uses
the persistent natural policy, including all its admission checks; when that
policy is off, it requests no correction. The checker also rejects source or
HCI gaps outside that window. It requires both source gaps and both HCI gaps to agree
within 2 ms before accepting the listening comparison. Natural stalls
use the measured Tahoe rule only after the natural-event guard admits them.
The dump's `natural_candidates`, `natural_suppressed` and `natural_rejection`
show how that guard treated observed gaps. Ordinary release builds still omit
the RTP trial entirely.

The same firmware masks off bit 11 of the AU word for receiver timing.
Two Tahoe recordings contain 80,258 valid encoded units, including
38,831 with that bit set. Both recordings use the full 12-bit sender
counter, matching LibrePods. Replay recognized both `B7FF → B800` and
`BFFF → B000` as consecutive AUs once their low bits were decoded.

The [capture checker](tools/pixel-rtp-trial/assess_rtp.py) checks the sequence
at the gap and the following second of outgoing packets separately. From a
sample directory with the original snapshots and packet trace, run
`python path/to/assess_rtp.py check before.json after.json wire.tsv`.
Offline checks use only Python. Live capture also requires `adb` on the
host's PATH and access to the Pixel's Bluetooth snoop log through root.
This measures what the phone sent. Listening is still needed to tell whether
the AirPods played it cleanly.

In the December 2 listening test the music cut out after a 91.2 ms gap with
ordinary numbering. The first corrected sample followed while the listener
was still recovering from that interruption. After pause/resume, a repeat
with a 90.3 ms gap and eight skipped numbers sounded normal or recovered
immediately. The repeat used a new encoder session. The three captures showed
100, 100 and 99 consecutive outgoing packets in the following second.
Recurring glitches in ordinary playback still need a longer listening run.

### Existing native boundary

The private Pixel implementation resolves named functions and validates their
instruction roles and complete loaded bodies before installing an independent
Game Mode hook transaction. Unsupported Game Mode contexts leave the working
AAC-ELD route available. The actual BTA handle, AVDT handle, local media CID,
peer address and ACL handle are distinct and cross-checked on Bluetooth's native
main thread. A Java connection event or cached HAL delay cannot establish them.

The app communicates with the Bluetooth process through explicit, signed-app
broadcasts with shared sender identity, UID/package checks, process/client
nonces, increasing request IDs and an app-owned Binder lease. It accepts only
verified Google or AOSP Bluetooth packages with UID1002. No Bluetooth audio is
acquired through this control channel.

The first hardware prerequisite is deliberately separate from receiver tuning:
read the selected connection's Automatic Flush Timeout (`0C27`), briefly write
96 slots (`0C28`), read 96 back, write the exact captured original, then read that
original back. The original can be zero. A successful write acknowledgement
alone does not prove restoration. Commands bind to the native peer, media and
encoder generations and ACL; cleanup may outlive an encoder reset only while
the original peer, media incarnation, ACL and local CID still match.

The debug-only, non-exported `NativeGameProbeReceiver` exposes query, read and
that bounded round trip for the lab. It never sends the receiver's `0B` target,
starts a finite clock adjustment or changes codec/bitrate/packet grouping.
Native operation deadlines and restoration run independently of app polling.
Late native callback contexts remain owned until reclaimed, rather than being
freed on a Java timeout. A lost acknowledgement is treated as uncertainty.

The separate finite clock API uses accepted media frames and CLOCK_BOOTTIME,
retains the 100 ms primer and existing bounded catch-up behavior, and normalizes
on stop, owner change, queue pressure, cancellation or expiry. Its completion
is quantized to whole 480-sample access units. Neither source-clock accounting
nor a DelayReport measures acoustic latency.

### October 26 clock and control recovery fixes

A Pixel 10 follow-up caught a cancelled slow-clock adjustment after a 23,402 us
media gap, with the host queue empty. Ordinary playback already tolerates such
timer gaps through its four-AU catch-up budget. The old two-period clock guard
cancelled sooner. The repaired clock uses that same bounded catch-up capacity
(40 ms normally, 44 ms at interval 11), without enlarging queues or changing the
codec, primer or target. Completion is checked only after the whole callback's
accepted-AU ledger and a settled next media deadline. A first catch-up AU cannot
claim drift that later AUs undo. Remaining debt after a full burst cancels;
underflow, discard, reset, queue pressure, ownership and expiry still normalize
the clock. Thirteen sanitizer test targets and three regression mutations pass.
The later private manual acceptance below covers this repair on one Pixel 10;
the host checks do not establish acoustic latency.

The app's AACP validation callback runs both before and after a control write.
It previously moved the freshness boundary again during post-write publication,
which could reject a fast report that had already arrived. The timestamp now
comes from the exact owned-socket `beforeWrite` boundary, once. A separate
attempt receipt distinguishes a rejected, never-written target from a possibly
partial write. Only the former can avoid a new remote-restoration obligation;
an uncertain write still needs owned restoration and fresh readback. An explicit
preference change can retry pending same-owner cleanup once, without a polling
retry loop. Seventy-five focused transport, engine, policy and UI checks pass,
including a reply received during write before publication and a publication
failure after bytes were written. This does not turn a write ACK into proof of
the AirPods' target or acoustic latency.

Forced cleanup now retains its existing bounded report window after native
restoration finishes; a later valid Off report is still consumed. Previously,
the first native-restored tick moved straight to the unresolved state and
ignored that reply. Reports outside the original two-second freshness window,
known unsent writes and replaced control owners remain unconfirmed. A failed
Prepare that lost its owner before the first HCI read has a separate terminal
no-mutation proof. Only the exact request with no remote debt can be retired
that way; this is not called verified restoration and does not invent a baseline.

The UI distinguishes unsupported, waiting, failed-start and pending-restoration
states. A restored native controller with an unconfirmed remote target is not
reported as an active Game Mode or as fully confirmed Off.
The normal future restore obligation during startup/active playback is not an
error; tests cover the actual active/issue-NONE/pending-obligation state.

The private Pixel 10 follow-up (Pro 3, firmware 9A348) completed On and Off with
the captured controller baseline of 0 retained. Same-process receipts showed
fresh receiver reports, completed finite clocks and exact native restoration;
the listener reported good sound. About five minutes of subsequent host
observations stayed on one encoder generation without additional PCM underflows
or host discards. That is limited live evidence for this debug comparison, not
a default change or an acoustic-latency measurement. Background admission,
interrupted transitions and other supported devices remain separate checks.

The final October 26 manual check used private APK SHA-256
`3177cfb4908fa26b5786bfadafc5600fa6858bcd5d5ccf003676a5e19baa2264` and native library
`379898fd7941fbe484babf9dabbd2e46f5fe8ee937ea0547e867c1482f8c73d9`.
The user repeated On for five seconds, then Off for five seconds, and reported:
“Works now—switch and audio are correct.” Same-process observations remained on
media generation 1 and encoder generation 70. Final Off request 31 had no held
lease or pending restoration, controller baseline/current both 0 with verified
restoration, and a completed clock at normal interval 10 after a 77 ms drift
budget. The cumulative underflow/discard counters stayed at 127/116 throughout
the observed check; these are unchanged totals, not a claim of zero earlier
faults. Local evidence is `outputs/codec-quality-followup-20261026/game-accepted-private.json`.

This APK used `privateGameKeepFlushBaseline=true`, retaining the captured 0-slot
controller baseline. At that checkpoint the normal source default was 96 slots;
the private result did not validate that default. The later November 6 builds
preserved the captured baseline. Five-second user actions
are not measured transition times, and neither the drift budget nor the final
receipt measures acoustic latency.

Clock request acceptance is separate from actual encoder admission. A queued
request can be refused while the source is late or its queue is full. The
private implementation records a bounded, metadata-only admission reason and
retains every timing and ownership check. For transient media-age, deadline-debt
or queue-pressure refusals, it waits until a real accepted non-primer audio
callback and retries on Bluetooth's main thread within the original one-second
deadline. Polling alone cannot trigger a retry. At most one retry is queued;
cancellation, ownership changes and expiry invalidate it. A settled refusal
releases the saved controller baseline promptly and keeps the transition
unconfirmed rather than treating a zero clock serial as success.

Before treating the private switch as release support, extend the controlled
proof below to cancellation, calls and normal playback recovery. The Pixel 10
Pro XL's Bluetooth native library and framework match the tested Pixel 7 Pro
byte for byte in the October 25 preflight. Its later private ELD listening check
also passed. The saved Pixel 10 capture contains the same accepted ELD/Delay
Reporting negotiation and two accepted Starts separated by a Suspend. Its
subsequent typed-native controller round trip passed after that capture ended,
so that first capture does not prove controller operations. A later Pixel 10
capture contains the coordinated trial below. Pixel 7's full On/Off transition
and broader lifecycle checks remain pending.

### Pixel 7 Pro live controller round trip

The October 25/26 private SDK37 trial completed the selected connection's exact
Automatic Flush Timeout sequence: baseline **0 → 96 → 0**. The final zero was
read from the controller after restoration, not inferred from the write ACK.
All commands and completions named the same ACL handle `000B`, and every
Command Complete status was zero.

| Operation | Request frame | Completion frame | Verified result |
| --- | --- | --- | --- |
| Read original, `0C27` | 2557 | 2558 | 0 slots |
| Write trial value, `0C28` | 2560 | 2563 | 96 slots acknowledged |
| Read trial value, `0C27` | 2568 | 2569 | 96 slots |
| Restore original, `0C28` | 2573 | 2576 | 0 slots acknowledged |
| Verify original, `0C27` | 2577 | 2580 | 0 slots |

The same capture accepted the known 48 kHz/256 kbps Apple AAC-ELD configuration
at frames 388/390. SetConfig explicitly included Delay Reporting, category `08`
with zero payload bytes, alongside Media Transport and Media Codec. A fresh
peer DelayReport at frame 391 reported 1500 tenths of a millisecond (150 ms),
acknowledged at frame 392. Open completed at 393/395 and Start at 1046/1070.
The local media CID was `0043`, linked to peer CID `7B06` at 396/399. These are
capture identifiers, not a native BTA/AVDT handle assignment.

The five controller operations occupied 58.912 ms on wire, from the first Read
to the final readback; the app-side operation took about 237 ms. This establishes
controller acceptance and exact restoration on one active ELD route. There was
no AACP `09`/control `0B` write, receiver-target change, coordinated finite-clock
trial, Suspend or reconfiguration in that interval. It does not establish a
complete Game Mode transition, acoustic latency, or restoration during SCO,
disconnect, ownership replacement or a lost completion.

The local capture `game-roundtrip-private.btsnoop`, SHA-256
`f6747408c5be26b4824e3dd6b2a467a1f58a46053fad7f818e9eae3b7e3c02a0`,
contains 4052 complete records over 50.155982 seconds, with no reported drops,
truncated records or L2CAP reassembly errors. One 475 µs timestamp inversion at
2265/2266 is outside the controller sequence. The preceding bounded capture,
`game-initial-private.btsnoop` (SHA-256
`f83b8152017457e82f5ed954880ecac1dc1c10951d73fb3c9204cb3e2adcee9c`),
contains accepted ELD/Delay Reporting/Open but no Start, controller flush command
or receiver-target write. Capture absence claims cover only those saved intervals.

After capture cleanup and the Bluetooth restart, tracing was off and the user
confirmed clean playback and working stem controls. The complete native Game
Mode cycle was not tested by that controller-only trial.

### Pixel 10 coordinated On/Off trial

Pixel 10 Pro XL, Android 17 `CP3A.261005.005`, completed one controlled On/Off
cycle with Pro 3 model `A3064`, firmware `9A348`, using private APK SHA-256
`05f8215b4bd1b8c05b7541cf1fe4ff9785b03b21984371ff23efab3f60dc6c8c`.
The user reported continuous, clean music through both changes.

The local `game-clock-admission-private.btsnoop`, SHA-256
`d9d05c279005d285b1bafad5fdec0fcca34d8a9d06aae6ba5f26d4d41ff7d25c`,
accepted the existing 48 kHz/256 kbps ELD configuration at389/391 with negotiated
Delay Reporting `08/len0`. The initial report392/393 was1500 tenths ms.

| Operation | Request frame | Completion/report frames | Verified result |
| --- | --- | --- | --- |
| Read original flush | 12576 | 12579 | 0 slots, controller status00 |
| Apply/verify Game flush | 12583 / 12590 | 12585 / 12591 | 96 slots acknowledged and read back |
| Receiver target60 ms | 12622 | Delay12633 / ACK12634 | Fresh report1550 tenths ms |
| Receiver target150 ms | 15221 | Delay15237 / ACK15238 | Fresh report560 tenths ms |
| Restore/verify original flush | 15497 / 15501 | 15498 / 15505 | 0 slots acknowledged and read back |

Independent native receipts tie request1 to actual clock1, 11 ms cadence and an
85 ms drift budget, then Completed4 at normal10 ms. Request2 ties to clock2,
9 ms cadence and94 ms drift, then Completed4 at10 ms. Both admitted on their
first attempts; this hardware trial does not exercise the transient retry or
establish the original preview refusal's cause. Fresh reports need not equal
the requested receiver targets, and neither reports nor source-clock completion
measure acoustic latency.

The file contains19,526 complete records over112.771062 seconds, with no
reported drops, truncation or L2CAP reassembly errors. Two timestamp inversions
of1 and134 µs are outside the command/report exchanges. Its8689 single-AU RTP
packets have continuous sequence numbers and480-sample timestamp steps except
one2400-sample step across the initial pause. No independent AAC decode is
claimed. Codec, bitrate, grouping, volume and hearing profiles were unchanged.

The captured build restored the measured controller baseline and normal clock
but incorrectly reported StaleOwner during graceful cleanup. A deterministic
regression reproduced a held-state check racing explicit Restore. The fix
rechecks that the hold is still live under the same mutex before applying that
optimistic abort; actual HCI ownership checks are unchanged. It passed42 native
HCI/runtime checks and13 encoder checks with sanitizers.

The follow-up private APK SHA-256
`de3ac2de7425b0c3df5ac1348c372cf1fd8a12afb66298b7da0ceaf4a02571b0`
was installed and ordinary audio was confirmed. The user stopped before its
final On/Off test, so that earlier build did not complete a final live cycle.
The later baseline-preserving build's manual acceptance is recorded above.
Capture cleanup completed and tracing was off; raw evidence remains local.

### Delay Reporting negotiation race

One later Pixel 10 reconnect negotiated ELD without Delay Reporting. This was
visible on wire before Game Mode admission: `game-zero-delay-private.btsnoop`
(SHA-256 `7df83356bb65b56b0af1cbe7aaf01d387dd60e21b8a2ec88349bf6870e014520`)
used legacy GetCapabilities at frame 363 and SetConfig373 contained only
Media Transport `01` and Media Codec `07`. Reporting `08` was absent, so zero
delay/report serial in the native snapshot correctly meant no negotiated report.
Game Mode must remain unavailable in that session rather than inventing a delay.

The successful `first-eld-private.btsnoop` received the peer's AudioSink SDP1.3
response at983 before Discover1000/GetAllCapabilities1003. In the failed session,
the host's service-discovery sequence509–552 arrived after SetConfig373 and still
reported the peer's AVDTP1.3 support. Earlier SDP323–348 ran in the opposite
direction, from AirPods to phone, and did not supply Android with the peer's
sink version. GetAllCapabilities is signal `0C`; legacy GetCapabilities is `02`.

The retained native stack explains this choice. `bta_av_next_getcap` passes
`all_capabilities = avdtp_version > 0x0102` to `AVDT_GetCapReq`, which selects
`0C` or `02`. `tBTA_AV_SCB::OnConnected` loads the selected peer's two-byte
`AvdtpVersion` cache entry. The A2DP SDP callback updates that version from the
real service and persists a nonzero result; its failure path clears the current
SCB version. Thus capability discovery can run before usable peer-version
evidence arrives. This does not establish whether the failed run had a missing
cache entry or a later clear. A selected-key read after the third, valid
reconnect returned `03 01` (little-endian `0103`); that later cache value is not
a snapshot of the failed negotiation.

No cache or native negotiation patch has been applied for this race. A repair
must use actual per-peer SDP/version evidence and correct discovery ordering;
globally forcing GetAllCapabilities or setting the reporting flag would bypass
that contract. The complete failed capture has 10,998 records over72.576864s,
with no reported drops, truncation or L2CAP reassembly errors. Only its saved
interval is covered by the absence of Delay Reporting.

The complete retained Note8 symbol inventory has no simple
`L2CA_SetFlushTimeout`/`BTM_SetFlushTimeout` entry point. `L2CA_FlushChannel`
discards queued packets, and `L2CA_SetChnlFlushability` controls packet-boundary
flushability; neither sets the controller's automatic flush timeout. The GD ACL
connection exposes asynchronous automatic-flush read/write methods, but safely
owning that connection, dispatching on its handler and verifying completion is
still a prerequisite. The prototype reports `ControllerFlushUnavailable` rather
than treating one of the queue operations as a successful Game Mode transition.

## Existing paths and evidence

| Path | Established behavior | Limit |
| --- | --- | --- |
| LibrePods dongle | The live switch sends feature operation `7`, body `04 01` or `04 00`, then reads audio status with `09`. Byte 12 is the requested preference; byte 13 is the policy phase; flag `08` in byte 15 reports eligibility. Firmware permits Off even after eligibility is lost. | A requested preference is not an active-policy report. Phase 2 is sent/unconfirmed; phase 3 requires a fresh AVDTP delay report, not an acoustic measurement. |
| Dongle firmware | Recognized Pro 3, firmware major at least 8, negotiated AAC-ELD and endpoint Delay Reporting are required. It waits 500 ms after active playback, requests 60 ms and restores its explicit 150 ms policy on disable/pause/source or microphone changes. | These are the dongle's eligibility and restoration rules; they do not establish Android host support. |
| Captured macOS transition | The October 14 transition sent 60 ms, then 150 ms; immediate delay reports were 28 ms and 90 ms. Controller flush values were 96 and 320 slots, or 60 and 200 ms. Finite clock adjustments completed, with clean playback reported by the listener. | The run used patched Mac host checks. It proves one coordinated transition, not a universal original target, a 500 ms Mac rule or measured speaker latency. Idle/suspended restoration was not established by that capture. |
| Current NTPods policy | A 500 ms Start gate, explicit 60/150 ms targets, fresh-report wait, finite clock adjustment and media flush coordination. Its supported Pro 3 AAC path is independent of AAC-ELD. | Windows reopens its media channel to change flush settings because its driver cannot update them in place. Do not assume that mechanism or its fallback is available on Android. |

The wire command is a four-byte little-endian millisecond value, not a boolean:

```text
60 ms:  04 00 04 00 09 00 0B 3C 00 00 00
150 ms: 04 00 04 00 09 00 0B 96 00 00 00
```

The original receiver target is not generally readable. AVDTP DelayReport is a
different value and must not become the restoration target. Here 150 ms is an
explicit Windows/dongle restoration policy, not a discovered Android default.
There is no evidence that switching Game Mode must select ELD, change bitrate,
change RTP timestamps or change packet grouping. Those belong to the audio route.

The USB switch permits Off when its current requested preference is On, including
after the eligibility flag clears. Enabling still requires that flag. The UI
binds the edit to its displayed editor revision and replaces the audio controls
when controller, selected peer or control session changes; existing link,
microphone and controller transaction guards still apply. The controller checks
the current reported eligibility when admitting On and immediately before its
RPC commit, so a queued enable cannot outlive loss of the support flag. Off does
not acquire that eligibility requirement. This recovery change
does not establish new firmware behavior or native Android Game Mode support.

## Smallest required native boundary

Expose the native UI only when the hook reports a usable boundary for
the actual route; keep unsupported routes unavailable. Java connection state, an Apple identity flag,
encoder availability and successful AACP transmission do not provide it.

| Hook observation/action | Required ownership and completion |
| --- | --- |
| Current route snapshot | Selected peer identity, ACL/media generation, codec, stream state, accepted Start time from a monotonic clock, Delay Reporting negotiation, current SCO/microphone demand and exclusive route ownership. |
| Delay observation | A valid AVDTP DelayReport for that media session, with its own reception serial and value in tenths of a millisecond. Preserve distinct receptions of identical numbers. |
| Flush preparation/restoration | Actual controller/media-path success for 96 slots and restoration to the original captured value, with the same owner checked before and after. The Pixel 7 Pro active-route round trip above passed; suspended/SCO and failure-path restoration still need live validation. |
| Receiver target write | Current AACP socket plus the matching audio owner/generation, 60 or 150 as LE32. Mark the restore obligation before a write that may reach the peer. A lost send result is not proof that nothing changed. |
| Finite clock adjustment | A versioned source-clock operation with a drift budget, a normal-clock cancellation path and a completion report tied to the same owner/clock generation. Expiry or interruption is failure, never successful drift. |
| Stop/SCO/disconnect | Cancel unsent application, restore the local normal clock, and retire stale callbacks. Remote restoration can only use an explicitly owned connection to the original peer; never send old cleanup to a replacement peer/session. Call audio must not wait for the full Game Mode transition deadline. |

`AACPManager.captureAudioSocket()`, `ownsAudioSocket()` and the guarded
`sendControlCommand()` can supply control-channel ownership. They cannot supply
the missing media observations, flush or clock actions. Those must come from the
real native A2DP route, including any offload path actually selected by Android.
Build-pinned Note8 Start/stop/timer functions have been identified, but static
function addresses are not a usable runtime adapter. Restoration while media is
suspended, especially during SCO, still needs Android-specific validation.
The source's `set_tx_flush` queue-discard function is not the controller's
Automatic Flush Timeout operation. Updating cached HAL delay metadata likewise
does not establish a fresh on-wire DelayReport.

Peer and host eligibility remain separate. NTPods reads canonical SDP attribute
`A001`, bit 20, for its ELD policy; explicit false disables it. Its tested Pro 3
AAC fallback must not be silently copied into native Android. An eventual Android
AAC policy needs its own verified host adapter and route evidence. The native
private Mac capability query `31` is also **not** LibrePods' AACP capability enum
`HEARING_AID_V2(31)`.

## Pixel receiver target trials

AirPods settings → Audio → Game Mode shows a per-device receiver target from
15 to 60 ms. A slider release saves the target. During playback with Game Mode
active, changing the setting restores the old transition before sending the
latest selection. The build flag `-PpixelGameReceiverTargetMs` changes the
initial value for Pixel trials. The standard initial value is 60 ms.
Lower targets use the same owned prepare, fresh report, clock correction and
150 ms restoration sequence.
The final write rechecks the delay report against the selected target. After a
completed native restore on the same route, a low report older than two seconds
can describe the buffer before the restore. Activation still requires a fresh
report after the new write.

On the Pixel 10 Pro with AirPods Pro 3 running 9B47, 45 and 35 ms sounded
clean during the first comparisons. The 25 and 15 ms targets each sounded
clean on the first pass and glitched on a repeat. The 35 ms target passed
the repeat listening check. The 15 ms trace before switching it off contained
766 consecutive media packets sent by the host, with a
median spacing of 10.046 ms and a maximum of 13.031 ms. Sender underrun and
discard counts stayed steady. Controller completion callbacks had gaps up to
39.630 ms at 15 ms and 46.282 ms at 25 ms. Those callbacks cannot establish
arrival times at the earbuds.

The Pixel held 48 kHz, 256 kbps and one AAC-ELD frame per packet at every
target. Both Classic AAC-ELD receiver profiles use 480 samples per frame, or
10 ms at 48 kHz. Replaying the 9B47 receiver code with an 8.5 ms minimum
lead showed that each 10 ms increase in target covered one more frame of
elapsed time before the receiver moved the playout anchor forward.
The DSP can conceal two consecutive missing AAC-ELD frames with its default
budget and then requests zero-fill. The trial does not measure acoustic delay
or identify the exact stage that missed the playout deadline.

In the 9B47 startup path, sample-tick and unclassified streams reserve
4.500 ms before checking the required 8.500 ms lead. Classified
millisecond streams use packet age in place of that fixed amount.
With other anchor offsets set to zero, the last elapsed time before
the first 10 ms advance is 2.000, 12.000, and 17.000 ms for sample-tick
targets of 15, 25, and 30 ms. The same millisecond fixtures with zero
packet age allow 6.500, 16.500, and 21.500 ms. A normal consecutive
millisecond pair can establish its mode before the first anchor.
A gapped pair can reach startup still unclassified. This distinguishes
the captured Pixel sample ticks and Tahoe millisecond timestamps at
startup without establishing what happened in a live hitch.
The AVDTP DelayReport also depends on the prior packet's AU count and
the age of the receiver's timing record.

The private 25 ms comparison used `-PpixelGameRobustPackets=true`. It
excluded the 3 Mbit/s EDR packet types while preserving other permissions
on the selected link. The test kept AAC-ELD bitrate, frame size and the
controller flush timeout fixed. Pixel189 applies that packet policy by
default during Game Mode on the supported controller.

The Pixel accepted a change to packet mask `EE1C` and entered 25 ms Game Mode
with 48 kHz, 256 kbps AAC-ELD. The listener reported clean playback and
confirmed the Pause after approximately 95 seconds was deliberate. Game Mode
reactivated when playback resumed. The link was re-established to load the
test build, so this check cannot isolate packet permissions from reconnect
effects.

On the same link and track, 15 ms still glitched with mask `EE1C`. The sender's
underrun and discard counts stayed flat. The retained HCI window contained
687 consecutively numbered packets, with a 63.031 ms maximum observed gap
between host writes and an 81.740 ms gap between controller credit callbacks.
Neither establishes delivery or playout timing inside the AirPods. The
listener confirmed playback was clean again after returning to 25 ms.

The slider was verified on the same connection at 25 → 35 → 25 ms while
Game Mode stayed selected. Each change completed restoration and received a
fresh timing report for the new write. A saved 35 ms selection survived app
replacement. Selecting 25 ms while off caused no new receiver report, and
turning Game Mode on then applied the saved selection.

The private `-PpixelGameMacFlush=true` comparison enabled the same 60 ms
controller flush timeout used by the recorded Mac Game Mode transition.
The app and native backend use the same build selection and verify the
written timeout before enabling Game Mode. On exit they restore the actual
baseline. A Pixel snapshot counted 1,338 automatically flushable media
starts and two other starts marked non-automatically flushable on the media
link. This sample only covers the channels it observed. A separate capture
confirmed that the baseline build read, wrote and read back 0 slots on that
link. The timeout caps controller packet lifetime and is independent of the
chosen earbud target.
The Pixel accepted the test build at a 25 ms target after a Bluetooth
restart. Its controller reported 0 slots before the write and verified
96 slots afterward. Playback resumed using 48 kHz, 256 kbps AAC-ELD.
With that timeout, the listener still heard subtle glitches at 25 ms and
found 15 ms unlistenable. The 60 ms controller timeout was retained for
further Pixel tests. The listener had selected a 30 ms receiver target by
the next check. That setting was active, and its listening result is open.

The private RTP trial reports `RTP send timing` for validated, steady
single-AU writes at the AVDT-to-L2CAP boundary. The last gap of at least
15 ms has a boot-clock timestamp and the outgoing RTP sequence and
timestamp, so it can be matched against the HCI capture. The line also
counts send calls that took at least 5 ms to return. Statistics reset for a
new media or encoder generation. Priming, clock adjustment and rejected
writes break the gap measurement across those intervals. Compare the
result with the existing `Feeding continuity` timing to see where a gap
first becomes visible. L2CAP acceptance and HCI completion are both on the
phone side of the link.

On the existing 30 ms build, a passive seven-second HCI sample contained
701 consecutive media packets with 12.612 ms maximum spacing. Controller
credit callbacks on that link had gaps up to 42.442 ms during the same
sample. The new send timing was unavailable on that installed build. This
sample is a baseline for comparing the diagnostics and had no coincident
listening report.

After loading the timing build at 30 ms, the same media generation
recorded five additional submission gaps of at least 15 ms in about
690 ms. One reached 90.362 ms. Encoder enqueue spacing stayed at or below
20.882 ms across that feeding session. Underrun and discard counts stayed
flat during the burst. That places the long interval between accepted
encoder output and the AVDT-to-L2CAP submission point. The HCI ring no
longer held those packets when copied. A later 62-second scheduler and
HCI sample had zero new submission gaps of at least 15 ms but included
three HCI intervals above that threshold, up to 19.109 ms, with continuous
RTP sequence numbers. No listening timestamp was available for either sample.

The follow-up timing build measures time spent preparing each accepted
AVDT write separately from the original write call. It records preparation
time and the packet identity for the longest submission gap as well as the
most recent gap. This can distinguish a delay inside the hook from time
spent waiting for Android to call it.

Three SDK 37 test restarts ended when the vendor `bcmbtlinux` HAL received
SIGKILL and Android aborted the Bluetooth process on HAL death. The native
crashes followed the shell's Bluetooth-disable request by 67.014 s with
WritePreparation, 66.963 s with the restored SendTiming build, and
66.887 s with the matched WritePreparation build. The third restart kept
the original HAL process until the delayed crash. Android replaced it and
the AirPods reconnected on AAC-ELD. In that run, Android's Thread daemon
exited with status 4 about 65 seconds before the HAL died. The installed
`ot-daemon` maps status 4 to `RadioSpinelReset` and uses it when the
Thread radio resets unexpectedly. The Thread HAL is configured to reach
that radio through the Bluetooth vendor service's dispatcher socket.
The Thread networking services also restarted with the HAL. The vendor
configuration enables Accelerated BT On, the Thread dispatcher and
HAL recovery by restart. Its shutdown handler has an accelerated reset
path and reports reset failures to the vendor diagnostics. The retained
log shows the HAL deaths. It does not identify which vendor branch
triggered the three crashes. The installed HAL has several direct
self-SIGKILL paths, including client death, initialization failure and
diagnostic recovery. The SIGKILL alone cannot distinguish them. Keep
this failure separate from in-stream RTP gaps when interpreting a
capture after an app update.

One controlled restart with the matched APK held `ot-daemon` stopped
using Android's temporary Thread test override. Bluetooth remained on the
same vendor HAL PID for 92.109 seconds after disable. AAC-ELD playback
resumed and crossed the previous 67-second crash window. The crash count
stayed at three, and the signal trace recorded no SIGKILL for that HAL.
After clearing the override, the daemon returned to running with the Thread
radio still disabled. Playback and the same HAL survived more than three
minutes after restoration.

The fixed-gap APK restart reproduced the HAL SIGKILL while `ot-daemon`
remained stopped. The Android Bluetooth process aborted 64.879 seconds
after the disable request. Android recorded the crash at 65.743 seconds
and reconnected A2DP about 6.7 seconds after the abort. No controlled
RTP trial had fired. Temporarily stopping the Thread daemon therefore
does not reliably prevent the crash. The source of the SIGKILL is still
unconfirmed. The Thread test override was cleared and the radio remained
disabled.

One controlled restart set
`persist.bluetooth.disable.accelerate.bt.on` to `true` for the restart
and watch window, then restored the original `false`.
Thread's daemon kept running, the HAL PID stayed unchanged, and the
crash count stayed at four for 107.531 seconds. The AirPods reconnected
and streamed AAC-ELD without a new encoder underrun or host discard.
The listener confirmed that the same track sounded normal after restart.
The targeted signal trace recorded no kill of the HAL and no observed
events at the traced ACL/SCO timeout, dump, or kill entries. The trace
hooks and the temporary override were removed. The resumed connection
reported 150 ms with Game Mode off and no pending restore.

The Pixel's enabled modern HAL reads `accelerated_bt_on_enabled` from
`/vendor/etc/bluetooth/hal_config.json`. Its references to the property
above write firmware-preparation status. The legacy HAL reads the
property to choose a reset path. The successful restart therefore
does not establish which modern reset path ran. In the modern router,
the warm path submits the firmware-configured Reset command and
preserves the transport. Full cleanup closes the transport, destroys
the vendor Thread handler, and clears queued HCI commands. The
SIGKILL branch on failing runs remains unconfirmed. The Game Mode
state also differed from the preceding failed restart.

The fixed-gap failure replaced the HAL by 63.907 seconds while the
same Android Bluetooth process was still alive. The app crash count
then rose. The modern HAL has 60-second ACL and SCO setup monitors
that can request a coredump on expiry. Its coredump generator can kill
the HAL after a completed dump or a separate six-second timeout.
The timing alone cannot identify either monitor as the cause. A
monitor armed after disable plus the full six-second timeout would
already be too late for that run.

The reconnected stream reported 30 ms once. LibrePods recorded a failed
Game Mode request with a pending receiver restore. The listener reported
severe distortion after reconnection. During one capture of this state,
the encoder's maximum gap was 13.246 ms and the matching AVDT maximum was
13.391 ms. There were no L2CAP refusals or congestion events on the new
media channel. A later distorted sample captured one 24.932 ms gap at
the encoder and a matching 24.851 ms gap at AVDT. Their end times differed
by 70 µs. A short PCM read preceded the new AU by 5.85 ms. The listener
continued to hear distortion after AAC-ELD returned to regular spacing.
Both Pause/Start and a case reconnect still sounded glitchy. Android
also logged an accepted AVDTP Suspend and Start around one microphone
session, with handset microphone teardown and no SCO occupancy at Start.
The listener also reproduced it without using the microphone.

With Game Mode switched off, one explicit 150 ms restore on the running
stream elicited a new 39 ms DelayReport. The previous report was 30 ms
and over 11 minutes old. The encoder stayed on generation 14 and no
controlled RTP trial fired. The listener reported clean playback after
the write, with the same track and media stream. The app retained its
pending restore because the debug command ran outside the Game Mode
coordinator. This comparison supports the stranded receiver setting as
the cause of this persistent episode.

The known-good Tahoe Game Mode capture requested 60 ms and reported 28 ms.
It sent two 10 ms AUs per media packet and used a 60 ms controller flush
timeout. A prior Pixel comparison also sounded clean at a 60 ms request
with one AU per packet. Pairing outbound ACLs with same-handle completion
credits in order gives a controller queue-release proxy. The saved
clean Tahoe Game Mode window matched 1,003 media packets with a 7.323 ms
median and 11.949 ms p95. The saved clean Pixel 60 ms window matched
1,167 media packets with an 18.991 ms median, 31.363 ms p95 and 52.960 ms
maximum. Both accounted for every outgoing ACL on the selected handle,
including non-media traffic, with zero unmatched completion credits.
The captures use earlier firmware. These measurements show how much
less timing margin a 30 ms target can leave on the Pixel. They do not
measure RF delivery or inside-earbud playout.

On the current 9B47 stream after the manual restore, a single steady HCI
window held 762 contiguous RTP packets with a 12.736 ms maximum host
gap. The same completion proxy matched 760 media packets, with a
19.258 ms median, 29.763 ms p95, and 43.582 ms maximum. The capture
starts with two unmatched opening credits and ends with two outstanding
ACLs. This is a steady-packet sample after the write, independent of
the listener's confirmation.

The app now keeps a pending receiver restore when the Bluetooth server
or media route changes. It requests 150 ms only with a fresh proof of
the current stream and control socket for the same AirPods. Local hold
and clock commands remain bound to the original Bluetooth server. The
native SCO callback also preserves accepted A2DP Start state unless
AVDTP actually stops the stream. SCO demand and active links continue
to block Game Mode while present. Host tests cover both fixes. Live
recovery with the new implementation remains unverified.

The first WritePreparation APK also used a 60 ms fallback for devices
without a saved preference. The Pixel kept its saved 30 ms target. The
matched comparison APK restores the SendTiming fallback of 25 ms.
APK comparison verified identical DEX and resources. The native hook
libraries are the only changed payloads.

A later 84-second AAC-ELD sample on the matched build covered 8,406
accepted submissions with zero new gaps of at least 15 ms, underruns or
host discards. Preparation peaked at 0.442 ms. Among the 8,398 captured
HCI packet pairs in the same window, four gaps were at least 15 ms and
the longest was 20.520 ms. All captured pairs had consecutive RTP sequence
numbers. The capture places that additional variation after the AVDT
submission point. It gives no earbud arrival times or listening timestamps.

A second sample joined the send counters and HCI by the actual RTP
sequence range 46409–52897. All 6,488 adjacent intervals were present.
The longest HCI interval was 17.599 ms. Four controller completion credits
for the same ACL handle arrived during that interval, the first 0.119 ms
after the previous packet and the last 2.601 ms before the next packet.
The native counters recorded no new gaps of at least 15 ms, underruns,
discards, L2CAP refusals or congestion events. A sustained lack of
controller credits does not explain that gap. This sample did not cover
an audible hitch and cannot rule out RF retries or receiver underruns.

After the explicit 150 ms restore, a longer passive capture observed
14,078 additional native packets on generation 14 with no new PCM
underruns, host discards, or AVDT submission gaps of at least 15 ms.
The exact RTP span 48838–62915 contained 14,077 contiguous HCI intervals.
Five were at least 15 ms. The two longest were 21.262 ms and 21.106 ms
and were immediately followed by 1.850 ms and 1.948 ms intervals.
This is host-side packet bunching after the measured submission
boundary. The capture has no listening timestamps.

A passive boot-clock trace followed 9,911 consecutive packets from the
BR/EDR shim to the synchronous HCI backend return on the same connection.
The shim never exceeded a 13.847 ms interval. All five backend intervals
of at least 15 ms first grew between the shim and HAL entry. The longest
was 20.105 ms, followed by 2.102 ms. Its packet spent 8.893 ms between the
shim and HAL entry, against a 0.428 ms median. The synchronous backend call
never exceeded 2.721 ms. For one of the five gaps, the GD callback
processed three credits in the final 0.639 ms before dispatch. Three gaps
had no credit callback between dispatches. Callback timing alone gives
no count of credits already available. These probes measure host
dispatch with snoop logging enabled. They give no RF arrival times.

Another 120-second sample recorded the scheduler's actual Classic credit
counter on all connections. It matched 12,021 consecutive media packets
through dequeue and HAL entry. The counter never fell below seven of
twelve credits. This run's maximum HAL interval was 14.364 ms.

With the GD submission boundary added, a third trace matched all
15,024 media packets and found two HAL intervals above 15 ms. For RTP
40102 the shim interval was 11.283 ms. The same packet reached the
GD handler in 0.215 ms, reached scheduler dequeue 3.089 ms after
the shim, and reached HAL entry 4.792 ms after it. The resulting
HAL interval was 15.692 ms. Ten or more Classic credits were available
while the packet waited for dequeue. The GD thread was on CPU for
2.970 ms and runnable off CPU for 0.096 ms in that wait. This gap
shows work ahead of the media queue while credits were available.
For RTP 49892 the 17.356 ms gap was already present at AVDT
submission. The same gap was 17.372 ms at the shim and 17.499 ms
at HAL entry. Media creation recorded no new PCM underflow or discard.
The two gaps grew at different points, and neither required exhausting
the controller's Classic credits.

A listening comparison on the same connection used the app's 30 ms
Game Mode target twice. With Bluetooth service dumps during the first
sample, 28 of 10,401 HAL intervals reached 15 ms, across five bursts.
The listener heard repeated hitches. The three largest intervals
were 159.888, 110.981, and 103.516 ms. Each gained most of its delay
between the shim and GD handler entry while that thread was asleep.
Those three bursts overlap Bluetooth dump requests. The pinned
native dump posts onto the same GD handler used for audio dispatch.
Its callback runs the controller and ACL dumps and writes the snooz
file synchronously. Take full Bluetooth dumps outside listening
windows so the diagnostics do not contaminate the timing.

The repeat used passive probes without Bluetooth service polling.
The listener heard no hitch. After the Game Mode switch settled,
only one of 9,900 consecutive HAL intervals reached 15 ms. That
interval was 17.997 ms and was already 17.490 ms at the shim.
The Classic credit counter never fell below seven over the capture.
The fresh AVDTP reports were 164.0 and 151.0 ms in the two runs.
The 30 ms app target therefore does not establish a matching receiver
report or acoustic delay. The comparison demonstrates that polling
can contaminate a listening trial. Spontaneous low-delay hitches
and their over-the-air timing remain separate questions.

A short follow-up captured the AACP write at HCI and parsed the peer's
AVDTP DelayReport on the same boot clock. The 30 ms request was followed
46.746 ms later by a 159.0 ms report. The 150 ms restore was followed
30.131 ms later by a 42.0 ms report. Both reports arrived before the
finite source-clock corrections. The sender added 118.920 ms of spacing
during the first correction and removed 107.647 ms during restoration.
Those are consistent with the requested 119 ms and 108 ms corrections.
Outside the transitions, the measured average returned to 10.000 ms
per packet. The clean listening run independently measured a 111.833 ms
spacing change near the 151.0 ms report's expected 111 ms correction.

The 9B47 timing replay reproduced estimates of 151, 46, 159 and 42 ms
with either a 30 or 150 ms configured target. Each pair held the
processor timing fixed and changed only the configured field. A separate
matching-stream replay forwarded exactly 30,000 µs to the render queue.
The host trace proves the writes and the sender's pacing. The live
receiver's applied setting and settled acoustic latency remain unmeasured.

In 9B47 firmware replays, the Classic AAC-ELD packet classifier advanced
exactly one 480-sample unit for consecutive packets across intervals
from 1 to 22 ms. Rounded versions of all five measured long/short host
interval pairs produced the same result with synthetic contiguous AAC
units. A true two-unit sequence gap advanced 960 samples. A separate
DSP replay reached an established render deadline with a
480-sample shortfall. The receiver produced one quantum of codec
concealment, or silence after reaching its concealment limit, and
advanced the render position. The PCM classifier then rejected the
late unit and accepted the next contiguous unit. This explains how
bunched delivery could make a brief hitch at low buffer headroom
without packet loss. Neither replay attributes an audible hitch to
one of the measured host gaps or supports changing RTP numbering for
those gaps.

The DSP has a separate concealment cutoff after qualifying short gaps.
The score can persist during clean output and disables concealment at
ten, even with the ordinary two-concealment counter reset. A new
positive gap restarts the recovery streak. Ten uninterrupted
decode-output passes clear the cutoff. The replay shows a way intermittent
deficits can start producing silence after earlier gaps were concealed.
The live Pixel trace gives no access to the receiver's score.

The initialized receiver's long-gap arithmetic also reconstructs full
2,048-AU periods from arrival time. With consecutive RTP and inner
numbers the replay advanced 480 samples at 20,474 ms and 983,520 at
20,475 ms in either initialized timestamp mode. Normal counter wraps
and tested 1.617 and 2.398 second retained-stream seams advanced as
indicated by their AU counters. A live receiver may replace its
media stream before the longer condition is reached.

The PCM short-read fix retains the normal 10 ms timer phase while
skipping overdue slots. In the regression, an incomplete PCM read from
the 1210 ms callback serviced at 1216 ms previously moved the next
deadline to 1226 ms, so the 1220 ms callback skipped its read. The new
deadline accepts 1220 ms and preserves the partial samples for the next
completed AU. It performs no extra PCM read in the failing callback.
The feeding dump records the incomplete read duration, how late its
callback was, and the next music deadline to verify actual occurrences.

A separate isolated-shortage regression found that one incomplete callback
can leave one 10 ms source slot unrecovered after PCM returns. The optional
`EncoderHost.try_read_pcm` path can repay that debt using available PCM while
retaining partial samples and the bounded burst limit. The Pixel adapter
enables this path on the verified Pixel 10 Pro XL Bluetooth image. The
five-minute comparison at a fixed 15 ms receiver target stayed clean in
both configurations. A controlled live stall and acoustic latency
measurement remain pending. See [the PCM recovery handoff](PCM-RECOVERY-HANDOFF.md).

The silence primer now keeps that same timer phase after a late callback.
A regression wakes the 1010 ms primer at 1026 ms. The callback at
1030 ms accepts the next primer whether the late one queued, produced
no AAC output, or was refused by the host. The last-primer regression
also verifies that the first music frame can use the next regular
callback. Priming still submits at most one AU per callback.

The `--settings` service dump includes the selected target and the report value,
serial and age. Starting playback on an existing Bluetooth link can retain a
report from an earlier stream. Compare report serials across each target write,
and record AAC-ELD underruns and discards on the same encoder generation.
The first report at a transition can still reflect the prior receiver timing.
Neither switch-on nor switch-off reports establish acoustic latency.
The 9B47 replay also found two receiver state machines between the buffer
request and the live LRS property write. Both must accept the request for
the new target to reach the property setter. The matching setter replay
stored exact 15,000 and 25,000 µs values. A fresh report is therefore useful
for matching a transition to the media session. Confirming a low target's
stability still requires sustained playback and a trace of audible failures.

### Pixel174 pause/resume at 15 ms

The sender limits its requested drain to 111 ms at a 15 ms receiver target.
Three resumes produced 120.45, 109.94 and 110.12 ms of additional packet
spacing. During the drain, each resume had 11 or 12 gaps of at least 15 ms
at the outbound Bluetooth shim. Each packet carried 10 ms of AAC-ELD. The
corresponding ten-second steady windows had no gaps of that size. The
listener rated two starts usable, with one cleaner.

The stock Pixel media timer reads the encoder interval at TX start. Its
10 ms callbacks deliver an 11 ms average by occasionally skipping a tick.
In an ideal-clock test of the actual encoder, that produced twelve 20 ms
gaps and a 120 ms drain. When driven once every 11 ms during the adjustment,
the encoder produced 111 intervals of 11 ms and drained exactly 111 ms.
Both schedules preserved every audio unit and returned to 10 ms spacing.
The stock timer already has its next wakeup queued when it calls the
encoder. Even pacing on a live Pixel requires coordinating with that timer.
The physical playout delay and the cause of sustained stutter remain open.

The 9B47 deferred report job looks up current stream timing when it runs.
At a fixed sample position, aging a one-AU timing record from 10 to 20 ms
changed the reported value from 156 to 136 ms in replay. Queued jobs for two
different target writes could produce identical reports. For owned cleanup,
LibrePods uses the native report arrival time to check the two-second
deadline. Starting a clock adjustment also requires timely observation by
the app.

For direct 256 kbps stereo AAC-ELD, Pixel174 sent each of its ten startup
silence units in the same four-byte form observed in three Tahoe
starts. It fed the encoder ten frames of zero PCM and sent one
unit per original deadline. The encoded startup payload fell from 3,200
bytes to 40 across 100 ms. The firmware parser accepted the compact units,
and two offline decoder comparisons produced identical output through all
ten silent frames and the following 50 music frames. The native tests
cover the 16-bit and Q31 PCM inputs.

Pixel206 uses four compact silence units on this path when playback starts
or resumes. Each unit still occupies one 10 ms slot. In the Pixel205
comparison at a 15 ms receiver target, the same music reached Bluetooth
controller submission 61.6–62.3 ms earlier from the accepted Start with
four units across the 4–18 second windows. Both passages sounded clean.
The comparison did not measure acoustic playout.

On Pixel206, four five-second pauses at 15 ms each resumed with four compact
units on the same connection. The first ordinary packet reached the controller
52.0–53.5 ms after the accepted Start. The listener reported clean playback on
all four resumes. All 9,016 packets retained continuous RTP sequence numbers
and 480-sample timestamp steps. Two submission intervals exceeded 20 ms,
at 24.8 and 26.7 ms, both within the first second of their respective starts.

### Pixel175 sender pacing at 15 ms

When a fresh receiver report calls for a drain at the 15 ms target, the
Pixel sender spaces its 10 ms audio units 11 ms apart for up to 111 units.
The stock Bluetooth worker waits until the next packet deadline if it falls
within the current 10 ms tick. A pause, route change or clock cancellation
during that wait retires the pending packet. Restoration and the other
receiver targets keep their existing timing.

On the stock callback schedule in the native test, all 111 intervals were
11 ms and the RTP timestamps advanced by 480 samples per packet. Steady
playback returned to the ordinary 10 ms cadence when the drain finished.

On the Pixel, **both pause/resume starts sounded unusable**. Both requested
111 ms of drain. Between the first and last actual pacing waits, the longest
controller-submission intervals were 13.25 and 13.09 ms. Shortly afterward
each start had one gap (17.61 and 18.10 ms). The following ten-second windows
had zero intervals of 15 ms or longer. RTP sequence numbers and 480-sample
timestamp steps were continuous throughout both resumes.

The settled sender timeline was about 120 ms later on both starts. A fresh
AVDTP DelayReport does not tell the sender how much decoded audio the buds
have in reserve. In a 9B47 replay, the report estimator gave the same result
after twelve accepted packets and twelve refused decoder enqueues with matching
packet timing. Compare a 15 ms target with zero sender drain against the
same target with the capped drain, holding priming and transport settings
constant. Measuring acoustic latency is necessary to distinguish a stable
low-delay result from retaining more audio in the receiver.

### Pixel176 blind drain comparison

The same signed build replayed the same 22-second passage in both orders
with the AirPods target at 15 ms. The listener preferred zero sender drain
both times and rated the second zero-drain passage clean throughout.
With zero drain the measured sender timeline shifted 0.70 and 0.94 ms.
Requesting 111 ms of drain shifted it 110.55 and 120.24 ms. All four
measured starts sent the same ten startup packets, restored the receiver
to 150 ms before requesting 15 ms, received a fresh report and preserved
the RTP sequence and sample timestamps. One incomplete pair was excluded
because Game Mode never sent its 15 ms request. Acoustic latency was not
measured. Pixel176 selected the two conditions through a private build override.

### Pixel177 sender timing at 15 ms

On entry and after a resume, a valid fresh report above the 15 ms target
leaves the sender at its ordinary cadence. The earbuds receive the same
15 ms request. Their firmware reads that target when it anchors the stream
and when it calculates playback-clock corrections. A delay report can
arrive before the earbuds schedule a correction. The phone still checks
the report and stream owner before marking Game Mode active. A report below
target keeps its existing speed-up calculation. Turning Game Mode off
uses the normal 150 ms restore path.

On the Pixel 10 Pro XL, two five-second pauses followed by the same
22-second passage both sounded clean at 15 ms. The post-write reports were
152 and 145 ms. Relative to the pre-write RTP sample clock, the settled
controller submission times shifted by +0.552 and +0.546 ms. Both resumes
had continuous RTP numbers and 480-sample timestamp steps. During the
second listening passage a single submission interval reached 20.769 ms.
An earlier warmup stayed in Waiting for timing on a cached 7 ms report
and sent no target write. The two measured passages followed a reconnect.
Acoustic delay remains unmeasured.

### Starting Game Mode with a cached report

The AirPods can report 7 or 8 ms after a suspend and keep the same media
channel on the next Start. Android retains that report until another arrives.
LibrePods can send the request at any supported target once a valid
below-target report is more than two seconds old. Activation still needs
a new, valid post-write report on the current connection.

On Pixel178, a pause left a 5 ms report on the existing AirPods connection.
It was 43.9 seconds old when the silent stereo test began. After the buds
accepted Start, LibrePods sent the 15 ms request at +755.3 ms and received a
fresh 137 ms report at +802.6 ms. Game Mode became active on the same media
channel. This check measured startup signalling. Acoustic latency was not
measured.

## Bounded transition contract and vectors

The original integration requirements came from the Windows policy. The pure
`NativeGameModePolicy` tests admission, owner/fresh-report guards and clock math.
The private SDK37 coordinator uses it and binds its actual AACP writer to the
original socket/control session and a fresh native Hold proof. The Note8's
`ControllerFlushUnavailable` continues to reject admission. Bind every pending
operation to the peer, media/control generations and explicit user intent.
Apply only after all adapters are ready, Delay Reporting is negotiated, any
recent positive report is at least the selected Game Mode target, Start has
settled for 500 ms and no SCO/microphone or competing route operation is pending.
The 150 ms refill can start on a warm stream with a low estimate. Its own
post-write measurement controls the refill as described above.

Judge the two-second post-write deadline by when the report arrived.
Use a ten-second independent clock
safeguard and a fifteen-second transition deadline if porting this policy.
These are Windows policy bounds, not timings recovered from every Apple host.
Drain preceding reports before saving the serial for a target write. Only a
subsequent valid same-owner reception can drive the clock calculation. Successful
transmission, response arrival and completed coordination are separate results.

| Case / input | Required result |
| --- | --- |
| Hook missing; or flush/clock/offload adapter unavailable | No native Game Mode switch or target write. Keep ordinary playback available. |
| Pro 3 using Android AAC; only the Windows AAC fallback is known | No automatic native eligibility inference. Host readiness must be established independently. |
| Fully ready owner; Start age 499 ms | Wait without sending `0B`. |
| Same ready owner; Start age 500 ms; requested on; delay 1500 tenths | Admit one owned transition toward 60 ms. Do not declare it active or change codec/bitrate from this event. |
| Delay Reporting absent, or a positive report below the target that is at most two seconds old | Wait for timing. A valid older report permits one attempt with fresh confirmation. |
| Fully ready owner; current delay exactly 600 tenths | Admit through the same owned prepare/write/fresh-report sequence. Equal post-write delay needs no clock drift; it does not bypass restoration. |
| Off before admission; peer/generation replaced; or SCO begins before the write | Cancel the unsent target. No delayed 60 ms write may escape the cancellation. |
| Target write accepted; only pre-write report serial is present | Remain unconfirmed; the cached number cannot complete the transition. |
| Fresh same-owner report has the same numeric value as before the write | Accept its freshness by serial, not numeric inequality. It still does not prove the target buffer value or audible latency. |
| Fresh report 280 tenths after target 60 | Windows calculation: interval multiplier `0.9`, drift 22 ms; use this post-write report, not the older 1500-tenths report. |
| Fresh report 900 tenths during explicit restore to 150 | Interval multiplier `0.9`, drift 60 ms. The target-150 exception does not subtract 10 ms. |
| Report from another peer/media generation; or clock completion from another clock generation | Ignore as confirmation and retire/cancel stale work; never publish active success. |
| Missing reply, clock expiry or transition deadline | A normal prefill may remeasure once within the transition deadline. On failure release the local hold and retain any unconfirmed receiver restore. |
| Off, pause, microphone/SCO demand or route loss after target may have been sent | Cancel further application, normalize the local clock, and retain an explicit original-peer restoration obligation until completed or marked unresolved. A disconnect is not remote restoration proof. |
| Restore sent on a replacement route without confirmation | Turning Game Mode back on after the report deadline can retry once on the verified route. Other pairs keep their own restore state. |
| Saved preference is read without an active eligible route | Do not claim active Game Mode or send a target from UI hydration. Wait for real current-session admission. |

Native DelayReport receipt time is sampled on callback entry, before forwarding
to the stock callback. Route and SCO observation retain their later sample.
Otherwise a report that arrived before a target write could appear fresh merely
because the stock callback finished after that write. Reentrant newer reports
cannot be overwritten by the older callback's eventual completion.

The finite clock calculation truncates the report's tenths to whole milliseconds.
For every Game Mode target from 15 to 60 ms, a valid report at or above
target keeps normal cadence with zero clock work. For a shortfall above
10 ms, subtract 10 ms from the correction. A smaller shortfall uses the
full difference. Thus `1500 -> 60` keeps a 10 ms cadence and `280 -> 60`
uses a 9 ms cadence for 22 ms of correction. The 150 ms normal refill uses
the entire shortfall and never drains an overfull buffer. An explicit Off
transition can also correct an overshoot at an 11 ms cadence. Actual clock
work is limited to 500 ms. The native sender measures submitted samples
against nominal progress and reports completion.

## Source references and acceptance boundary

- Current LibrePods [dongle editor](app/src/main/kotlin/me/kavishdevar/librepods/dongle/DongleController.kt), [audio status decoder](app/src/main/kotlin/me/kavishdevar/librepods/dongle/DongleProtocol.kt) and [existing USB UI](app/src/main/kotlin/me/kavishdevar/librepods/presentation/screens/settings/DongleSettings.kt).
- Existing guarded [AACP transport](core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/AACPManager.kt) and [control IDs](core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/types/ControlCommand.kt).
- [Dongle Game Mode contract](https://github.com/Ripthulhu/airpods-dongle/blob/main/docs/CONTROL-EXTENSIONS.md#game-mode) and [firmware policy](https://github.com/Ripthulhu/airpods-dongle/blob/main/src/btstack/playback_options.h).
- [Captured Mac transition](https://github.com/Ripthulhu/ntpods/blob/main/docs/MACOS-AUDIO-CAPTURE-2026-10-12.md#working-gaming-transition), [Windows policy and limits](https://github.com/Ripthulhu/ntpods/blob/main/docs/WINDOWS-AUDIO-LATENCY.md#automatic-receiver-buffer-policy), and [Windows state machine/calculation tests](https://github.com/Ripthulhu/ntpods/blob/main/windows/daemon/src/playback/buffer.rs).

The coordinator cancels its transition on route loss or microphone activity
and retains receiver restoration when the target may have reached the earbuds.
The owned AAC-ELD path has a separate encoder-failure fallback. The capture
results above cover specific routes and firmware. Call/SCO transitions and
restoration across longer runs still need end-to-end checks.

## Portable follow-up

Normal Debug and Release builds enable the owned encoder and PCM32/Q31 path
using the legacy `LIBREPODS_PRIVATE_OWNED_FDK` and
`LIBREPODS_PRIVATE_WIDE_PCM` option names. The APK and its encoder source bundle
come from the same source build; CI and Pixel installation no longer substitute
an older native library. See [the encoder build and license boundary](AAC-ELD-XPOSED.md).
Inclusion does not bypass runtime compatibility or establish a new listening
result. Raw captures, device keys and historical private APKs are not build inputs.

The recorded baseline-preserving local build passed the manual On/Off check
above, including final native Complete/error0, no hold/clock/restore obligation,
and exact original controller readback. Use diagnostic **query only** while the
coordinator owns a hold; the separate read/roundtrip probe has its own cleanup.
Do not force Game Mode when category08 was not negotiated: preserve ordinary
ELD playback and capture SDP/discovery ordering for the unresolved race above.

Calls/SCO and HQ-microphone recovery, Game Mode pause/case return, long-run
stability and Pixel 7's full On/Off cycle remain pending. Ordinary ELD one-bud,
stem and automatic case-return checks passed separately; they do not establish
those Game Mode lifecycle checks.

From `android/`, portable Android checks are:

```sh
./gradlew :app:testDebugUnitTest --tests '*NativeGame*' :app:lintDebug :app:assembleDebug
```

The native host suites require no phone or linked FDK encoder. For example,
in a Unix host shell with CMake and an ASan/UBSan-capable compiler:

```sh
cmake -S tools/native-pixel17-hci-tests -B build/game-tests -DCMAKE_BUILD_TYPE=Debug -DCMAKE_CXX_FLAGS='-fsanitize=address,undefined -fno-omit-frame-pointer' -DCMAKE_C_FLAGS='-fsanitize=address,undefined -fno-omit-frame-pointer'
cmake --build build/game-tests -j2
ctest --test-dir build/game-tests --output-on-failure
cmake -S tools/native-eld-tests -B build/eld-tests -DCMAKE_BUILD_TYPE=Debug -DCMAKE_CXX_FLAGS='-fsanitize=address,undefined -fno-omit-frame-pointer' -DCMAKE_C_FLAGS='-fsanitize=address,undefined -fno-omit-frame-pointer'
cmake --build build/eld-tests -j2
ctest --test-dir build/eld-tests --output-on-failure
```
