# 9B47 audio ingress, workloop and controller evidence

This **12 December 2026** bundle supports the
[audio ingress and recovery follow-up](../../audio-ingress-and-recovery.md).
It extends, without replacing, the prior
[audio lifecycle](../audio-lifecycle-20261211/README.md) and
[audio recovery](../audio-recovery-20261212/README.md) receipts.

## Contents and bounds

| Package | Source regions | Selected bytes | Original-instruction fixtures | Result |
| --- | ---: | ---: | ---: | --- |
| [AVDTP ingress](avdtp-ingress/FINDINGS.md) | 205 | 6,660 | 76 | Registered single-packet receive parser to installed application callbacks; selected stop work and segmented list/shared-stream event paths; START policy boundary |
| [Workloop queue](workloop-queue/FINDINGS.md) | 44 | 2,688 | 10 | Real pending-bit source, construction/attachment, enable gate, scanner, coalescing, successful stop/pause and controlled failure continuations |
| [Clock subscribers](clock-subscribers/FINDINGS.md) | 109 | 6,260 | 5 | Original broker and selected registered A2DP listener; connected completion sequence to shared-stream ST5 under a remaining-client condition |
| [ReceiveBuffer controller](receive-buffer-controller/FINDINGS.md) | 42 | 3,118 | 25 | Internal FC35 command, alternate ACIB dispatch table, real connection lookup, gap-monitor configuration/history and diagnostic latch |
| **Total** | **400** | **18,726** | **116** | Counts sum the package regions; some selected source ranges overlap |

Each package contains a human-readable finding, bounded proof, machine-readable
source specification, verifier, original-instruction replay and two receipts.
The source checks and replay have different evidence levels: static branches
that are documented but not executed must retain that qualification.

## Exact private inputs

| Input | Bytes | SHA-256 |
| --- | ---: | --- |
| `rkof.bin` | 2,546,848 | `576004812545fab41dfe354e5fa24f9196e2bd751102c84ccb2b0d8e595d77dd` |
| `acib.bin` | 1,066,208 | `c40f76a92fb0afbdeb2a77a6526e7a087ccf8b548535df73f18799a603558047` |

Code and table addresses are zero-based offsets within the specified image.
RAM/MMIO addresses are explicitly identified. Hash consistency pins the input;
it is not independent Apple signature verification. Original firmware and
private captures are excluded.

## Reproduce the bundle

Verify the committed file set, receipt structure, source identities and pinned
earlier script dependencies without firmware:

```sh
python3 verify_bundle.py
```

Check all source assertions with private inputs:

```sh
python3 verify_bundle.py --rkof /path/to/rkof.bin --acib /path/to/acib.bin
```

Also rerun all 116 original-instruction fixtures:

```sh
python3 verify_bundle.py --rkof /path/to/rkof.bin --acib /path/to/acib.bin --replay
```

The bundle verifier uses Python's standard library. The source checks additionally
require Capstone; replays require Unicorn. The recorded environment uses Python
3.12, Capstone distribution 5.0.9 (module 5.0.7) and Unicorn 2.1.4. No network
or device access is required. Reproduction writes into a temporary directory
and compares with the committed receipts rather than replacing them.

The workloop replay imports the prior lifecycle `pll/replay_scheduler.py`.
The subscriber replay imports lifecycle `tracker/replay_lifecycle.py` and
`tracker/replay_routing.py`. Their exact hashes are checked before import;
they are not duplicated here. All dependencies resolve inside the repository
evidence tree. Other scratch inspectors and generators are not included.

## What these fixtures do and do not join

The AVDTP raw-payload cases stop at policy/work-submission boundaries. Separate
segments execute the installed stop callback, list dispatch and shared-stream
state table. Shared-stream table cases record action invocations without
executing their effects; their optional observer callback is absent. They do
not execute signaling responses, stream creation or complete asynchronous
teardown.

The subscriber continuation executes the original broker, registered listener
and state engines, including installed observer wrappers. Their downstream
observer interface remains controlled. This sequence begins at supplied waiting
states and does not retrospectively connect every intermediate transition from
the raw signaling case. Its other-client branch reaches ST5; its last-client
branch stops with backend work pending. Other listeners and ST5 consumers are
outside these fixtures.

The workloop cases use original constructors, source/list logic, wake word,
uncontended mutex path and one-pass scanning. Thread creation, hardware replies,
tracker guard locks and clocks are controlled. No RTK thread is launched and
no concurrent disable between the scanner check and callback is tested.

The controller cases execute RKOF payload/sender slices separately from the
ACIB dispatch/configuration. Synthetic time and packet contexts drive the gap
comparison. Diagnostic latch cases are a separate continuation, stopping before
generic error handling. Physical counter units, audio-buffer allocation,
source-clock reset and acoustic effects are not established.

These distinctions are material. Accepted host controls, submitted internal
commands, a controller success status, shared-stream ST5 and actual audible
recovery are separate observations. None of these receipts is a live fault
capture or a verified playback stability fix.
