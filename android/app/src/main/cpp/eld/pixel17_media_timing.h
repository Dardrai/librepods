// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "pixel17_game_host.h"
#include <array>

namespace eld {
struct Pixel17MediaGap { uint64_t end_us = 0, duration_us = 0; };

struct Pixel17MediaPacket {
    uint16_t acl = 0, cid = 0;
    static Pixel17MediaPacket parse(const uint8_t* bytes, size_t size) {
        if (!bytes || size < 28 || size > 65539) return {};
        const auto word = [bytes](size_t at) { return uint16_t(bytes[at] | (uint16_t(bytes[at+1]) << 8)); };
        const auto handle = word(0);
        const auto flags = handle & 0xf000;
        if ((flags != 0 && flags != 0x2000) || size_t(word(2)) != size-4 || word(4) < 20 ||
            word(6) < 64 || bytes[8] != 0x80 || (bytes[9] & 0x7f) != 0x60 ||
            (bytes[20] & 0xf0) != 0xb0 || (bytes[22] & 0xf0) != 0x10) return {};
        return {uint16_t(handle & 0xfff), word(6)};
    }
};

// Non-destructive peak history. A preflight snapshot cannot consume a gap before the policy poll.
class Pixel17MediaTiming {
public:
    void observe(const Pixel17GameHostState& route, Pixel17MediaPacket packet, uint64_t now_us) {
        if (route.native_sco && same(route)) {
            last_us_ = 0;
            peaks_ = {};
            return;
        }
        if (!live(route) || !packet.cid || packet.acl != route.acl_handle || now_us <= route.started_ns/1000) return;
        if (!same(route)) {
            owner_ = route;
            cid_ = packet.cid;
            last_us_ = 0;
            peaks_ = {};
        }
        if (packet.cid != cid_ || now_us <= last_us_) return;
        if (last_us_ && now_us-last_us_ >= 15000) {
            auto& peak = peaks_[(now_us/bucket_us) % peaks_.size()];
            if (peak.end_us/bucket_us != now_us/bucket_us || now_us-last_us_ >= peak.duration_us)
                peak = {now_us, now_us-last_us_};
        }
        last_us_ = now_us;
    }

    Pixel17MediaGap peak(const Pixel17GameHostState& route, uint64_t now_us) const {
        Pixel17MediaGap result;
        if (!live(route) || !same(route)) return result;
        for (const auto& candidate : peaks_) {
            if (candidate.end_us <= now_us && now_us-candidate.end_us <= 1000000 &&
                candidate.duration_us >= result.duration_us &&
                (candidate.duration_us > result.duration_us || candidate.end_us > result.end_us)) result = candidate;
        }
        return result;
    }

private:
    static constexpr uint64_t bucket_us = 250000;
    static bool live(const Pixel17GameHostState& route) {
        return route.streaming && route.route_valid && route.encoder_ready && !route.native_sco && route.started_ns;
    }
    bool same(const Pixel17GameHostState& route) const {
        return route.media_generation == owner_.media_generation && route.encoder_generation == owner_.encoder_generation &&
            route.started_ns == owner_.started_ns && route.acl_handle == owner_.acl_handle &&
            route.media_cid == owner_.media_cid && route.sco_resumes == owner_.sco_resumes;
    }
    Pixel17GameHostState owner_{};
    uint16_t cid_ = 0;
    uint64_t last_us_ = 0;
    std::array<Pixel17MediaGap,5> peaks_{};
};
}
