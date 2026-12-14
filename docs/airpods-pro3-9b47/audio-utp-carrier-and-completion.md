# Correction reports: UTP carrier, local completion and the next graph stage

This **12 December 2026** continuation follows the [channel, credit and
PLL-disable pass](audio-channel-credit-and-pll-disable.md). The selected ordinary
correction report now reaches an identified carrier: **UTP over AAP logical
service `0x10`, with outer type 4**. Original instructions assemble the 24-byte
input to the lower L2CAP send interface. Cold registration source selects PSM
`0x1001`; the configured peer's host versus inter-bud role remains unresolved.

The completion investigation also identifies actual local status producers.
**Local queue availability can produce status zero, and a local send error can
restore the same report credit.** Credit therefore measures eligibility for
another report, rather than successful receipt by the phone. Separately, the
ordinary `pmgr` operation commits the component's `pwrd` stage and advances to
an LRS configuration-removal request in the next `pw1 ` stage.

For our implementation, this supplies a concrete envelope to recognize in
future captures, prevents a wrong service-4 opcode or ACK interpretation, and
locates the next recovery boundary. It does not yet justify a host subscription
command, a sender timing adjustment or a claimed fix for the reported distortion.
The [evidence bundle](evidence/audio-utp-carrier-completion-20261212/README.md)
contains **10 finite fixtures** across four packages, with explicit inputs,
controlled interfaces and unexecuted boundaries recorded separately.

## 1. The ordinary drain builds a complete inner frame

The preceding positive fixture stopped before flush scheduler `0x36b7c`. The
new continuation executes that scheduler, explicitly delivers its registered
callback `0x36c6c`, runs original frame builder `0x48efc`, and explicitly delivers
the second registered callback `0x490fc`. Both callbacks clear their original
timer handles and reset their deadlines. The matching critical-section release
and scheduler mutex releases execute through the declared runtime controls.

For the selected single queued report, original code chooses complete-frame
mode 3 and creates this 20-byte inner frame:

```text
03 00 06 05 d8 47 03 00 00 00 00 00 30 00 00 00 00 00 00 00
```

The prefix is mode 3, a cleared second byte, internal channel 6 and selector 5.
The remaining sixteen bytes preserve the earlier original periodic payload
words `[215000, 0, 48, 0]`. This selected mode does not write fragment indices
into the cleared byte. Descriptor `13 22` remains metadata in the fragment
record; it is not appended to these twenty bytes.

The queue test has a narrower meaning than a carrier-state test: accessor
`0x1cf0ea` loads the queue at carrier `+0x30` and tails to the queue-count getter
`0x6e6fa`. The source's comparisons against 20 and 1 therefore concern queue
occupancy. A single queued frame takes the ordinary unaggregated path.

Original copying consumes the lower message's logical vector and advances its
cursor. A separate frame allocation retains the bytes even after the earlier
message payload is overwritten by the fixture. The two queue nodes are freed;
the channel message, fragment and frame remain live at the stop. Selector 5
credit is still zero because no completion has been delivered.

The drain stops before `0x4d2f0` with a compatible supplied composite connection
`0x00100040`, the actual frame pointer, length 20, argument 3 equal to 1, and
stack pointers to descriptor `13 22` and the fragment cookie. Additional
controls establish reuse of an already-scheduled source timer and an empty
source queue producing no carrier frame. Timer delivery is explicit; these
fixtures do not measure scheduling latency or concurrency.

**Evidence:** [normal drain, frame ownership and scheduling controls](evidence/audio-utp-carrier-completion-20261212/notification-drain/FINDINGS.md).

## 2. UTP uses logical service 16 on the common AAP transport

Source configuration passes logical service `0x10` and initialized callback
table RAM `0x2000b740` to registration `0x4d15c`. The table's file location is
verified through the image's initialized DATA descriptor, rather than an
assumed RAM subtraction. Its completion slot `+8` contains `0x489e9`.

The cold registration branch selects **PSM `0x1001`**. The finite carrier
fixture starts with a compatible already-initialized module and executes the
original application registration, connection lookup, vector construction,
priority queue and ACL-context lookup. It does not execute cold connection
establishment. Source diagnostics name the route `bt_utp_aap`, and the common
service switch distinguishes service 16, named **UTP**, from service 4, named
**AACP**. UTP is retained as the firmware's name without expanding its acronym.

These identifiers belong to different layers:

| Identifier | Meaning in the selected path |
| --- | --- |
| `0x1001` | PSM selected by the common transport's cold registration |
| Outer type 4 | Ordinary data message in that transport |
| Logical service `0x10` | Firmware-named UTP service |
| Composite `0x00100040` | Compatible fixture connection: service 16 plus lower identifier `0x0040` |
| Application client `0x6d` | Registered correction-notification client |
| Internal channel 6 | Channel selected for that client |
| Selector 5 | Correction report selector inside the channel message |

In particular, **logical service `0x10` is not service-4 smart-routing opcode
`0x0010`**. The corresponding headers begin `04 00 10 00` and `04 00 04 00`
respectively. The correction path introduces no new entry into the service-4
opcode table.

The configured link contains a synthetic peer address in the fixture. Original
lookup resolves its service-specific connection and matching ACL context, but
the supplied connection fields do not establish which real peer would receive
the report. Sharing the usual PSM does not close that question.

**Evidence:** [registration, initialized DATA, service names and connection lookup](evidence/audio-utp-carrier-completion-20261212/notification-carrier/FINDINGS.md).

## 3. The lower handoff contains a 24-byte logical buffer

The carrier continuation begins with a compatible input matching the companion
drain's output. Original constructor `0x4bb14` and the following serializer
create a four-byte inline outer header and a second vector segment that
references the existing twenty-byte frame. This stage does not make another
owned copy of the frame.

| Offset in the lower input | Width | Selected value | Interpretation |
| --- | ---: | --- | --- |
| 0 | 2 | `04 00` | Outer type 4, little-endian |
| 2 | 2 | `10 00` | Logical service 16, little-endian |
| 4 | 1 | `03` | Inner complete-frame mode 3 |
| 5 | 1 | `00` | Cleared inner-header byte in this mode |
| 6 | 1 | `06` | Internal channel 6 |
| 7 | 1 | `05` | Notification selector 5 |
| 8 | 16 | Four little-endian words `[215000, 0, 48, 0]` | Original selected periodic payload |

The resulting logical bytes are:

```text
04 00 10 00 03 00 06 05 d8 47 03 00 00 00 00 00 30 00 00 00 00 00 00 00
```

Original common enqueue preserves callback `0x4cd49`, the fragment cookie,
frame pointer and frame length in the transmit record. Its normal priority
dequeue and ACL lookup reach lower interface `0x668c0`, with callback `0x4c095`
and the 24-byte vector. Execution stops before that interface's first
instruction and supplies no return. A second fixture clears the module-active
field and obtains original error `0x79` before transmit-record allocation.

These are **bytes handed to L2CAP**, not a captured radio packet or a complete
L2CAP/HCI frame. Lower headers, segmentation, transmission and peer receipt
remain unexecuted. The aggregate verifier checks agreement between the drain's
output and the carrier's explicit input, including frame, descriptor and
connection identifier. Agreement across these finite fixtures does not turn
them into a continuous live transmission.

**Evidence:** [original outer serializer and lower boundary receipt](evidence/audio-utp-carrier-completion-20261212/notification-carrier/replay-results.json).

## 4. Local capacity and local errors both lead to credit rearm

The preceding pass executed the installed credit callback after a supplied
lower completion. This pass identifies the source-installed transport chain
that reaches it:

| Layer | Original selected callback | Role |
| --- | --- | --- |
| Pending lower-channel work | `0x66854` | Clears pending callback/vector/length and constructs status zero |
| Common transmit record | `0x4c094` | Recovers the record from the vector and calls its stored callback |
| Service lookup | `0x4cd48` | Restores service handle, frame pointer/length and fragment cookie |
| Registered UTP service | `0x489e8` | Selects the carrier callback and original channel-message cookie |
| Internal channel completion | `0x36a94` | Reaches the installed application callback and record cleanup |
| Application credit | `0x142958`, store at `0x1429ac` | Restores selector credit to one without testing completion status |

There are now two concrete local origins to distinguish.

**Local availability:** bounded source shows that the selected accepted-enqueue
result `0x19c`, under the source's stack-flag condition, posts wrapper `0x66b2c`.
A queue-capacity threshold transition can also post a wrapper reaching
`0x66854`. The latter routine itself executes the instruction setting status
zero before calling the pending callback. The selected queue source returns
`0x19c` after an accepted enqueue with remaining capacity; it does not require
proof of peer receipt for this notification.

**Local send error:** a nonzero result other than `0x19c` from the common
lower send follows a source path posting wrapper `0x4c0ce`. The selected
fixture uses `0x19a`, a result present in local pending/full conditions. The
wrapper forwards that value unchanged through the transport callbacks; the
existing adapter later normalizes it to boolean 1, and the application still
restores credit. These values are local to the identified call sites, not a
universal delivery-status dictionary.

The two finite completion cases explicitly supply source-shaped scheduled
events and compatible outstanding records. They execute the original event
wrappers, lookups, pending-field clearing where applicable, callbacks and
credit store. Earlier submission and scheduling conditions are bounded static
evidence; they are not silently joined to the carrier fixture as a completed
radio lifecycle.

| Explicit event continuation | Transport callback status | Application status | Credit |
| --- | ---: | ---: | --- |
| Local availability | Original producer creates 0 | 0 | 0 → 1 |
| Local send error | Wrapper forwards `0x19a` | 1 | 0 → 1 |

Both stop before flush scheduler `0x36b7c`, inside the channel completion.
Outer fragment cleanup, transmit-record cleanup and enclosing callback returns
remain unexecuted. Thus even a zero-status credit restoration cannot be used
as a phone-delivery counter, latency sample or command to acknowledge from the
host. The source establishes local queue feedback; lower radio acknowledgments
and production event timing remain separate questions.

**Evidence:** [completion producers, event controls and exact stop boundary](evidence/audio-utp-carrier-completion-20261212/notification-completion-source/FINDINGS.md).

## 5. The graph commits pwrd, then requests LRS configuration removal

The resource continuation executes original `pmgr` native operation `0x6a`
at `0x12d304`, after the already-executed LRS reset and actual PLL-backed
`audp` disable. It calls generic resource delegate `0x15bf18`, clears the
caller's change flag, commits the resource and returns original zero.

Bootstrap binds four actual lower power-service references. Operation `0x6a`
bypasses both their enable loop, selected by operation 1, and their disable
loop, selected by operation `0x6d`. The list remains intact and none of those
four objects executes. This establishes a resource-state commit without
asserting physical power-off.

Both connected cancellation histories now commit component state **`pwrd`**
and start the next four-byte state **`pw1 `**, including its trailing space.
The first next-stage child is `lrs0`; it requests configuration zero through
`0x1629a8`. The replay stops before that wrapper executes and supplies no
return.

| Observation at the new stop | Selected cancellation error | Selected cancellation success |
| --- | --- | --- |
| Tracker state | `updt` | `idle` |
| Component committed / next state | `pwrd / "pw1 "` | `pwrd / "pw1 "` |
| `pmgr` and `audp` current state | `pwrd` | `pwrd` |
| PLL software enabled / changed bytes | `0 / 1` | `0 / 1` |
| LP / BT state | `5 / 16` | `5 / 16` |
| LP completion `0x105` queued | No | No |

The isolated control executes an ordinary `pmgr` resource request and repeats
it. The first request commits and returns zero; the identical repeat returns
zero without reentering the native method. It does not imply component or LP
completion. No new runtime substitution is added for the `pmgr` continuation.

Static inspection of the next LRS setter reaches another backend through
`LRS+0x94`. Its binding and execution remain the next recovery question. The
saved PLL arithmetic and prior cancellation distinction remain intact at the
current stop.

**Evidence:** [pmgr operations, real lower list and graph continuation](evidence/audio-utp-carrier-completion-20261212/pmgr-service/FINDINGS.md).

## 6. Verification and implementation priorities

| Package | New finite fixtures | Declared regions | Selected bytes |
| --- | ---: | ---: | ---: |
| Notification drain | 3 | 181 | 4,188 |
| UTP carrier | 2 | 120 | 3,528 |
| Completion sources | 2 | 120 | 3,412 |
| pmgr service | 3 | 42 | 746 |
| Total | **10** | **463** | **11,874** |

Region and byte totals sum the four specifications and may overlap across
packages. Earlier suites remain hash-pinned dependencies, not additional new
fixtures. The bundle records exact source identity, bounded proofs, replay
scripts and receipts, and can reproduce all eight source/replay receipts into
temporary files without replacing the committed evidence.

The next transport priority is the **normal service-16 peer selection and
session lifecycle**: which link is selected, how the provider becomes active,
and whether this correction channel is made available to the phone. Those
facts are needed before implementing a subscription or treating the report as
host feedback. On recovery, the next boundary is **LRS configuration removal
and its `+0x94` backend**, followed by the remaining graph and LP completion.
