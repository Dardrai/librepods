# Audio ingress, workloop events and controller diagnostics

This **12 December 2026** follow-up closes several boundaries left open by
the [audio recovery investigation](audio-recovery.md) in AirPods Pro 3 /
**9B47**. It follows actual AVDTP receive callbacks, executes the tracker's
real event-source gates, follows selected clock-completion subscribers, and
identifies an internal controller consumer of ReceiveBuffer control `0x0B`.

The subsequent [target and restart follow-up](audio-start-and-targets.md) adds
the installed START policy/create continuation, a local reconfiguration/start
sequence, further last-client release gates, and the direct active-target route.
It also corrects the scope of ReceiveBuffer's 15–1000 check: that check gates
the peer-property/controller branch, not every effect of the control handler.
The receipts in this earlier bundle retain their original execution boundaries.

The main results are:

- Incoming AVDTP SUSPEND, CLOSE and ABORT can reach the selected stream stop
  request through installed callbacks. START reaches an intervening policy
  callback; receipt alone does not create or start the audio stream.
- Successful tracker stop disables its event sources but retains a pending
  event. Pause leaves that source enabled. This changes which delayed
  callbacks can actually reach the state guard from the earlier replay.
- The selected completion subscribers can reach shared-stream teardown/ST5
  while an injected tracker-cancellation failure remains unresolved. The
  last Bluetooth-clock client follows a different, still-pending path.
- One ReceiveBuffer branch configures a controller packet-gap monitor through
  internal command FC35. It clears that monitor's timestamps and history even
  for an unchanged value. That is a different state boundary from the
  source-clock PI integral.

These are pinned source findings and controlled executions of original
instructions. The four investigations use separate, explicitly bounded
fixtures; they do not form one uninterrupted execution from a live phone to
sound output. No new firmware image, application behavior, device experiment
or cause of the user's audio distortion is claimed.

## 1. Actual AVDTP signaling reaches the audio stop request

The PSM `0x19` initializer installs receive callback `0x4f644`. Its
single-packet path reaches `0x4f838`, which parses the header's message type,
transaction label and signal identifier, then selects the corresponding
handler. The initialized core callback table is installed at `0x993c8`.

The new source trace and raw-payload replays establish this distinction:

| Received signal | Selected local route | Proven endpoint |
| --- | --- | --- |
| START, ID `7` | Handler `0x501b4`, callback `0x76b04`, application event `5` | Application state `0 → 1`, then a policy callback slot whose installed implementation remains unresolved |
| CLOSE, ID `8` | Callback `0x76a48`, cleanup helper to `0x77ab8` | Audio work operation `0x17`, callback `0x10f9fc` |
| SUSPEND, ID `9` | Handler `0x50488`, callback `0x76c68`, cleanup through `0x77ab8/0x77bd4` | The same selected audio stop work item |
| ABORT, ID `10` | Callback `0x76f40`, cleanup helper to `0x77ab8` | The same selected audio stop work item |

The selected stop route requires matching endpoint/application objects, the
application's enabled guard, application state byte `+0x0a == 4`, and audio
state byte `+0x5e` in `1..3`. CLOSE additionally uses an existing media channel
in the fixture. The raw cases stop at work submission, before protocol
response completion or media-channel shutdown.

The downstream stop callback uses the installed stream-list method at slot
`+0x1c → 0x105570`. That queues list message `0x102`, event `2`. The selected
list action calls A2DP stream virtual `+0x48 → 0x103afe`, then `0x104190`,
which queues shared-stream message `0x102`, event `2`.

The original shared-stream state table shows the stop event moving active
state `24` to waiting state `27`; other tested descendants in the same
region also reach `27`. Later events `29` and `30` move that waiting state
into the teardown hierarchy. Those later messages and the lower teardown
actions are not supplied by the raw AVDTP replay. State-table execution with
recorded action calls is not a full execution of every teardown action.

START has a significant boundary of its own. Application event `5` reaches
policy; the actual audio-create route waits for a separate event `6`. The
replay does not fabricate that approval or equate an accepted signaling
packet with a fresh tracker/decoder initialization.

This also leaves a distinction between protocol and user action: a music
app's Pause button, AVRCP pause, USB silence, AVDTP SUSPEND and link closure
are not interchangeable observations. The new result closes the named
incoming signaling path. It does not show which signal a host sends during a particular pause/resume sequence.

**Evidence:** [AVDTP ingress, bindings and replay boundaries](evidence/audio-ingress-20261212/avdtp-ingress/FINDINGS.md).

## 2. A pending tracker event survives disable, but the scanner skips it

The earlier late-event fixtures deliberately held a signal and invoked its
callback after cancellation. That proved the callback's state guard while
leaving real event-queue semantics open. This pass executes the actual RTK
event source and workloop scanner.

The tracker attaches its two embedded event wrappers to the supplied
workloop owner. Signaling the source sets a **single pending byte**, so
multiple signals coalesce. The tracker copies new payload data before
signaling; two signals before a scan produce one callback using the most
recent copied payload in the controlled case.

Disable does not clear pending. The scanner separately requires the source
to be enabled before delivering it:

| Ordered operation | Source state after operation | Next original scan |
| --- | --- | --- |
| Signal, then successful tracker stop | Disabled, pending remains `1` | Skips the callback and retains pending |
| Signal, then successful tracker pause | Still enabled and pending | Delivers once; the tracker state guard rejects the continuation in `paus` |
| Signal, disable, scan, then enable | Enabled with retained pending work | Requests a wake; a subsequent scan can deliver |
| Remove an enabled pending source, then add it again | Pending retained across removal | Reattachment makes the pending source eligible again |
| Two signals before one scan | One pending flag; last copied payload | One callback |

A signal presented while the source is already disabled returns mapped error
`0xe00002d8` without setting pending or waking the owner. The tracker producer
copies its payload before that rejected signal; pending retention is distinct
from accepting new signals while disabled.

Thus the earlier manually delivered callback after a successful stop was
**not proof that the real scanner delivers through a disabled source**. Its
state-guard result remains valid as a direct callback test. The actual
post-stop scanner behavior is now narrower: it skips delivery until the
source becomes eligible again. The pause ordering does reach the guard and
reports `0xe00002c9` in this controlled sequence.

Retained pending work also gives the next investigation a specific target:
what a complete later start does before enabling or scanning that source.
The current result does not establish a stale event on a live restart, nor
the timing of an interrupt during the production scheduler's critical
sections. The replay uses the real pending/list logic, wake word and
uncontended mutex path; it does not start an RTK thread or execute scheduler
contention.

**Evidence:** [event-source ownership, enable gates and coalescing](evidence/audio-ingress-20261212/workloop-queue/FINDINGS.md).

## 3. Installed completion subscribers can finish upper teardown without repairing cancellation

The preceding callback investigation ended at clock notification API
`0xfe334`. The new trace shows that this API publishes synchronously through
the broker. The selected A2DP factory registers its embedded synchronization
listener for clock namespace `0x4354`.

The listener translates clock code `7` into sync message `0x118`, event
`24`, **only if the request generation matches**. A mismatched generation
produces no queued sync event. In waiting sync state `45`, event `24` moves
to `46`; its entry action requests release of the associated Bluetooth-clock
client.

The original Bluetooth-clock action counts the other active clients. That
count changes the result:

| Fixture condition | Upper continuation | Lower tracker after injected cancellation failure |
| --- | --- | --- |
| Another Bluetooth-clock client remains active | Selected client release completes locally; sync reaches `109`, shared stream reaches terminal state `40`, and stream namespace `0x5354` emits code `5` (ST5) | Still `updt`, scheduling words zero, checked PI fields unchanged |
| This is the last active Bluetooth-clock client | Queues another backend step; replay ends at sync `46`, shared stream `39` | Still `updt`; no completed ST5 route is claimed |

The first condition now connects the original installed error recorder,
completion callbacks, clock state transitions, broker, selected listener,
Bluetooth-clock session-list operations and shared-stream completion.
Upper completion still does not establish lower cancellation success.
The success-control fixture reaches the same upper notifications with a
tracker that did reach `idle`.

Clock state-zero entry also publishes code **`6`**. That is not equivalent to
code `7`: the selected listener queues event `30` without the same generation
check. In the teardown fixture's sync state `46`, event `30` is unhandled.
In a separate waiting state `91`, it instead enters state `89` and queues a
new **type-1 clock-enable request**. That request is not delivered in this
pass, and type `1` is distinct from the source-tracker type `0` setup used by
the failure fixture. It therefore establishes neither a universal repair
nor a universally inert notification.

The sequences start from supplied, source-compatible waiting states and
explicitly deliver queued messages. The installed state-engine observer
wrappers run, but their downstream observer interface is controlled. Other
production subscribers, the last-client backend operation, ST5 consumers
and real concurrent reachability remain open.

**Evidence:** [selected clock subscribers and connected teardown sequences](evidence/audio-ingress-20261212/clock-subscribers/FINDINGS.md).

## 4. ReceiveBuffer has a separate controller gap-monitor consumer

The range-valid peer-property/controller branch first attempts peer storage. A failed
or unchanged storage result does not itself return from the enclosing
handler. A later branch, conditional on peer, descriptor and connection
lookups, constructs a six-byte internal request:

| Payload offset | Width | Source |
| ---: | ---: | --- |
| 0 | u16 LE | Connection object's first halfword |
| 2 | u16 LE | Validated ReceiveBuffer value |
| 4 | u16 LE | Descriptor halfword used as a packet selector by the controller |

RKOF submits internal operation `0x35`; its sender forms controller command
**`0xfc35`**. ACIB resolves that opcode through a separate **35-entry dispatch
table** selected for `0xfc10–0xfc9c`, rather than the main table used in the
earlier controller-statistics investigation.

The actual handler requires a valid active connection. It then configures
the selected controller slot and clears monitor state:

| State | Effect |
| --- | --- |
| Selected slot `+0xb8` | Stores the requested threshold |
| Selected slot `+0xba` | Stores the packet selector |
| Selected slot `+0xbc`, `+0xc0` | Clears matching-packet and diagnostic timing words |
| Shared history | Clears its write index and all eight eight-byte records |

**Reissuing the same valid controller value still clears this state.** There
is no equality guard in that configuration function. This is separate from
the peer-property setter's changed-value check and from the source-clock
controller's retained PI integral.

The consumer compares matching packets' unsigned low counter difference,
divided by 1000, with the stored threshold. A first matching sample only
initializes history. Equality reaches the gap branch; a different packet
selector contributes a history entry without advancing the matching-packet
timestamp. History/timestamp updates after reporting assume the error
interface returns, as supplied in the controlled replay. The counter's
software path reaches latched hardware registers,
but their physical time unit is not calibrated in this evidence. The
fixtures therefore test native-counter arithmetic rather than claiming
measured latency.

The reporting path can reach error **`0x806f`**, subject to its secondary
throttle. Its error wrapper can latch the first diagnostic and, under a
separate runtime gate, reach additional backend handling. It must not be
reduced to an inert print, or described as a demonstrated reset. That later
error continuation is not executed here.

This bundle closes one downstream consumer of ReceiveBuffer. The
[later active-target follow-up](audio-start-and-targets.md#1-receivebuffer-has-a-separate-active-target-route)
closes a separate route from the normalized host handler to the active LRS target
store, including its unequal range checks. The conditional internal `0xE2`
branch and physical buffer allocation remain unresolved. Repeated control writes
are not validated as a recovery method by these results.

**Evidence:** [RKOF-to-ACIB FC35 path, gap monitor and diagnostic latch](evidence/audio-ingress-20261212/receive-buffer-controller/FINDINGS.md).

## Practical consequences and remaining questions

A stop-complete notification alone cannot certify that every lower
component stopped. A pending event alone cannot establish that its callback
can run while disabled. And an accepted ReceiveBuffer value can have a
controller-monitor effect without proving that the active source-clock
target changed.

The next useful boundaries are concrete:

1. Follow START policy completion and the later event `6` into stream creation
   and initialization, then connect a complete stop/start lifecycle to the
   retained workloop pending flag.
2. Execute the last Bluetooth-clock client's backend completion and selected
   ST5 consumers, keeping other listener/observer effects separate.
3. Follow ReceiveBuffer's remaining propagation branches into active-target
   application, and trace the runtime gate and continuation of error `0x806f`.
4. Compare these source paths with a timestamped capture of the user's
   actual distorted-audio recovery sequence. Firmware reachability and
   acoustic causation are different evidence levels.

The [evidence bundle](evidence/audio-ingress-20261212/README.md) contains exact
input hashes, bounded source, original-instruction replay programs and their
receipts. Full firmware and private captures are excluded. Prior receipts
remain unchanged; the distinctions above refine the claims that can be made
from them.
