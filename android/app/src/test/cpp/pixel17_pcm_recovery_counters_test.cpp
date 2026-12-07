// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../main/cpp/eld/pixel17_pcm_recovery_counters.h"

#include <cassert>
#include <thread>
#include <vector>

int main() {
    eld::PixelPcmRecoveryCounters counts;
    auto snapshot = counts.snapshot();
    assert(!snapshot.bound && snapshot.completed_calls == 0 && snapshot.returned_bytes == 0);
    assert(snapshot.queue_capacity_bytes == 0 && snapshot.queue_available_bytes == 0 && snapshot.staged_bytes == 0);
    counts.observe_queue(7680, 3840, 960);
    snapshot = counts.snapshot();
    assert(snapshot.queue_capacity_bytes == 7680 && snapshot.queue_available_bytes == 3840 && snapshot.staged_bytes == 960);
    assert(snapshot.completed_calls == 0 && snapshot.returned_bytes == 0);
    counts.observe_queue(15360, 0, 8);
    counts.set_bound();
    assert(counts.read(3840, 3840) == 3840);
    assert(counts.read(1920, 3840) == 1920);
    assert(counts.read(0, 3840) == 0);
    for (size_t i = 0; i < eld::kPixelPcmRecoveryRejectCount; ++i)
        assert(counts.reject(static_cast<eld::PixelPcmRecoveryReject>(i)) == 0);
    snapshot = counts.snapshot();
    assert(snapshot.queue_capacity_bytes == 15360 && snapshot.queue_available_bytes == 0 && snapshot.staged_bytes == 8);
    assert(snapshot.bound && snapshot.completed_calls == 3 + eld::kPixelPcmRecoveryRejectCount);
    assert(snapshot.returned_bytes == 5760 && snapshot.full == 1 && snapshot.partial == 1 && snapshot.data_empty == 1);
    for (auto rejected : snapshot.rejected) assert(rejected == 1);
    counts.set_bound(); // Re-observing binding does not erase process-lifetime evidence.
    assert(counts.snapshot().completed_calls == snapshot.completed_calls);

    // Diagnostics may sample while reads finish. Concurrent updates must not
    // lose outcomes/bytes or require the audio reader's locks for a snapshot.
    eld::PixelPcmRecoveryCounters concurrent;
    concurrent.set_bound();
    constexpr unsigned workers = 4, iterations = 30000;
    std::atomic<unsigned> finished{0};
    std::vector<std::thread> threads;
    for (unsigned worker = 0; worker < workers; ++worker) threads.emplace_back([&] {
        for (unsigned i = 0; i < iterations; ++i) {
            switch (i % 3) {
            case 0: concurrent.read(3840, 3840); break;
            case 1: concurrent.read(1920, 3840); break;
            case 2: concurrent.reject(eld::PixelPcmRecoveryReject::NativeMutexBusy); break;
            }
        }
        finished.fetch_add(1, std::memory_order_release);
    });
    uint64_t previous_calls = 0, previous_bytes = 0;
    while (finished.load(std::memory_order_acquire) != workers) {
        snapshot = concurrent.snapshot();
        assert(snapshot.bound && snapshot.completed_calls >= previous_calls && snapshot.returned_bytes >= previous_bytes);
        assert(snapshot.completed_calls <= workers * iterations);
        previous_calls = snapshot.completed_calls;
        previous_bytes = snapshot.returned_bytes;
    }
    for (auto& thread : threads) thread.join();
    snapshot = concurrent.snapshot();
    const uint64_t each = workers * iterations / 3;
    assert(snapshot.completed_calls == workers * iterations);
    assert(snapshot.full == each && snapshot.partial == each && snapshot.data_empty == 0);
    assert(snapshot.returned_bytes == each * (3840 + 1920));
    for (size_t i = 0; i < snapshot.rejected.size(); ++i)
        assert(snapshot.rejected[i] == (i == static_cast<size_t>(eld::PixelPcmRecoveryReject::NativeMutexBusy) ? each : 0));
}
