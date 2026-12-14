// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../main/cpp/eld/encoder_interface.h"

// Reuse the codec/PCM fixture without modifying its existing scheduling tests.
// The wrappers below inspect health from inside the encoder's external calls.
#define main encoder_fixture_main
#define eld_fdk_open fixture_fdk_open
#define eld_fdk_reset fixture_fdk_reset
#define eld_fdk_close fixture_fdk_close
#include "eld_encoder_test.cpp"
#undef eld_fdk_close
#undef eld_fdk_reset
#undef eld_fdk_open
#undef main

#include <chrono>
#include <condition_variable>
#include <iterator>
#include <mutex>
#include <thread>

namespace {
enum class HealthStage { None, Read, Open, Reset, Close, Peer };
struct HealthGate {
    std::mutex mutex;
    std::condition_variable changed;
    HealthStage stage = HealthStage::None;
    bool entered = false, released = false;

    void arm(HealthStage next) {
        std::lock_guard<std::mutex> lock(mutex);
        stage = next; entered = released = false;
    }
    void visit(HealthStage current) {
        std::unique_lock<std::mutex> lock(mutex);
        if (stage != current || entered) return;
        entered = true;
        changed.notify_one();
        changed.wait(lock, [this] { return released; });
    }
    void await() {
        std::unique_lock<std::mutex> lock(mutex);
        assert(changed.wait_for(lock, std::chrono::seconds(2), [this] { return entered; }));
    }
    void release() {
        std::lock_guard<std::mutex> lock(mutex);
        released = true; stage = HealthStage::None;
        changed.notify_one();
    }
} health_gate;
std::array<uint8_t, 6> selected_peer{1, 2, 3, 4, 5, 6};

void assert_stable_health() {
    const auto health = eld::encoder_health();
    const auto status = eld::encoder_status();
    assert(!health.resetting && health.generation == status.generation &&
           health.active == status.active && health.failed == status.failed);
    assert(!std::memcmp(health.peer, status.peer, sizeof(health.peer)));
}
void assert_inactive_health(bool resetting = false) {
    // Called while the encoder mutex is held. A same-mutex implementation would
    // deadlock; CTest's bounded timeout turns that regression into a test failure.
    const auto health = eld::encoder_health();
    assert(!health.active && health.resetting == resetting);
}
template<class Work, class Inspect> void while_blocked(HealthStage stage, Work work, Inspect inspect) {
    health_gate.arm(stage);
    std::thread worker(work);
    health_gate.await();
    inspect(); // Must finish while PCM/FDK/peer work still owns the encoder mutex.
    health_gate.release();
    worker.join();
    assert_stable_health();
}
bool health_peer(uint8_t* out, size_t size) {
    assert_inactive_health();
    health_gate.visit(HealthStage::Peer);
    assert(size == selected_peer.size());
    if (failed_peer_read) { out[0] = 0xff; return false; }
    std::memcpy(out, selected_peer.data(), size);
    return true;
}
uint32_t health_read(uint8_t* out, uint32_t capacity) {
    const auto health = eld::encoder_health();
    assert(health.active && !health.failed && health.generation);
    assert(!std::memcmp(health.peer, selected_peer.data(), selected_peer.size()));
    health_gate.visit(HealthStage::Read);
    return read_pcm(out, capacity);
}
void health_failed(uint64_t generation) {
    failed(generation); // Existing fixture checks the callback is outside the encoder mutex.
    assert_stable_health();
}
void health_start(uint16_t mtu = 672) {
    const eld::Note8PeerParams parameters{true, true, mtu};
    native_cie.fill(0xd5);
    std::memcpy(native_cie.data(), cie, sizeof(cie));
    encoder->init(&parameters, native_cie.data(), health_read, enqueue);
}
void assert_peer(const eld::EncoderHealth& health) {
    assert(!std::memcmp(health.peer, selected_peer.data(), selected_peer.size()));
}
}

extern "C" int eld_fdk_open(const EldFdkApi* api, uint32_t bitrate, EldFdkEncoder** out, EldFdkConfig* config) {
    assert_inactive_health();
    health_gate.visit(HealthStage::Open);
    return fixture_fdk_open(api, bitrate, out, config);
}
extern "C" int eld_fdk_reset(EldFdkEncoder* value) {
    assert_inactive_health(true);
    health_gate.visit(HealthStage::Reset);
    return fixture_fdk_reset(value);
}
extern "C" void eld_fdk_close(EldFdkEncoder** value) {
    assert_inactive_health();
    health_gate.visit(HealthStage::Close);
    fixture_fdk_close(value);
}

int main() {
    const auto initial = eld::encoder_health();
    assert(!initial.generation && !initial.active && !initial.failed);
    assert(std::all_of(std::begin(initial.peer), std::end(initial.peer), [](uint8_t b) { return b == 0; }));
    defaults();
    custom_codec = custom_peer = true;
    primer_frames = 4;
    eld::EncoderHost host{{api_open,api_set,api_get,api_info,api_encode,api_close,kTestPcmWidth},
        allocate,release,health_failed,health_peer};
    host.codec_info = native_codec_info;
    host.peer_params = native_peer_params;
    host.pcm_sample_bytes = kTestPcmWidth;
    host.compact_silence_primer = true;
    host.catch_up_after_stall = true;
    host.monotonic_us = clock_us;
    assert(eld::encoder_prepare(host));
    assert_stable_health();

    health_start();
    auto active = eld::encoder_health();
    assert(active.active && !active.failed && active.generation > initial.generation);
    assert_peer(active);
    for (unsigned i = 0; i < primer_frames; ++i) tick(i);
    while_blocked(HealthStage::Read, [] { tick(primer_frames); }, [&] {
        const auto health = eld::encoder_health();
        assert(health.active && !health.failed && health.generation == active.generation);
        assert_peer(health);
    });

    for (const bool flush : {false, true}) {
        active = eld::encoder_health();
        while_blocked(HealthStage::Reset, [flush] { if (flush) encoder->flush(); else encoder->reset(); }, [&] {
            const auto health = eld::encoder_health();
            assert(health.resetting && !health.active && !health.failed && health.generation == active.generation + 1);
            assert_peer(health);
        });
        assert(eld::encoder_health().active);
    }

    // Replacement never advertises the previous live encoder while the new one opens.
    active = eld::encoder_health();
    selected_peer = {6, 5, 4, 3, 2, 1};
    while_blocked(HealthStage::Open, [] { health_start(); }, [] { assert_inactive_health(); });
    assert(eld::encoder_health().generation == active.generation + 1);
    assert_peer(eld::encoder_health());
    selected_peer = {2, 4, 6, 8, 10, 12};
    while_blocked(HealthStage::Peer, [] { health_start(); }, [] { assert_inactive_health(); });
    assert_peer(eld::encoder_health());

    active = eld::encoder_health();
    while_blocked(HealthStage::Close, [] { encoder->cleanup(); }, [&] {
        const auto health = eld::encoder_health();
        assert(!health.active && !health.failed && health.generation == active.generation);
        assert_peer(health);
    });
    assert(eld::encoder_health().generation == active.generation + 1);
    const auto idle_generation = eld::encoder_health().generation;
    encoder->reset();
    assert(eld::encoder_health().generation == idle_generation);

    defaults(); fail_open = true; health_start();
    assert_stable_health();
    assert(!eld::encoder_health().active && eld::encoder_health().failed);
    assert_peer(eld::encoder_health());
    defaults(); health_start(); fail_reset = true;
    while_blocked(HealthStage::Reset, [] { encoder->reset(); }, [] { assert_inactive_health(true); });
    assert(!eld::encoder_health().active && eld::encoder_health().failed);

    defaults(); health_start();
    for (unsigned i = 0; i < primer_frames; ++i) tick(i);
    active = eld::encoder_health();
    fail_encode = true; tick(primer_frames);
    assert_stable_health();
    assert(!eld::encoder_health().active && eld::encoder_health().failed);
    assert(eld::encoder_health().generation == active.generation);

    defaults(); health_start();
    active = eld::encoder_health();
    selected_peer = {12, 10, 8, 6, 4, 2};
    while_blocked(HealthStage::Peer, [] { eld::encoder_fail_route(); }, [] { assert_inactive_health(); });
    const auto route_failure = eld::encoder_health();
    assert(!route_failure.active && route_failure.failed && route_failure.generation == active.generation + 1);
    assert_peer(route_failure);

    defaults(); failed_peer_read = true; health_start();
    assert_stable_health();
    const auto unknown_peer = eld::encoder_health();
    assert(unknown_peer.active && !unknown_peer.failed);
    assert(std::all_of(std::begin(unknown_peer.peer), std::end(unknown_peer.peer), [](uint8_t b) { return b == 0; }));
    encoder->cleanup();
    assert_stable_health();
    assert(!eld::encoder_health().active && !eld::encoder_health().failed && allocations.empty());
}
