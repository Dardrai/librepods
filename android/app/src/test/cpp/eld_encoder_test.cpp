// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../main/cpp/eld/encoder_interface.h"
#include "../../main/cpp/eld/note8_adapter.h"
#include "../../main/cpp/eld/wire.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdlib>
#include <cstring>
#include <set>
#include <type_traits>
#include <vector>
#if LIBREPODS_RTP_TRIAL
#include "../../main/cpp/eld/pixel17_rtp_trial.h"
#include <sys/system_properties.h>
#include <unistd.h>
#endif

#ifndef ELD_TEST_PCM_BYTES
#define ELD_TEST_PCM_BYTES 2
#endif
constexpr uint32_t kTestPcmWidth = ELD_TEST_PCM_BYTES;
constexpr size_t kTestPcmBytes = 480 * 2 * kTestPcmWidth;
struct EldFdkEncoder { bool valid = true; };
namespace {
bool fail_open = false, fail_reset = false, fail_encode = false, fail_alloc = false;
bool accept = true, oversized_read = false;
bool negative_read = false, unaligned_read = false, failed_peer_read = false;
bool custom_codec = false, custom_peer = false, reject_codec = false, reject_params = false;
unsigned primer_frames = 10;
bool catch_up = false;
bool finite_clock = false;
bool pair_packets = false;
bool opportunity_arm = false;
unsigned opportunities = 0;
uint64_t opportunity_serial = 0;
uint64_t monotonic_now = 1000000, enqueue_delay_us = 0;
uint64_t pcm_read_delay_us = 0, encode_delay_us = 0;
unsigned read_clock_fault = 0;
bool incomplete_codec = false, incomplete_params = false;
unsigned empty_encodes = 0, failures = 0, reads = 0, closes = 0, zero_inputs = 0;
unsigned note8_codec_reads = 0, note8_peer_reads = 0, custom_codec_reads = 0, custom_peer_reads = 0;
size_t read_limit = kTestPcmBytes;
size_t pcm_available = SIZE_MAX;
size_t try_read_limit = kTestPcmBytes;
unsigned try_reads = 0;
bool invalid_try_read = false;
using ModelSample = std::conditional_t<kTestPcmWidth == 4, int32_t, int16_t>;
struct ProducerModel {
    static constexpr size_t capacity_frames = 480 * 64;
    std::array<uint8_t, capacity_frames * 2 * kTestPcmWidth> ring{};
    uint64_t produced = 0, consumed = 0, encoded = 0;
    static ModelSample sample(uint64_t frame) { return static_cast<ModelSample>(frame % 30000 + 1); }
    uint64_t resident() const { return produced - consumed; }
    void produce_until(uint64_t elapsed_us) {
        // One AU of initial source prefill, then an independent 48 kHz producer.
        const uint64_t target = 480 + elapsed_us * 48 / 1000;
        assert(target >= produced && target - consumed <= capacity_frames);
        for (; produced < target; ++produced) {
            const auto value = sample(produced);
            auto* frame = ring.data() + (produced % capacity_frames) * 2 * kTestPcmWidth;
            std::memcpy(frame, &value, kTestPcmWidth);
            std::memcpy(frame + kTestPcmWidth, &value, kTestPcmWidth);
        }
    }
    uint32_t read(uint8_t* out, uint32_t capacity) {
        const auto frames = std::min(uint64_t(capacity / (2 * kTestPcmWidth)), resident());
        for (uint64_t i = 0; i < frames; ++i)
            std::memcpy(out + i * 2 * kTestPcmWidth,
                        ring.data() + ((consumed + i) % capacity_frames) * 2 * kTestPcmWidth,
                        2 * kTestPcmWidth);
        consumed += frames;
        return static_cast<uint32_t>(frames * 2 * kTestPcmWidth);
    }
};
ProducerModel* producer_model = nullptr;
uint8_t cie[20]{};
std::array<uint8_t, eld::kEncoderCodecStorage> native_cie{};
std::set<void*> allocations;
std::vector<std::vector<uint8_t>> payloads;
std::vector<uint32_t> timestamps;
std::vector<uint64_t> enqueue_times;
const eld::EncoderInterface* encoder = eld::encoder_interface();
void* allocate(size_t size) {
    if (fail_alloc) return nullptr;
    void* p = std::malloc(size);
    assert(p && allocations.insert(p).second);
    return p;
}
void release(void* p) { assert(allocations.erase(p) == 1); std::free(p); }
uint32_t read_pcm(uint8_t* out, uint32_t capacity) {
    ++reads;
    monotonic_now += pcm_read_delay_us;
    if (read_clock_fault == 1) monotonic_now = 0;
    else if (read_clock_fault == 2) --monotonic_now;
    if (negative_read) return UINT32_MAX;
    if (unaligned_read) return capacity - 1;
    if (oversized_read) return capacity + 4;
    if (producer_model) return producer_model->read(out, static_cast<uint32_t>(std::min(size_t(capacity), read_limit)));
    const auto count = static_cast<uint32_t>(std::min({read_limit, size_t(capacity), pcm_available}));
    if (pcm_available != SIZE_MAX) pcm_available -= count;
    std::memset(out, 0x42, count);
    return count;
}
uint32_t try_read_pcm(eld::ReadPcm source, uint8_t* out, uint32_t capacity) {
    assert(source == read_pcm);
    ++try_reads;
    if (invalid_try_read) return capacity + 1;
    // Deliberately separate from read_pcm: its simulated blocking delay must
    // never run during an additional nonblocking recovery attempt.
    const auto limit = static_cast<uint32_t>(std::min(size_t(capacity), try_read_limit));
    if (producer_model) return producer_model->read(out, limit);
    const auto count = static_cast<uint32_t>(std::min(size_t(limit), pcm_available));
    if (pcm_available != SIZE_MAX) pcm_available -= count;
    std::memset(out, 0x42, count);
    return count;
}
bool enqueue(eld::PacketHeader* packet, size_t frames, uint32_t pcm_bytes) {
    assert((frames == 1 || (pair_packets && frames == 2)) &&
           pcm_bytes == frames * kTestPcmBytes && packet->event == 0);
    assert(packet->offset == 32 && packet->layer_specific == frames);
    assert(packet->len == frames * 14 || (frames == 1 && custom_codec && custom_peer && packet->len == 8));
    auto* data = reinterpret_cast<uint8_t*>(packet + 1);
    uint32_t timestamp = 0;
    std::memcpy(&timestamp, data, sizeof(timestamp));
    timestamps.push_back(timestamp);
    enqueue_times.push_back(monotonic_now);
    payloads.emplace_back(data + packet->offset, data + packet->offset + packet->len);
    release(packet); // Ownership transfers even on false; ASAN/double-free assertion guards it.
    monotonic_now += enqueue_delay_us;
    return accept;
}
uint64_t clock_us() { return monotonic_now; }
void clock_opportunity() {
    ++opportunities;
    const auto health=eld::encoder_status(); // Must run outside encoder mutex.
    if(opportunity_arm) {
        const uint8_t target[]={1,2,3,4,5,6};
        eld::EncoderClockAdmission admission;
        opportunity_serial=eld::encoder_clock_begin_checked(target,6,health.generation,9,22,&admission);
        assert(opportunity_serial && admission.reason==eld::EncoderClockRejection::None);
        opportunity_arm=false;
    }
}
void failed(uint64_t generation) {
    ++failures;
    const auto snapshot = eld::encoder_status(); // Recovery must run outside the encoder lock.
    assert(snapshot.failed && !snapshot.active && snapshot.generation == generation);
}
bool peer(uint8_t* out, size_t size) {
    if (size != 6) return false;
    if (failed_peer_read) { out[0] = 0xff; return false; }
    const uint8_t address[] = {1,2,3,4,5,6};
    std::memcpy(out, address, sizeof(address));
    return true;
}
int32_t api_open(EldFdkHandle*, uint32_t, uint32_t) { return 0; }
int32_t api_set(EldFdkHandle, uint32_t, uint32_t) { return 0; }
uint32_t api_get(EldFdkHandle, uint32_t) { return 0; }
int32_t api_info(EldFdkHandle, EldFdkInfo*) { return 0; }
int32_t api_encode(EldFdkHandle, const EldFdkBufDesc*, const EldFdkBufDesc*, const EldFdkInArgs*, EldFdkOutArgs*) { return 0; }
int32_t api_close(EldFdkHandle*) { return 0; }
bool native_codec_info(const void* codec, uint8_t* out, size_t size) {
    ++custom_codec_reads;
    assert(size == 45); // The Pixel source ABI copies the whole 45-byte native storage.
    if (reject_codec || codec != native_cie.data()) return false;
    if (!incomplete_codec) std::memcpy(out, native_cie.data(), native_cie.size());
    return true;
}
bool native_peer_params(const void* peer, uint16_t* mtu) {
    ++custom_peer_reads;
    if (reject_params) { *mtu = UINT16_MAX; return false; }
    if (!peer) return false;
    const auto* bytes = static_cast<const uint8_t*>(peer);
    if (bytes[0] > 1 || bytes[1] > 1) return false;
    if (!incomplete_params) *mtu = static_cast<uint16_t>(bytes[2] | uint16_t(bytes[3]) << 8);
    return true;
}
void start(uint16_t mtu = 672) {
    const eld::Note8PeerParams p{true, true, mtu};
    native_cie.fill(0xd5);
    std::memcpy(native_cie.data(), cie, sizeof(cie));
    encoder->init(&p, custom_codec ? native_cie.data() : cie, read_pcm, enqueue);
}
void send_at(uint64_t now) { monotonic_now = now; encoder->send_frames(now); }
enum class WaitAction { None, Cancel, Reset, Replace, QueueFull, EarlyReturn };
WaitAction wait_action = WaitAction::None;
unsigned wait_calls = 0;
void wait_until(uint64_t deadline_us) {
    assert(deadline_us > monotonic_now && deadline_us - monotonic_now < 10000);
    ++wait_calls;
    monotonic_now = deadline_us;
    const auto action = wait_action;
    wait_action = WaitAction::None;
    // Lifecycle callbacks can run on another thread while the source waits.
    if (action == WaitAction::EarlyReturn)
        --monotonic_now;
    else if (action == WaitAction::QueueFull)
        encoder->queue_length(12);
    else if (action == WaitAction::Cancel)
        assert(eld::encoder_clock_cancel(eld::encoder_clock_status(false).serial));
    else if (action == WaitAction::Reset)
        encoder->reset();
    else if (action == WaitAction::Replace) {
        encoder->cleanup();
        start();
    }
}
void tick(unsigned index) { send_at(1000000 + uint64_t(index) * 10000); }
void defaults() {
    fail_open = fail_reset = fail_encode = fail_alloc = oversized_read = false;
    negative_read = unaligned_read = failed_peer_read = false;
    reject_codec = reject_params = incomplete_codec = incomplete_params = false;
    accept = true;
    empty_encodes = 0;
    read_limit = kTestPcmBytes;
    try_read_limit = kTestPcmBytes;
    invalid_try_read = false;
    pcm_available = SIZE_MAX;
    producer_model = nullptr;
    enqueue_delay_us = 0;
    pcm_read_delay_us = encode_delay_us = 0;
    read_clock_fault = 0;
    pair_packets = false;
    assert(eld::make_configuration(cie, sizeof(cie)));
}
}
extern "C" int eld_fdk_open(const EldFdkApi* api, uint32_t bitrate, EldFdkEncoder** out, EldFdkConfig* cfg) {
    if (fail_open) return ELD_FDK_CONFIG;
    assert(*out == nullptr);
    *out = new EldFdkEncoder;
    *cfg = {48000,2,480,api->pcm_sample_bytes,bitrate,eld::max_au_bytes(bitrate),0,{0xf8,0xe6,0x50,0}};
    return ELD_FDK_OK;
}
extern "C" int eld_fdk_reset(EldFdkEncoder*) { return fail_reset ? ELD_FDK_CODEC : ELD_FDK_OK; }
extern "C" void eld_fdk_close(EldFdkEncoder** out) {
    if (*out) { ++closes; delete *out; *out = nullptr; }
}
template<typename Sample> int mock_encode(const Sample* pcm, size_t frames, uint8_t* out, size_t cap, size_t* bytes) {
    assert(sizeof(Sample) == kTestPcmWidth && frames == 480 && cap >= 321);
    monotonic_now += encode_delay_us;
    if (fail_encode) return ELD_FDK_CODEC;
    const bool zero = std::all_of(pcm, pcm + 960, [](auto sample) { return sample == 0; });
    if (zero) ++zero_inputs;
    else if (producer_model) {
        for (size_t i = 0; i < frames; ++i)
            for (size_t channel = 0; channel < 2; ++channel)
                assert(pcm[i * 2 + channel] == ProducerModel::sample(producer_model->encoded + i));
        producer_model->encoded += frames;
        assert(producer_model->encoded <= producer_model->consumed);
    }
    else assert(std::all_of(pcm, pcm + 960, [](auto sample) {
        return sample == (sizeof(Sample) == 4 ? 0x42424242 : 0x4242);
    }));
    *bytes = empty_encodes ? (--empty_encodes, 0) : 10;
    std::memset(out, 0x7a, *bytes);
    return ELD_FDK_OK;
}
extern "C" int eld_fdk_encode(EldFdkEncoder*, const int16_t* pcm, size_t frames, uint8_t* out, size_t cap, size_t* bytes) {
    return mock_encode(pcm, frames, out, cap, bytes);
}
extern "C" int eld_fdk_encode_q31(EldFdkEncoder*, const int32_t* pcm, size_t frames, uint8_t* out, size_t cap, size_t* bytes) {
    return mock_encode(pcm, frames, out, cap, bytes);
}
namespace eld {
#if LIBREPODS_RTP_TRIAL
std::vector<uint16_t> stamped_skips;
bool pixel17_rtp_ready() noexcept { return true; }
void pixel17_rtp_stamp(PacketHeader*, uint16_t skip, uint64_t, bool) noexcept { stamped_skips.push_back(skip); }

void rtp_trial_cases() {
    const char* policy = "log.tag.LibrePodsRtpTrial";
    const char* command = "log.tag.LibrePodsRtpArm";
    defaults(); start();
    const uint32_t generation = encoder_status().generation;
    assert(!encoder_rtp_can_adjust(generation)); // Silence primer.
    const auto lookups = test_property_lookups;
    for (unsigned i = 0; i <= 20; ++i) tick(i);
    assert(test_property_lookups == lookups);
    assert(encoder_rtp_can_adjust(generation));
    auto arm = [&](char which, uint64_t deadline) {
        test_set_property(command, std::to_string(getpid()) + ":" +
            std::to_string(encoder_status().generation) + ":" + std::to_string(deadline) + ":" + which);
    };
    auto sends = [&](unsigned t, std::initializer_list<uint16_t> expected) {
        stamped_skips.clear();
        tick(t);
        assert(stamped_skips == std::vector<uint16_t>(expected));
    };

    // Both properties can first appear after the feed starts. A paced B affects only its first AU.
    arm('B', 1600);
    for (unsigned t = 21; t < 29; ++t) sends(t, {});
    sends(29, {9});
    sends(30, {0});
    arm('C', 1600);
    for (unsigned t = 31; t < 39; ++t) sends(t, {});
    sends(39, {8}); // Same 90 ms source interval, one fewer skipped RTP number.
    sends(40, {0});
    test_set_property(policy, "on");
    sends(41, {0});
    arm('B', 1000); // Expired. Neither suppress nor inject a stall.
    sends(42, {0});
    arm('A', 1800);
    sends(43, {});
    arm('B', 1000); // A rejected command cannot cancel an already armed sample.
    for (unsigned t = 44; t < 51; ++t) sends(t, {});
    sends(51, {0});

    // A late callback with queued PCM catches up without advancing the receiver
    // a second time. No ordinary incomplete read established producer shortage.
    sends(60, {0, 0, 0, 0});
    sends(61, {0, 0, 0, 0});
    sends(62, {0, 0, 0});
    sends(63, {0});
    sends(63, {}); // Debt paid. Duplicate callback adds no packet.
    sends(64, {0});

    const auto before = encoder_status().pcm_read_calls;
    encoder->queue_length(12);
    assert(!encoder_rtp_can_adjust(generation));
    for (unsigned t = 65; t <= 68; ++t) sends(t, {});
    assert(encoder_status().pcm_read_calls == before);
    encoder->queue_length(0);
    sends(69, {0, 0, 0, 0});
    sends(70, {0, 0});
    // Even if only the local enqueue count reaches twelve during catch-up, a deferral clears the anchor.
    encoder->queue_length(10);
    sends(75, {0, 0});
    encoder->queue_length(0);
    sends(79, {0, 0, 0, 0});
    sends(80, {0, 0, 0, 0});
    sends(81, {0});

    // A missing upstream PCM frame remains a genuine supply gap.
    pcm_available = 0;
    for (unsigned t = 82; t <= 85; ++t) sends(t, {});
    pcm_available = SIZE_MAX;
    sends(86, {5});
    const uint8_t peer[] = {1, 2, 3, 4, 5, 6};
    const auto clock = encoder_clock_begin(peer, sizeof(peer), generation, 9, 22);
    assert(clock && !encoder_rtp_can_adjust(generation));
    assert(encoder_clock_cancel(clock));
    // Feeding reset consumes an outstanding one-shot, keeping the separate natural policy.
    arm('A', 2000);
    encoder->reset();
    for (unsigned t = 87; t <= 99; ++t) sends(t, {0});
    assert(!encoder_rtp_can_adjust(generation));
    sends(108, {0, 0, 0, 0});
    encoder->cleanup();

    defaults(); start();
    for (unsigned i = 0; i <= 20; ++i) tick(i);
    // Completing old partial PCM must not acquire an artificial receiver gap.
    read_limit = kTestPcmBytes / 2;
    sends(21, {});
    pcm_available = 0;
    sends(22, {}); sends(23, {});
    read_limit = kTestPcmBytes; pcm_available = SIZE_MAX;
    sends(24, {0});
    sends(25, {0});
    // A subsequent zero-read shortage on the ordinary phase remains eligible.
    pcm_available = 0;
    sends(26, {}); sends(27, {}); sends(28, {});
    pcm_available = SIZE_MAX;
    sends(29, {4});
    // Prior shortage does not license a later callback to combine backlog and
    // a skip. The retained timer debt is serviced without changing its headers.
    pcm_available = 0;
    sends(30, {}); sends(31, {});
    pcm_available = SIZE_MAX;
    sends(35, {0, 0, 0, 0});
    sends(36, {0});
    // A complete slow read is ambiguous: producer wait and lock contention
    // have the same result here, without a prior observed PCM shortage.
    pcm_read_delay_us = 40000;
    sends(37, {0});
    encoder->cleanup();

    auto warm = [&] {
        defaults(); start();
        for (unsigned i = 0; i <= 20; ++i) tick(i);
        stamped_skips.clear();
    };
    // Prior shortage cannot license current blocking work and then source
    // catch-up for the same elapsed time. Exercise both sources of work delay.
    for (bool slow_encode : {false, true}) {
        warm();
        const auto previous_timestamp = timestamps.back();
        pcm_available = 0; sends(21, {});
        pcm_available = SIZE_MAX;
        (slow_encode ? encode_delay_us : pcm_read_delay_us) = 40000;
        sends(22, {0});
        assert(monotonic_now == 1260000 && timestamps.back() == previous_timestamp + 480);
        pcm_read_delay_us = encode_delay_us = 0;
        sends(27, {0, 0, 0, 0}); // Keep normal catch-up when correction is refused.
        assert(timestamps.back() == previous_timestamp + 5 * 480);
        encoder->cleanup();
    }
    for (unsigned fault = 0; fault != 4; ++fault) {
        warm();
        pcm_available = 0;
        sends(21, {}); sends(22, {}); sends(23, {});
        pcm_available = SIZE_MAX;
        if (fault == 0) read_clock_fault = 2; // The ready sample goes backwards.
        if (fault == 1) { // A zero entry sample cannot become valid by a later read.
            monotonic_now = 0; pcm_read_delay_us = 1240000;
        } else monotonic_now = fault == 2 ? 1239999 : fault == 3 ? 1280000 : 1240000;
        stamped_skips.clear();
        encoder->send_frames(1240000);
        // Entry must not precede the supplied tick or conceal a delayed callback.
        assert(stamped_skips == std::vector<uint16_t>{0});
        encoder->cleanup();
    }
    // An invalid controlled sample resumes under the persistent policy. Retained
    // PCM is ineligible even when that policy is enabled; OFF never inherits B/C.
    for (bool enabled : {false, true}) {
        test_set_property(policy, enabled ? "on" : "off");
        warm();
        arm(enabled ? 'C' : 'B', 1600);
        for (unsigned t = 21; t < 29; ++t) sends(t, {});
        pcm_available = kTestPcmBytes / 2;
        sends(29, {});
        pcm_available = SIZE_MAX;
        sends(30, {0}); // 100 ms: outside the controlled 87-93 ms window.
        sends(31, {0});
        encoder->cleanup();
    }
    test_set_property(policy, "off");
    warm(); arm('B', 1600);
    for (unsigned t = 21; t < 29; ++t) sends(t, {});
    pcm_read_delay_us = 40000;
    sends(29, {0}); // Entry is in the window, packet readiness is not.
    encoder->cleanup();

    warm(); arm('B', 1600);
    for (unsigned t = 21; t < 29; ++t) sends(t, {});
    sends(30, {0, 0, 0, 0}); // A late release retires the hold before normal scheduling.
    encoder->cleanup();
}
#endif
bool note8_codec_info(const void* codec, uint8_t* out, size_t size) {
    ++note8_codec_reads;
    if (codec != cie || size < sizeof(cie)) return false;
    std::memcpy(out, cie, sizeof(cie));
    return true;
}
bool note8_peer_params(const void* opaque, Note8PeerParams* out) {
    ++note8_peer_reads;
    if (!opaque || !out) return false;
    *out = *static_cast<const Note8PeerParams*>(opaque);
    return true;
}
void scheduler_cases() {
    const auto failures_before = failures;
    auto begin = [] {
        defaults(); start();
        for (unsigned i = 0; i <= 20; ++i) tick(i);
        const auto health = eld::encoder_status();
        assert(health.packets == 21 && health.send_calls == 21 && health.pcm_read_calls == 21 - primer_frames);
        assert(health.pcm_read_bytes == (21 - primer_frames) * kTestPcmBytes && health.max_gap_us == 10000);
        assert(health.clock_rebases == 0 && health.burst_max == 1);
    };
    const auto first = payloads.size();
    const auto reads_before = reads;
    begin();
    uint64_t now = 1200000 + 475000; // Exact 475 ms callback stall, with the PCM source still available.
    encoder->send_frames(now);
    auto health = eld::encoder_status();
    assert(health.max_gap_us == 475000 && health.max_due_lag_us == 465000);
    if (!catch_up) {
        assert(health.packets == 22 && health.burst_max == 1 && health.clock_rebases == 1);
        encoder->send_frames(now + 10000);
        assert(eld::encoder_status().packets == 23); // Legacy hosts retain the original one-AU policy.
        return;
    }
    assert(health.packets == 25 && health.burst_max == 4 && health.catch_up_aus == 3);
    unsigned callbacks = 1;
    while (health.packets < (now - 1000000) / 10000 + 1 && callbacks < 32) {
        const auto before = health.packets;
        now += 10000; ++callbacks; encoder->send_frames(now); health = eld::encoder_status();
        assert(health.packets - before >= 1 && health.packets - before <= 4);
    }
    assert(callbacks <= 17 && health.packets == (now - 1000000) / 10000 + 1);
    assert(health.clock_rebases == 0 && reads - reads_before == health.packets - primer_frames);
    assert(health.pcm_read_bytes == health.pcm_read_calls * kTestPcmBytes);
    for (size_t i = first; i < payloads.size(); ++i) {
        assert(timestamps[i] == (i - first) * 480);
        assert((((payloads[i][0] & 15) << 8) | payloads[i][1]) == int((i - first) & 4095));
    }
    const auto caught_up = health.packets;
    now += 10000; encoder->send_frames(now); encoder->send_frames(now);
    assert(eld::encoder_status().packets == caught_up + 1); // Steady cadence and duplicate suppression restored.

    begin(); encoder->queue_length(10); now = 1675000;
    encoder->send_frames(now);
    assert(eld::encoder_status().packets == 23 && eld::encoder_status().clock_rebases == 0);
    encoder->queue_length(12); encoder->send_frames(now + 10000);
    assert(eld::encoder_status().packets == 23 && eld::encoder_status().clock_rebases == 0);
    const auto full_reads = eld::encoder_status().pcm_read_calls;
    encoder->send_frames(now + 20000);
    assert(eld::encoder_status().pcm_read_calls == full_reads && eld::encoder_status().queue_deferrals == 3);
    encoder->queue_length(0); encoder->send_frames(now + 30000);
    assert(eld::encoder_status().packets == 27 && eld::encoder_status().burst_max == 4);

    for (size_t available : {size_t(0), size_t(kTestPcmBytes / 2), size_t(kTestPcmBytes)}) {
        begin(); pcm_available = available; now = 1675000;
        const auto previous_reads = reads;
        encoder->send_frames(now); health = eld::encoder_status();
        assert(health.packets == 21 + available / kTestPcmBytes && health.underflows == 1);
        assert(reads - previous_reads == (available == kTestPcmBytes ? 2u : 1u));
        assert(health.clock_rebases == 1 && health.active && !health.failed);
        pcm_available = SIZE_MAX;
        const auto previous_packets = health.packets;
        encoder->send_frames(now + 10000);
        assert(eld::encoder_status().packets == previous_packets + 1); // Missing/partial PCM cannot retain old debt.
    }

    for (const size_t available : {size_t(0), size_t(kTestPcmBytes / 2)}) {
        begin();
        pcm_available = available;
        send_at(1216000); // The 1210 ms callback was late and the PCM was incomplete.
        health = eld::encoder_status();
        assert(health.packets == 21 && health.underflows == 1 && health.rebased_periods == 1);
        assert(health.continuity.last_underflow_due_lag_us == 6000 &&
               health.continuity.last_underflow_next_due_us == 1220000);
        assert(health.pcm_read_calls == 22 - primer_frames && health.pcm_read_bytes == (21 - primer_frames) * kTestPcmBytes + available);
        pcm_available = SIZE_MAX;
        tick(22); // The timer is back on its original 1220 ms phase.
        tick(22);
        health = eld::encoder_status();
        assert(health.packets == 22 && health.pcm_read_calls == 23 - primer_frames && health.burst_max == 1);
        assert(health.pcm_read_bytes == (22 - primer_frames) * kTestPcmBytes && timestamps.back() == 21 * 480);
        tick(23);
        assert(eld::encoder_status().packets == 23 && timestamps.back() == 22 * 480);
    }

    begin(); accept = false; now = 1675000;
    const auto before_flush = payloads.size();
    encoder->send_frames(now); health = eld::encoder_status();
    assert(payloads.size() == before_flush + 1 && health.host_discards == 1);
    assert(health.packets == 21 && health.clock_rebases == 1 && health.active && !health.failed);
    accept = true; encoder->send_frames(now + 10000);
    assert(eld::encoder_status().packets == 22 && timestamps.back() == 22 * 480);

    enum class PrimerResult { Queued, Empty, Refused };
    for (const auto late_result : {PrimerResult::Queued, PrimerResult::Empty, PrimerResult::Refused}) {
        defaults(); start(); tick(0);
        const auto before = reads;
        empty_encodes = late_result == PrimerResult::Empty ? 1 : 0;
        accept = late_result != PrimerResult::Refused;
        send_at(1026000); // The original 1010 ms primer slot woke up late.
        accept = true;
        const auto after_late = encoder_status();
        tick(3); // Recover on the 1030 ms timer slot without a catch-up burst.
        tick(3);
        const auto recovered = encoder_status();
        assert(recovered.packets == after_late.packets + 1);
        assert(recovered.primer_remaining == after_late.primer_remaining - 1);
        assert(recovered.burst_max == 1 && reads == before);
    }

    defaults(); start();
    const auto reads_before_resume = reads;
    for (unsigned i = 0; i + 1 < primer_frames; ++i) tick(i);
    send_at(1000000 + (primer_frames - 1) * 10000 + 16000); // Last primer is 16 ms late.
    assert(encoder_status().primer_remaining == 0 && reads == reads_before_resume);
    tick(primer_frames + 1);
    tick(primer_frames + 1);
    assert(encoder_status().packets == primer_frames + 1 && encoder_status().burst_max == 1);
    assert(reads == reads_before_resume + 1 && timestamps.back() == primer_frames * 480);

    defaults(); start(); tick(0); now = 1475000;
    encoder->send_frames(now);
    assert(eld::encoder_status().packets == 2 && eld::encoder_status().clock_rebases == 1);
    const auto primer_reads = reads;
    for (unsigned i = 1; i <= primer_frames - 2; ++i) {
        encoder->send_frames(now + i * 10000);
        assert(eld::encoder_status().packets == i + 2 && reads == primer_reads);
    }
    encoder->send_frames(now + (primer_frames - 1) * 10000);
    assert(reads == primer_reads + 1 && eld::encoder_status().burst_max == 1); // A late primer never bursts.
    const auto metrics = eld::encoder_status();
    encoder->reset(); encoder->send_frames(now + 15000000);
    assert(eld::encoder_status().max_gap_us == metrics.max_gap_us); // An intentional reset clears the call anchor.
    assert(eld::encoder_status().send_calls == metrics.send_calls + 1);
    encoder->cleanup();
    assert(eld::encoder_status().send_calls == metrics.send_calls + 1 && failures == failures_before);
}
void timing_cases() {
    auto begin = [] {
        defaults(); start();
        for (unsigned i = 10 - primer_frames; i < 10; ++i) tick(i);
        assert(encoder_status().pcm_read_calls == 0);
    };
    begin();
    // Fluoride can wait for a complete frame: a successful read need not be quick.
    pcm_read_delay_us = 9000;
    encode_delay_us = 250;
    enqueue_delay_us = 700;
    tick(10);
    auto health = encoder_status();
    assert(health.active && !health.failed && health.underflows == 0);
    assert(health.packets == primer_frames + 1 && health.pcm_read_calls == 1 && health.pcm_read_bytes == kTestPcmBytes);
    assert(timestamps.back() == primer_frames * 480);
    assert(health.pcm_read_max_us == (finite_clock ? 9000U : 0U));
    assert(health.pcm_read_slow_calls == (finite_clock ? 1U : 0U));
    assert(health.encode_max_us == (finite_clock ? 250U : 0U));
    assert(health.enqueue_max_us == (finite_clock ? 700U : 0U));
    assert(health.callback_max_us == (finite_clock ? 9950U : 0U));
    pcm_read_delay_us = 999;
    tick(11);
    assert(encoder_status().pcm_read_slow_calls == (finite_clock ? 1U : 0U));
    pcm_read_delay_us = 1000;
    tick(12);
    health = encoder_status();
    assert(health.underflows == 0 && health.packets == primer_frames + 3);
    assert(health.pcm_read_slow_calls == (finite_clock ? 2U : 0U));
    assert(health.pcm_read_max_us == (finite_clock ? 9000U : 0U));
    assert(health.callback_max_us == (finite_clock ? 9950U : 0U));
    encoder->cleanup();
    assert(encoder_status().callback_max_us == health.callback_max_us);
    for (unsigned fault : {1U, 2U}) {
        begin(); // A new source session clears the old timings.
        read_clock_fault = fault;
        tick(10); // Zero/backwards clocks must not turn into giant unsigned durations.
        health = encoder_status();
        assert(health.active && health.packets == primer_frames + 1 && health.underflows == 0);
        assert(health.pcm_read_max_us == 0 && health.pcm_read_slow_calls == 0);
        assert(health.encode_max_us == 0 && health.enqueue_max_us == 0 && health.callback_max_us == 0);
    }
    defaults();
}
void diagnostic_cases() {
    auto begin = [] {
        defaults(); monotonic_now = 1000000; start();
        for (unsigned i = 10 - primer_frames; i < 10; ++i) tick(i);
    };
    constexpr std::array<uint64_t, 6> limits{100, 500, 1000, 5000, 10000, 20000};
    for (uint64_t duration : {0U, 99U, 100U, 499U, 500U, 999U, 1000U,
                              4999U, 5000U, 9999U, 10000U, 19999U, 20000U, 20001U}) {
        begin(); pcm_read_delay_us = duration; tick(10);
        const auto health = encoder_status();
        size_t bucket = 0;
        while (bucket < limits.size() && duration >= limits[bucket]) ++bucket;
        for (size_t i = 0; i < health.pcm_read_duration_counts.size(); ++i)
            assert(health.pcm_read_duration_counts[i] == (finite_clock && i == bucket ? 1U : 0U));
    }
    for (unsigned fault : {1U, 2U}) {
        begin(); read_clock_fault = fault; tick(10);
        for (auto count : encoder_status().pcm_read_duration_counts) assert(count == 0);
    }
    begin(); pcm_available = kTestPcmBytes / 2; tick(10); tick(11);
    auto health = encoder_status();
    assert(health.pcm_short_reads == 1 && health.pcm_zero_reads == 1 && health.underflows == 2);
    assert(health.feeding_read_calls == 2 && health.feeding_read_bytes == kTestPcmBytes / 2);
    pcm_available = SIZE_MAX; tick(12);
    health = encoder_status();
    assert(health.pcm_short_reads == 1 && health.pcm_zero_reads == 1);
    assert(health.feeding_read_calls == 3 && health.feeding_read_bytes == kTestPcmBytes);
    assert(health.pcm_read_calls == 3 && health.pcm_read_bytes == kTestPcmBytes);
    const auto counts = health.pcm_read_duration_counts;
    encoder->reset(); health = encoder_status();
    assert(health.feeding_resets == 1 && health.feeding_read_calls == 0 && health.feeding_read_bytes == 0);
    assert(health.primer_remaining == primer_frames && health.primer_aus == primer_frames);
    assert(health.pcm_read_calls == 3 && health.pcm_read_duration_counts == counts);
    accept = false; tick(13);
    assert(encoder_status().primer_remaining == primer_frames && encoder_status().primer_aus == primer_frames);
    accept = true; empty_encodes = 1; tick(14);
    assert(encoder_status().primer_remaining == primer_frames && encoder_status().primer_aus == primer_frames);
    tick(15);
    assert(encoder_status().primer_remaining == primer_frames - 1 && encoder_status().primer_aus == primer_frames + 1);
    encoder->flush(); health = encoder_status();
    assert(health.feeding_resets == 2 && health.primer_remaining == primer_frames && health.primer_aus == primer_frames + 1);
    encoder->cleanup(); health = encoder_status();
    assert(health.primer_remaining == 0 && health.primer_aus == primer_frames + 1 && health.feeding_resets == 2);
    defaults(); start(); health = encoder_status();
    assert(health.feeding_resets == 0 && health.primer_aus == 0 && health.pcm_read_calls == 0);
    for (auto count : health.pcm_read_duration_counts) assert(count == 0);
    encoder->cleanup();

    begin();
    assert(encoder_status().continuity.last_media_us == 0); // Accepted primers are not music.
    tick(10);
    auto continuity = encoder_status().continuity;
    assert(continuity.max_gap_us == 0 && continuity.last_media_us == (finite_clock ? 1100000U : 0U));
    pcm_read_delay_us = 9000;
    pcm_available = 0;
    tick(11);
    continuity = encoder_status().continuity;
    assert(continuity.underflow_run == 1 && continuity.max_underflow_run == 1);
    assert(continuity.last_underflow_us == (finite_clock ? 1119000U : 0U));
    assert(continuity.last_underflow_read_us == (finite_clock ? 9000U : 0U));
    assert(continuity.last_media_us == (finite_clock ? 1100000U : 0U));
    pcm_read_delay_us = 0;
    pcm_available = SIZE_MAX;
    tick(12);
    continuity = encoder_status().continuity;
    assert(continuity.underflow_run == 0 && continuity.max_underflow_run == 1);
    assert(continuity.max_gap_us == (finite_clock ? 20000U : 0U));
    assert(continuity.max_gap_end_us == (finite_clock ? 1120000U : 0U));
    pcm_available = kTestPcmBytes / 2;
    tick(13); tick(14); tick(15); // A partial frame followed by two empty reads.
    continuity = encoder_status().continuity;
    assert(continuity.underflow_run == 3 && continuity.max_underflow_run == 3);
    assert(continuity.last_underflow_us == (finite_clock ? 1150000U : 0U));
    pcm_available = SIZE_MAX;
    enqueue_delay_us = 500;
    tick(16); tick(17);
    continuity = encoder_status().continuity;
    assert(continuity.underflow_run == 0 && continuity.max_underflow_run == 3);
    assert(continuity.max_gap_us == (finite_clock ? 40500U : 0U));
    assert(continuity.max_gap_end_us == (finite_clock ? 1160500U : 0U));
    assert(continuity.last_media_us == (finite_clock ? 1170500U : 0U));
    encoder->flush();
    for (unsigned i = 510 - primer_frames; i <= 510; ++i) tick(i);
    continuity = encoder_status().continuity;
    assert(continuity.last_media_us == (finite_clock ? 6100500U : 0U));
    assert(continuity.max_gap_us == 0 && continuity.max_gap_end_us == 0);
    assert(continuity.last_underflow_us == 0 && continuity.underflow_run == 0 && continuity.max_underflow_run == 0);
    encoder->cleanup();
}
void source_conservation_cases() {
    defaults(); monotonic_now = 1000000; start();
    ProducerModel source;
    producer_model = &source;
    uint64_t now = 1000000;
    auto deliver = [&](uint64_t time) {
        source.produce_until(time - 1000000);
        send_at(time);
        assert(source.consumed == source.encoded);
        assert(encoder_status().pcm_read_bytes == source.consumed * 2 * kTestPcmWidth);
        assert(encoder_status().underflows == 0 && encoder_status().host_discards == 0);
    };
    for (unsigned i = 0; i < primer_frames; ++i) deliver(1000000 + i * 10000);
    assert(source.produced == primer_frames * 480 && source.consumed == 0);
    assert(encoder_status().primer_aus == primer_frames && encoder_status().primer_remaining == 0);
    for (unsigned i = primer_frames; i <= 60; ++i) {
        now = 1000000 + i * 10000; deliver(now);
        assert(source.resident() == primer_frames * 480); // Equal rates retain the primer's upstream reserve.
    }
    if (finite_clock) {
        const uint8_t target[] = {1,2,3,4,5,6};
        for (uint32_t interval : {11U, 9U}) {
            assert(encoder_clock_begin(target, 6, encoder_status().generation, interval, 80));
            now += 10000; deliver(now);
            auto clock = encoder_clock_status();
            assert(clock.phase == EncoderClockPhase::Active);
            const auto anchor_resident = source.resident(), anchor_encoded = source.encoded;
            for (unsigned i = 0; i < 200 && clock.phase == EncoderClockPhase::Active; ++i) {
                now += 10000; deliver(now); clock = encoder_clock_status();
            }
            assert(clock.phase == EncoderClockPhase::Completed);
            assert(clock.actual_frames == source.encoded - anchor_encoded);
            const auto reserve_change = int64_t(source.resident()) - int64_t(anchor_resident);
            assert(reserve_change == -clock.signed_progress_frames);
            assert(interval == 11 ? reserve_change >= 80 * 48 : reserve_change <= -80 * 48);
            const auto steady_resident = source.resident();
            for (unsigned i = 0; i < 50; ++i) {
                now += 10000; deliver(now);
                assert(source.resident() == steady_resident);
            }
        }
    }
    const auto before_reset = source.resident();
    encoder->reset();
    assert(encoder_status().feeding_resets == 1 && encoder_status().feeding_read_calls == 0);
    for (unsigned i = 0; i < primer_frames; ++i) { now += 10000; deliver(now); }
    assert(source.resident() == before_reset + primer_frames * 480 && encoder_status().primer_aus == primer_frames * 2);
    assert(encoder_status().feeding_read_calls == 0 && encoder_status().feeding_read_bytes == 0);
    now += 10000; deliver(now);
    assert(source.resident() == before_reset + primer_frames * 480 && encoder_status().feeding_read_calls == 1);
    assert(encoder_status().feeding_read_bytes == kTestPcmBytes);
    encoder->cleanup();
    defaults();
}
void clock_cases() {
    using Phase = EncoderClockPhase;
    if (!finite_clock) {
        assert(encoder_clock_status().phase == Phase::Unavailable);
        const uint8_t target[] = {1,2,3,4,5,6};
        assert(encoder_clock_begin(target,6,encoder_status().generation,9,22) == 0);
        return;
    }
    const uint8_t target[] = {1,2,3,4,5,6};
    auto begin = [] {
        defaults(); monotonic_now = 1000000; start();
        for (unsigned i = 0; i <= 20; ++i) tick(i);
        return encoder_status().generation;
    };
    defaults(); start();
    assert(!encoder_clock_begin(target,6,encoder_status().generation,9,22)); // Priming is not rate-adjusted.
    const auto generation = begin();
    uint8_t other[] = {6,5,4,3,2,1}, zero[6]{}, broadcast[6];
    std::memset(broadcast,0xff,sizeof(broadcast));
    for (auto peer : {other,zero,broadcast}) assert(!encoder_clock_begin(peer,6,generation,9,22));
    assert(!encoder_clock_begin(target,5,generation,9,22));
    assert(!encoder_clock_begin(target,6,generation+1,9,22));
    for (auto interval : {0u,10u,12u}) assert(!encoder_clock_begin(target,6,generation,interval,22));
    assert(!encoder_clock_begin(target,6,generation,9,0));
    assert(!encoder_clock_begin(target,6,generation,11,501));

    uint64_t previous_serial = 0;
    for (auto interval : {9u,11u}) {
        const auto first = payloads.size();
        const auto gen = begin();
        const auto initial_packets = encoder_status().packets;
        const auto serial = encoder_clock_begin(target,6,gen,interval,interval == 9 ? 22 : 80);
        assert(serial > previous_serial && !encoder_clock_cancel(previous_serial));
        previous_serial = serial;
        auto clock = encoder_clock_status();
        assert(clock.version == 1 && clock.phase == Phase::Armed && clock.effective_interval_tenths == 10);
        assert(clock.encoder_generation == gen && std::equal(target,target+6,clock.peer));
        assert(!encoder_clock_begin(target,6,gen,interval,22));
        uint64_t now = 1200000;
        for (unsigned i = 0; i < 200 && clock.phase != Phase::Completed; ++i) {
            now += 10000; send_at(now); clock = encoder_clock_status();
            assert(clock.phase == Phase::Active || clock.phase == Phase::Completed);
        }
        assert(clock.phase == Phase::Completed && clock.effective_interval_tenths == 10);
        const auto progress = interval == 9 ? clock.signed_progress_frames : -clock.signed_progress_frames;
        assert(progress >= int64_t(clock.target_drift_ms)*48 && progress < int64_t(clock.target_drift_ms)*48+480);
        assert(clock.actual_frames == (encoder_status().packets-initial_packets-1)*480);
        assert(clock.nominal_frames == (monotonic_now-clock.started_us)*48/1000);
        for (size_t i = first; i < payloads.size(); ++i) {
            assert(timestamps[i] == (i-first)*480);
            assert((((payloads[i][0]&15)<<8)|payloads[i][1]) == int((i-first)&4095));
        }
        const auto packets = encoder_status().packets;
        for (unsigned i = 1; i <= 5; ++i) send_at(now+i*10000);
        assert(encoder_status().packets == packets+5);
        assert(encoder_clock_cancel(serial)); // A terminal receipt remains idempotent.
    }
    auto arm = [&] {
        const auto gen = begin();
        const auto serial = encoder_clock_begin(target,6,gen,11,500);
        assert(serial); send_at(1210000);
        assert(encoder_clock_status().phase == Phase::Active);
        return serial;
    };
    auto serial = arm();
    enqueue_delay_us = 5000; send_at(1220000); enqueue_delay_us = 0;
    auto clock = encoder_clock_status();
    assert(clock.phase == Phase::Active && clock.actual_frames == 480 && clock.nominal_frames == 720);
    assert(clock.signed_progress_frames == -240); // Measure enqueue completion, not callback entry.
    assert(!encoder_clock_cancel(serial+1) && encoder_clock_cancel(serial));
    assert(encoder_clock_status().phase == Phase::Cancelled);
    assert(encoder_clock_status().stop_reason == EncoderClockStopReason::Requested);

    serial = arm(); clock = encoder_clock_status();
    monotonic_now = clock.deadline_us;
    assert(encoder_clock_status(false).phase == Phase::Active); // Reading dump metadata is passive.
    assert(encoder_clock_status().phase == Phase::Expired);
    assert(encoder_clock_status().stop_reason == EncoderClockStopReason::Deadline);
    assert(encoder_clock_status().effective_interval_tenths == 10);
    assert(encoder_clock_status().actual_frames == 0 && encoder_clock_cancel(serial));

    arm(); send_at(1685000);
    assert(encoder_clock_status().phase == Phase::Cancelled); // A radio/scheduler stall cannot claim drift.
    assert(encoder_clock_status().stop_reason == EncoderClockStopReason::MediaGap);
    assert(encoder_clock_status().effective_interval_tenths == 10);
    arm(); encoder->queue_length(12);
    assert(encoder_clock_status().phase == Phase::Cancelled);
    assert(encoder_clock_status().stop_reason == EncoderClockStopReason::QueueFull);
    assert(encoder_clock_status().stop_host_queue_length == 12);
    encoder->queue_length(0); const auto queued_packets = encoder_status().packets;
    send_at(1685000);
    assert(encoder_status().packets == queued_packets+4); // Normal catch-up retains its queue debt.

    for (size_t available : {size_t(0),size_t(kTestPcmBytes / 2)}) {
        arm(); pcm_available = available; send_at(1220000);
        assert(encoder_clock_status().phase == Phase::Cancelled && encoder_status().active);
        assert(encoder_clock_status().stop_reason == EncoderClockStopReason::Underflow);
        pcm_available = SIZE_MAX; send_at(1230000);
        assert(encoder_clock_status().effective_interval_tenths == 10);
    }
    arm(); accept = false; send_at(1220000);
    assert(encoder_clock_status().phase == Phase::Cancelled && encoder_clock_status().actual_frames == 0);
    assert(encoder_clock_status().stop_reason == EncoderClockStopReason::HostDiscard);
    assert(encoder_status().host_discards == 1 && encoder_status().active);
    arm(); encoder->reset();
    assert(encoder_clock_status().phase == Phase::Cancelled && encoder_clock_status().effective_interval_tenths == 10);
    assert(encoder_clock_status().stop_reason == EncoderClockStopReason::FeedingReset);
    arm(); encoder->cleanup();
    assert(encoder_clock_status().phase == Phase::Cancelled);
    assert(encoder_clock_status().stop_reason == EncoderClockStopReason::Retired);
    arm(); monotonic_now = 1200000;
    assert(encoder_clock_status().phase == Phase::Cancelled); // A backwards clock is never successful drift.
    assert(encoder_clock_status().stop_reason == EncoderClockStopReason::InvalidTime);

    const auto gen = begin(); encoder->queue_length(12); send_at(1675000); encoder->queue_length(0);
    assert(!encoder_clock_begin(target,6,gen,9,22)); // Existing catch-up debt is not a rate-adjustment budget.
    const auto retry_gen=begin();
    monotonic_now=1215000;
    EncoderClockAdmission diagnostic;
    assert(!encoder_clock_begin_checked(target,6,retry_gen,9,22,&diagnostic));
    assert(diagnostic.reason==EncoderClockRejection::DueDebt && diagnostic.due_lag_us==5000 && diagnostic.media_age_us==15000);
    const auto before=opportunities;
    opportunity_arm=true; send_at(1220000);
    assert(opportunities==before+1 && opportunity_serial && encoder_clock_status().phase==Phase::Armed);
    encoder_clock_cancel(opportunity_serial);
    const auto accepted=opportunities;
    encoder->queue_length(12); send_at(1230000); assert(opportunities==accepted);
    encoder->queue_length(0); pcm_available=0; send_at(1240000); assert(opportunities==accepted);
    pcm_available=SIZE_MAX; accept=false; send_at(1250000); assert(opportunities==accepted);
    accept=true;
    begin(); const auto settled=opportunities; const auto packets_before=encoder_status().packets;
    pcm_available=kTestPcmBytes; send_at(1220000);
    assert(encoder_status().packets==packets_before+1 && opportunities==settled);
    // One real AU followed by a burst underflow is not a settled clock opportunity.
    pcm_available=SIZE_MAX;
    assert(allocations.empty());
}
void live_drain_timer_cases() {
    if (!finite_clock) return;
    defaults(); start();
    for (unsigned i = 0; i <= 20; ++i) tick(i);
    uint64_t next_tick = monotonic_now;
    const uint8_t peer[] = {1,2,3,4,5,6};
    auto callback = [&] {
        next_tick += 10000;
        send_at(std::max(next_tick, monotonic_now));
    };
    auto arm = [&](bool paced) {
        const auto serial = encoder_clock_begin_checked(peer, 6, encoder_status().generation, 11, 111, nullptr, paced);
        assert(serial);
        callback(); // The accepted normal-rate AU anchors the adjustment.
        assert(encoder_clock_status().phase == EncoderClockPhase::Active);
    };
    const auto idle_waits = wait_calls;
    callback();
    assert(enqueue_times.back() == next_tick && wait_calls == idle_waits);
    arm(true);
    const size_t anchor = enqueue_times.size() - 1;
    for (unsigned i = 0; i < 140 && encoder_clock_status().phase == EncoderClockPhase::Active; ++i) callback();
    const auto clock = encoder_clock_status();
    assert(clock.phase == EncoderClockPhase::Completed && clock.signed_progress_frames == -111 * 48);
    assert(wait_calls > idle_waits && enqueue_times.size() == anchor + 112);
    for (size_t i = anchor + 1; i < enqueue_times.size(); ++i) {
        assert(enqueue_times[i] - enqueue_times[i - 1] == 11000);
        assert(timestamps[i] - timestamps[i - 1] == 480);
        const auto counter = [](const auto& packet) { return ((packet[0] & 15) << 8) | packet[1]; };
        assert(counter(payloads[i]) == ((counter(payloads[i - 1]) + 1) & 4095));
    }
    const auto finished_waits = wait_calls;
    for (unsigned i = 0; i < 100; ++i) {
        const auto before = timestamps.size();
        callback();
        assert(timestamps.size() == before + 1 && timestamps.back() - timestamps[before - 1] == 480);
        const auto gap = enqueue_times.back() - enqueue_times[before - 1];
        assert(i == 0 ? gap >= 9000 && gap <= 11000 : gap == 10000);
    }
    assert(wait_calls == finished_waits);
    assert(encoder_status().underflows == 0 && encoder_status().host_discards == 0 && encoder_status().burst_max == 1);

    for (auto action : {WaitAction::Cancel, WaitAction::Reset, WaitAction::Replace,
                        WaitAction::QueueFull, WaitAction::EarlyReturn}) {
        defaults(); start();
        for (unsigned i = 0; i <= 20; ++i) tick(i);
        next_tick = monotonic_now;
        arm(true);
        const auto before = timestamps.size();
        const auto reads_before = reads;
        wait_action = action;
        callback();
        assert(wait_action == WaitAction::None && timestamps.size() == before && reads == reads_before);
        if (action == WaitAction::QueueFull) encoder->queue_length(0);
        if (action == WaitAction::EarlyReturn)
            assert(encoder_clock_cancel(encoder_clock_status(false).serial));
        const auto waits = wait_calls;
        for (unsigned i = 0; i <= 10; ++i) callback();
        assert(timestamps.size() == before + 11 && wait_calls == waits);
        assert(encoder_status().primer_remaining == 0);
    }

    defaults(); start();
    for (unsigned i = 0; i <= 20; ++i) tick(i);
    next_tick = monotonic_now;
    const auto prior_waits = wait_calls;
    arm(false); // The same native drift budget from an ordinary request keeps stock pacing.
    for (unsigned i = 0; i < 140 && encoder_clock_status().phase == EncoderClockPhase::Active; ++i) callback();
    assert(encoder_clock_status().phase == EncoderClockPhase::Completed && wait_calls == prior_waits);
    encoder->cleanup();
}
void pcm_stall_recovery_cases() {
    if (!finite_clock) return;
    enum class Stall { Buffered, Expired, QueueFull };
    for (const auto stall : {Stall::Buffered, Stall::Expired, Stall::QueueFull}) {
        const unsigned missing_slots = stall == Stall::Expired ? 7 : 4;
        defaults(); start();
        for (unsigned i = 0; i <= 20; ++i) tick(i);
        const auto first = timestamps.size() - 1;
        const auto base = encoder_status().packets;
        pcm_available = 0;
        for (unsigned i = 1; i <= missing_slots; ++i) tick(20 + i);
        assert(encoder_status().packets == base);
        if (stall == Stall::QueueFull) {
            encoder->queue_length(12);
            encoder->queue_length(0);
        }

        // The producer fills its FIFO before the next callback, including what was late.
        pcm_available = (missing_slots + 1) * kTestPcmBytes;
        tick(21 + missing_slots);
        const bool catches_up = stall == Stall::Buffered;
        assert(encoder_status().packets == base + (catches_up ? 4 : 1));
        pcm_available += kTestPcmBytes;
        tick(22 + missing_slots);
        assert(encoder_status().packets == base + (catches_up ? 6 : 2));
        if (catches_up) assert(enqueue_times.back() - enqueue_times[first] == 60000);
        assert(encoder_status().burst_max <= 4);
        for (size_t i = first + 1; i < timestamps.size(); ++i) {
            assert(timestamps[i] == timestamps[i - 1] + 480);
            const auto sequence = ((payloads[i][0] & 15) << 8) | payloads[i][1];
            assert(sequence == static_cast<int>((i - first + 20) & 4095));
        }
    }

    defaults(); start();
    for (unsigned i = 0; i <= 20; ++i) tick(i);
    const auto base = encoder_status().packets;
    pcm_available = 0;
    for (unsigned i = 21; i <= 24; ++i) tick(i);
    for (unsigned i = 25; i <= 29; ++i) {
        pcm_available = kTestPcmBytes; // This source can supply only one AU per tick.
        tick(i);
        assert(encoder_status().packets == base + i - 24);
    }
    assert(encoder_status().burst_max == 1 && encoder_status().underflows == 5);
    defaults();
}

void nonblocking_pcm_recovery_cases() {
    auto begin = [] {
        defaults(); start();
        for (unsigned i = 0; i <= 20; ++i) tick(i);
        pcm_available = 0; tick(21);
        assert(encoder_status().underflows == 1);
    };
    // An isolated shortage can contain partial PCM. Both cases recover exactly
    // the two clock-owned frames without an additional ordinary read.
    for (size_t partial : {size_t(0), kTestPcmBytes / 2}) {
        defaults(); start();
        for (unsigned i = 0; i <= 20; ++i) tick(i);
        pcm_available = partial; tick(21);
        pcm_available = 2 * kTestPcmBytes - partial;
        const auto before = encoder_status().packets;
        const auto normal = reads, tries = try_reads;
        pcm_read_delay_us = 1000;
        tick(22);
        assert(encoder_status().packets == before + 2 && pcm_available == 0);
        assert(reads == normal + 1 && try_reads == tries + 1 && monotonic_now == 1221000);
        assert(encoder_status().underflows == 1 && encoder_status().pcm_recovery_deferrals == 0);
        assert(timestamps.back() == 22 * 480);
    }

    for (size_t partial : {size_t(0), kTestPcmBytes / 2}) {
        defaults(); start();
        for (unsigned i = 0; i <= 20; ++i) tick(i);
        pcm_available = partial; send_at(1216000); // Late service of the 1210 ms slot.
        const auto before = encoder_status().packets;
        pcm_available = 2 * kTestPcmBytes - partial;
        const auto normal = reads;
        tick(22); // Preserve the original 1220 ms phase, not 1226 ms.
        assert(reads == normal + 1 && encoder_status().packets == before + 2 && pcm_available == 0);
        assert(timestamps.back() == 22 * 480);
    }

    // No available PCM (or a partial nonblocking read) defers repayment, not
    // another scheduled underflow. The next normal tick completes the partial
    // frame, and the extra attempt still uses only the optional reader.
    for (size_t partial : {size_t(0), kTestPcmBytes / 2}) {
        begin();
        const auto before = encoder_status().packets;
        pcm_available = 2 * kTestPcmBytes; try_read_limit = partial;
        auto normal = reads, tries = try_reads;
        tick(22);
        assert(encoder_status().packets == before + 1 && reads == normal + 1 && try_reads == tries + 1);
        assert(encoder_status().underflows == 1 && encoder_status().pcm_recovery_deferrals == 1);
        // Retrying the same timer slot, even in a new callback, does not admit
        // another ordinary read. Preserve any partial nonblocking data too.
        try_read_limit = 0;
        tick(22); send_at(1221000);
        assert(reads == normal + 1 && try_reads == tries + 3);
        assert(encoder_status().packets == before + 1 && encoder_status().underflows == 1);
        assert(encoder_status().pcm_recovery_deferrals == 3);
        const uint8_t target[]{1,2,3,4,5,6};
        EncoderClockAdmission admission;
        assert(!encoder_clock_begin_checked(target, 6, encoder_status().generation, 9, 8, &admission));
        assert(admission.reason == EncoderClockRejection::Pending);
        pcm_available += kTestPcmBytes; try_read_limit = kTestPcmBytes;
        normal = reads; tries = try_reads;
        if (!partial) {
            send_at(1229000); // An early tick within the ordinary phase tolerance.
            assert(reads == normal + 1 && try_reads == tries + 1);
            assert(encoder_status().packets == before + 3 && pcm_available == 0);
        }
        tick(23);
        assert(encoder_status().packets == before + 3 && pcm_available == 0);
        assert(reads == normal + 1 && try_reads == tries + 1);
        assert(timestamps.back() == 23 * 480 && encoder_status().underflows == 1);
    }

    // A consistently early timer must not postpone every extra read until the
    // recovery window expires. Repay the admitted slot, then keep normal phase.
    begin(); pcm_available = kTestPcmBytes; tick(22);
    auto normal = reads, tries = try_reads;
    auto before = encoder_status().packets;
    pcm_available = 2 * kTestPcmBytes;
    send_at(1229000);
    assert(encoder_status().packets == before + 2 && pcm_available == 0);
    assert(reads == normal + 1 && try_reads == tries + 1);
    for (unsigned i = 24; i <= 26; ++i) {
        pcm_available = kTestPcmBytes; normal = reads; tries = try_reads;
        send_at(1000000 + i * 10000 - 1000);
        assert(reads == normal + 1 && try_reads == tries && pcm_available == 0);
        assert(timestamps.back() == i * 480);
    }

    // The per-callback bound can leave debt for another callback. That debt
    // must keep its nonblocking provenance instead of falling back to read_pcm.
    begin();
    for (unsigned i = 22; i <= 24; ++i) tick(i);
    pcm_available = 5 * kTestPcmBytes;
    normal = reads; tries = try_reads;
    before = encoder_status().packets;
    tick(25);
    assert(encoder_status().packets == before + 4 && reads == normal + 1 && try_reads == tries + 3);
    pcm_available += kTestPcmBytes; normal = reads; tries = try_reads;
    tick(26);
    assert(encoder_status().packets == before + 6 && reads == normal + 1 && try_reads == tries + 1);
    assert(pcm_available == 0 && encoder_status().burst_max == 4);

    // A genuinely starved source has only one AU per tick. No-data try reads
    // cannot extend the original recovery window or create new underflows.
    begin();
    tries = try_reads;
    for (unsigned i = 22; i <= 29; ++i) {
        pcm_available = kTestPcmBytes; normal = reads;
        tick(i);
        assert(reads == normal + 1 && encoder_status().underflows == 1);
        assert(try_reads == tries + std::min(i - 21, 6U));
    }
    assert(encoder_status().pcm_recovery_deferrals == 6);
    pcm_available = 4 * kTestPcmBytes; normal = reads; tries = try_reads;
    tick(30);
    assert(reads == normal + 1 && try_reads == tries); // Expired debt cannot trigger blocking catch-up.

    begin();
    pcm_available = 8 * kTestPcmBytes; pcm_read_delay_us = 9000;
    normal = reads; tries = try_reads; before = encoder_status().packets;
    const auto calls_before_expiry = encoder_status().pcm_read_calls;
    send_at(1265000); // Entry is within 60 ms; completion of the normal read is not.
    assert(reads == normal + 1 && try_reads == tries && encoder_status().packets == before + 1);
    assert(encoder_status().pcm_shortage_expirations == 1 && encoder_status().pcm_shortage_expired_aus == 5);
    assert(encoder_status().pcm_read_calls == calls_before_expiry + 1);
    pcm_read_delay_us = 0;
    send_at(1280000);
    assert(reads == normal + 2 && try_reads == tries && encoder_status().packets == before + 2);

    // Retire an admitted-but-unpaid recovery across lifecycle and queue events.
    enum class Retire { Queue, Reset, Reinit, Discard, Empty, Pair };
    for (auto action : {Retire::Queue, Retire::Reset, Retire::Reinit,
                        Retire::Discard, Retire::Empty, Retire::Pair}) {
        begin(); pcm_available = kTestPcmBytes; tick(22); // One accepted AU, then a no-data deferral.
        tries = try_reads;
        if (action == Retire::Queue) {
            encoder->queue_length(12); encoder->queue_length(0);
            normal = reads; tick(22);
            assert(reads == normal && try_reads == tries);
        }
        if (action == Retire::Reset) encoder->reset();
        if (action == Retire::Reinit) { encoder->cleanup(); start(); }
        if (action == Retire::Discard) accept = false;
        if (action == Retire::Empty) empty_encodes = 1;
        if (action == Retire::Pair) pair_packets = true;
        pcm_available = 20 * kTestPcmBytes; normal = reads;
        tick(23);
        assert(reads <= normal + 1 && try_reads == tries);
        accept = true;
        for (unsigned i = 24; i <= 30; ++i) {
            normal = reads; tick(i);
            assert(reads <= normal + 1 && try_reads == tries);
        }
    }
#if LIBREPODS_RTP_TRIAL
    begin(); pcm_available = kTestPcmBytes; tick(22);
    tries = try_reads; normal = reads;
    test_set_property("log.tag.LibrePodsRtpTrial", "on");
    tick(22); // Retiring debt must not admit another ordinary read in this slot.
    assert(reads == normal && try_reads == tries);
    pcm_available = 20 * kTestPcmBytes;
    tick(23);
    assert(reads == normal + 1 && try_reads == tries);
    test_set_property("log.tag.LibrePodsRtpTrial", "off");
    begin(); pcm_available = kTestPcmBytes; tick(22);
    normal = reads; tries = try_reads;
    test_set_property("log.tag.LibrePodsRtpArm", std::to_string(getpid()) + ":" +
        std::to_string(encoder_status().generation) + ":1800:B");
    for (unsigned i = 23; i <= 30; ++i) tick(i);
    assert(reads == normal && try_reads == tries);
    pcm_available = 20 * kTestPcmBytes;
    tick(31); // The trial replaces its deadline; expired recovery cannot add reads.
    assert(reads == normal + 1 && try_reads == tries);
#endif
    begin(); pcm_available = 2 * kTestPcmBytes; invalid_try_read = true;
    tick(22);
    assert(encoder_status().failed && !encoder_status().active);

    // Use ordered, independently produced samples, not an always-full mock.
    // Delay delivery until the real FIFO empties, permit one failed read, then
    // deliver all samples accumulated by the 48 kHz source clock. Repeating
    // isolated misses must neither lose samples nor accumulate upstream delay.
    defaults(); start();
    ProducerModel source; producer_model = &source;
    unsigned slot = 0;
    auto deliver = [&](bool produce) {
        if (produce) source.produce_until(uint64_t(slot) * 10000);
        const auto prior_reads = reads;
        tick(slot++);
        assert(reads <= prior_reads + 1);
        assert(source.consumed == source.encoded);
        assert(encoder_status().pcm_read_bytes == source.consumed * 2 * kTestPcmWidth);
    };
    while (slot <= 20) deliver(true);
    const auto resident = source.resident(), anchor_time = enqueue_times.back();
    const auto anchor_timestamp = timestamps.back();
    for (unsigned cycle = 0; cycle < 5; ++cycle) {
        const auto underflows = encoder_status().underflows;
        do { deliver(false); } while (encoder_status().underflows == underflows);
        assert(source.resident() == 0);
        before = encoder_status().packets;
        deliver(true);
        assert(encoder_status().packets == before + 2 && source.resident() == resident);
        for (unsigned i = 0; i < 5; ++i) deliver(true);
        assert(source.resident() == resident);
        assert(uint64_t(timestamps.back() - anchor_timestamp) * 1000000 / 48000 ==
               enqueue_times.back() - anchor_time);
    }
    encoder->cleanup(); defaults();
    assert(allocations.empty());
}

void receiver_refill_cases() {
    using Phase = EncoderClockPhase;
    const uint8_t target[] = {1,2,3,4,5,6};
    // The coordinator chooses the drift. Exercise its provisional zero-report
    // budget and the measured shortfalls after 21 ms and 13 ms reports.
    enum class Feed { Buffered, Backpressure, PrimerOnly };
    auto refill = [&](unsigned drift_ms, Feed feed) {
        defaults(); monotonic_now = 1000000; start();
        ProducerModel source;
        producer_model = &source;
        // The extra 120 ms is queued PCM, never a faster source. Without it
        // the four silent primers leave just 40 ms to borrow at 48 kHz.
        const unsigned prefill_us = feed == Feed::PrimerOnly ? 0 : 120000;
        unsigned slot = 0;
        auto deliver = [&] {
            source.produce_until(prefill_us + slot * 10000);
            tick(slot++);
            assert(source.encoded == source.consumed);
        };
        const auto first = timestamps.size();
        for (unsigned i = 0; i < 60; ++i) deliver();
        assert(encoder_status().primer_aus == 4 && !encoder_status().primer_remaining);
        const auto generation = encoder_status().generation;
        const auto serial = encoder_clock_begin(target, 6, generation, 9, drift_ms);
        assert(serial);
        deliver(); // The first accepted AU starts the clock at normal cadence.
        auto clock = encoder_clock_status();
        assert(clock.phase == Phase::Active && clock.effective_interval_tenths == 9);
        const auto reserve = source.resident(), anchor = source.encoded;
        for (unsigned i = 0; i < 180 && clock.phase == Phase::Active; ++i) {
            if (feed == Feed::Backpressure && i == 9) {
                assert(source.encoded > anchor);
                encoder->queue_length(12);
                encoder->queue_length(0);
            } else deliver();
            clock = encoder_clock_status();
        }
        assert(clock.serial == serial && clock.encoder_generation == generation);
        assert(clock.effective_interval_tenths == 10);
        assert(clock.actual_frames == source.encoded - anchor);
        assert(clock.signed_progress_frames == int64_t(reserve) - int64_t(source.resident()));
        if (feed == Feed::Buffered) {
            assert(clock.phase == Phase::Completed);
            // An exact 10 ms host timer gains one AU every nine callbacks.
            const unsigned extra_aus = (drift_ms + 9) / 10;
            assert(clock.signed_progress_frames == int64_t(extra_aus) * 480);
            assert(monotonic_now - clock.started_us == extra_aus * 90000);
        } else {
            assert(clock.phase == Phase::Cancelled && clock.signed_progress_frames < int64_t(drift_ms) * 48);
            assert(clock.stop_reason == (feed == Feed::Backpressure ?
                    EncoderClockStopReason::QueueFull : EncoderClockStopReason::Underflow));
            if (feed == Feed::PrimerOnly) assert(!source.resident() && clock.signed_progress_frames == 40 * 48);
        }
        const auto settled = source.resident();
        for (unsigned i = 0; i < 50; ++i) {
            deliver();
            assert(source.resident() == settled);
        }
        const auto status = encoder_status();
        assert(status.active && !status.host_discards && !status.underflows && !status.feeding_resets);
        for (size_t i = first; i < timestamps.size(); ++i) {
            assert(timestamps[i] == (i - first) * 480);
            assert((((payloads[i][0] & 15) << 8) | payloads[i][1]) == int((i - first) & 4095));
        }
        encoder->cleanup(); defaults();
    };
    for (unsigned ms : {150U, 129U, 137U}) refill(ms, Feed::Buffered);
    refill(150, Feed::Backpressure);
    refill(150, Feed::PrimerOnly);
}

void clock_catch_up_cases() {
    if (!finite_clock) return;
    using Phase = EncoderClockPhase;
    const uint8_t target[] = {1,2,3,4,5,6};
    auto begin = [&](uint32_t interval, uint32_t drift_ms) {
        defaults(); monotonic_now = 1000000; start();
        for (unsigned i = 0; i <= 20; ++i) tick(i);
        const auto packets = encoder_status().packets;
        assert(encoder_clock_begin(target,6,encoder_status().generation,interval,drift_ms));
        send_at(1210000);
        assert(encoder_clock_status().phase == Phase::Active);
        return packets + 1; // The arming AU ran at the normal rate, before the drift ledger.
    };
    auto ledger = [](uint64_t packets_at_anchor) {
        const auto clock = encoder_clock_status();
        assert(clock.actual_frames == (encoder_status().packets - packets_at_anchor) * 480);
        assert(clock.nominal_frames == (monotonic_now - clock.started_us) * 48 / 1000);
        assert(clock.signed_progress_frames == static_cast<int64_t>(clock.actual_frames) -
            static_cast<int64_t>(clock.nominal_frames));
        return clock;
    };
    for (uint64_t gap : {22000U, 23402U, 25000U, 35000U, 44000U}) {
        const auto packets_at_anchor = begin(11,15);
        uint64_t now = 1210000;
        for (unsigned i = 0; i < 5; ++i) { now += 11000; send_at(now); }
        assert(ledger(packets_at_anchor).signed_progress_frames == -5 * 48);
        const auto previous_packets = encoder_status().packets;
        const auto previous_timestamp = timestamps.back();
        now += gap;
        send_at(now);
        auto clock = ledger(packets_at_anchor);
        const auto accepted = encoder_status().packets - previous_packets;
        assert(accepted == gap / 11000 && accepted <= 4);
        assert(timestamps.back() - previous_timestamp == accepted * 480);
        // The first catch-up AU appears to exceed 15 ms; the remaining accepted
        // AUs undo that apparent progress. Neither media-gap nor early success is valid.
        assert(clock.phase == Phase::Active && clock.effective_interval_tenths == 11);
        assert(-clock.signed_progress_frames < 15 * 48);
        assert(clock.stop_reason == EncoderClockStopReason::None);
        assert(encoder_status().underflows == 0 && encoder_status().host_discards == 0);
        for (unsigned i = 0; i < 30 && clock.phase == Phase::Active; ++i) {
            now += 11000; send_at(now); clock = ledger(packets_at_anchor);
        }
        assert(clock.phase == Phase::Completed && clock.effective_interval_tenths == 10);
        assert(-clock.signed_progress_frames >= 15 * 48 && -clock.signed_progress_frames < 25 * 48);
    }

    // Enqueue completion, not callback entry, determines whether debt is settled.
    const auto packets_at_anchor = begin(11,10);
    pcm_read_delay_us = 15000;
    send_at(1221000);
    auto clock = ledger(packets_at_anchor);
    assert(clock.actual_frames == 480 && clock.nominal_frames == 26 * 48);
    assert(clock.phase == Phase::Active && clock.effective_interval_tenths == 11);
    pcm_read_delay_us = 0;
    send_at(1237000);
    clock = ledger(packets_at_anchor);
    assert(clock.actual_frames == 960 && clock.signed_progress_frames == -7 * 48);
    assert(clock.phase == Phase::Active); // Paying the late AU removes the false 16 ms result.
    assert(encoder_clock_cancel(clock.serial));
    assert(encoder_clock_status().effective_interval_tenths == 10);

    // A fault later in a burst must still cancel a first AU's apparent completion.
    for (bool queue_full : {false, true}) {
        const auto anchor = begin(11,15);
        for (unsigned i = 1; i <= 5; ++i) send_at(1210000 + i * 11000);
        if (queue_full) encoder->queue_length(10);
        else pcm_available = kTestPcmBytes;
        send_at(1300000);
        clock = ledger(anchor);
        assert(clock.phase == Phase::Cancelled && clock.effective_interval_tenths == 10);
        assert(clock.stop_reason == (queue_full ? EncoderClockStopReason::QueueFull : EncoderClockStopReason::Underflow));
        assert(clock.actual_frames == (queue_full ? 7U : 6U) * 480);
    }

    for (uint32_t interval : {9U, 11U}) {
        begin(interval,500);
        const uint64_t gap = 4 * std::max(10U, interval) * 1000 + 1;
        send_at(1210000 + gap);
        clock = encoder_clock_status();
        assert(clock.phase == Phase::Cancelled && clock.effective_interval_tenths == 10);
        assert(clock.stop_reason == EncoderClockStopReason::MediaGap && clock.stop_media_age_us == gap);
        assert(clock.actual_frames == 0); // The oversized gap never enters the drift budget.
    }

    const auto debt_anchor = begin(9,500);
    for (unsigned i = 1; i <= 8; ++i) send_at(1210000 + i * 10000);
    send_at(1330000); // Within 40 ms, but this phase needs five AUs; the callback may send only four.
    clock = ledger(debt_anchor);
    assert(clock.phase == Phase::Cancelled && clock.effective_interval_tenths == 10);
    assert(clock.stop_reason == EncoderClockStopReason::DueDebt);
    assert(encoder_status().burst_max == 4);
    defaults();
}
}
void packet_pair_cases() {
    start();
    for (unsigned i = 0; i < 12; ++i) tick(i);
    assert(payloads.size() == 12 && reads == 12 - primer_frames);
    pair_packets = true;
    tick(12);
    assert(payloads.size() == 12 && reads == 13 - primer_frames);
    tick(13);
    assert(payloads.size() == 13 && reads == 14 - primer_frames && timestamps.back() == 12 * 480);
    assert(payloads.back().size() == 28 && payloads.back()[1] == 12 && payloads.back()[15] == 13);

    tick(14);
    read_limit = 0;
    tick(15);
    assert(payloads.size() == 14 && payloads.back().size() == 14 && timestamps.back() == 14 * 480);
    assert(eld::encoder_status().underflows == 1);
    read_limit = kTestPcmBytes;
    tick(16);
    assert(payloads.size() == 14);
    pair_packets = false;
    tick(17);
    assert(payloads.size() == 16 && timestamps[14] == 15 * 480 && timestamps[15] == 16 * 480);

    pair_packets = true;
    tick(18);
    encoder->flush();
    tick(19);
    assert(payloads.size() == 17 && payloads.back().size() == 8 && timestamps.back() == 17 * 480);
    encoder->cleanup();
    start(500);
    const auto before_small_mtu = payloads.size();
    for (unsigned i = 20; i < 32; ++i) tick(i);
    assert(payloads.size() == before_small_mtu + 12 && payloads.back().size() == 14);
    encoder->cleanup();
    assert(allocations.empty());
}

int main(int argc, char** argv) {
    const bool test_pair = argc == 2 && std::strcmp(argv[1], "--pair") == 0;
    const bool test_pcm_recovery = argc == 2 && std::strcmp(argv[1], "--pcm-recovery") == 0;
    if (argc == 2) {
        finite_clock = test_pcm_recovery || std::strcmp(argv[1], "--clock") == 0;
        catch_up = test_pair || finite_clock || std::strcmp(argv[1], "--catch-up") == 0;
        custom_codec = catch_up || std::strcmp(argv[1], "--pixel") == 0 || std::strcmp(argv[1], "--pixel-codec") == 0;
        custom_peer = catch_up || std::strcmp(argv[1], "--pixel") == 0 || std::strcmp(argv[1], "--pixel-peer") == 0;
        assert(custom_codec || custom_peer);
    } else assert(argc == 1);
    defaults();
    eld::EncoderHost host{{api_open,api_set,api_get,api_info,api_encode,api_close,kTestPcmWidth}, allocate,release,failed,peer};
    host.pcm_sample_bytes = kTestPcmWidth;
    if (custom_codec) host.codec_info = native_codec_info;
    if (custom_peer) host.peer_params = native_peer_params;
    host.catch_up_after_stall = catch_up;
    host.compact_silence_primer = custom_codec && custom_peer;
    primer_frames = host.compact_silence_primer ? 4 : 10;
    if (finite_clock) { host.monotonic_us = clock_us; host.clock_opportunity=clock_opportunity; host.wait_until_us=wait_until; }
    if (test_pair || test_pcm_recovery) host.pair_frames = [](uint64_t) { return pair_packets; };
    if (test_pcm_recovery) host.try_read_pcm = try_read_pcm;
    auto invalid_host = host; invalid_host.allocate = nullptr;
    assert(!eld::encoder_prepare(invalid_host));
    invalid_host = host; invalid_host.pcm_sample_bytes = kTestPcmWidth == 2 ? 4 : 2;
    assert(!eld::encoder_prepare(invalid_host));
    invalid_host = host; invalid_host.fdk.pcm_sample_bytes = 0;
    assert(!eld::encoder_prepare(invalid_host));
    assert(eld::encoder_prepare(host) && eld::encoder_ready());
    if (test_pcm_recovery) {
        eld::nonblocking_pcm_recovery_cases();
        eld::receiver_refill_cases();
#if LIBREPODS_RTP_TRIAL
        // The shipping Pixel adapter binds this optional reader. Repeat the
        // trial classifications with its independent ordinary-read fence.
        eld::rtp_trial_cases();
        assert(allocations.empty());
#endif
        return 0;
    }
    if (test_pair) {
        packet_pair_cases();
        return 0;
    }
#if LIBREPODS_RTP_TRIAL
    eld::rtp_trial_cases();
    eld::live_drain_timer_cases();
    assert(allocations.empty());
    return 0;
#endif
    assert(!eld::encoder_prepare(host));
    assert(encoder->interval_ms() == 10 && encoder->effective_frame_size() == 0);
    start();
    assert(eld::encoder_status().active && encoder->effective_frame_size() == 672);
    assert(eld::encoder_status().peer[5] == 6);
    for (unsigned i = 0; i < primer_frames; ++i) tick(i);
    assert(reads == 0 && zero_inputs == primer_frames && payloads.size() == primer_frames);
    const uint8_t primer_bytes = host.compact_silence_primer ? 4 : 10;
    for (unsigned i = 0; i < primer_frames; ++i) {
        const auto& packet = payloads[i];
        assert(packet.size() == eld::kAuHeaderSize + primer_bytes && packet[1] == i && packet[3] == primer_bytes);
        assert(timestamps[i] == 480 * i);
        if (host.compact_silence_primer)
            assert(std::equal(eld::kStereoSilenceAu.begin(), eld::kStereoSilenceAu.end(), packet.begin() + 4));
    }
    tick(primer_frames);
    assert(reads == 1 && payloads.size() == primer_frames + 1 && timestamps.back() == primer_frames * 480);
    const std::array<uint8_t,4> header{0xb0,static_cast<uint8_t>(primer_frames),0x10,0x0a};
    assert(std::equal(header.begin(), header.end(), payloads.back().begin()));
    assert(payloads.back().size() == 14 && std::all_of(payloads.back().begin() + 4, payloads.back().end(),
                                                       [](uint8_t b) { return b == 0x7a; }));
    tick(primer_frames); // Duplicate tick cannot emit another packet.
    assert(payloads.size() == primer_frames + 1);
    encoder->queue_length(12);
    tick(primer_frames + 1);
    assert(payloads.size() == primer_frames + 1 && reads == 1);
    encoder->queue_length(0);
    read_limit = kTestPcmBytes / 2;
    tick(primer_frames + 2);
    assert(payloads.size() == primer_frames + 1 && eld::encoder_status().underflows == 1);
    tick(primer_frames + 3);
    assert(payloads.size() == primer_frames + 2 && reads == 3);
    const auto previous_timestamp = timestamps.back();
    const auto previous_generation = eld::encoder_status().generation;
    encoder->flush();
    assert(eld::encoder_status().generation > previous_generation);
    tick(14);
    assert(timestamps.back() == previous_timestamp + 480); // Flush keeps RTP continuity.
    encoder->cleanup();
    assert(!eld::encoder_status().active && allocations.empty());
    const auto packet_count = payloads.size();
    tick(15);
    assert(payloads.size() == packet_count);

    defaults();
    start(100); // Peer MTU cannot hold a complete negotiated AU.
    assert(eld::encoder_status().failed && failures == 1);
    defaults(); fail_open = true; start();
    assert(eld::encoder_status().failed && failures == 2);
    defaults(); cie[12] = 0; start();
    assert(eld::encoder_status().failed && failures == 3);
    defaults(); start(); fail_encode = true; tick(0);
    assert(eld::encoder_status().failed && failures == 4 && allocations.empty());
    tick(1);
    assert(failures == 4); // Retired failure is reported exactly once.
    defaults(); start(); fail_alloc = true; tick(0);
    assert(failures == 5 && allocations.empty());
    defaults(); start();
    for (unsigned i = 0; i < 10; ++i) tick(i);
    const auto before_suspend = eld::encoder_status();
    accept = false; tick(10); tick(11); // Native tx-flush consumes late timer packets on pause.
    assert(eld::encoder_status().active && !eld::encoder_status().failed && failures == 5);
    assert(eld::encoder_status().packets == before_suspend.packets && allocations.empty());
    assert(eld::encoder_status().host_discards == 2);
    assert(timestamps.back() == 11 * 480);
    accept = true; encoder->reset(); tick(12); // Normal resume re-primes without a codec fallback.
    assert(eld::encoder_status().active && !eld::encoder_status().failed && failures == 5);
    assert(eld::encoder_status().packets == before_suspend.packets + 1 && timestamps.back() == 12 * 480);
    const std::array<uint8_t,4> resumed_header{0xb0,0x0c,0x10,primer_bytes};
    assert(std::equal(resumed_header.begin(), resumed_header.end(), payloads.back().begin()));
    const auto before_priming_flush = eld::encoder_status().packets;
    accept = false; tick(13); // A dropped primer does not count as priming the AirPods.
    accept = true;
    const auto before_resume_reads = reads;
    for (unsigned i = 14; i < 13 + primer_frames; ++i) tick(i);
    assert(reads == before_resume_reads && eld::encoder_status().packets == before_priming_flush + primer_frames - 1);
    tick(13 + primer_frames);
    assert(reads == before_resume_reads + 1 && eld::encoder_status().active && failures == 5);
    encoder->cleanup();
    assert(eld::encoder_status().host_discards == 3 && allocations.empty());
    defaults();
    assert(eld::make_configuration(cie, sizeof(cie), 192000));
    start(); tick(0);
    assert(eld::encoder_status().active && payloads.back().size() == 14 && payloads.back()[3] == 10);
    assert(eld::encoder_status().primer_remaining == 9);
    encoder->cleanup();
    defaults(); start(); fail_reset = true; encoder->reset();
    assert(failures == 6 && eld::encoder_status().host_discards == 0 && allocations.empty());
    defaults(); start(); empty_encodes = 17;
    for (unsigned i = 0; i < 17; ++i) tick(i);
    assert(failures == 7 && eld::encoder_status().failed);
    defaults(); start();
    for (unsigned i = 0; i < 10; ++i) tick(i);
    oversized_read = true; tick(10);
    assert(failures == 8 && allocations.empty());
    defaults(); start();
    const auto before_stall = payloads.size();
    tick(0); tick(1000000); // Stalled controller never drains a million overdue periods.
    assert(payloads.size() == before_stall + 2);
    encoder->cleanup();
    assert(allocations.empty() && closes > 0);
    const auto before_failure = eld::encoder_status().generation;
    eld::encoder_fail_route();
    const auto route_failure = eld::encoder_status();
    assert(route_failure.failed && !route_failure.active && failures == 9);
    assert(route_failure.peer[0] == 1 && route_failure.generation > before_failure);
    defaults(); failed_peer_read = true; start();
    assert(eld::encoder_status().active);
    for (auto value : eld::encoder_status().peer) assert(value == 0);
    eld::encoder_fail_route();
    for (auto value : eld::encoder_status().peer) assert(value == 0);
    for (bool* invalid_read : {&negative_read, &unaligned_read}) {
        defaults(); start();
        for (unsigned i = 0; i < 10; ++i) tick(i);
        *invalid_read = true;
        const auto before = failures; tick(10);
        assert(failures == before + 1 && eld::encoder_status().failed && allocations.empty());
    }
    for (bool* invalid : {&reject_codec, &incomplete_codec, &reject_params, &incomplete_params}) {
        if ((invalid == &reject_codec || invalid == &incomplete_codec) ? !custom_codec : !custom_peer) continue;
        defaults(); *invalid = true;
        const auto before = failures; start();
        assert(failures == before + 1 && eld::encoder_status().failed && allocations.empty());
    }
    if (custom_codec) {
        defaults();
        const eld::Note8PeerParams p{true, true, 672};
        const auto before = failures;
        encoder->init(&p, cie, read_pcm, enqueue); // A valid legacy CIE is not a Pixel-owned object.
        assert(failures == before + 1 && eld::encoder_status().failed);
    }
    if (custom_peer) {
        defaults(); start();
        const uint8_t invalid_peer[] = {2, 1, 0xa0, 2};
        const auto before = failures;
        encoder->init(invalid_peer, custom_codec ? native_cie.data() : cie, read_pcm, enqueue);
        assert(failures == before + 1 && eld::encoder_status().failed);
    }
    defaults(); start();
    encoder->init(nullptr, custom_codec ? native_cie.data() : cie, read_pcm, enqueue);
    assert(eld::encoder_status().failed);
    defaults(); start();
    encoder->init(nullptr, nullptr, read_pcm, enqueue);
    assert(eld::encoder_status().failed);
    defaults(); start();
    encoder->init(nullptr, nullptr, nullptr, enqueue);
    assert(eld::encoder_status().failed);
    assert(custom_codec ? custom_codec_reads > 0 && note8_codec_reads == 0 : note8_codec_reads > 0);
    assert(custom_peer ? custom_peer_reads > 0 && note8_peer_reads == 0 : note8_peer_reads > 0);
    eld::scheduler_cases();
    eld::clock_cases();
    eld::live_drain_timer_cases();
    eld::clock_catch_up_cases();
    eld::pcm_stall_recovery_cases();
    eld::timing_cases();
    eld::diagnostic_cases();
    eld::source_conservation_cases();
    encoder->cleanup();
    assert(allocations.empty());
    return 0;
}
