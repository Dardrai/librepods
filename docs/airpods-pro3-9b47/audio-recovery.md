# Audio recovery: installed callbacks, delayed completion and target updates

This **12 December 2026** investigation continues the
[audio lifecycle trace](audio-lifecycle.md) for AirPods Pro 3 / **9B47**.
It follows the installed error recorder and disable-completion callbacks that
the earlier controlled fixtures deliberately left absent, examines the state
guard reached by a delayed tracker event, and closes the selected internal
receiver-target update route.

The later [audio ingress and recovery pass](audio-ingress-and-recovery.md)
closes the selected subscribers and original workloop scanner left outside
this pass. In particular, a successful stop disables the source and the real
scanner retains/skips its pending event; the manually delivered callback below
does not establish delivery through that gate. The later pass also identifies
ReceiveBuffer's separate controller gap-monitor branch. The receipts here
remain the original bounded experiments.

The main correction is that **completion of an outer disable request does not
establish that tracker cancellation succeeded**. With the installed callbacks
present, the bounded error sequence records the cancellation failure and can
still reach the clock manager's ordinary completion notification, while the
tracker remains in `updt` with its scheduling words cleared.

These are source-verified firmware paths and ordered executions of original
instructions with controlled external replies. They are not a live fault
capture, an asynchronous race test, or evidence that this failure caused the
reported distorted audio. The findings describe receiver behavior.

## 1. The installed reporter records errors in a diagnostic ring

The previous pass followed the reporter to a callback pointer at RAM
`0x20116a70 + 0x14` but replayed it with that pointer null. Bootstrap now closes
its installed destination: an object at RAM `0x20115f10`, with table
`0x23ec3c`, whose method at slot `+8` is **`0x128628`**.

That method writes a `CrashLog.cpp` diagnostic record. It increments the
record counter, selects a circular slot, and stores the source name, source
line, error value and timestamp. The inspected method does not retry tracker
cancellation, initialize the PI controller, or reset the PLL. Its name does
not mean that each recorded error causes a device crash.

In the controlled cancellation-error sequence, the installed recorder receives
two entries for injected status `0xe00002bc`:

| Source label | Source line | Meaning within the replay |
| --- | ---: | --- |
| `Tracker.cpp` | 896 | The tracker preoperation failed |
| `HeadsetLRSClientManager.cpp` | 499 | The enclosing manager observed the cancellation failure |

The status is deliberately supplied at the scheduler boundary. These source
labels and line values are possible diagnostic evidence to look for; they
are not errors observed on the user's earbuds.

**Evidence:** [installed reporter and completion callbacks](evidence/audio-recovery-20261212/callbacks/FINDINGS.md).

## 2. Installed disable completion can still propagate success

The installed callback at **`0x12d64c`** counts completion of the reader and
tracker operations. In the inspected source-path disable sequence, the counter
falls from two to one to zero. Reaching zero calls the registered completion
method **`0x10b1f4`**.

The following internal route is closed through its notification API boundary:

| Stage | Observed behavior in the bounded sequence |
| --- | --- |
| Tracker cancellation | The injected failure leaves tracker state `updt`; its four scheduling words are already zero |
| Error reporter | Both failures are written to the installed diagnostic ring |
| Reader/tracker completion counter | The installed completion callbacks still reduce the count to zero |
| Backend completion | Message `0x105` is queued with a zero status word and the saved request handle |
| Clock-manager action 6 | Queues internal message `0x109` |
| Clock-manager action 12 | Reaches subscriber notification API `0xfe334`, with code `7` |
| Local tracker after those calls | Remains `updt`; actual stop and PI initialization have not executed |

The enclosing source path also clears its active-owner field and marks its
stored request type inactive. This confirms that the earlier local divergence
was not merely an artifact of omitting the installed error and completion
callbacks.

The replay executes the installed message builders and action code. Queue
delivery is driven explicitly, and the corresponding state-table route is
checked independently. The operating-system scheduler and subscribers after
`0xfe334` are outside the replay. Static inspection also closes the subsequent
state-zero entry action `19`: it invalidates the backend handle with `0xffff`
and can issue notification code `6`; its body contains no tracker/PLL repair
dispatch. Its state-engine invocation is not replayed. Later listeners or
other recovery mechanisms could still act; this result does not establish a
permanent device state.

All message numbers in this section are **internal firmware messages**. They
are not new AACP commands or a host-visible success acknowledgment.

**Evidence:** [callback source proof and replay boundaries](evidence/audio-recovery-20261212/callbacks/FINDINGS.md).

## 3. A delayed event meets a state guard after cancellation

The installed tracker workloop callback at `0x141446` reaches continuation
`0x141324`. It advances the scheduled time and subtracts the previous step
from the remaining request before calling the real next-step implementation
at `0x141810`.

That next step accepts only **`updt`, `paup` and `stup`**. The whitelist is
encoded in the original instructions; a queued callback is not, by itself,
permission to schedule another correction.

Two ordered fixtures execute the original interrupt handler and tracker
callback, hold the resulting event, then run successful public
`cancelUpdateAndStop` or `cancelUpdateAndPause` before explicitly delivering
the held event. These sequences establish:

| Observation | After successful cancel-stop | After successful cancel-pause |
| --- | --- | --- |
| Tracker state before event delivery | `idle` | `paus` |
| Next-step result | State rejection `0xe00002c9` | State rejection `0xe00002c9` |
| Tracker state afterward | `idle` | `paus` |
| New tracker/LRS trigger submission | None | None |
| Trigger-register writes by the delivered workloop | None | None |

The rejected callback is not entirely inert. The outer continuation already
advanced the scheduling time: with a controlled interval of ten and zeroed
time words, the low word becomes **10,000 native units** before the state
check rejects the step. The callback then reports the state error. These
fixtures keep that reporter callback null and check the original zero-return
continuation; the installed recorder is exercised separately in section 1.

The recorded signal queue and explicit delivery order are controlled. They do
not establish that a real workloop permits this interleaving, that an event
survives every cancellation, or that a concurrent hardware race exists.

### A failed cancellation has a different later continuation

Two further fixtures inject an IRQ-disable or trigger-clear failure into the
original public cancellation path. The tracker remains `updt`, and its
request/time words are already zero. The requested stop or pause does not run.

The fixture then supplies successful hardware replies to a later presented
interrupt and delivers the original callback. With the controlled PLL
readback set to the nominal **12,288,000** and the fixture's configured caps,
the zero-remaining-request path executes update completion and changes
**`updt → runn`**, without rearming a trigger. It also executes the installed
pending-configuration callback and copies the pending configuration record to
the active one.

This is a conditional software continuation, not a recovery guarantee. It
does not complete the previously failed stop/pause request, and the fixture
does not run the enclosing owner-disable path or its completion callbacks.
In the trigger-clear failure case, IRQ disable has already succeeded; the
fixture's later presented interrupt is not proof that hardware would generate
one. Tracker completion hooks remain null in this package.
It also does not cover every non-nominal PLL readback: the downstream cap
calculation can change a zero request when the current frequency is outside
its total limit. The successful upper completion in section 2 and the delayed
event here are separate bounded sequences, not one end-to-end execution.

**Evidence:** [ordered interrupt, cancellation and workloop fixtures](evidence/audio-recovery-20261212/late-events/FINDINGS.md).

## 4. The selected target-update route does not take a lifecycle transition

The selected A2DP stream target method at **`0x103b22`** requires a non-null
sync object and a null stream pointer field at `+0xe0`. When those gates permit it, it
multiplies the supplied milliseconds by 1,000 and reaches sync method
`0x10272c`, which queues internal message **`0x111`**.

The installed route continues through distinct message and property layers:

| Layer | Target-update operation |
| --- | --- |
| Selected sync machine | Event `17`, inherited from parent states `18` or `57`, executes action `4` without a destination-state replacement |
| Clock manager | Internal message `0x103`; event `3`, inherited from parent state `1`, executes action `3` without a destination-state replacement |
| Installed implementation | `0x10afa8` reaches sequence slot `+0x148`, formatter `0x1347b0` |
| LRS property | Internal `lrsM` property `0x207` reaches setter `0x12c5bc`, writing the target at LRS `+0x1c8` |
| Target getter | `0x13b486` divides the stored native value by 1,000 |

The new fixture executes the original message adapter and hierarchical state
engine for every stored sync and clock-manager state record. The target event
is handled in sync states **18–34 and 57–81**, and clock states **1–6**.
Every examined starting state remains unchanged by that event, including sync
states `19` and `66` and clock-manager paused state `5`. The corresponding
pause/resume entry or exit actions are not rerun by this target event.
Optional state-engine callbacks are null in these fixtures; the callbacks'
possible production side effects are outside this result.

A separate replay follows the installed lower implementation into the actual
LRS property store and getter, stopping before generic property bookkeeping
at `0x12c5f6`. Another bounded calculator slice exercises the
changed-target branch: it updates target word `+0x128` while retaining the
other inspected bytes in `+0x120..+0x173`, including the PI integral. This is
target-branch retention; subsequent normal calculations can still evolve the
controller state.

These are internal API, event and property routes. The
[later active-target follow-up](audio-start-and-targets.md#1-receivebuffer-has-a-separate-active-target-route)
connects the normalized ReceiveBuffer handler to this method and the LRS target
store, through the installed audio callback and matching-stream lookup. That
follow-up also distinguishes the peer-storage range check from the common tail.
Synthetic starting states and explicitly delivered messages do not establish
which states or orderings occur during the user's session.

**Evidence:** [selected target update, original state-engine replay and calculator branch](evidence/audio-recovery-20261212/target-update/FINDINGS.md).

## 5. Interpretation for diagnostics

Keep the following observations separate when analyzing a recovery sequence:

1. The lower-level cancellation status.
2. The tracker state and its remaining request/time words.
3. Whether actual tracker stop or initialization ran.
4. The outer completion counter and message status.
5. Any later clock subscriber or stream-manager action.
6. Whether a change only updates the target or actually enters a lifecycle
   transition.

A higher-level completion alone cannot distinguish the successful-stop and
cancellation-error paths documented here. Conversely, these controlled error
paths do not establish that the user's audio fault involves a failed hardware
clear. The unresolved host playback mapping and an actual device trace remain
necessary before changing recovery behavior in LibrePods.

The original [lifecycle evidence](evidence/audio-lifecycle-20261211/README.md)
remains unchanged and reproducible. The
[new evidence bundle](evidence/audio-recovery-20261212/README.md) records the
additional closures and the still-open boundaries.

## 6. Continue from these boundaries

The next host-ingress pass should identify the producers of the stream API
and actual Start/Suspend/Close/Abort events. An exploratory lead from this pass
is the BT audio callback table at `0x238fc0`, copied into interfaces around
`0x111bd4..0x111c2e`. That lead is not part of this package's verified wire
mapping and should be pinned before assigning callbacks to AVDTP commands.

The recovery continuation should follow clock notifications in namespace
`0x4354`, especially codes `7` and `6`, into their real subscribers. The event
ordering question then needs the workloop's queue, cancellation and coalescing
rules. Neither a presented callback nor the absence of a local reset call
settles those downstream effects.

For a device investigation, the useful missing evidence is the original
cancellation status and a matching state/notification sequence during the
reported fault. The current pass supplies exact places to investigate; it
does not supply a verified new recovery command or firmware fix.
