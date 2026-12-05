// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "rtp_overwait.h"
#include "wire.h"

namespace eld {
// Called in send order on the selected media channel. The caller retains the
// adjusted value on the packet for any retry that occurs after a newer write.
class RtpOverwaitLedger {
public:
    uint16_t adjust(uint64_t media_generation, uintptr_t stream_identity, uint16_t stock,
                    uint32_t timestamp, uint16_t au, uint16_t delta) {
        if (!stream_identity || !media_generation || media_generation < generation_) return stock;
        if (media_generation > generation_) {
            generation_ = media_generation;
            stream_ = stream_identity;
            offset_ = 0;
        } else {
            if (stream_ != stream_identity) return stock;
            if (timestamp == last_timestamp_ && au == last_au_ &&
                (stock == last_stock_ || stock == last_adjusted_))
                return last_adjusted_;
            // Only signal a missing outer packet for uninterrupted encoded audio.
            if (stock == static_cast<uint16_t>(last_stock_ + 1) &&
                timestamp == last_timestamp_ + static_cast<uint32_t>(kFrameSamples) &&
                au == ((last_au_ + 1) & 0xfff) &&
                delta <= kRtpTrialMaxWaitUs / kRtpTrialPacketUs) {
                offset_ = static_cast<uint16_t>(offset_ + delta);
            }
        }
        last_stock_ = stock;
        last_timestamp_ = timestamp;
        last_au_ = au;
        last_adjusted_ = static_cast<uint16_t>(stock + offset_);
        return last_adjusted_;
    }

    uint16_t offset() const { return offset_; }

private:
    uint64_t generation_ = 0;
    uintptr_t stream_ = 0;
    uint32_t last_timestamp_ = 0;
    uint16_t last_stock_ = 0;
    uint16_t last_au_ = 0;
    uint16_t last_adjusted_ = 0;
    uint16_t offset_ = 0;
};
}
