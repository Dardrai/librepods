# AAC-ELD RTP capture checks

These tools inspect the Pixel's existing HCI H4 btsnoop records. They write
packet metadata; they do not save audio. `watch_rtp.py --file` accepts existing
H4 btsnoop files, not a Mac USB pcapng recording. It deliberately does not
reassemble fragmented ACL packets or invent neighboring packets across files.
Filtered records can still provide outer RTP headers when their audio is absent.
Overlapping captures of the same packet pair are combined when their observed
fields agree. Known fields fill missing ones, and full payload coverage is kept
when any compatible copy has it. Contradictory observations remain separate and
make the affected trial inconclusive; the checker does not select a convenient
copy or ignore a conflict on the packet completing the following second.

```sh
python3 android/tools/pixel-rtp-trial/watch_rtp.py --file capture.btsnoop --out wire.tsv
python3 -I -m unittest discover -s android/tools/pixel-rtp-trial
```

Run these commands from the repository root.
For live trial commands, see [GAME-MODE.md](../../GAME-MODE.md).

## Framing and continuity

The supported Classic AAC-ELD layout repeats a four-byte `Bseq + 1size` header
before each AU, for one, two or three AUs in a packet. Synthetic tests include
the header and length patterns checked in the December 2026 Tahoe capture;
their coded bytes are zeros. No private capture, audio or device identifiers
are checked in.

The first thirteen TSV columns retain their existing meaning. In particular,
`au` and `au_step` contain the raw twelve-bit header counter and its modulo-4096
advance. Native trial counters use that representation. The additional
`receiver_au` and `receiver_au_step` use the lower eleven bits and modulo 2048,
matching the independently inspected 9B47 receiver. A raw header can therefore
carry a value above 2047 without a receiver continuity gap.

| Column | Meaning |
| --- | --- |
| `previous_au_count`, `au_count` | AU counts established from all repeated headers and their declared bounds. Blank if the capture cannot establish the complete layout. |
| `previous_au_valid`, `au_valid` | `1`: all headers fit the declared payload; `0`: invalid or unsupported framing was observed; blank: required header bytes were not captured. This does not validate the compressed audio. |
| `previous_au_single`, `au_single` | Whether the first observed valid header accounts for the complete declared payload. `0` rules out a valid single-AU layout even if later headers are filtered out. |
| `au_complete` | Whether the complete current RTP payload was captured. Header layout can be known even when the final AU's coded bytes were filtered out. |
| `au_internal_gaps` | Nonconsecutive modulo-2048 AU counters inside the current packet. Blank until the full header layout is known. |
| `receiver_au_step` | Advance from the previous packet's first AU to the current packet's first AU, modulo 2048. A normal triple-to-pair transition advances by three. |
| `timestamp_samples_match` | Timestamp difference equals `480 × previous_au_count`. |
| `timestamp_media_ms_match` | Timestamp difference is within two integer ticks of `10 × previous_au_count`. |
| `timestamp_host_ms_match` | Timestamp difference, interpreted as milliseconds, is within 2 ms of the observed host packet interval. |

The sample and media-millisecond comparisons require consecutive outer packet
numbers, complete valid header layouts, no internal AU gap, and the expected
receiver AU advance. They remain blank when that evidence is absent. The host
interval comparison only needs full timestamp fields and the observed interval.
These are consistency flags, not proof of the receiver's current clock mode.
The comparisons assume the observed 48 kHz, 480-sample AAC-ELD profile.
Host scheduling can alter a packet's observed interval; a single edge need not
identify a clock convention. Neither timestamp convention measures acoustic
latency or the receiver's buffer occupancy.

The packet span and counter continuity concern host submissions. A sequence
discontinuity does not identify radio loss, an intentional producer-wait skip,
a discarded encoded AU or a capture problem by itself. A short continuous
window does not establish long-session listening stability.

## Controlled trial assessment

`assess_rtp.py` checks the existing **single-AU, 480-sample timestamp** trial.
It does not reinterpret paired/triple Mac traffic as that experiment. If the
wire metadata establishes another grouping or malformed headers, the trial
cannot pass. Filtered or older TSVs retain an explicit unknown result rather
than claiming their AU layout was verified.
An invalid tag in a partial AU header is already a malformed observation even
when the remaining size bytes were filtered out.

For compatibility, the overall trial can still pass with unknown layout or
inner/timestamp fields when the native trial and available outer-header evidence
match. Inspect the individual result fields: such a pass is not complete AAC
wire validation. An observed contradiction always rejects the trial.
In particular, an incorrect captured timestamp step rejects the trial even if
the AU counter is missing, and an incorrect AU step rejects it when the
timestamp is missing.

The following second must retain consecutive outer headers and, when captured,
ordinary raw AU and sample-tick progression. A second with observed inner-AU or
timestamp discontinuities no longer passes on outer sequence numbers alone.
These checks do not claim that the AirPods accepted or rendered the audio.
