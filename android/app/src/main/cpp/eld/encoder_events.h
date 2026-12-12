// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>

namespace eld {
enum class EncoderEventFlag : uint32_t {
    Underflow = 1U << 0,
    RecoveryDeferred = 1U << 1,
    WorkBudget = 1U << 2,
    CatchUpExpired = 1U << 3,
    QueueFull = 1U << 4,
    HostDiscard = 1U << 5,
    SlowRead = 1U << 6,
    LongCallback = 1U << 7,
    LateCallback = 1U << 8,
    DeadlineRebased = 1U << 9,
    EncoderFailure = 1U << 10,
    EmptyOutput = 1U << 11,
    InvalidClock = 1U << 12,
    ShortageExpired = 1U << 13,
};
inline constexpr uint32_t encoder_event_bit(EncoderEventFlag flag) {
    return static_cast<uint32_t>(flag);
}
inline constexpr size_t kEncoderEventCapacity = 32;

// Metadata only: no PCM, coded audio, pointers or peer identifiers. A record is
// one anomalous callback, or a run of consecutive callbacks with the same flags,
// generation and source-clock mode. Byte/read counts sum across that run; timing
// values are maxima. The before/after fields bound the entire run. Host queue is
// the encoder's callback-entry snapshot, not FMQ occupancy or receiver headroom.
struct EncoderEvent {
    // CLOCK_BOOTTIME when the host supplies it; zero is unavailable. InvalidClock
    // identifies a bad supplied clock, rather than a legacy host with none.
    uint64_t first_us = 0, last_us = 0;
    uint64_t generation = 0, callbacks = 1;
    uint64_t packet_begin = 0, packet_end = 0;
    uint64_t callback_gap_us = 0, due_lag_us = 0, read_max_us = 0, work_max_us = 0;
    uint64_t ordinary_reads = 0, recovery_reads = 0, requested_bytes = 0, returned_bytes = 0;
    uint64_t host_queue = 0;
    uint32_t flags = 0;
    uint32_t partial_begin = 0, partial_end = 0;
    uint32_t staged_begin = 0, staged_end = 0;
    uint32_t timestamp_begin = 0, timestamp_end = 0;
    uint32_t clock_phase = 0, interval_tenths = 10;
    uint16_t au_begin = 0, au_end = 0, primer_begin = 0, primer_end = 0;
};
struct EncoderEventSnapshot {
    std::array<EncoderEvent, kEncoderEventCapacity> events{}; // Oldest to newest.
    size_t count = 0;
    uint64_t anomalous_callbacks = 0, overwritten_spans = 0;
};

// All access is under the existing encoder mutex. Recording never allocates,
// logs, samples a clock or takes another lock. History survives encoder init,
// feeding reset and cleanup so a resume does not erase the preceding evidence.
class EncoderEventHistory {
public:
    void observe(const EncoderEvent& event) noexcept {
        if (!event.flags) {
            consecutive_ = false;
            return;
        }
        anomalous_callbacks_ += event.callbacks;
        if (count_ && consecutive_) {
            auto& previous = events_[(next_ + kEncoderEventCapacity - 1) % kEncoderEventCapacity];
            const bool valid_time = previous.first_us && previous.last_us >= previous.first_us &&
                event.first_us >= previous.last_us &&
                event.first_us - previous.last_us <= 1000000 && event.last_us >= event.first_us;
            if (valid_time && !(event.flags & encoder_event_bit(EncoderEventFlag::InvalidClock)) &&
                previous.flags == event.flags && previous.generation == event.generation &&
                previous.clock_phase == event.clock_phase && previous.interval_tenths == event.interval_tenths) {
                previous.last_us = event.last_us;
                previous.callbacks += event.callbacks;
                previous.packet_end = event.packet_end;
                previous.callback_gap_us = std::max(previous.callback_gap_us, event.callback_gap_us);
                previous.due_lag_us = std::max(previous.due_lag_us, event.due_lag_us);
                previous.read_max_us = std::max(previous.read_max_us, event.read_max_us);
                previous.work_max_us = std::max(previous.work_max_us, event.work_max_us);
                previous.ordinary_reads += event.ordinary_reads;
                previous.recovery_reads += event.recovery_reads;
                previous.requested_bytes += event.requested_bytes;
                previous.returned_bytes += event.returned_bytes;
                previous.host_queue = std::max(previous.host_queue, event.host_queue);
                previous.partial_end = event.partial_end;
                previous.staged_end = event.staged_end;
                previous.timestamp_end = event.timestamp_end;
                previous.au_end = event.au_end;
                previous.primer_end = event.primer_end;
                return;
            }
        }
        events_[next_] = event;
        next_ = (next_ + 1) % kEncoderEventCapacity;
        if (count_ < kEncoderEventCapacity) ++count_;
        else ++overwritten_spans_;
        consecutive_ = true;
    }

    EncoderEventSnapshot snapshot() const noexcept {
        EncoderEventSnapshot result;
        result.count = count_;
        result.anomalous_callbacks = anomalous_callbacks_;
        result.overwritten_spans = overwritten_spans_;
        const auto first = (next_ + kEncoderEventCapacity - count_) % kEncoderEventCapacity;
        for (size_t i = 0; i < count_; ++i) result.events[i] = events_[(first + i) % kEncoderEventCapacity];
        return result;
    }

private:
    std::array<EncoderEvent, kEncoderEventCapacity> events_{};
    size_t next_ = 0, count_ = 0;
    uint64_t anomalous_callbacks_ = 0, overwritten_spans_ = 0;
    bool consecutive_ = false;
};
}
