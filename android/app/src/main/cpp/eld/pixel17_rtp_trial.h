// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdint>

namespace eld {
struct PacketHeader;
bool pixel17_rtp_ready() noexcept;
bool encoder_rtp_can_adjust(uint32_t encoder_generation);
void pixel17_rtp_stamp(PacketHeader* packet, uint16_t skip, uint64_t encoder_generation, bool warm) noexcept;
}
