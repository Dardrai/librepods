// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "../../main/cpp/eld/pixel17_rtp_packet.h"
#include <cassert>

inline void test_rtp_packet() {
    using namespace eld::pixel17_rtp;
    WriteCounters writes;
    assert(writes.observe(1) == WriteResult::Accepted);
    assert(writes.congested == 0 && writes.refused == 0);
    assert(writes.observe(2) == WriteResult::Congested);
    assert(writes.congested == 1 && writes.refused == 0);
    assert(writes.observe(0) == WriteResult::Refused);
    assert(writes.observe(255) == WriteResult::Refused);
    assert(writes.congested == 1 && writes.refused == 2);

    WriteTiming timing;
    timing.observe(950, 1000, 1100, 1, 0);
    timing.observe(10900, 11000, 11500, 2, 480);
    assert(timing.samples == 2 && timing.max_gap_us == 10000 && timing.gaps == 0);
    timing.observe(24000, 26000, 31000, 3, 960);
    assert(timing.gaps == 1 && timing.last_gap_us == 15000 && timing.last_gap_end_us == 26000);
    assert(timing.last_gap_seq == 3 && timing.last_gap_timestamp == 960);
    assert(timing.max_prepare_us == 2000 && timing.last_gap_prepare_us == 2000);
    assert(timing.max_call_us == 5000 && timing.slow_calls == 1 && timing.last_slow_end_us == 31000);
    timing.observe(44000, 46000, 46100, 4, 1440);
    timing.observe(60000, 62000, 62100, 5, 1920);
    assert(timing.max_gap_us == 20000 && timing.max_gap_end_us == 46000);
    assert(timing.max_gap_seq == 4 && timing.max_gap_timestamp == 1440 && timing.max_gap_prepare_us == 2000);
    assert(timing.last_gap_us == 16000 && timing.last_gap_seq == 5);
    timing.observe(0, 0, 0, 6, 2400); // Untimed priming/correction does not bridge the pause.
    timing.observe(200100, 200000, 200100, 7, 2880);
    timing.observe(200000, 210000, 209999, 8, 3360);
    timing.observe(509900, 510000, 510100, 9, 3840);
    assert(timing.samples == 7 && timing.gaps == 3 && timing.max_gap_us == 20000 && timing.max_prepare_us == 2000);

    struct Owned { eld::PacketHeader packet; uint8_t bytes[39]; };
    static_assert(offsetof(Owned, bytes) == sizeof(eld::PacketHeader));
    constexpr uint64_t cookie = 0x676633299aULL, scoped = 0x13d993eULL;
    constexpr uint32_t ts = 0x81592384;
    for (const uint16_t offset : {19, 20}) {
        Owned p{};
        p.packet = {0, 7, 32, 1};
        std::memcpy(p.bytes, &ts, sizeof(ts));
        uint8_t au[] = {0xb7,0x45,0x10,0x03,0x91,0x55,0xee};
        std::memcpy(p.bytes+32, au, sizeof(au));
        write_tag(&p.packet, {13, 5, Phase::Queued}, cookie);
        // Stock Fluoride builds RTP after the stamp and can prepend one SCMS octet.
        p.packet.offset = offset;
        p.packet.len = static_cast<uint16_t>(sizeof(p.bytes) - offset);
        uint8_t rtp[] = {0x80,0xe0,0xff,0xff,0x81,0x59,0x23,0x84,0,0,0,1};
        std::memcpy(p.bytes+offset, rtp, sizeof(rtp));
        if (offset == 19) p.bytes[31] = 2;
        Media m{};
        assert(read_media(&p.packet, cookie, scoped, &m));
        assert(m.tag.value == 5 && m.tag.phase == Phase::Queued && m.tag.generation == 13);
        assert(m.stock == 65535 && m.timestamp == ts && m.au == 0x745);
        Owned copied = p;
        assert(!read_media(&copied.packet, cookie, scoped, &m));
        assert(!read_media(&p.packet, cookie+1, scoped, &m));
        ++p.packet.offset;
        assert(!read_media(&p.packet, cookie, scoped, &m));
        --p.packet.offset;
        --p.packet.len;
        assert(!read_media(&p.packet, cookie, scoped, &m));
        ++p.packet.len;
        p.bytes[offset+4] ^= 1;
        assert(!read_media(&p.packet, cookie, scoped, &m));
        p.bytes[offset+4] ^= 1;
        p.bytes[16] ^= 1;
        assert(!read_media(&p.packet, cookie, scoped, &m));
        p.bytes[16] ^= 1;
        p.packet.layer_specific = 0;
        assert(!read_media(&p.packet, cookie, scoped, &m));
        p.packet.layer_specific = 1;
        write_tag(&p.packet, {13, 5, Phase::QueuedWarm}, cookie);
        assert(read_media(&p.packet, cookie, scoped, &m));
        assert(m.tag.phase == Phase::QueuedWarm && m.tag.value == 5);
        p.bytes[18] = uint8_t(Phase::Queued);
        assert(!read_media(&p.packet, cookie, scoped, &m));
        write_tag(&p.packet, {13, 4, Phase::Sent}, scoped);
        assert(read_media(&p.packet, cookie, scoped, &m));
        assert(m.tag.phase == Phase::Sent && m.tag.value == 4);
        assert(!read_media(&p.packet, cookie, scoped+1, &m));
        assert(!std::memcmp(p.bytes + offset, rtp, sizeof(rtp)));
        assert(!std::memcmp(p.bytes + 32, au, sizeof(au)));
        if (offset == 19) assert(p.bytes[31] == 2);
    }
}
