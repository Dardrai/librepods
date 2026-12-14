// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>

namespace eld {
// A cache in the sender can advance before a packet is even built. Only a
// peer's own register-notification or paired response establishes the level.
struct ExactVolumeProof {
    uint64_t generation = 0, serial = 0, confirmedMs = 0;
    int level = -1, request = -1, accepted = -1, label = -1;
    bool pending = false;
};

class ExactVolumeLedger {
    struct Channel {
        uint8_t peer[6]{};
        int subscription = -1;
        bool interim = false;
        ExactVolumeProof proof{};
    };
    Channel links[256]{};
    uint64_t generation = 0;

public:
    void link(uint8_t handle, unsigned event, unsigned result, const uint8_t* peer) {
        if (event > 3) return; // Congestion and browse have independent lifetimes.
        auto& ch = links[handle];
        ch = Channel{};
        if (event <= 1 && !result && peer) {
            for (auto& previous : links) {
                if (!previous.proof.generation || std::memcmp(previous.peer, peer, 6)) continue;
                previous.proof = ExactVolumeProof{};
                previous.proof.generation = ++generation;
                previous.subscription = -1;
            }
            std::memcpy(ch.peer, peer, 6);
            ch.proof.generation = ++generation;
        }
    }

    ExactVolumeProof read(const uint8_t* peer) const {
        ExactVolumeProof p{};
        if (!peer) return p;
        for (const auto& ch : links) {
            if (!ch.proof.generation || std::memcmp(ch.peer, peer, 6)) continue;
            if (p.generation) return {}; // Ambiguous control connection.
            p = ch.proof;
        }
        return p;
    }

    void packet(uint8_t handle, uint8_t label, bool response, const uint8_t* avc,
                size_t size, uint64_t nowMs) {
        auto& ch = links[handle];
        auto& p = ch.proof;
        if (!p.generation || label > 15 || !avc) return;
        // A reused transaction label invalidates its previous association.
        if (!response) {
            if (label == ch.subscription) ch.subscription = -1;
            if (p.pending && label == p.label) p.pending = false;
        }
        static constexpr uint8_t panel[] = {0x48, 0, 0, 0x19, 0x58};
        if (size < 11 || size > 15 || std::memcmp(avc+1, panel, sizeof(panel)) ||
            avc[7] != 0 || avc[8] != 0 || avc[9] != size - 10) return;
        if (avc[6] == 0x31 && avc[10] == 0x0d) {
            if (!response && size == 15 && avc[0] == 3) {
                ch.subscription = label;
                ch.interim = false;
            } else if (response && size == 12 && label == ch.subscription && avc[11] < 128 &&
                       avc[0] == (ch.interim ? 0x0d : 0x0f)) {
                if (ch.interim) ch.subscription = -1;
                ch.interim = true;
                ++p.serial;
                p.level = avc[11];
                p.confirmedMs = nowMs;
                p.label = p.request = p.accepted = -1;
                p.pending = false;
            }
        } else if (avc[6] == 0x50 && size == 11) {
            if (!response && !avc[0] && avc[10] < 128) {
                ++p.serial;
                p.request = avc[10];
                p.accepted = p.level = -1;
                p.confirmedMs = 0;
                p.label = label;
                p.pending = true;
            } else if (response && p.pending && p.label == label) {
                p.pending = false;
                if (avc[0] == 9 && avc[10] < 128) {
                    p.accepted = p.level = avc[10];
                    p.confirmedMs = nowMs;
                }
            }
        }
    }
};
} // namespace eld
