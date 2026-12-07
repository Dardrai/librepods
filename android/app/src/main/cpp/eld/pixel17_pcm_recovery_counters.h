// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>

namespace eld {
enum class PixelPcmRecoveryReject : size_t {
    ArgumentOrTicket,
    LifetimeBusy,
    LifecycleOrFeed,
    NativeMutexBusy,
    NativeMutexError,
    InactiveSession,
    InvalidQueue,
    Count
};
inline constexpr size_t kPixelPcmRecoveryRejectCount = static_cast<size_t>(PixelPcmRecoveryReject::Count);

struct PixelPcmRecoverySnapshot {
    bool bound = false;
    uint64_t completed_calls = 0;
    uint64_t returned_bytes = 0;
    uint64_t full = 0;
    uint64_t partial = 0;
    uint64_t data_empty = 0; // No complete interleaved PCM frame was available.
    std::array<uint64_t, kPixelPcmRecoveryRejectCount> rejected{};
    uint64_t queue_capacity_bytes = 0;
    uint64_t queue_available_bytes = 0;
    uint64_t staged_bytes = 0;
};

// Bluetooth-process lifetime: feeding resets and native route changes do not
// erase evidence. There is deliberately no live reset. Only completed attempts
// are counted; observing the ordinary source/client hooks is not a recovery read.
class PixelPcmRecoveryCounters {
    static_assert(std::atomic<uint64_t>::is_always_lock_free);
    static_assert(std::atomic<bool>::is_always_lock_free);
public:
    void set_bound() noexcept { bound_.store(true, std::memory_order_relaxed); }

    // Last valid pre-read observation; zero until observed, retained across sessions.
    // The caller already owns the native feed lock and has validated these values.
    void observe_queue(uint64_t capacity, uint64_t available, uint64_t staged) noexcept {
        queue_capacity_bytes_.store(capacity, std::memory_order_relaxed);
        queue_available_bytes_.store(available, std::memory_order_relaxed);
        staged_bytes_.store(staged, std::memory_order_relaxed);
    }

    uint32_t reject(PixelPcmRecoveryReject reason) noexcept {
        rejected_[static_cast<size_t>(reason)].fetch_add(1, std::memory_order_relaxed);
        return 0;
    }

    // Preserve the reader's result. The caller has already enforced read bounds.
    uint32_t read(uint32_t count, uint32_t requested) noexcept {
        if (!count) data_empty_.fetch_add(1, std::memory_order_relaxed);
        else {
            returned_bytes_.fetch_add(count, std::memory_order_relaxed);
            (count == requested ? full_ : partial_).fetch_add(1, std::memory_order_relaxed);
        }
        return count;
    }

    // Independent atomic loads never acquire the feed/encoder locks or retry.
    // A live snapshot can cross a read completion; bytes and outcomes may then
    // differ by in-flight updates. Completed calls are derived from the sampled
    // outcomes. The last queue fields can cross observations too; they are not an
    // atomic occupancy sample. All fields are exact once the reader is quiescent.
    PixelPcmRecoverySnapshot snapshot() const noexcept {
        PixelPcmRecoverySnapshot result;
        result.bound = bound_.load(std::memory_order_relaxed);
        result.returned_bytes = returned_bytes_.load(std::memory_order_relaxed);
        result.full = full_.load(std::memory_order_relaxed);
        result.partial = partial_.load(std::memory_order_relaxed);
        result.data_empty = data_empty_.load(std::memory_order_relaxed);
        result.completed_calls = result.full + result.partial + result.data_empty;
        for (size_t i = 0; i < result.rejected.size(); ++i) {
            result.rejected[i] = rejected_[i].load(std::memory_order_relaxed);
            result.completed_calls += result.rejected[i];
        }
        result.queue_capacity_bytes = queue_capacity_bytes_.load(std::memory_order_relaxed);
        result.queue_available_bytes = queue_available_bytes_.load(std::memory_order_relaxed);
        result.staged_bytes = staged_bytes_.load(std::memory_order_relaxed);
        return result;
    }

private:
    std::atomic<bool> bound_{false};
    std::atomic<uint64_t> returned_bytes_{0}, full_{0}, partial_{0}, data_empty_{0};
    std::array<std::atomic<uint64_t>, kPixelPcmRecoveryRejectCount> rejected_{{0, 0, 0, 0, 0, 0, 0}};
    std::atomic<uint64_t> queue_capacity_bytes_{0}, queue_available_bytes_{0}, staged_bytes_{0};
};
}
