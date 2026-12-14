# AirPods Pro 3 / 9B47 protocol research

This collection covers a specific firmware revision. It combines packet
captures, host code, firmware analysis and offline replay. See
[evidence levels](#evidence-levels) for the limits of each method.
For current LibrePods behavior, start with the
[Android protocol reference](../../android/PROTOCOL.md).

| Question | Application behavior | Supporting research |
| --- | --- | --- |
| Why do only five sensor services appear? | [Service discovery](../protocol/sensors.md#discovery) | [Fast Connect and primary changes](capture-findings.md) |
| What does a stem report mean? | [Inputs and gestures](../../android/PROTOCOL.md#stem-controls-without-media-playback) | [Raw and classified input](stem-input.md) |
| How can I tell if a bud is in an ear? | [Sensor readings](../protocol/sensors.md) | [In-ear detection](ied-diagnostics.md) |
| What happens after a pause or handoff? | [Game Mode recovery](../../android/GAME-MODE.md) | [Receiver lifecycle](audio-lifecycle.md) and [buffer targets](audio-start-and-targets.md) |
| What can a playback report prove? | [Telemetry](../protocol/telemetry.md) | [Report transport](audio-transport.md) and [activation](audio-enablement.md) |
| How does Charge to Full work? | [Case controls](../protocol/case.md) | [Charging override](charging-override.md) |

The [implementation opportunities](implementation-opportunities.md) analysis
compares an earlier Android revision. Use the linked application guides
above to check what the current build implements.

## Reading guide

| Reference | Contents |
| --- | --- |
| [UTP carrier, local completion and graph stage](audio-utp-carrier-and-completion.md) | Three ordinary drain controls, two type4/service16 carrier controls, two local completion-event controls and three pmgr/graph controls; peer/session selection and LRS configuration removal remain open |
| [Correction channel, completion credit and PLL disable](audio-channel-credit-and-pll-disable.md) | Three original service/channel controls, three registration/completion-credit controls and four actual PLL-disable/graph controls; its carrier and pmgr boundaries are advanced by the later pass |
| [LRS reset, PLL preparation and notifications](audio-reset-pll-notifications.md) | Twelve reset controls through `lrs0` to the next `audp` disable, five actual PLL encoding controls and five copied-notification/credit controls stopping at outgoing transport |
| [LRS service and periodic update](audio-service-and-periodic-update.md) | Six shared-LRS disable controls, nine ordinary PI/history/notification/step controls, and Android closure/MTIC contract corrections; its generic-reset boundary is advanced by the later pass |
| [Audio teardown and completion ordering](audio-teardown-and-ordering.md) | Seven retained-completion ordering fixtures, eight ST5 context/notification fixtures, and four last-LP graph/vote fixtures; production ordering, policy delivery and exclusive lower-service effects remain bounded |
| [Audio targets and restart](audio-start-and-targets.md) | ReceiveBuffer common-tail active propagation and upper-bound asymmetry, selected START policy/create paths, local restart with retained pending work, and further Bluetooth-clock completion gates |
| [Audio ingress and recovery](audio-ingress-and-recovery.md) | Raw AVDTP stop ingress and START policy boundary, real workloop coalescing/enable gates, selected teardown subscribers and internal FC35 gap-monitor behavior |
| [Audio recovery](audio-recovery.md) | Installed error recorder and disable-completion callbacks, delayed event state guards, controlled cancellation-error continuation, target-update routing and remaining host boundaries |
| [Audio lifecycle](audio-lifecycle.md) | Installed stream-to-clock route, pending pause/stop cancellation, PI retention, ordinary PLL-zero versus local reset, scheduler failure boundaries and DSP effective-state/reset rules |
| [Clock and sensor follow-up](clock-and-sensor-followup.md) | Tracker step/total limits and PLL/ASRC selector, initialized PLL baseline and encoder endpoint, reset errors, ULLA/ULLA Lite mode producer, SCM source metadata and adjustable header clock |
| [11 December corrections](protocol-corrections.md) | Rechecked control ingress/validation, local dispatch coverage, mode-dependent MTIC fields and completed Neo field provenance |
| [Stem input](stem-input.md) | Classified gestures versus numeric telemetry, control-channel experiments, exact provider binding, feature GET/SET sequence, report layouts, signed fields and cleanup |
| [Capture findings](capture-findings.md) | Progress from service discovery to raw delivery, both physical stems in separate sessions, swipe direction, marker corrections, duplicate routes, analytics and validation boundaries |
| [IED and diagnostics](ied-diagnostics.md) | Automatic wear-state events, D9 reads, E9/EA collection, report 0x0d, retained/empty statistics, state-dependent source policy, diagnostic hints and driver rings |
| [Off-ear controls](off-ear-controls.md) | Continued tabletop telemetry, separate Neo recognition/rate controls, IED injection and motion-output boundaries, unresolved restoration, and the implemented Android no-playback control gate |
| [Audio runtime](audio-runtime.md) | Source-clock correction and reset scopes, decoder statistics lifecycle and histogram meanings, microphone batching, and internal controller read semantics |
| [Audio telemetry transport](audio-transport.md) | Installed MTIC audio-quality exporter, mode-dependent layout, iOS UARP/AACP bridge, captured asset transfers, peer eligibility, and separate legacy/controller diagnostics |
| [Audio telemetry enablement](audio-enablement.md) | Device ID SDP gate, stream-teardown snapshot trigger, state-dependent MTIC solicitation, historical discard audit, and current optional diagnostic retention/interpretation limits |
| [Host features](host-features.md) | Camera capability and unresolved activation, Intel/ARM host findings, raw-gesture API behavior, audio-route distinctions and pinned binary evidence |
| [Implementation opportunities](implementation-opportunities.md) | Pinned app baseline, selective gesture ownership and native-action suppression, camera integration, charging reasons, temporary charging-window research and logical-service closure |
| [Temporary full charge](charging-override.md) | Unix clock and Apple payload writer, paired DEOC/OBC operations, unchanged normal preference, actual firmware policy replays, expiry and device-test boundaries |
| [Evidence files](evidence/README.md) | Redacted machine-readable summaries, trace data, reproducible figure and provenance |

The repository's [AACP opcode index](../opcodes.md) and
[control-command reference](../control_commands.md) link the relevant message
names to these details. Existing [Android protocol contracts](../../android/PROTOCOL.md)
and the shared [motion sensor contract](../../android/SENSOR-PROTOCOL.md) describe
implemented application behavior. Their motion schemas and subscription rules
must not be silently replaced with the separate stem layouts documented here.

## Established results

| Finding | Evidence boundary |
| --- | --- |
| Button Send Mode can forward classified swipes on Android | Marked left/right events using control `0x05`; this is separate from continuous sensor data |
| A twenty-service catalog is exposed in the tested prime/reconnect sessions | Exact captured descriptors and dynamic IDs; opcode `0x45` is not established as the sole cause or a universally sufficient unlock |
| Raw stem input needs a separate driver-forwarding gate in the tested setup | Baseline `drvcomm` feature `0x82 = 0`; enabling forwarding produced actual input, and subsequent GET readback confirmed `1` in two successful sessions |
| Touch, squeeze, hold and swipe telemetry works on both stems separately | Right-responsive A3063 / location 1 session, then left-responsive A3064 / location 2 session; physical side is grounded in marked actions |
| Swipe trajectory orientation agrees across the two stems | All six right and 21 left classified swipes agree; the scale is an uncalibrated internal value, not distance |
| Native Neo and neorelay are duplicate delivery routes in these captures | Byte-equivalent report payloads after their ID byte; two services do not establish two simultaneous physical streams |
| Internal Neo codes 2 and 4 have firmware-derived names | Named RTPF completion paths establish DoubleClick and TripleClick; the raw captures still lack those values. RKOF maps them to AACP events 6 and 7 |
| Neo report 01 carries separately sourced header and input-frame words | Bytes 2–9 come from an adjustable dispatch clock; bytes 12–19 preserve normalized SCM channel-1 metadata reused on channel-0 completion. A shared timebase or latency calculation is not established |
| Processed force and baseline are signed 16-bit fields | Firmware producers, sign-extending loads, serializers and literal capture bytes |
| Analytics carries event-associated diagnostics | All 39 reports correlate with the active provider's classifications across both sessions; hold analytics arrives with release |
| IED state is available through both passive events and a manual query | Probe 0.1.8 native events and D9 replies agree with user-reported in-ear and tabletop configurations; detailed state and hint are separate fields |
| Native IED statistics can be populated or empty despite a valid response | Two successful E9/EA exchanges produce report 0x0d; tabletop extrema retain reset seeds, while B moments can retain earlier collection history |
| IED collection does not force its input sources on | The pinned TABLETOP policy requests Kadabra StopScan and disables acceptance by the IED acceleration adapter; E9 does not override this policy |
| Tabletop telemetry can continue with inactive Neo processing | T018 native force changes from 60 to 1 report/s with advancing device clock/counter and 59 reports after TABLETOP; no timestamped removal marker or off-ear motion proof |
| Neo rate and classified-output activation are separate | C0 gates automatic updates and DE=2 enables recognition/output; D0=4 alone only changes scan policy. C0 clear has no immediate natural-state resync; no off-ear override was sent or implemented |
| Driver feature 83 exposes internal communication rings | Two complete native snapshots match firmware capacity initializers; these are non-atomic processor diagnostics, not audio-latency or RF counters |
| A2DP target changes feed a stateful source-clock controller | The traced PI calculation retains its integral across target changes; this is firmware behaviour, not a new stability defect or measured convergence time |
| Ordinary periodic dispatch preserves distinct correction stages | Nine fixtures connect original PI calculation, history, notification, limits and arm. Raw zero remains zero in history but becomes request one under selected nominal inputs; raw/notification 486 can produce first step 122. The counter hint retains the integral |
| Ordinary correction reaches the concrete PLL encoder | Five nominal-input fixtures execute actual initialization/readback/preparation and carry the real address/word into original submission; register programming and physical correction are not inferred |
| Correction notifications use UTP over AAP logical service16 | Earlier copied queues and channel6 registration now continue through ordinary drains and type4/service16 framing: `04 00 10 00 03 00 06 05` plus the sixteen-byte payload at the lower L2CAP input. Cold source selects PSM0x1001; peer identity and delivery remain open |
| Notification credit can follow local capacity or local send error | Two event continuations execute the actual zero-status producer or posted error wrapper through registered callbacks to credit1. Earlier controls establish status-independent rearm. This is eligibility for another attempt, not a host application ACK or receipt measurement |
| The installed source tracker has downstream total and step limits | Closed PLL/ASRC setup profiles select different native frequency caps; this does not map them to Game Mode or prove closed-loop stability |
| Tracker lifecycle has state-dependent reset scopes | Ordinary pause/resume retains the PI integral; a start cancelling a pending stop skips initialization. Internal sync pause is not yet mapped to a host Pause action |
| Cancellation and outer disable have separate failure boundaries | Scheduling words are cleared before cancellation; an error can leave the tracker updating while the outer handler clears its active path. The 11 December fixture omits installed callbacks; the 12 December follow-up checks their continuation separately |
| Installed completion callbacks can propagate success after a cancellation error | Selected continuations reach shared-stream state 40 and ST5 while the tracker remains updating, with another BT client or with the last BT client and another LP client. Later graph and ST5 fixtures trace selected downstream effects; real fault occurrence remains open |
| AVDTP stop signaling reaches the selected audio stop request | Raw single-packet SUSPEND/CLOSE/ABORT traces reach audio work operation 0x17. START's installed policy request and selected grant/create path are now traced separately; complete arbitration and stop/start execution remain open |
| Tracker stop and pause differ at the event-source enable gate | Stop disables and retains pending work, so the real scanner skips it; pause leaves the source enabled and the controlled late callback reaches the state guard. Re-enable/removal and coalescing are separately replayed |
| Local reconfiguration/start re-enables retained completion work | Original static/dynamic/start APIs reset the PI integral and enable the pending source. With no intervening new update, its original scan rejects `runn` and submits no trigger. Pause/resume retains the checked PI fields |
| A retained completion can advance a newer update's bookkeeping in a selected local ordering | Seven later fixtures include busy-error completion and zero-remaining completion while the newer LRS request stays armed. The actual scanner drains completion before periodic update when both sources are already pending; production reachability and glitch causation remain open |
| Selected ST5 lower APIs retire matching, ready application contexts before notification | Eight fixtures execute A2DP/HFP field clearing and preserve the original stream ID in queued policy `0x10c`. Mismatch/readiness controls preserve contexts; policy delivery and the actual analytics interface remain unexecuted, and checked tracker snapshots do not establish global reset behavior |
| Last-LP component idle depends on resource votes | Four fixtures execute generic graph handling. Exclusive votes stop before lower `0x1670ac` without a return; already-idle and other-votes-held controls obtain original graph success, reach LP state 0 and leave BT `0x109` pending. Other resource votes can retain `runn` while the component reaches `idle` |
| The LP resource and tracker share the lower LRS object | Later six-fixture service work binds `lrs0+0x28` and tracker `+0x218` to RAM `0x20011008`. A later disable can clear trigger/enable state while the checked tracker remains `updt`; connected cases then stop before generic reset `0x1670f6` |
| Ordinary LRS reset preserves the checked software fields and advances its resource child | Twelve controls execute reset and selected error prefixes. Connected cases commit `lrs0` to `pwrd`, retain the tracker snapshot and stop before the next audio-port disable; whole-graph completion remains open |
| The audio-port resource uses the same PLL as periodic correction | Four later controls bind `audp+0x28` to RAM `0x2001126c`, execute its ordinary no-op service slot and generic enabled-byte clearing, retain saved arithmetic/changed state, and advance the graph to `pmgr` before its native operation0x6a |
| The ordinary pmgr stage commits pwrd without running lower power loops | Three controls execute operation0x6a and the generic resource commit; connected cases commit component `pwrd`, begin `pw1 `, and stop before LRS configuration removal. Four source-installed lower references remain untouched; LP closure and physical power effects remain open |
| DSP client requests are aggregated before lifecycle notifications | The guarded effective target is the maximum requested rank with an idle floor. Downward `runn` steps to `pwrd`; a client's request change alone does not establish a decoder reset |
| PLL offsets use an initialized baseline | Repeating the same offset does not accumulate in the translator. The accepted `+1` fraction encodes to a word the shared getter decodes as zero; runtime reachability and audible effects are unproved |
| Local PLL reset status does not guarantee restoration | Its setter-failure path returns zero and leaves the changed flag unchanged; a host pause/resume route to that callback remains unproved |
| Receiver target validation is branch-specific | Control `0x0b` reads u16. Its 15–1000 check gates peer storage/controller propagation; a common-tail callback checks minimum 15 only and can apply larger values to the active target under the replayed gates. This is not an extended supported or measured latency range |
| ReceiveBuffer has distinct cached and active-target effects | The installed callback updates stream configuration before matching an active stream and reaches the actual LRS target store through selected messages. Undelivered notifications, observers and subsequent PI calculations remain separate |
| One ReceiveBuffer branch configures a controller gap monitor | Internal FC35 stores threshold/selector and clears timestamps/shared history, even for an unchanged controller value. This is separate from active-target propagation and does not make error 806F a proven reset |
| Decoder statistics have a local graph reset boundary | Notification 5 maps to `prme → runn`; the PLC histogram's final bin can count zero attempts as well as runs of eight or more. This is not a mapping of every AVDTP resume |
| One native AMP microphone construction batches four encoded units | Four 7.5 ms units represent 30 ms of source audio; the packetizer preserves partial batches. This is not measured end-to-end delay or the downlink buffer target |
| Decoder histograms have a mode-dependent MTIC export route | Installed 9B47 provider submits event `0x00110001` with a 451-byte payload; the `dwn0` branch supplies PLC/GAP histograms, while modes 4/5 select ULLA/ULLA Lite and populate shared positions differently. No native audio row has been captured |
| Audio-provider eligibility has a remote SDP input | Device ID source/vendor fields reach the Apple-pattern gate; the existing identity setting supplies an accepted pair, but initialized/cached positives and multipoint ownership prevent a universal prerequisite claim |
| The audio-quality snapshot has a stream-teardown trigger | The ordinary A2DP/HFP stop lifecycle collects before completion and reaches the exporter; a UI pause and every eventual record's freshness remain unproved |
| MTIC requests and app retention are separate requirements | Solicitation reconsiders queued metrics in an applicable state; the current session supports optional bounded raw retention and manual export. Disabled capture or copy limits can still leave content unretained |
| The current MTIC audio parser needs a producer-provenance qualification | Source at `f47e29a` recognizes the model/event/firmware/length family but labels shared fields as PLC/GAP without a collection-mode gate. Mode-4/5 evidence prevents treating those labels as confirmed histograms solely from family recognition |
| Current Android handles logical-service closure before ordinary dispatch | The exact type-2/service-4 request retires owned state before sensor delivery; the terminal response is conditional on the accepted settings socket. Physical ACL loss, reconnection and audio recovery are separate questions |
| Internal controller statistics have consuming read semantics | ACIB's `0xfe09` returns 74 data bytes then clears 108 state bytes; `0xfe0b` returns a 244-byte ring snapshot and updates pending-count accounting. A compiled AACP tunnel is traced, but its production-related gate and retail acceptance remain unobserved |
| Camera capability was already advertised | Width-aware capabilities parsing plus named Apple host consumer; that host activation trace remains incomplete. Current Android camera actions are documented separately in the app contract |
| Classified delegation bypasses a native action dispatcher | Six mask bits, per-peer storage, media/call dispatch bypass and single-press takeover's secondary multi-click suppression; separate swipe and context paths prevent a universal side-effect claim |
| A host control name is not proof of a local setter | The 9B47 callback directly returns for catalog IDs `0x1e/27/38/3f/40/41`; `0x42` returns through a common gate. This is not a whole-device absence claim |
| Battery statuses 5 and 6 have separate policy meanings | Pinned host names DEOC and OBC; status-6 support and distinct labels were implemented in pixel220. Status 0 retains a failure-context ambiguity |
| Opcode 0x59 has a persistent Unix-seconds window | Apple inner writer and 0x1B clock are resolved; an active window plus an empty OBC token produces a 100% target in bounded actual-instruction replay while retaining the normal preference. Physical charging remains untested |
| Temporary full charge involves two policies | Exact 9B47 OBC accepts prefix `01` and an unsigned millisecond duration through selector `0x20000`; zero clears its current prediction. The DEOC exception expires by time, not a proven single-charge lifecycle |

The R014/L015 raw stream averages about 60 reports per second in each continuous category.
It includes both sensor readings and internal algorithm state. Calling it raw
input does not imply every field is an ADC value, that the physical units are
known, or that these observations apply to every firmware/model.

## Evidence levels

The individual references distinguish:

1. **Firmware or host-code proof:** a pinned image, exact field serializer,
   consumer, producer, or bounded instruction range establishes an encoding or
   control path. This alone does not establish a successful hardware session.
2. **Literal wire observation:** a captured packet establishes actual transmitted
   bytes, returned values, reports and ordering. A successful write or SET status
   is separate from readback and from observed report delivery.
3. **Marked interaction correlation:** user-labelled physical actions and their
   associated signals establish empirical meanings such as side or direction.
   Marker time is not the exact instant of contact; one marker may contain several
   actions or a later correction. The later E018/T018 IED trials have user-reported
   physical setups but no markers, so they cannot establish placement timestamps.
4. **Open inference:** a plausible explanation still needing a controlled capture
   or a more complete code trace. Such conclusions remain labelled as unresolved.

Public documentation retains input hashes, firmware identities, report offsets,
capture record references and redacted derived evidence. The original private
captures and complete Apple firmware/host binaries are not included. Field offsets
include the report-ID byte unless explicitly stated otherwise. Ordinary AACP
opcodes, control identifiers, capability IDs, service IDs and HID report IDs are
different namespaces even when their numeric values coincide.

## Implementation boundaries

Use the discovered provider identities and exact reviewed descriptors. Bind work
to the current connection and descriptor generation, preserve unknown payloads,
and cancel on service retirement. Read previous feature values before changing
them; verify selector state before accessing a selected parameter. Readbacks
confirm configuration, while actual current-provider input establishes delivery.
Stop requests restoration of recorded baselines; the successful captures do not
contain final cleanup GETs proving restored state.

Report IDs and lengths must select a layout together with the provider. In
particular, relay ID `0x02` can carry Mando samples while native Neo ID `0x02`
carries force. The 35-, 70- and 94-byte touch formats have different offsets.
Preserve signed values and original bytes; do not merge independent gesture
code namespaces or count duplicate service routes as extra physical actions.

## Open questions

- Validated off-ear classified presses/swipes and a current-state restoration
  procedure for the Neo candidate; the Android no-playback fix does not establish either.
- Physical validation of the temporary full-charge sequence, including closed-case
  charging, observed 100%, expiry, another host's prediction and matching-key cancellation.
- Simultaneous raw access to both buds, and safe continuity across an active-bud
  handover within one capture.
- Physical units, calibration and absolute meaning of the touch trajectory;
  applicability to other firmware versions and models.
- Live raw observations of the now firmware-named double/triple classifier
  values and interpretation of remaining analytics fields; the physical SCM
  timestamp source, its units/reset behavior, and its relationship to the
  independently adjustable report-header clock.
- Successful START arbitration and audio-create work delivery into tracker, PLL and
  DSP reset boundaries; actual pause-button signaling, scheduler/divider behavior
  during a glitch, and reachability of the fractional encoder endpoint under the
  installed limits.
- Production reachability of the replayed local ordering in which a new update
  precedes retained completion. When both installed sources are already pending,
  the real scanner drains completion before entering periodic update; the selected local
  experiment does not establish a production race or the reported glitch's cause.
- LRS configuration removal at `0x1629a8` and the backend reached through
  `LRS+0x94`, after the now-committed `pwrd` stage starts `pw1 `; whole-graph
  and LP completion remain open. Ordinary PLL disable preserves saved
  arithmetic and its prepared/changed flag, and pmgr0x6a bypasses its power loops.
- Normal UTP service16 peer selection, session lifecycle and provider activation.
  The selected channel6 frame and type4/service16 lower input are established,
  but host versus inter-bud destination and host receipt remain open. Local
  capacity/error completion sources establish no peer-delivery metric.
- Delivery of ST5 policy `0x10c`,
  the actual analytics interface and other observers beyond the checked contexts;
  ReceiveBuffer configuration/secondary notifications, E2 and later property effects;
  the runtime gate and continuation of controller diagnostic `0x806f`.
- The complete Apple-specific camera activation/ownership sequence. LibrePods'
  implemented Android camera action is a separate host integration; advertising
  the Apple capability does not establish that sequence.
- A distinct Apple-silicon host profile. The retained Intel profile and available
  ARM code do not establish one by themselves.
- A live native MTIC audio-quality record on the user's stream, including actual
  SDP identity, the mapping of phone actions to stream teardown and shared-cache
  freshness, plus a proved collection-mode discriminator before assigning
  histogram meanings and qualification of the current parser/export labels;
  retail availability of the separate gated controller tunnel. Keep
  their distinct reset and consuming read boundaries.
- Standard LE Audio/LC3 or Vision ULLA interoperability with a non-Apple host;
  static Apple-host code is not an end-to-end implementation.

## Related audio work

The fork's [AAC-ELD integration](../../android/AAC-ELD-XPOSED.md) and
[Game Mode reference](../../android/GAME-MODE.md) document the separate audio
path. Stem report cadence, host receive gaps, and setup-to-first-report intervals
do not measure acoustic latency or establish audio stability. The host-feature
reference keeps standard LE Audio, HFP/eSCO codec extensions, A2DP and ULLA
observations separate. The [audio runtime follow-up](audio-runtime.md) records
the new bounded firmware traces and their offline evidence. The
[transport follow-up](audio-transport.md) connects the histogram exporter to
MTIC/UARP, matches the iOS bridge and reconstructs existing Mac transfers.
The [enablement follow-up](audio-enablement.md) traces the SDP producer gate,
stream-stop reporting and queue solicitation, and identifies the app retention
work needed to observe those records.
No new audio capture or APK build is implied by those findings.

The [implementation follow-up](implementation-opportunities.md) compares these
protocols with its pinned app baseline and records four source-backed evidence
groups. Its original implementation gaps are historical; consult the current
[Android contract](../../android/PROTOCOL.md) for application behavior.
