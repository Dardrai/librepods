// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdint>

namespace eld {
inline constexpr uint64_t kRtpTrialPacketUs = 10000;
inline constexpr uint64_t kRtpTrialMaxWaitUs = 500000;
inline constexpr uint64_t kRtpArmedGapUs = 90000;
inline constexpr uint64_t kRtpArmedGapToleranceUs = 3000;

enum class RtpNaturalGapRejection : uint8_t {
    None, NoShortage, RetainedPcm, StagedAu, AdditionalAu, RecoveryPending, CallbackDebt,
    InvalidClock, WorkBudget
};
struct RtpNaturalGapState {
    bool ordinary_shortage = false;
    bool retained_pcm = false;
    bool staged_au = false;
    bool additional_au = false;
    bool recovery_pending = false;
    uint64_t callback_us = 0;
    uint64_t due_us = 0;
    uint64_t started_us = 0;
    uint64_t ready_us = 0;
};
// An output gap also occurs when an encoder callback is late while PCM is still
// queued. Do not combine source catch-up with a receiver-position correction.
// An ordinary incomplete read is the positive shortage evidence available here;
// a full but slow read cannot distinguish producer wait from other blocking.
inline constexpr RtpNaturalGapRejection rtp_natural_gap_rejection(const RtpNaturalGapState& gap) {
    if (gap.retained_pcm) return RtpNaturalGapRejection::RetainedPcm;
    if (gap.staged_au) return RtpNaturalGapRejection::StagedAu;
    if (gap.additional_au) return RtpNaturalGapRejection::AdditionalAu;
    if (gap.recovery_pending) return RtpNaturalGapRejection::RecoveryPending;
    if (!gap.callback_us || !gap.due_us ||
        (gap.callback_us >= gap.due_us ? gap.callback_us - gap.due_us : gap.due_us - gap.callback_us) > 2000)
        return RtpNaturalGapRejection::CallbackDebt;
    // The Android source tick and the Pixel host's actual samples both use
    // CLOCK_BOOTTIME. Prior shortage does not license delayed entry or new work
    // that leaves source debt for the next callback to catch up a second time.
    if (!gap.started_us || !gap.ready_us || gap.started_us < gap.callback_us || gap.ready_us < gap.started_us)
        return RtpNaturalGapRejection::InvalidClock;
    if (gap.started_us - gap.callback_us > 2000 ||
        (gap.started_us > gap.due_us && gap.started_us - gap.due_us > 2000))
        return RtpNaturalGapRejection::CallbackDebt;
    if (gap.ready_us - gap.started_us >= kRtpTrialPacketUs)
        return RtpNaturalGapRejection::WorkBudget;
    return gap.ordinary_shortage ? RtpNaturalGapRejection::None : RtpNaturalGapRejection::NoShortage;
}
inline constexpr const char* rtp_natural_gap_rejection_name(RtpNaturalGapRejection reason) {
    switch (reason) {
        case RtpNaturalGapRejection::None: return "none";
        case RtpNaturalGapRejection::NoShortage: return "no_shortage";
        case RtpNaturalGapRejection::RetainedPcm: return "retained_pcm";
        case RtpNaturalGapRejection::StagedAu: return "staged_au";
        case RtpNaturalGapRejection::AdditionalAu: return "additional_au";
        case RtpNaturalGapRejection::RecoveryPending: return "recovery_pending";
        case RtpNaturalGapRejection::CallbackDebt: return "callback_debt";
        case RtpNaturalGapRejection::InvalidClock: return "invalid_clock";
        case RtpNaturalGapRejection::WorkBudget: return "work_budget";
    }
    return "unknown";
}

inline constexpr uint16_t rtp_armed_gap_candidate(uint64_t elapsed_us) {
    // The test compares two counts on the same nominal gap, even if jitter crosses 90 ms.
    return elapsed_us >= kRtpArmedGapUs - kRtpArmedGapToleranceUs &&
           elapsed_us <= kRtpArmedGapUs + kRtpArmedGapToleranceUs
        ? kRtpArmedGapUs / kRtpTrialPacketUs : 0;
}

// The trial sends one 10 ms AU per RTP packet. Tahoe counts the whole wait once
// the supply deadline is more than 20 ms late. Ignore gaps beyond the trial range.
inline constexpr uint16_t rtp_overwait_skip(uint64_t previous_us, uint64_t current_us) {
    if (!previous_us || current_us <= previous_us) return 0;
    const uint64_t elapsed_us = current_us - previous_us;
    if (elapsed_us <= kRtpTrialPacketUs + 20000 || elapsed_us > kRtpTrialMaxWaitUs) return 0;
    return static_cast<uint16_t>(elapsed_us / kRtpTrialPacketUs);
}
}
