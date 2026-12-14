// SPDX-License-Identifier: GPL-3.0-or-later
#include "exact_volume.h"
#include <array>
#include <cassert>

namespace {
using eld::ExactVolumeLedger;
constexpr uint8_t peer[]{1, 2, 3, 4, 5, 6}, other[]{1, 2, 3, 4, 5, 7};
// AV/C bodies without the AVCT header. The Tahoe trace registered on label 7
// and set 63 on label 8. Use a one-unit excursion to test the restore too.
constexpr uint8_t subscribe[]{3, 0x48, 0, 0, 0x19, 0x58, 0x31, 0, 0, 5, 13, 0, 0, 0, 0};
constexpr uint8_t interim[]{15, 0x48, 0, 0, 0x19, 0x58, 0x31, 0, 0, 2, 13, 63};
constexpr uint8_t changed[]{13, 0x48, 0, 0, 0x19, 0x58, 0x31, 0, 0, 2, 13, 59};

void volume(ExactVolumeLedger& ledger, uint8_t label, uint8_t code, uint8_t level,
            uint64_t ms, uint8_t handle = 1) {
    const uint8_t body[]{code, 0x48, 0, 0, 0x19, 0x58, 0x50, 0, 0, 1, level};
    ledger.packet(handle, label, code != 0, body, sizeof(body), ms);
}

void round_trip() {
    ExactVolumeLedger l;
    l.link(1, 0, 0, peer);
    l.packet(1, 7, true, interim, sizeof(interim), 1); // No subscription.
    l.packet(1, 7, false, subscribe, sizeof(subscribe), 2);
    l.packet(1, 6, true, interim, sizeof(interim), 3);
    l.packet(1, 7, true, changed, sizeof(changed), 4); // Must see interim first.
    assert(l.read(peer).level == -1);
    l.packet(1, 7, true, interim, sizeof(interim), 5);
    const auto base = l.read(peer);
    assert(base.generation && base.serial && base.level == 63 && base.confirmedMs == 5);
    volume(l, 8, 0, 62, 6);
    auto p = l.read(peer);
    assert(p.pending && p.request == 62 && p.serial == base.serial + 1);
    assert(p.level == -1 && p.accepted == -1 && !p.confirmedMs);
    volume(l, 8, 9, 62, 7);
    p = l.read(peer);
    assert(!p.pending && p.level == 62 && p.accepted == p.request && p.label == 8);
    assert(p.serial == base.serial + 1 && p.confirmedMs == 7);
    volume(l, 9, 0, 63, 8);
    volume(l, 9, 9, 63, 9);
    p = l.read(peer);
    assert(p.level == base.level && p.generation == base.generation && p.serial == base.serial + 2);
    assert(p.accepted == 63 && p.label == 9 && p.confirmedMs == 9);
    l.packet(1, 7, true, changed, sizeof(changed), 10);
    p = l.read(peer);
    assert(p.serial == base.serial + 3 && p.level == 59 && p.accepted == -1 && p.request == -1);
    volume(l, 9, 9, 63, 11); // Late duplicate cannot undo a stem change.
    assert(l.read(peer).level == 59 && l.read(peer).confirmedMs == 10);
}

void reuse_after_acceptance() {
    ExactVolumeLedger l;
    l.link(1, 0, 0, peer);
    // The Pixel reused label 1 for the restore after the first reply.
    // A previous accepted value cannot stand in for the new response.
    volume(l, 1, 0, 80, 1);
    volume(l, 1, 9, 80, 2);
    const auto set = l.read(peer);
    volume(l, 1, 0, 81, 3);
    const auto pending = l.read(peer);
    assert(pending.serial == set.serial + 1 && pending.pending && pending.accepted == -1);
    volume(l, 1, 9, 81, 4);
    const auto restored = l.read(peer);
    assert(restored.level == 81 && restored.accepted == 81 && restored.serial == pending.serial);
    l.link(2, 1, 0, peer);
    assert(!l.read(peer).generation);
    l.link(2, 3, 0, nullptr);
    assert(l.read(peer).generation != restored.generation && l.read(peer).level == -1);
}

void require_valid_reply() {
    ExactVolumeLedger l;
    l.link(1, 1, 0, peer);
    volume(l, 8, 0, 0x80, 1);
    assert(!l.read(peer).pending);
    constexpr std::array<uint8_t, 11> ack{9, 0x48, 0, 0, 0x19, 0x58, 0x50, 0, 0, 1, 63};
    for (size_t i = 0; i < ack.size(); ++i) {
        auto malformed = ack;
        malformed[i] ^= 0x80;
        volume(l, 8, 0, 63, 2);
        l.packet(1, 8, true, malformed.data(), malformed.size(), 3);
        assert(l.read(peer).accepted == -1 && l.read(peer).level == -1);
    }
    volume(l, 8, 0, 63, 4);
    l.packet(1, 8, true, ack.data(), ack.size() - 1, 5);
    volume(l, 8, 10, 63, 6); // REJECTED consumes the request.
    volume(l, 8, 9, 63, 7);
    assert(!l.read(peer).pending && l.read(peer).accepted == -1);
    volume(l, 9, 0, 63, 8);
    volume(l, 9, 9, 62, 9); // Preserve rounding as evidence, not an exact match.
    const auto p = l.read(peer);
    assert(p.request == 63 && p.level == 62 && p.accepted == 62);
    volume(l, 8, 0, 63, 10);
    l.packet(1, 8, false, subscribe, sizeof(subscribe), 11);
    volume(l, 8, 9, 63, 12);
    assert(!l.read(peer).pending && l.read(peer).accepted == -1);
}

void require_same_link() {
    ExactVolumeLedger l;
    l.link(1, 0, 1, peer);
    assert(!l.read(peer).generation);
    l.link(1, 1, 0, peer);
    l.link(2, 1, 0, other);
    const auto first = l.read(peer).generation;
    volume(l, 8, 0, 63, 1);
    volume(l, 7, 9, 63, 2); // Wrong label.
    volume(l, 8, 9, 63, 3, 2); // Other peer.
    assert(l.read(peer).pending && l.read(other).level == -1);
    l.link(1, 3, 0, nullptr);
    assert(!l.read(peer).generation);
    l.link(1, 0, 0, peer);
    volume(l, 8, 9, 63, 4);
    assert(l.read(peer).level == -1 && l.read(peer).generation != first);
    l.link(2, 1, 0, peer);
    assert(!l.read(peer).generation);
}

void manual_mute_while_pending() {
    ExactVolumeLedger l;
    l.link(1, 0, 0, peer);
    l.packet(1, 7, false, subscribe, sizeof(subscribe), 1);
    l.packet(1, 7, true, interim, sizeof(interim), 2);
    volume(l, 8, 0, 62, 3);
    const auto pending = l.read(peer);
    constexpr uint8_t muted[]{13, 0x48, 0, 0, 0x19, 0x58, 0x31, 0, 0, 2, 13, 0};
    l.packet(1, 7, true, muted, sizeof(muted), 4);
    volume(l, 8, 9, 62, 5);
    const auto p = l.read(peer);
    assert(!p.pending && p.serial > pending.serial && p.accepted == -1 && p.level == 0);
}
} // namespace

int main() {
    round_trip();
    reuse_after_acceptance();
    require_valid_reply();
    require_same_link();
    manual_mute_while_pending();
}
