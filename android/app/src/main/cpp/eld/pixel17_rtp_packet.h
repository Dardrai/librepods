// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "encoder_interface.h"
#include "wire.h"
#include <algorithm>
#include <cstring>

namespace eld::pixel17_rtp {
// The producer owns 32 bytes ahead of its AU. BT_HDR data[0..3] is the host
// timestamp; the stock RTP and optional SCMS headers start at data[20] or [19].
constexpr size_t au_offset = 32;
enum class Phase : uint8_t { Queued = 0x71, Sent = 0x72, QueuedWarm = 0x73 };
struct Tag { uint32_t generation; uint16_t value; Phase phase; };
enum class WriteResult : uint8_t { Refused, Accepted, Congested };
struct WriteCounters {
    uint64_t congested = 0, refused = 0;
    WriteResult observe(uint8_t result) {
        // Pinned L2CAP returns 1 for success and 2 for an accepted, congested write.
        if (result == 1) return WriteResult::Accepted;
        if (result == 2) {
            ++congested;
            return WriteResult::Congested;
        }
        ++refused;
        return WriteResult::Refused;
    }
};
struct WriteTiming {
    uint64_t samples = 0, last_send_us = 0, max_gap_us = 0, gaps = 0, max_call_us = 0, slow_calls = 0;
    uint64_t max_prepare_us = 0, max_gap_end_us = 0, max_gap_prepare_us = 0;
    uint64_t last_gap_us = 0, last_gap_end_us = 0, last_gap_prepare_us = 0, last_slow_end_us = 0;
    uint16_t max_gap_seq = 0, last_gap_seq = 0;
    uint32_t max_gap_timestamp = 0, last_gap_timestamp = 0;

    void break_run() { last_send_us = 0; }

    void observe(uint64_t entry_us, uint64_t start_us, uint64_t end_us, uint16_t sequence, uint32_t timestamp) {
        if (!start_us || end_us < start_us) { break_run(); return; }
        const auto prepare_us = entry_us && entry_us <= start_us ? start_us - entry_us : 0;
        ++samples;
        max_prepare_us = std::max(max_prepare_us, prepare_us);
        if (last_send_us && start_us >= last_send_us) {
            const auto gap = start_us - last_send_us;
            if (gap > max_gap_us) {
                max_gap_us = gap;
                max_gap_end_us = start_us;
                max_gap_seq = sequence;
                max_gap_timestamp = timestamp;
                max_gap_prepare_us = prepare_us;
            }
            if (gap >= 15000) {
                ++gaps;
                last_gap_us = gap;
                last_gap_end_us = start_us;
                last_gap_seq = sequence;
                last_gap_timestamp = timestamp;
                last_gap_prepare_us = prepare_us;
            }
        }
        last_send_us = start_us;
        const auto call = end_us - start_us;
        max_call_us = std::max(max_call_us, call);
        if (call >= 5000) { ++slow_calls; last_slow_end_us = end_us; }
    }
};
inline uint32_t native_u32(const uint8_t* p) {
    uint32_t result;
    std::memcpy(&result,p,sizeof(result));
    return result;
}
inline uint16_t be16(const uint8_t* p) { return uint16_t(p[0]) << 8 | p[1]; }
inline uint64_t signature(const PacketHeader* packet, const uint8_t* data, Tag tag, uint64_t cookie) {
    // Bind to the original allocation as well as its timestamp and AU. A different
    // stream's duplicated buffer can carry the same headroom bytes and must fail.
    uint64_t bits = cookie ^ reinterpret_cast<uintptr_t>(packet);
    bits = (bits ^ (uint64_t(native_u32(data)) << 32 | native_u32(data + au_offset))) * UINT64_C(0x9e3779b185ebca87);
    bits ^= uint64_t(tag.generation) << 32 | uint64_t(tag.value) << 8 | uint8_t(tag.phase);
    return (bits ^ (bits >> 29)) * UINT64_C(0xc2b2ae3d27d4eb4f);
}
inline void write_tag(PacketHeader* packet, Tag tag, uint64_t cookie) {
    auto* data = reinterpret_cast<uint8_t*>(packet + 1);
    const uint64_t seal = signature(packet, data, tag, cookie);
    std::memcpy(data + 4, &seal, sizeof(seal));
    std::memcpy(data + 12, &tag.generation, sizeof(tag.generation));
    std::memcpy(data + 16, &tag.value, sizeof(tag.value));
    data[18] = uint8_t(tag.phase);
}
struct Media {
    Tag tag;
    uint8_t* rtp;
    uint32_t timestamp;
    uint16_t stock;
    uint16_t au;
};
inline bool read_media(PacketHeader* packet, uint64_t cookie, uint64_t sent_cookie, Media* out) {
    if (!packet || !out || packet->layer_specific != 1 ||
        (packet->offset != 19 && packet->offset != 20)) return false;
    const size_t headers = au_offset - packet->offset + kAuHeaderSize;
    if (packet->len <= headers || packet->len > headers + kMaximumAu) return false;
    auto* data = reinterpret_cast<uint8_t*>(packet + 1);
    auto* rtp = data + packet->offset;
    const auto* au = data + au_offset;
    const uint32_t ts = uint32_t(be16(rtp + 4)) << 16 | be16(rtp + 6);
    if (rtp[0] != 0x80 || (rtp[1] & 0x7f) != 96 || ts != native_u32(data) ||
        (au[0] >> 4) != 0xb || (au[2] >> 4) != 1 ||
        (be16(au + 2) & 0xfff) != packet->len - headers) return false;
    Tag tag{};
    std::memcpy(&tag.generation, data + 12, sizeof(tag.generation));
    std::memcpy(&tag.value, data + 16, sizeof(tag.value));
    tag.phase = static_cast<Phase>(data[18]);
    if (!tag.generation || (tag.phase != Phase::Queued && tag.phase != Phase::Sent &&
                            tag.phase != Phase::QueuedWarm)) return false;
    uint64_t seal;
    std::memcpy(&seal, data + 4, sizeof(seal));
    if (seal != signature(packet, data, tag, tag.phase == Phase::Sent ? sent_cookie : cookie)) return false;
    *out = {tag, rtp, ts, be16(rtp + 2), static_cast<uint16_t>(be16(au) & 0xfff)};
    return true;
}
}
