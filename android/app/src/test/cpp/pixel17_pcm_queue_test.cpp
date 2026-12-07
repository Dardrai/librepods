// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../main/cpp/eld/pixel17_pcm_queue.h"

#include <cassert>

int main() {
    uint8_t staging[16]{1, 2, 3};
    uint8_t out[16]{};
    size_t staged = 3;
    unsigned reads = 0;
    const auto unavailable = [&](uint8_t*, size_t) { ++reads; return false; };
    assert(!eld::drain_pixel_pcm(out, sizeof(out), 8, staging, staged, 0, unavailable));
    assert(!eld::drain_pixel_pcm(out, sizeof(out), 8, staging, staged, 4, unavailable));
    assert(staged == 3 && !reads);
    assert(!eld::drain_pixel_pcm(out, sizeof(out), 8, staging, staged, 5, unavailable));
    assert(staged == 3 && reads == 1);
    const auto read = [&](uint8_t* dest, size_t count) {
        ++reads;
        assert(count == 5);
        for (size_t i = 0; i < count; ++i) dest[i] = static_cast<uint8_t>(4 + i);
        return true;
    };
    assert(eld::drain_pixel_pcm(out, sizeof(out), 8, staging, staged, 7, read) == 8);
    assert(staged == 0 && reads == 2);
    for (size_t i = 0; i < 8; ++i) assert(out[i] == 1 + i);
    staged = 11;
    for (size_t i = 0; i < staged; ++i) staging[i] = static_cast<uint8_t>(i + 1);
    assert(eld::drain_pixel_pcm(out, 8, 8, staging, staged, 0, unavailable) == 8);
    assert(staged == 3 && reads == 2 && staging[0] == 9 && staging[2] == 11);

    const uint8_t ring[]{1, 2, 3, 4, 5, 6, 7, 8};
    eld::copy_pixel_pcm_ring(out, ring, sizeof(ring), 14, 5);
    assert(out[0] == 7 && out[1] == 8 && out[2] == 1 && out[3] == 2 && out[4] == 3);
}
