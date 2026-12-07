// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace eld {
inline void copy_pixel_pcm_ring(uint8_t* out, const uint8_t* buffer, size_t capacity,
    uint64_t cursor, size_t count) {
    const size_t offset = cursor % capacity;
    const size_t tail = std::min(count, capacity - offset);
    std::memcpy(out, buffer + offset, tail);
    if (tail < count) std::memcpy(out + tail, buffer, count - tail);
}

// Caller holds both the feed lifetime and the native client's PCM mutex.
template<class Read>
size_t drain_pixel_pcm(uint8_t* out, size_t bytes, size_t frame_bytes, uint8_t* staging,
    size_t& staged, size_t available, Read read) {
    if (available > SIZE_MAX - staged) return 0;
    size_t count = std::min(bytes, staged + available);
    count -= count % frame_bytes;
    if (!count) return 0;

    const size_t from_stage = std::min(staged, count);
    if (from_stage < count && !read(out + from_stage, count - from_stage)) return 0;
    if (from_stage) {
        std::memcpy(out, staging, from_stage);
        staged -= from_stage;
        std::memmove(staging, staging + from_stage, staged);
    }
    return count;
}
}
