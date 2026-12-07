# AAC-ELD source review: format, feeding and validation limits

Research date: 7 December 2026. Code comparison baseline:
[`3bfcee8ca19fa3e3d6edc627dfc7f76fd4feccc2`](https://github.com/Ripthulhu/librepods/tree/3bfcee8ca19fa3e3d6edc627dfc7f76fd4feccc2).
The bounded-read, encoder-health and diagnostic changes accompanying this document
are assessed separately from that baseline.

The public sources support the implementation's central media-format choices.
They also support fixing additional blocking PCM reads and avoiding event-observer
waits behind encoder work. They do not establish that these changes cure every
sporadic crackle, that a 15 ms target guarantees sufficient receiver reserve, or
that the project implements every Apple sender policy.

## Sources and their scope

Apple's [Accessory Design Guidelines for Apple Devices](https://developer.apple.com/accessories/Accessory-Design-Guidelines.pdf),
linked from its [accessories page](https://developer.apple.com/accessories/), is the
**30 October 2026 edition**, 408 pages. The reviewed PDF's SHA-256 is:

```text
d94721a5c78039ec813a897027754fb42ed3d21890d6f1c2af3c02854aafd81e
```

Printed and physical PDF page numbers agree for the cited sections. AAC-ELD is
covered by §52.4, pages 314–317; verification is in §52.5, pages 317–318; delay
reporting guidance is in §56.10, page 334. Chapter 52 addresses accessory
**receivers of Apple-device audio**. Its statement that this public feature starts
in iOS 27.0 does not establish the absence of earlier private AirPods paths.

The Android comparison uses immutable public-source revisions, not a claim about
the source revision used to build the phone's Bluetooth image:

| Component | Reviewed revision |
|---|---|
| Bluetooth module | [`745ee92b87ed62b5a8a1bac47d5df8cad623bf59`](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/) |
| Hardware interfaces | [`1a56e38edc2f2f6189ef405ee1edce554e15cbc0`](https://android.googlesource.com/platform/hardware/interfaces/+/1a56e38edc2f2f6189ef405ee1edce554e15cbc0/) |
| libfmq | [`2f538a2ce58e459721a81cc54f68a8296f874b0c`](https://android.googlesource.com/platform/system/libfmq/+/2f538a2ce58e459721a81cc54f68a8296f874b0c/) |
| Audio framework | [`e2f098935447ca4945946de5cb69db843fe3f003`](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/) |

## Media format: substantial agreement, bounded support

Apple's [tables 52-4/5 and §52.4.2](https://developer.apple.com/accessories/Accessory-Design-Guidelines.pdf#page=315)
describe 48 kHz stereo, 480 samples per frame, variable frame lengths, up to three
frames per RTP packet, a 256 kb/s default and a 96–320 kb/s advertised range.
Delay Reporting capability is required when the accessory supports AAC-ELD.

| LibrePods choice | Assessment |
|---|---|
| Vendor codec type `0xFF`, vendor `0x004C`, codec `0x8001` | The fixed fields in the project's 14-byte vendor CIE agree with the documented format. Its platform representation adds a three-byte wrapper. |
| AAC-ELD AOT 39, stereo 48 kHz, granule 480 | The wrapper checks initialized frame length, channel count, ASC `f8e65000` and parameter readback. The public guide supplies no reason to substitute a 512-sample encoder. |
| Source range 128–256 kb/s | This is narrower than the guide's receiver-facing range. A peer maximum below 128 kb/s cannot be selected. That is an interoperability limit, not a demonstrated fault in the tested 256 kb/s AirPods stream. |
| One AU per ordinary RTP packet | This is within the documented grouping range. Optional pairing requires separate validation. |

Implementation references are [wire.cpp](app/src/main/cpp/eld/wire.cpp) and
[fdk_encoder.cpp](app/src/main/cpp/eld/fdk_encoder.cpp). A receiver's advertised
maximum does not require this source to transmit at 320 kb/s.

### The VBR flag and encoder mode are different controls

The CIE's final bytes `83 e8 00` represent the enabled **VBR flag** and a
256,000-bit/s value. “High rate flag” is inaccurate terminology. The local FDK
encoder nevertheless selects mode 0 and a peak limit. FDK documents mode 0 as CBR
with a small LD/ELD bit reservoir; modes 1–5 select VBR. Variable AU sizes alone
therefore do not prove quality-based VBR encoding. Under VBR, FDK ignores the
ordinary bitrate argument. See [FDK's encoder API documentation](https://android.googlesource.com/platform/external/aac/+/master/libAACenc/include/aacenc_lib.h).

This distinction warrants accurate documentation and an isolated experiment,
not an immediate wire-bit change. The guide does not establish that bounded CBR
AUs are rejected by a decoder supporting variable-length frames. Standard AAC
rules also cannot silently override Apple's vendor codec: [A2DP 1.4.1,
§§4.5.2.5–6 and 4.7](https://www.bluetooth.com/wp-content/uploads/Files/Specification/HTML/a2dp_v1-4-1_1752513648/A2DP_v1.4.1/out/en/index-en.html)
distinguishes standard MPEG AAC from vendor-defined formats. A VBR experiment must
revalidate average/peak rate, initialized configuration and maximum AU size;
reusing the current 321-byte guard without that work could create failures.

### No speculative extra prefix or timestamp correction

Apple's [§52.4.3, page 316](https://developer.apple.com/accessories/Accessory-Design-Guidelines.pdf#page=316)
describes standard RTP followed by a two-byte packet command and a two-byte
per-frame size, with optional opcode fields. The ordinary `Bseq`, `1size`, raw-AU
layout can fit that description. No missing additional two-byte prefix has been
established. Nor should the Apple payload be replaced with LATM or generic
RFC 3640 AU headers. The optional paired implementation repeats the four-byte
prefix per AU. The later December Tahoe capture review parsed all 2,098 packets
and 5,205 AUs with that repeated layout and no additional leading prefix.
Synthetic header/length fixtures now cover pairs, triples and grouping changes
in the [capture tools](tools/pixel-rtp-trial/README.md). This establishes the
observed framing, not the stability or latency of pairing on the Pixel.
Both pairing and RTP experiments are OFF by default in [CMakeLists.txt](app/src/main/cpp/CMakeLists.txt).

The source advances content timestamps by 480 samples per AU, preserves continuity
across feeding resets and initializes counters for a new transport.
[RFC 3550 §5.1](https://www.rfc-editor.org/rfc/rfc3550.html#section-5.1) supports a
sampling timeline, including for stored audio; delayed dispatch alone is not a
reason to replace it with elapsed wall time. The current compact primer sends
four 10 ms silence units at 256 kb/s, otherwise ten. This is a project choice,
not an Apple requirement; inserted silence and PCM accumulating upstream are
different latency quantities. See [encoder_interface.cpp](app/src/main/cpp/eld/encoder_interface.cpp).

## What the public guide does not guarantee

The inspected AAC-ELD sections do not specify Game Mode commands, a 15 ms receiver
target, decoded-buffer occupancy, source clock correction or silence primers.
[§56.10](https://developer.apple.com/accessories/Accessory-Design-Guidelines.pdf#page=334)
recommends delay at most 1,000 ms and reports no faster than once per second.
That update limit is not a requirement for periodic one-second reports. Neither
a successful proprietary target request nor a fresh DelayReport demonstrates
15 ms acoustic latency or enough playable audio to survive the next disturbance.
These sources do not validate a rapid feedback controller driven by sparse delay
values.

## Android feeding and the current patch

### Return promptly after producing available audio

The public [A2DP worker](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/system/btif/src/btif_a2dp_source.cc#931)
samples queue depth, calls `send_frames`, then issues `bta_av_ci_src_data_ready`.
Enqueue alone does not issue that notification. An extra PCM wait can therefore
delay the normal dispatch opportunity for an AU already encoded in the same
callback. Other downstream work may already be running, so this does not prove
every packet waits for callback return. The public underflow counter also tests
only an incomplete result: a full but slow read does not increment it.

The [public A2DP client](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/system/audio_hal_interface/aidl/a2dp/client_interface_aidl.cc#457)
holds an internal mutex while polling byte availability, consuming partial data
and sleeping in 1 ms steps, with a nominal 10 ms timeout. One successful read
does not reserve another AU. The patch consequently permits one ordinary read
per admitted native slot and uses the optional nonblocking reader for additional
work, including duplicate callbacks. It checks elapsed callback work before
starting extras and retains the four-AU limit. This does **not** make the first
ordinary read, encoding, enqueue or the entire callback meet a hard 10 ms deadline.

An unavailable extra read preserves ordered partial PCM. Generic debt uses a
**separate 60 ms deferral episode**, starting at the first incomplete extra read
or elapsed-budget denial. Isolated-shortage recovery retains its original missed
deadline and separate window. This prevents indefinite pending clock admission
while allowing available old backlog to drain through bounded bursts. Reset and
retirement clear the lifecycle's scheduling state; ordinary-slot fencing survives
debt cancellation within a live feed.

### Keep PCM cadence, media adjustment and presentation clocks distinct

HAL [PCM configuration](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/system/audio_hal_interface/aidl/a2dp/a2dp_encoding_aidl.cc#298)
has separate rate, sample-width, channel and interval fields. At 48 kHz, stereo
PCM32, each 480-sample AU consumes **3,840 bytes**. A finite 9 ms media cadence
can drain existing PCM reserve; it cannot require a 48 kHz producer to generate
new samples faster. An 11 ms cadence can grow upstream backlog and backpressure.
The patch changes neither sample counts nor the source sample rate.

Android's [codec callback clock](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/system/common/time_util.cc)
uses `CLOCK_BOOTTIME`; `MONOTONIC_RAW` is the FLOSS alternative. The patch's elapsed
budget uses BOOTTIME too. Separately, [PresentationPosition](https://android.googlesource.com/platform/hardware/interfaces/+/1a56e38edc2f2f6189ef405ee1edce554e15cbc0/bluetooth/audio/aidl/android/hardware/bluetooth/audio/PresentationPosition.aidl)
specifies `CLOCK_MONOTONIC`. The [transport accounting helper](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/system/audio_hal_interface/aidl/a2dp/a2dp_encoding_aidl.cc#194)
counts returned bytes and samples that presentation clock. These separate domains
are intentional. Each newly returned byte must be accounted exactly once;
diagnostic counters must not replace HAL accounting or its timestamp.

### Queue and lifecycle evidence need their own interpretation

Public [FMQ nonblocking reads](https://android.googlesource.com/platform/system/libfmq/+/2f538a2ce58e459721a81cc54f68a8296f874b0c/include/fmq/MessageQueueBase.h#1261)
use acquire/copy/release cursor operations without EventFlag signaling. The
[reference producer](https://android.googlesource.com/platform/hardware/interfaces/+/1a56e38edc2f2f6189ef405ee1edce554e15cbc0/bluetooth/audio/utils/aidl_session/BluetoothAudioSession.cpp#413)
polls when full. Absence of an EventFlag wake in a private direct reader is thus
not established as a bug by these sources.

The [reference software provider](https://android.googlesource.com/platform/hardware/interfaces/+/1a56e38edc2f2f6189ef405ee1edce554e15cbc0/bluetooth/audio/aidl/default/A2dpSoftwareAudioProvider.cpp#31)
allocates 7,680 bytes: 20 ms at stereo 48 kHz PCM32, compared with 40 ms at PCM16.
That is a reason to measure the Pixel queue, not evidence of its actual capacity.
Likewise, `host_discards` counts rejection of the current packet; the native
[enqueue contract](app/src/main/cpp/eld/pixel17_wire_contract.cpp) also distinguishes
backlog-drop paths that accept the current packet. Zero host discards alone does
not establish loss-free transport.

Presentation latency also depends on the selected HAL. The public
[legacy output path](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/system/audio_bluetooth_hw/stream_apis.cc#51)
accepts remote delay only above 50 ms and below 1,000 ms; otherwise it falls back
to buffer duration plus 200 ms. The newer reference AIDL path differs. This does
not identify the Pixel's behavior, but prevents equating a 15 ms receiver target
with Android's reported end-to-end presentation latency.

Public [start/stop handling](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/745ee92b87ed62b5a8a1bac47d5df8cad623bf59/system/btif/src/btif_a2dp_source.cc#876)
includes feeding reset, residual PCM drain, timer cancellation, suspension
acknowledgment and flushing. Recovery must not retain old-session PCM or queue
pointers through those transitions. A normal stop-time discard is not itself
evidence of a defect.

## Upstream AudioFlinger and application delivery

A Bluetooth interval or receiver target does not select an Android low-latency
application path. [FAST admission](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/services/audioflinger/Threads.cpp#2470)
separately requires compatible requested flags and format, matching sink sample
rate, a FastMixer and available slots. [AAudio MMAP selection](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/media/libaaudio/src/core/AudioStreamBuilder.cpp#169)
also requires a low-latency request and permitted policy; failed opening can fall
back to the legacy path. Record actual output and track flags after routing.

The normal mixer can use [larger blocks than the HAL](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/services/audioflinger/Threads.cpp#3269).
It also [throttles sudden downstream drains](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/services/audioflinger/Threads.cpp#4604),
including after standby, to avoid starving applications. A nominal 10 ms consumer
interval therefore does not promise evenly spaced producer writes or immediate
refill of several frames. This supports consuming available backlog without
waiting for future samples during extra catch-up.

Per-track [resampling](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/services/audioflinger/Threads.cpp#6200)
and [sink-format conversion](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/services/audioflinger/Threads.cpp#4397)
separate the source file's format from the Bluetooth byte budget. A 44.1 kHz
track mixed into 48 kHz stereo PCM32 still delivers 384,000 bytes/s at that HAL
boundary. Size reads from the negotiated HAL format, not the media file.

Upstream starvation can also be hidden from Bluetooth's short-read counter.
When enabled tracks are not ready, the mixer can [write a zero-filled output
buffer and tally track underruns](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/services/audioflinger/Threads.cpp#4336).
A full downstream PCM read can then coexist with an earlier interruption in
application audio. Compare same-track [AudioTrack underrun deltas](https://developer.android.com/reference/android/media/AudioTrack#getUnderrunCount())
or an instrumented application's AAudio xrun count with the encoder counters.
This is a possible failure boundary, not evidence that the user's application
actually underruns.

The [AudioFlinger dump](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/services/audioflinger/Threads.cpp#2360)
provides normal frame count, writes, delayed writes, output flags and frames
written. Delayed writes can reflect downstream backpressure; they are not alone
proof of app starvation or radio loss. Take before/after observations and use
existing timing traces during listening rather than frequent full dumps.
Mark pause/resume and track recreation: [start readiness](https://android.googlesource.com/platform/frameworks/av/+/e2f098935447ca4945946de5cb69db843fe3f003/services/audioflinger/Tracks.cpp#1339)
depends on the start threshold, and an [AudioTrack timestamp](https://developer.android.com/reference/android/media/AudioTrack#getTimestamp(android.media.AudioTimestamp))
is not an acoustic observation. The actual Pixel mixer, effects, spatializer and
vendor-policy route remain device measurements.

## Private Pixel limits and validation

No matching phone ELF was available for this public-source comparison. Public
AOSP does not establish the Pixel's private staging layout, mutex offsets,
accounting treatment of staged bytes, actual FMQ capacity or producer behavior.
The existing adapter remains restricted by its device/image and native ABI
checks in [pixel17_runtime.cpp](app/src/main/cpp/eld/pixel17_runtime.cpp). This patch
does not broaden that binding.

The short encoder-health snapshot separates lifecycle observation from PCM,
FDK and enqueue work. Commands still validate current ownership. Native recovery
counters distinguish unavailable data from route, lifetime, mutex and queue
rejections; their process lifetime differs from feeding-reset counters.
`last_valid_queue` reports capacity, available and staged bytes before a valid
optional read, remains zero until observed, and is not a continuous atomic
occupancy trace.

Host regressions cover S16/Q31 ordering, duplicate callbacks, elapsed budgets,
early-slot debt, bounded expiry, reset, pairing and finite clocks. They do not
execute the private Bluetooth stack, measure acoustic latency or reproduce a
listener's current crackle. Game Mode OFF retains the shared AAC-ELD source path
and is not a codec control.

## Controlled device follow-up

1. Compare the patch with the prior build using identical codec, bitrate, primer
   and grouping settings, first with Game Mode OFF and then the usual target.
   Record audible-event times and correlate read durations, deferrals, encoder
   gaps and host transmit timing. Avoid repeated full dumps during listening.
2. Capture the route contract and actual queue capacity once: CIE, FDK settings,
   ASC, AU sizes, HAL format, presentation counters and RTP deltas. Distinguish
   host submission from controller, radio and acoustic delivery.
3. Repeat controlled pause/resume sequences. Separate first PCM availability,
   first AU enqueue, data-ready notification and first transmit; measure primer
   and upstream PCM latency independently.
4. Keep VBR and multi-AU comparisons separate. Validate encoder bounds offline
   before VBR testing; retain the now-validated repeated AU headers if testing
   grouping. Neither experiment should obscure whether the shared-path fixes
   themselves improve long-session behavior.
