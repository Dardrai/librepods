# Hearing settings, backup and measurements

[Android protocol reference](../../android/PROTOCOL.md) · [Classic ATT](../../android/PROTOCOL.md#android-att-access) · [Hearing bench](../../android/tools/hearing-audio-check/README.md)

A hearing edit can span a service-4 AACP report and two complete ATT
records. Keep the received bytes for **this pair and session**. Sending
an edit, reading it back, hearing a difference and verifying an acoustic
level are separate tests.

| Task | Records |
| --- | --- |
| [Enable Hearing Aid or Media Assist](#mode-transactions) | AACP `09/2C`, `09/33`, `0x53` and an unchanged fitted profile |
| [Adjust a fitting or Transparency](#att-records) | One 104-byte AHPS or CT record |
| [Change a legacy preset](#headphone-accommodations) | PME flags and curves, CT equalizer, unchanged AHPS |
| [Back up or restore](#backup-and-restore) | Both ATT records, received mode reports, optional settings |
| [Inspect hardware history](#saved-diagnostics) | ATT `A4120002` |
| [Check the room](#spl0-ambient-noise) | WX SPL0, optional silent window using ATT `A4120001` |
| [Check the seal](#acoustic-seal-check) | AACP `0x21` and a separate playback asset |

## Mode transactions

### AACP reports

`09/2C` contains enrollment then Hearing Aid enable. `02 00 00 00` denotes
an inactive, unenrolled device. Preserve enrollment. `09/33` controls the
shared assistance path. Keep it on while either clinical mode is enabled.
A malformed mode report invalidates the affected editing baseline.

A full PME frame contains 140 bytes. Offsets below count from the first
byte of the AACP frame.

| Offset | Value |
| --- | --- |
| 0–7 | `04 00 04 00 53 00 84 00`, body length 132 |
| 8 | Selector `02` |
| 9 | Voice enrollment. Preserve opaque `00` on receipt. |
| 10, 11 | Voice (Phone), Media. `01` enabled, `02` disabled. |
| 12, 44, 76, 108 | Voice left, Media left, Voice right, Media right. Each holds eight finite float32 LE values. |

Reject missing or non-finite curves. Changes to flags preserve every curve
bit. Clinical Media Assist switches both flags together. With known flags
an explicit shared Off indicates Media Assist Off even when legacy
destinations are enabled. That display rule alone cannot authorize an edit.
The separate short route property `04 00 04 00 53 00 02 00 01 01` or
`… 01 02` remains unused. Its getter and activation policy are unresolved.

### Confirmation

1. Capture the control socket and session before admission. Recheck both
   under the settings lock. Require complete live reports. Enabling also
   requires supported, enrolled identity, consistent current modes, inactive
   CT and a fresh fitted record. An older PME report cannot override a
   pending legacy edit.
2. Update the shared gate if needed. For Hearing Aid, preserve enrollment,
   change its enable flag and request Transparency on enable. For Media
   Assist, keep the listening mode and change only the two PME flags.
   Explicit Off recovery preserves the other mode. Neither path writes
   the fitting.
3. Require a newer report for every changed control or PME record. Unchanged
   current-session records can stand. Verify enrollment and curves. During
   a Hearing Aid transition only, both PME destinations off, the accessory
   can zero or restore the inactive curve block. Enabling also requires
   byte-identical fitting readback.
4. After one second without confirmation the coordinator can refresh its
   own AACP/ATT connection once, leaving audio connected. Require fresh
   complete `2C`, `33` and PME reports on the replacement. Do not repeat
   writes. Admission, transmission and verification share a 15 s deadline.
   Calls, recording, mic use or ownership loss prevent the refresh.
   Partial sends, timeouts and mismatches remain unconfirmed.

See [HearingModes](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/devices/HearingModes.kt) for the packet plan,
the per-report revisions and the narrow curve exception.

## ATT records

The [fitted profile](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/att/types/HearingAid.kt)
is exactly 104 bytes. The header accepts `02 00` (read-only) or `02 02`
(editable) followed by `60 00` or `64 00`. Write `02 02 64 00`.
All remaining fields are float32 LE.

| Field | Left offset | Right offset | Valid values |
| --- | ---: | ---: | --- |
| Eight thresholds | 4 | 52 | 0–90 |
| Amplification | 36 | 84 | −1.5 to 1.5 |
| Tone | 40 | 88 | −1 to 1 |
| Conversation Boost | 44 | 92 | Exactly 0 or 1 |
| Ambient Noise Reduction | 48 | 96 | 0–1 |
| Own Voice | 100 | shared | 0–1 |

CT also has 104 bytes. Its EQ ranges are 4–35 and 52–83. Own Voice at 100
uses 0–1, with native center 0.5. For normalized CT amplification `a` and
balance `b` in [−1, 1], compute `L = a − min(b, 0)` and `R = a + max(b, 0)`.
Clamp wire gains to [−1, 2]. Tone spans [−1, 1]. Preserve existing
per-ear gains when editing another field.

Carry the original raw baseline through the edit. Before writing, require
a match against both cache and fresh read in the same session. Preserve all
untouched bytes. For fitted readback accept the known size convention and
require the exact 100-byte body. CT must match every byte. An unchanged
original permits four additional **reads**, 75 ms apart. Any other difference
immediately retires the editing baseline. Never resubmit the write to obtain
an echo.

## Headphone Accommodations

Require fresh evidence that **both** clinical modes are off. Legacy flag
edits use the PME packet above, independent of `09/33`. A received enrollment
of `00` or `02` permits a legacy plan. Exclude `01`. The **command** uses
`02` at byte 9. The expected **report** preserves the original byte 9.
Compare the entire expected report. Two native captures matched the other
139 bytes exactly. Master Off clears both flags while the host remembers
the selected destinations per pair.

| Preset | Source and transformation |
| --- | --- |
| Balanced Tone, Vocal Range, Brightness | Slight, Moderate or Strong. All nine 128-byte stock curve blocks match iOS 27.0.1 PersonalAudio and Tahoe / Pro 3 9A348 captures. Each preset repeats the same eight values in all four arrays. |
| Audiogram | Explicit selection with a validated enrolled AHPS source. If the PTA4 difference is below 15 dB, average the ears. Otherwise use the better-PTA ear, including exactly 15 dB. PTA4 uses 500, 1000, 2000 and 4000 Hz. |

For Audiogram, copy the 8000 Hz endpoint to the legacy 10000 Hz slot.
Replace zeros in the 500–6000 Hz slots with that endpoint. Leave a zero at
250 Hz intact. Use the same vector (0–90) in all four PME curves and clamp
both CT arrays to 0–80. Preserve the other 40 CT bytes. Compare the full
source before and after the operation. AHPS stays read-only here. Unknown
curves cannot imply an Audiogram match. See
[AccommodationsAudiogram](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/devices/AccommodationsAudiogram.kt).

A named preset coordinates the PME send, CT read/write/readback and unchanged
fitting verification. Native `SENT` indicates that the local transmission
and required ATT checks passed. Only matching received PME confirms it.
Further edits can use the owned sent record on the same socket and session
with matching received and edit revisions. A fresh report, profile change,
partial failure or lost owner ends that chain. No guessed `0F` getter,
subscription replay or automatic reconnect confirms a legacy flag.
The dongle requires the [settings lease](../../android/PROTOCOL.md#dongle-settings),
a newer full PME report and CT verification when changed.

## Backup and restore

Format 1 covers AirPods Pro 3 on 9B47. Bind a snapshot to the live Bluetooth
address, pair serial and both bud serials. The current primary can change
across a reconnect. Never use a cached friendly name as proof of identity.
The app stores one plain 413-byte file per pair in its private no-backup
directory, named `hearing-original-<pair identifier>.bin`. The file contains
the following data in order.

| Bytes | Data |
| --- | --- |
| 1 + 32 | Format version and SHA-256 pair identifier |
| 104 + 104 | Fitted Hearing Aid and Custom Transparency ATT records |
| 11 + 11 | Received AACP controls `2C` and `33` |
| 140 | Received `53` PME flags, selector, enrollment and curves |
| 1 + 1 + 4 | Stem gain swipe (zero if unavailable), region presence and padded support report |
| 4 | Big-endian CRC32 of the preceding 409 bytes to detect accidental damage |

[HearingBackup](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/devices/HearingBackup.kt)
encodes 409 bytes. [HearingBackupStore](../../android/app/src/main/kotlin/me/kavishdevar/librepods/utils/HearingBackupStore.kt)
appends the checksum and publishes the file without replacing an earlier
original. The checksum detects accidental damage.

1. For save and comparison, read both ATT values twice and require stable
   control reports. Compare the complete fitting except the known size
   convention, both PME destination flags independently, enrollment, curves
   and support. Never reuse masked curves as a legacy preset.
2. For restore, verify the file, pair and reviewed live state. Require a fresh
   wear report with both buds out. Send each changed record at most once.
   Neither enrollment nor region eligibility is provisioned.
3. Confirm control changes from new reports and ATT changes by rereading.
   After editing stem gain swipe (`09/2F`), a display timeout cannot renew
   the old report. If any change remains unconfirmed, preserve the original
   and compare on a **new connection** before further edits. There is no
   atomic multi-record commit.

On an enrolled 9B47 pair, a stem gain change required a reconnect to verify.
A separate private `-PpixelAudiogramTrial=true` check varied all 16 thresholds
by 1 dB in one write, preserving other fields. All temporary values matched
after a full disconnect. The original matched after restoration and a second
disconnect. This tested storage on one pair. Region support was unavailable.
The trial defaults off and accepts only transitions between the saved original
and its exact generated variant.

## Saved diagnostics

On a direct connection, **Read saved diagnostics** requests `A4120002`
once. Keep both earbuds out of the case and pause audio and microphone use.
The app requires one readable declaration and an unchanged pair, ATT bearer,
control session and primary. It checks the model number against the family
in the live Information report. The
[version-8 parser](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/att/types/HearingDiagnostics.kt)
accepts exactly 71 bytes.

| Model | Where to read | What appears per ear |
| --- | --- | --- |
| Pro 2 Lightning (`2014`) and USB-C (`2024`) | About → Firmware update | Stored component flags |
| AirPods 4 with ANC (`201B`) | About → Firmware update | Three raw ANC values without a pass/fail interpretation |
| Pro 3 (`2027`) on 9B47 | Hearing Aid | Local history and calibration estimate |

The Pro 2 and AirPods 4 ANC paths were added after Pixel229 and tested with
simulated ATT replies. Availability on physical units still needs confirmation. These
reads leave no local history and do not grant access to hearing backups.
Standard AirPods 4 have no verified result layout.

| Offset | Meaning |
| --- | --- |
| 0 | Version 8 |
| 1, 9 | Raw u64 LE measurement timestamps. Preserve without timezone adjustment. |
| 17, 21 | u32 LE result words. General status in bits 0–2, measurement in 3–5. |
| 25–32 | ANC bytes. Only `201B` uses 27, 29, 31 for the left ear and 28, 30, 32 for the right. |
| 33, 37 | u32 LE first-use values |
| 41–70 | Opaque tail |

For products `2014`, `2024` and `2027`, component interpretation requires
nonzero timestamps and completed measurement status 0 or 1. Preserve
unknown bits. An ATT `13` response to `A4120004` with value `31` establishes
submission only. Fresh self-check evidence requires independent timestamp
changes and completion for both ears. The saved read triggers no sweep.

### Local estimate

The estimate uses the dates and eight consecutive component counts for each
physical ear, stored locally for this pair outside the hearing backup. A new
date on either side increments the shared count once, up to three. Each changed
ear increments its flagged counters up to three and clears the others. Repeated
reads preserve history. The phone rejects future, regressing and older-than-one-year
dates, contradictory repeats, and new status-1 readings that may reuse old flags.
This conservative acceptance rule differs from the iPhone's date inequality test.

At one or two observations the component threshold is one. At three it is three.
Bits 7, 8, 9, 11 or 14 on either side, or all four external microphone counters
(bits 12 and 13 on both sides) reaching threshold block a selection. Otherwise
bit 10 selects the alternate rear-vent curve independently for each ear. Fewer
than three observations or any streak of one or two calls for another measurement.
The app has no Apple cloud history, does not assume a pass for recently used
devices and never applies this estimate to audio or an audiogram.

Sensitivity (`82F6BC0A-1BCA-4873-AFC9-EC5890E3469A`) accepts one finite
float32 LE. The volume curve (`D5F96AFA-2F2C-41BB-A7E6-F54ABE6235B4`)
requires 17 finite float32 values. Neither establishes absolute SPL.

## SPL0 ambient noise

[SplNoise](../../android/core/src/main/kotlin/me/kavishdevar/librepods/core/bluetooth/aacp/SplNoise.kt) binds a single WX
descriptor by Apple identity, 57-byte maximum size and HID fingerprint.
Service numbers vary. Invalidate the reading on a provider or primary
change, invalid input or one second without fresh data.

| Offset | Field |
| --- | --- |
| 0, 1, 3, 5 | Report ID 1, u16 LE version 1, u16 sequence, `00 00 2C 00` |
| 9–40 | Eight positive finite float32 LE band powers |
| 41 | Auditory estimate, already logarithmic. Can be peer-supplied, zero when inactive or −128 when disabled. |
| 45, 49 | Instantaneous and stationary levels in dBA, already logarithmic |
| 53–56 | Outside the interpreted power and level fields |

9B47 groups bins 1, 2, 3–4, 5–8, 9–16, 17–32, 33–64 and 65–128.
Apply `10 × log10(power)` once to the powers only. The graph interpolates
between adjacent log values, repeats the final point and blends 5% previous
with 95% current. Only eight points are measured. They do not map directly
to the eight hearing thresholds.

### Room classification

**Room estimate.** Advance the classifier before display sampling. Keep
separate running fractions over 50 reports for instantaneous >25 and >33
and stationary >23 and >33. Either upper history can select High. Otherwise
either lower history can select Moderate. Use a strict >0.50 to enter a
higher level, >0.40 to hold a level or to fall from High to Moderate.
Require at least 30 updates in the current state before changing it.
Low and Moderate meet the estimated room criterion. The preview waits for
both the 3.5 s initialization time and 50 fresh observations. Reset on an
invalid reading, a gap of at least one second, session or provider changes,
and at the boundaries of each silent check. Repeated identical records with
the same sequence count as wire reports only.

**Estimated interference.** In the absence of an actual tone, LibrePods
uses a hypothetical 25 dB HL reference and the B788 normal-vent table.
This reference is a preview choice. For each of eight candidate frequencies
the estimate places each band's power in the least and most sensitive bin
of the 9B47 auditory filter. The model assumes nonnegative local energy and
negligible DC. Six or more of the last ten estimates below a 5 dB signal
margin flag that frequency. Elevated means even the lower noise estimate
triggers the flag. Possible means only the upper estimate does. These
flags never change room readiness. The bins, vent state, actual per-tone
timing and absolute acoustic calibration are unavailable during a silent
check. Do not infer a hearing threshold from these estimates.

### Silent check

The viewer passively consumes input until the user starts a check. Reserve
the current control session and read the complete fitting on `A4120005`.
Discover the independent `A4120001` mode characteristic by UUID and require
an initial read of 0. Write 1 without response, verify activation by reading
1, and send 2 once per second while checking the same owner and idle state.
The foreground window lasts at most 20 seconds. On exit, including
cancellation, request 0 on the original connection and verify it by reading
0. If the route is still eligible, compare the entire fitting in memory with
a second read. Neither the sensor check nor the import preview writes the
fitting.

Two silent Pixel checks received 205 and 207 valid reports with zero
rejects. Each confirmed mode 0 and unchanged fitting afterward. The
[private 8 kHz comparison](../../android/tools/hearing-audio-check/README.md#8-khz-comparisons-on-the-private-pixel-build)
found equal playback-indicator sequences (byte 6, 0 → 12 → 0) in ordinary
and hearing-test modes. The listener reported the second tone louder.
The order was fixed. This indicator cannot verify acoustic parity.

The test-only `IPhoneStimulusReferenceTest` compares the recovered iOS
oscillator and pulse envelope with independent numeric fixtures before
route gain and equalization. It emits no audio. The normal and occluded
rear-vent calibration curves for Pro 3 differ at every fitting frequency,
by up to 3.867 dB at 1 kHz. A stored vent flag or an SPL0 reading cannot
establish the current per-ear fit or validate the Android output path.

## Acoustic seal check

iOS 27.0.1 (24A446) uses the same `E+D-US_ML.wav` for standalone fit
and hearing setup. The file lasts 22.344 s (stereo PCM16 at 44.1 kHz).
Threshold testing uses separate pulsed tones.

On 9B47 the AACP setup header is `04 00 04 00 21 00`, then setup type 1,
operation and LE16 data length. Start and stop are operations 1 and 3 with
empty data. A successful full **incoming** result uses operation 3, length 178,
LE16 status 0 and two 88-byte records in **right, left** order. Short status
replies and a host stop are never measurements. Within each record, Float32 LE
confidence is at +0, coherence at +4 and the three seal values at +16, +20 and +24.
The decoder rejects invalid or nonpositive seal inputs. The ordinary
0x2027 score is 0.3333 times the sum of ten times each input's base-ten logarithm.

For the inspected iOS 27.0.1 defaults, either confidence below −3 suppresses
both Settings verdicts and yields hearing setup code 3. Otherwise Settings uses
score ≥ 0 independently per ear. Hearing setup assigns 3 below −9, 1 above +6
and 2 including both boundaries. The higher code wins for the pair. These are
score thresholds, independent of sound level. The app uses the standalone rule.
These scores cannot establish a calibrated output level or hearing thresholds.

### Private Pixel playback

The private preview exposes **Hearing Health → Acoustic Seal Test** for Pro 3
on Android 16 or newer. It checks the live 9B47 pair, control session, physical
wear on both sides, current owner and primary bud. The test starts only on an
explicit tap. A single verified A2DP route to this pair must be rendering silence
before the setup request. Music starts only after the positive operation 2
acknowledgement. The host checks for a successful full result during this
transaction and tries to send Stop on the same connection. Cancellation,
wear changes, focus or route loss and leaving the screen end the test.
There is no transaction ID on the wire. The transport ignores unarmed results
and uses a five-second retry delay after failure on the same socket.

For private testing only, pass `-PearTipFitWav=/absolute/path/to/E+D-US_ML.wav`
to Gradle. The build and player check length and SHA-256
`962d8504c822fd73ea905d1e7a984ab65f17f1fd124b6bb7afe8d08efc545643`.
The file stays outside source control. Ordinary builds omit the file and menu.

With `-PpixelHearingBench=true` alone, the same private route is labeled
**Hearing sensor checks**. It offers the sensor comparisons without the
seal playback action. Supplying the verified WAV as well makes both sets
of controls available under **Acoustic Seal Test**. The private checks
remain separate from the audiogram preview and the live threshold editor.

The Pixel player starts at the beginning, limits playback to six seconds,
scales samples to one eighth, ramps the edges and does not loop. Check the
track and media-volume routes. While rendering silence, set the media index
to half maximum rounded down (12/25 on the test Pixel) and verify readback.
Mute blocks the check. Restore the original index only after stopping and
only while the same route and test level remain. A manual volume change
stops the test and keeps the new setting. Playback does not enter hearing-test
mode or write a profile. Its acoustic level relative to iOS is unverified.

## What the checks established

| Host and setup | Observation | Boundary |
| --- | --- | --- |
| Pixel 7 Pro, SDK 37 | AACP and ATT opened in Basic mode. Initial stock AHPS returned `0x0E`. Apple DID, restored stock and a later Apple DID session read both 104-byte records. | A subsequent stock session failed. History and readiness varied. The captures do not establish a vendor-only rule. |
| Note8, Android 13, Pro 3 / 9A348 | Six flag edits exercised all four Phone/Media combinations. Commands had `02` at byte 9 and reports `00`. Fourteen separate fitting writes returned the same 100-byte body with the normalized size. | The listener heard Hearing Aid changes. A separate preset comparison on AAC-LC produced no reported change despite matching CT writes. |
| Windows, Pro 3 / 9A348 | With Transparency enabled, changing only the 64 CT EQ bytes produced an audible difference. A later listener also distinguished Audiogram and Brightness / Strong in continuous AAC-ELD. | The earlier PME On/Off comparison was inconclusive. The processing location remains unresolved. |
| Pixel 7 Pro, AAC-ELD | [Two comparisons](../../android/PROTOCOL.md#pixel-7-pro-aac-eld-accommodations-check-2026-10-25) yielded no reported difference. | Matching the codec cannot establish Apple host processing. |
| Pixel 10 Pro XL | The accessory zeroed unused PME curves during a Hearing Aid transition with both destinations off. A later test confirmed On and Off, six identical fitting reads and no ATT writes. | Only that inactive transition justifies the narrow confirmation exception. |

Apple's `aufx/hear` host audio unit and accessory PME are distinct paths.
The apparent effect of one setting on one host cannot identify where
another host processes music. See the [companion Note8 and Windows checks](https://github.com/Ripthulhu/ntpods/blob/main/docs/NOTE8-ATT-WRITES-2026-10-24.md)
and [preset comparison](https://github.com/Ripthulhu/ntpods/blob/main/docs/MACOS-ACCOMMODATIONS-CAPTURE-2026-10-24.md).
