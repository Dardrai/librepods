# Correction channel, completion credits and PLL disable

This **12 December 2026** continuation advances the ordinary outgoing-notification
and audio-port boundaries from the [reset, PLL preparation and notification
pass](audio-reset-pll-notifications.md). It executes the installed outgoing
service, registers the real completion callbacks, and resolves `audp+0x28` to
the same PLL object used by periodic correction.

The immediate implementation value is a more precise recovery and telemetry
contract. **A replenished notification credit does not prove delivery, and
ordinary audio-port disable does not restore saved PLL correction state.** The
correction report now reaches an internal channel6 queue; its host versus
inter-bud destination and final wire encoding remain open. No new AACP command
or live audio fix follows from this pass.

The [evidence bundle](evidence/audio-channel-credit-disable-20261212/README.md)
contains **10 finite fixtures** using the same pinned AirPods Pro 3 / 9B47 image.
It preserves the difference between executed firmware, supplied compatible
state, controlled runtime interfaces and the next unexecuted boundary.

The later [UTP carrier and completion-source continuation](audio-utp-carrier-and-completion.md)
advances these historical boundaries: ordinary drains build the inner frame,
the carrier adds type4/service16 framing before the lower L2CAP interface, and
local availability/error events reach the credit callback. It also executes
pmgr0x6a, commits component `pwrd` and reaches LRS configuration removal in
`pw1 `. The original receipts below remain unchanged.

## 1. The outgoing notification uses internal channel 6

The prior replay stopped at `0xddb18` with local header `37 1d 03`, selector5
and a 16-byte correction payload. Source setup now binds that wrapper to service
RAM `0x200cbfb0`, installed vtable `0x2330d0`, slot `+0x14 → 0xeff50`.
Original registration maps application client **`0x6d` to channel 6**.

The old boundary-only fixture handle `0x0123` was not valid for this lower
implementation. The continuation uses the source-derived channel6 identifier.
This is an internal channel, not an assigned Bluetooth PSM or AACP opcode.

For the selected normal input, original instructions produce:

| Stage | Concrete result |
| --- | --- |
| Outgoing wrapper `0xddb18` | Channel6, selector5, local header `37 1d 03`, length16 |
| Installed adapter `0xeff50` | Translates the header into descriptor `03 13 22` |
| Channel submission `0x37300` | Builds an 80-byte internal message object |
| Logical body | Inline `06 05`, followed by the copied 16-byte correction payload |
| Channel queue | Original linked-queue append of the constructed message |
| Next boundary | Stops before flush scheduling `0x36b7c(0)`, with no supplied return |

The selected payload remains the earlier original periodic result, little-endian
words **`[215000, 0, 48, 0]`**. The resulting logical body is 18 bytes. It is not
a complete wire packet. The earlier analysis still applies: this notification
records a pre-cap request, not proof of the correction eventually programmed.

There are two distinct copies in this route. The upper notification queue owns
its inline copy. The lower message builder then allocates and copies the
16-byte segment again. Reusing the original producer storage and the later
consumer stack payload leaves the lower queued message unchanged.

Two ordinary negative controls exercise the service adapter directly:

| Supplied condition | Original lower status | Adapter result | New message |
| --- | --- | ---: | --- |
| Provider state4 | `0x0e14` | 1 | No allocation or enqueue |
| Registered channel queue absent | `0x0e1d` | 1 | No allocation or enqueue |

The positive replay stops before flush scheduling and critical-section release.
The negative controls return normally through the adapter. Neither is presented
as successful host delivery or as a completed parent notification lifecycle.

**Evidence:** [installed service, header translation and copied channel message](evidence/audio-channel-credit-disable-20261212/notification-transport/FINDINGS.md).

## 2. Lower completion restores one credit regardless of its status

The ordinary registration chain copies application callback table `0x240fcc`
for client `0x6d` and installs lower channel6 descriptor `0x233134`.
Their relevant slots are:

| Registration layer | Installed function |
| --- | --- |
| Carrier object callback table `0x22b584`, slot `+0x0c` | Lower completion dispatcher `0x36a94` |
| Channel6 descriptor `0x233134`, slot `+0x10` | Adapter `0xf017c` |
| Registered application table, slot `+0x0c` | Credit callback `0x142958` |
| Selected callback's target | Credit store `0x1429ac` |

The replay executes original client/channel registration and the selected
connection-field store. It then supplies a compatible normal completion event
at `0x36a94`; it does not invent an intervening radio transmission or a
queue-to-completion success. The complete bootstrap and carrier event producer
remain outside these fixtures.

Original lower dispatch forwards channel6, selector5, payload pointer, length16
and completion status. The adapter looks up the registered client, normalizes
the status to `status != 0`, and passes that boolean to `0x142958`.
For valid selector5, **the application callback ignores the status, payload and
length** and invokes the credit setter.

| Finite case | Initial selector5 credit | Forwarded status | Final credit |
| --- | ---: | ---: | ---: |
| Lower completion with supplied status0 | 0 | 0 | 1 |
| Lower completion with supplied status1 | 0 | 1 | 1 |
| Installed callback invoked twice while credit already1 | 1 | 0 | 1 after each invocation |

The setter stores exactly **1**, rather than incrementing a count. An already-set
credit takes a diagnostic path and still becomes1. The third control invokes
the callback directly; it does not reuse a freed message record or establish
that duplicate carrier completions are a valid lifecycle.

After the callback, the original lower dispatcher requests record release and
reaches `0x36b7c(0)`. Buffer cleanup, record free, timestamp and synchronization
are controlled interfaces; flush scheduling is the unexecuted boundary. The
selected credit setter neither repeats the previous packet nor signals an
immediate drain.

**Implementation consequence:** credit returning means that another notification
may be attempted. It must not be used as evidence that the earlier report was
received successfully. This path establishes no host application ACK requirement;
whether a lower radio/controller/peer acknowledgment precedes the completion is
still a question for the carrier trace. The meanings of the supplied lower
statuses remain unclassified.

**Evidence:** [original registration, completion status and boolean credit rearm](evidence/audio-channel-credit-disable-20261212/notification-credit/FINDINGS.md).

## 3. Audio-port disable uses the existing PLL object

Bootstrap identifies `audp+0x28` as **PLL RAM `0x2001126c`**, with installed
vtable `0x242158`. It is the same object already used in the periodic correction
path. The source binding goes through `0x1d5834 → 0x1da71c`, saves the pointer
in bootstrap storage, and writes it into `audp+0x28` at `0x1d6fa6..0x1d6fa8`.

Its ordinary service slot `+0x30 → 0x166ea8` consists of two instructions:

```asm
movs r0, #0
bx   lr
```

The generic wrapper `0x1670ac` then clears the PLL's enabled byte at `+0x11`.
The selected path performs no PLL register operation, saved-divider restore or
call to the separate reset slot `+0x34 → 0x161f08`.

| Checked PLL field | After ordinary disable |
| --- | --- |
| Enabled byte `+0x11` | 0 |
| Prepared/changed byte `+0x38` | Retains supplied1 |
| Saved arithmetic fields | Unchanged |
| PLL reset callback | Not called |
| Physical clock or power state | Not established by this path |

This replaces the preceding replay's opaque audio-service boundary with the
actual installed method and original generic bookkeeping. It does not substitute
a success for the whole audio port or resource graph.

Both inherited cancellation histories now execute through `audp`'s native
transition and reach **`pmgr` native entry `0x12d304`, operation `0x6a`**.
Execution stops before that body's first instruction, with no supplied return.

| State at the new boundary | Value |
| --- | --- |
| `lrs0` current / aggregate / component vote | `pwrd / pwrd / pwrd` |
| `audp` current / aggregate / component vote | `pwrd / pwrd / pwrd` |
| `pmgr` current / aggregate / component vote | `runn / pwrd / pwrd` |
| `lrsM` current / intermediate | `runn / pwrd` |
| LP / BT state | 5 / 16 |
| LP completion message `0x105` | Not queued |
| Tracker after selected prior cancellation error | Retains `updt` and checked history |
| Tracker after selected prior cancellation success | Retains `idle` and checked history |

**Implementation consequence:** audio-port disable is another distinct recovery
stage. It cannot be treated as a full timing reset, restored PLL baseline or
completed LP shutdown. This supports tracking the actual stop/restart boundaries
when evaluating recovery. The cause of the distortion remains open.

**Evidence:** [source-bound PLL service and connected graph continuation](evidence/audio-channel-credit-disable-20261212/audp-service/FINDINGS.md).

## 4. Verification and next useful questions

| Package | Finite fixtures | Declared regions | Selected bytes |
| --- | ---: | ---: | ---: |
| Notification service and channel queue | 3 | 147 | 3,084 |
| Notification completion and credit | 3 | 89 | 1,744 |
| Audio-port PLL disable | 4 | 24 | 494 |
| Total | **10** | **260** | **5,322** |

These region/byte totals sum declared ranges across packages and may overlap;
they do not count a unique slice of the firmware. Earlier suites are pinned
dependencies, not additional new fixtures. Each package includes bounded source,
an independent verifier, an original-instruction replay and recorded results.
The aggregate verifier checks the complete file set and 17 unique earlier-file
pins, then can reproduce all six source/replay receipts into temporary output.

The [next continuation](audio-utp-carrier-and-completion.md) resolves the normal
drain and selected carrier envelope, identifies local completion producers and
executes the ordinary pmgr transition. Its remaining transport question is
normal UTP service16 peer/session selection before any host subscription or
feedback interpretation. Its next recovery boundary is LRS configuration
removal after the committed `pwrd` stage. The concrete PLL arithmetic is already
covered; further detail there is useful when it answers a measured recovery or
clock hypothesis.
