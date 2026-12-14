# The selected correction frame uses UTP over AAP service16

This **12 December 2026** package follows the selected ordinary correction frame
through the installed carrier send wrapper `0x4d2f0`. It executes original
application registration, connection lookup, outer-header construction, vector
assembly, priority queues and ACL-context lookup, then stops before the lower
L2CAP send interface at `0x668c0`.

**Result:** the selected twenty-byte UTP frame is handed to the lower interface
with the four-byte outer header **`04 00 10 00`**: type4, logical service16.
The firmware names this service **UTP** and distinguishes it from service4,
named **AACP**. Cold registration source selects PSM **`0x1001`**. Sharing that
endpoint does not identify the configured peer as the phone or make the
correction selector an opcode in the ordinary service4 settings namespace.

## Source identity and evidence

- Image: AirPods Pro 3 / 9B47 `rkof.bin`, **2,546,848 bytes**.
- SHA-256: `576004812545fab41dfe354e5fa24f9196e2bd751102c84ccb2b0d8e595d77dd`.
- Code/file offsets and RAM addresses are distinguished below.
- [Bounded proof](bounded-proof.txt), [specification](proof-spec.json),
  [source verifier](verify_source.py), [verification receipt](verification.json),
  [replay](replay_notification_carrier.py), [replay receipt](replay-results.json).

The verifier covers **120 nonoverlapping regions / 3,528 selected bytes**, 76
words, 53 instruction anchors and 280 direct branch targets. All **739 observed
original instruction addresses** from the two finite fixtures are covered.
These are source hook addresses, not counts of retired instructions.

Bounded-proof SHA-256:

`2d0cf87bf2ecaf01ff13cc42e92dad2d779f251dc7698559d190ee1bda0232a9`

## 1. Service16, UTP and the shared PSM are source-bound

The normal source configuration at `0x36214..0x36246` passes callback table
RAM `0x2000b740`, logical service `0x10`, and the selected two configuration
halfwords `1, 1` into registration `0x4d15c`. The callback table comes from
initialized DATA: the descriptor at file `0x26dc60` specifies RAM base
`0x20000000`, file base `0x260000` and initialized length `0xdc28`. Thus this
table is at file `0x26b740`; its completion slot `+8` contains `0x489e9`.

Registration stores the service ID and callback table in the lower module at
RAM `0x2005df88`. Its cold branch selects **PSM `0x1001`**, then calls the
original PSM-registration functions `0x684e0` and `0x6847c`. The normal finite
send fixture instead starts with the module already initialized and active;
original application registration executes, while cold lower setup is established
by source evidence rather than a fabricated connection event.

The source name is independently visible in two places:

- The diagnostic at file `0x24d3fd` names `bt_utp_aap`.
- Common send `0x4bca0` branches on the logical service. Service4 selects
  string `AACP` at `0x24d660`; service16 selects `UTP` at `0x24d665`.

These names are retained as firmware identifiers. This package does not expand
the UTP acronym or infer a peer role from its name.

## 2. Original connection lookup selects a service-specific link

The selected carrier branch at `0x491cc..0x491f4` calls `0x4d2f0` when the
carrier object's first word is zero. Its arguments are the carrier's stored
connection identifier, frame pointer, frame length20, value1, and stack arguments
pointing to descriptor `13 22` and the fragment completion cookie. The companion
drain package executes that branch; this carrier package supplies its compatible
boundary input separately.

The finite connection identifier is **`0x00100040`**. Original lookup
`0x4cee0` matches the high halfword to registered service16 and the low halfword
to the link identifier `0x0040`; `0x4cf2c` returns the owning service record.
The first application link at module `+8` contains a synthetic six-byte address,
the link identifier at `+6`, and a supplied MTU1024 at `+8`. The common send
context at module `+0x150` is matched by the same lower identifier.

Original queue constructors create the four priority queues. Later original
ACL lookup `0x6315c` matches the synthetic address in a compatible supplied
controller list. The final lower call receives that matching context. None of
these fixtures identifies a real device, establishes a connection, or proves
that the selected configured peer is a host rather than another earbud.

## 3. The lower input has an outer service envelope

The selected frame passed to this wrapper is:

```text
03 00 06 05 d8 47 03 00 00 00 00 00 30 00 00 00 00 00 00 00
```

Its 16-byte correction content remains the earlier original periodic words
`[215000, 0, 48, 0]`. That receipt is hash-pinned. The four-byte UTP prefix matches
the companion ordinary drain replay; it is an explicit input here, not a
substituted result from an unexecuted send.

Original constructor `0x4bb14` receives outer type4, the looked-up service16,
the actual link record and descriptor. The serializer at `0x4d3ec..0x4d424`
creates the following input vector:

| Vector segment | Kind | Length | Contents |
| --- | ---: | ---: | --- |
| Outer AAP envelope | 3, inline | 4 | `04 00 10 00` |
| Existing UTP frame | 2, references supplied frame | 20 | `03 00 06 05` plus the sixteen-byte correction payload |
| Total | — | **24** | Header followed by unchanged frame |

This stage references the frame buffer; it does not add another owned copy of
those twenty bytes. The earlier upper and lower notification-copy results remain
separate. Frame lifetime through completion is not inferred from this send-prefix
fixture.

The complete 24-byte logical buffer at the lower handoff is:

```text
04 00 10 00 03 00 06 05 d8 47 03 00 00 00 00 00 30 00 00 00 00 00 00 00
```

This is the input handed to the lower L2CAP interface, **not a captured radio
packet**. Lower headers, segmentation, radio transmission and peer receipt are
outside the replay. The bytes demonstrate type4/service16 framing, not a new
type4/service4 opcode or a host-enable command.

## 4. Queueing preserves the completion linkage

The common original enqueue stores callback **`0x4cd49`** at transmit record
`+0x68`, the fragment cookie at `+0x60`, and the original frame pointer and
length at `+0x4c/+0x48`. It queues the record, selects the normal priority,
removes the original linked-list node and releases that node through the
controlled deallocator. Original ACL lookup and the remaining send prefix reach:

| Lower `0x668c0` argument | Selected value |
| --- | --- |
| `r0` | Completion callback `0x4c095` |
| `r1` | Lower identifier `0x0040` |
| `r2` | Matching compatible ACL context |
| `r3` | Transmit vector at record `+0x0c` |
| First / second stack word | 0 / 1 |

The positive fixture stops before the first instruction of `0x668c0`, with
`returned: null`. It supplies no lower acceptance or completion. The companion
completion package independently follows the callbacks from explicit source
event inputs, without claiming uninterrupted queue-to-radio execution.

The second fixture clears the supplied module-active field before the same
ordinary wrapper call. Original code returns **`0x79`** before allocating a
transmit record. The original source output and these state gates should not
be confused with a demonstrated connection to the sender.

## Controls and reproduction

Controlled interfaces are allocation, queue-node deallocation, the timestamp
and critical-section entry/exit. One diagnostic-only service16 statistics block
is skipped at `0x4bdac → 0x4be92`, preserving the checked transmit record,
common context, descriptor byte and ACL pointer in the live registers. Actual
header, vector, queue, priority and lookup instructions still execute. Invalid
input and unexpected runtime paths abort the finite replay.

The fixture's full initialization, provider activation, peer selection, link
establishment and cold PSM setup are not replayed. Initialized callback DATA is
loaded from the verified segment. The upper frame and established-link fields
remain compatible inputs. The packet shape and software behavior are version-
and path-specific; this does not establish a general live UTP subscription.

```bash
python verify_source.py --rkof /path/to/rkof.bin \
  --out /tmp/carrier-verification.json --proof /tmp/carrier-proof.txt
python replay_notification_carrier.py --rkof /path/to/rkof.bin \
  --evidence-root /path/to/docs/airpods-pro3-9b47/evidence \
  --out /tmp/carrier-replay.json
```

Capstone and Unicorn must be importable; the recorded environment uses Unicorn
2.1.4 and Capstone module5.0.7. Publication contains exactly seven files. The
private image, preparation helper, private paths and caches are excluded.
