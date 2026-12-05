// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdint>

namespace eld {
inline constexpr uint64_t kRtpTrialPacketUs = 10000;
inline constexpr uint64_t kRtpTrialMaxWaitUs = 500000;
inline constexpr uint64_t kRtpArmedGapUs = 90000;
inline constexpr uint64_t kRtpArmedGapToleranceUs = 3000;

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
