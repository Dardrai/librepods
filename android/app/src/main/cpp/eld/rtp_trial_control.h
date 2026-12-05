// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <charconv>
#include <cstdint>
#include <string_view>

namespace eld {
// A stale shell command must never interrupt a later connection or process.
inline char rtp_trial_arm(std::string_view command, uint32_t pid, uint64_t generation, uint64_t now_ms) {
    uint64_t fields[3]{};
    for (auto& field : fields) {
        const auto* begin = command.data();
        if (command.empty()) return 0;
        const auto* end = begin + command.size();
        const auto result = std::from_chars(begin, end, field);
        if (result.ec != std::errc{} || result.ptr == end || *result.ptr != ':') return 0;
        command.remove_prefix(result.ptr - begin + 1);
    }
    if (fields[0] != pid || fields[1] != generation || fields[2] < now_ms || fields[2] - now_ms > 5000) return 0;
    return command.size() == 1 && command[0] >= 'A' && command[0] <= 'C' ? command[0] : 0;
}
}
