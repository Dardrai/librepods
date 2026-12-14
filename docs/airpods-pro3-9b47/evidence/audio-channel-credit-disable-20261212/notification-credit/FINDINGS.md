# Correction notification credit follows lower completion

This **12 December 2026** package closes the selected credit-rearm callback
route for ordinary client `0x6d`, internal channel **6**, selector **5** and the
previously produced 16-byte correction payload. Original registration, selected
connection-field storage, completion dispatch, callback lookup and credit store
execute. The carrier supplies an explicit compatible completion event; its
queue, radio and completion lifecycle are not joined into an invented success.

**Result:** both supplied completion statuses 0 and 1 restore the consumed credit
to **1**. The application callback ignores the forwarded status, payload and
length. The same setter leaves an already-set credit at 1. This is eligibility
for another report, not evidence that a host received or acknowledged this one.

## Source identity and artifacts

- Image: AirPods Pro 3 / 9B47 `rkof.bin`, **2,546,848 bytes**.
- SHA-256: `576004812545fab41dfe354e5fa24f9196e2bd751102c84ccb2b0d8e595d77dd`.
- Addresses below are file/code offsets unless marked RAM.
- [Bounded proof](bounded-proof.txt), [specification](proof-spec.json),
  [source verifier](verify_source.py), [verification receipt](verification.json),
  [finite replay](replay_notification_credit.py), [replay receipt](replay-results.json).

The source verifier covers **89 nonoverlapping regions / 1,744 selected bytes**,
66 words, 57 instruction anchors and 125 direct branch targets. All **412
observed original firmware instruction addresses** from the three finite
fixtures lie within the declared code regions. This address count is hook
coverage, not a count of retired instructions or complete firmware execution.

Bounded-proof SHA-256:

`d22a8afa00fb9dbfe052a7171b64c00a2927ca1b2229bca564c61e521f394a74`

## 1. Original registration installs both callback levels

Bootstrap `0x1261c6..0x1261ca` selects application callback table `0x240fcc`
and client `0x6d`, then calls `0xddae4`. The installed service is RAM
`0x200cbfb0`, with vtable `0x2330d0`; registration slot `+0x10` selects
`0xeff04`. That adapter first calls `0xdd980`, which copies the original seven
callback words into the registered client record.

For client `0x6d`, the 40-byte record starts at `service+0x2c`. Its identifier
is at `service+0x30`, its channel/lookup identifier at `service+0x32`, and the
copied callback table at `service+0x38`. Table slot `+0x0c` contains
**`0x142959`**, the Thumb pointer for credit callback `0x142958`.

The same registration adapter maps the three clients through the bytes of
`0x00030601`. Client `0x6d` selects channel **6**, callback descriptor
`0x233134`, and original lower registration `0x36a40`. That function installs
the descriptor at RAM `0x200524a0 + 0x18 + 12*6` and constructs the channel
queue. Descriptor slot `+0x10` is **`0x000f017d`**.

The replay executes this entire selected registration chain. It supplies the
source-backed service/vtable identity and a compatible unregistered-client
sentinel, controls the allocator and synchronization interfaces, and verifies
the actual callback copy, descriptor installation and queue construction.

Original helper `0xdda58(service, 0x6d, 6, 0)` then stores the normal channel6
lookup identifier in the client record. This selected field-store operation is
executed separately from the full connection callback and event lifecycle.
The singleton lookup manager at RAM `0x20114c3c+0x0c` is explicitly bound to
the same service; its complete bootstrap assignment is not replayed.

## 2. A lower completion reaches the registered credit callback

Source setup `0x3625e..0x36260` stores callback table `0x22b584` in an allocated
carrier object's `+0x20` field. Table slot `+0x0c` contains **`0x00036a95`**.
This store occurs after the separate service-registration call to `0x4d15c`;
the package does not claim that `0x22b584` itself is passed to that call.

The finite completion cases begin at original dispatcher `0x36a94` with status
in `r0` and a compatible completed-message record in `r1`. The selected normal
message fields are also written by the ordinary builder at
`0x373fa..0x37406`:

| Record offset | Selected field |
| --- | --- |
| `+0` | Channel byte 6 |
| `+1` | Selector byte 5 |
| `+8` | Buffer-vector cleanup interface |
| `+0x44` | Original caller payload pointer |
| `+0x48` | Payload length `u16`, 16 |

The dispatcher records channel and selector at state `+0x90/+0x91`, records a
controlled timestamp, and calls the buffer cleanup interface before looking up
the installed channel callback. It then invokes `0xf017c` with:

| Argument | Value |
| --- | --- |
| `r0` | Channel 6 |
| `r1` | Selector 5 |
| `r2` | Payload pointer from record `+0x44` |
| `r3` | Length from record `+0x48` |
| First stack word | Original completion status |
| Second stack word | 0 |

Adapter `0xf017c` adds client `0x6d` and enters `0xf0008`. The original lookup
`0xf0044 → 0xdd9ec` matches that registered client and channel, then returns
the copied callback table. `0xf0008` selects slot `+0x0c`, normalizes the status
to `status != 0`, and passes it as the fifth argument to `0x142958`.

For valid selector5, **`0x142958` uses only the selector and notification
singleton**. It reaches `0x1429ac(object, 5)` without consulting the status,
payload or length. The callback's first argument remains channel6; it is not
identified here as an ACL handle or another public Bluetooth identifier.

After the callback, the original lower dispatcher requests record deallocation
through `0x1cc93a → 0x1a1334`, then tail-calls flush scheduling
**`0x36b7c(0)`**. Both complete-dispatch fixtures stop before that scheduler's
first instruction, with no supplied scheduler return. The optional state `+8`
flush callback is absent in these fixtures.

## 3. Credit is a boolean, independent of this callback's status

The original rearm helper takes the notification guard, addresses
`object + 0x110 + 4*selector`, and stores exactly **1**. For selector5 this is
`object+0x124`. It does not increment a counter. If the credit is already
nonzero, it logs first and then performs the same store of 1.

| Finite fixture | Supplied prior credit | Completion status | Result |
| --- | ---: | ---: | --- |
| Lower completion with zero status | 0 | 0 | Original callback receives 0; credit becomes 1 |
| Lower completion with nonzero status | 0 | 1 | Original callback receives 1; credit becomes 1 |
| Installed callback called twice while already rearmed | 1 | 0 | Credit remains 1 after each invocation |

All other selector credits remain unchanged. The two full-dispatch fixtures
observe the selected cleanup interfaces exactly once and end with registry
mutex and critical-section depths zero. The third fixture calls the installed
callback directly; it does not reuse a freed record, execute cleanup twice or
assert that duplicate carrier completions form a valid message lifecycle.

There is no packet replay, queue signal or immediate retransmission in the
selected credit setter. A callback return register in the receipt is merely the
observed ABI register value; the package does not interpret it as a delivery
status. The lower meanings of supplied status 0 and 1 remain unclassified.

## 4. Explicit interfaces and limits

The preceding notification-queue replay proves that an outgoing attempt
consumes selector5 credit before reaching `0xddb18`. Its script and receipt are
pinned, and the original periodic payload receipt is pinned separately. These
new fixtures supply that compatible consumed state and a compatible completion
record. They do **not** make an unreplayed send complete successfully.

Controlled interfaces are the registry mutex, critical-section entry/exit,
allocation, timestamp, buffer cleanup, record free and notification guard.
Diagnostic output is controlled; the already-set-credit logging-only block
`0x1429d2..0x1429ee` is skipped with `r6` and `r4`, the live credit destination,
preserved. Original setter instructions and function restoration still execute.

The observed relation is **lower completion → restored eligibility**. It does
not establish a required host application ACK, prove host receipt, classify the
channel as host or inter-bud transport, identify any underlying radio ACK,
confirm physical clock correction, or establish a new host command.
The carrier's normal event producer and final wire destination remain separate
questions. Likewise, the `+0x44` pointer carried for the callback must not be
confused with proof that the lower queued payload is borrowed; the companion
transport package executes and verifies its separate payload copy.

## Reproduction

Provide the legally available pinned image and the repository's existing
evidence tree. Capstone and Unicorn are required; the recorded environment uses
Unicorn 2.1.4 and Capstone module 5.0.7. Neither program changes the image.

```bash
python verify_source.py --rkof /path/to/rkof.bin \
  --out /tmp/credit-verification.json --proof /tmp/credit-proof.txt
python replay_notification_credit.py --rkof /path/to/rkof.bin \
  --evidence-root /path/to/docs/airpods-pro3-9b47/evidence \
  --out /tmp/credit-replay.json
```

The publication allowlist is exactly the seven linked files in this directory.
It excludes the firmware, preparation helper, private paths and caches.
