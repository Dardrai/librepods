// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../main/cpp/eld/rtp_overwait_ledger.h"
#include "../../main/cpp/eld/rtp_trial_control.h"
#include "eld_rtp_packet_cases.h"
#include <cassert>

int main() {
    test_rtp_packet();
    using eld::rtp_overwait_skip;
    constexpr uint64_t start = 1000000;
    assert(rtp_overwait_skip(0, start) == 0);
    assert(rtp_overwait_skip(start, start - 1) == 0);
    assert(rtp_overwait_skip(start, start) == 0);
    assert(rtp_overwait_skip(start, start + 10000) == 0);
    assert(rtp_overwait_skip(start, start + 30000) == 0);
    assert(rtp_overwait_skip(start, start + 30001) == 3);
    assert(rtp_overwait_skip(start, start + 39999) == 3);
    assert(rtp_overwait_skip(start, start + 40000) == 4);
    assert(rtp_overwait_skip(start, start + 335000) == 33);
    assert(rtp_overwait_skip(start, start + 500000) == 50);
    assert(rtp_overwait_skip(start, start + 500001) == 0);
    assert(rtp_overwait_skip(1, UINT64_MAX) == 0);
    assert(rtp_overwait_skip(UINT64_MAX - 70000, UINT64_MAX) == 7);
    assert(eld::rtp_armed_gap_candidate(86999) == 0);
    assert(eld::rtp_armed_gap_candidate(89636) == 9);
    assert(eld::rtp_armed_gap_candidate(90333) == 9);
    assert(eld::rtp_armed_gap_candidate(93000) == 9);
    assert(eld::rtp_armed_gap_candidate(93001) == 0);

    // Elapsed output silence alone does not distinguish an absent producer
    // frame from retained audio waiting for a delayed encoder callback.
    using Reason = eld::RtpNaturalGapRejection;
    const eld::RtpNaturalGapState shortage{true, false, false, false, false, start, start, start, start};
    assert(eld::rtp_natural_gap_rejection(shortage) == Reason::None);
    auto gap = shortage;
    gap.ordinary_shortage = false;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::NoShortage);
    gap = shortage; gap.retained_pcm = true;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::RetainedPcm);
    gap = shortage; gap.staged_au = true;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::StagedAu);
    gap = shortage; gap.additional_au = true;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::AdditionalAu);
    gap = shortage; gap.recovery_pending = true;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::RecoveryPending);
    for (const auto offset : {uint64_t(0), uint64_t(2000), uint64_t(2001)}) {
        gap = shortage; gap.callback_us = start + offset;
        gap.started_us = gap.ready_us = gap.callback_us;
        const auto expected = offset <= 2000 ? Reason::None : Reason::CallbackDebt;
        assert(eld::rtp_natural_gap_rejection(gap) == expected);
        gap.callback_us = start - offset;
        gap.started_us = gap.ready_us = gap.callback_us;
        assert(eld::rtp_natural_gap_rejection(gap) == expected);
    }
    gap = shortage; gap.callback_us = 0;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::CallbackDebt);
    gap = shortage; gap.due_us = 0;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::CallbackDebt);
    gap = shortage; gap.callback_us = UINT64_MAX;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::CallbackDebt);
    for (const auto work : {uint64_t(9999), uint64_t(10000), uint64_t(40000)}) {
        gap = shortage; gap.ready_us = start + work;
        assert(eld::rtp_natural_gap_rejection(gap) == (work < 10000 ? Reason::None : Reason::WorkBudget));
    }
    for (const auto delay : {uint64_t(2000), uint64_t(2001), uint64_t(40000)}) {
        gap = shortage; gap.started_us = gap.ready_us = start + delay;
        assert(eld::rtp_natural_gap_rejection(gap) == (delay <= 2000 ? Reason::None : Reason::CallbackDebt));
    }
    gap = shortage; gap.started_us = 0;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::InvalidClock);
    gap = shortage; gap.ready_us = 0;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::InvalidClock);
    gap = shortage; gap.started_us = start - 1;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::InvalidClock);
    gap = shortage; gap.ready_us = start - 1;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::InvalidClock);
    gap = shortage; gap.ready_us = UINT64_MAX;
    assert(eld::rtp_natural_gap_rejection(gap) == Reason::WorkBudget);

    eld::RtpOverwaitLedger ledger;
    constexpr uintptr_t stream = 42;
    assert(ledger.adjust(7, stream, 65534, 9600, 4094, 3) == 65534);
    assert(ledger.adjust(7, stream, 65535, 10080, 4095, 3) == 2);
    assert(ledger.adjust(7, stream, 65535, 10080, 4095, 3) == 2); // Retry with original header.
    assert(ledger.adjust(7, stream, 2, 10080, 4095, 3) == 2);     // Retry with adjusted header.
    assert(ledger.adjust(7, stream, 0, 10560, 0, 0) == 3);        // Both packet counters wrap.
    assert(ledger.adjust(7, stream, 1, 11040, 1, 4) == 8);        // Another stall accumulates.
    assert(ledger.adjust(7, stream, 4, 11520, 2, 4) == 11);       // Stock already signaled a gap.
    assert(ledger.adjust(7, stream, 5, 12480, 3, 4) == 12);       // Timestamp jump.
    assert(ledger.adjust(7, stream, 6, 12960, 5, 4) == 13);       // AU jump.
    assert(ledger.adjust(7, stream, 7, 13440, 6, 0) == 14);       // Stop treatment, retain offset.
    assert(ledger.adjust(7, stream, 8, 13920, 7, 51) == 15);      // Out of the experiment's range.
    assert(ledger.adjust(6, stream, 9, 960, 8, 3) == 9);          // Late packet from older stream.
    assert(ledger.adjust(7, stream + 1, 9, 0, 0, 3) == 9);
    assert(ledger.adjust(8, 0, 9, 0, 0, 3) == 9);
    assert(ledger.adjust(0, stream, 9, 0, 0, 3) == 9);
    assert(ledger.offset() == 7);
    auto refused = ledger;
    assert(refused.adjust(7, stream, 9, 14400, 8, 3) == 19);
    assert(ledger.adjust(7, stream, 10, 14880, 9, 3) == 17);     // Only commit accepted writes.
    assert(ledger.adjust(7, stream, 11, 0, 0, 0) == 18);         // Feeding reset in same transport.
    assert(ledger.adjust(8, stream, 11, 0, 0, 3) == 11);         // Reopened at same address.
    assert(ledger.offset() == 0);
    assert(ledger.adjust(8, stream, 65535, UINT32_MAX - 479, 4095, 0) == 65535);
    assert(ledger.adjust(8, stream, 0, 0, 0, 3) == 3);           // RTP sequence, time and AU wrap.

    using eld::rtp_trial_arm;
    assert(rtp_trial_arm("42:9:10000:A", 42, 9, 10000) == 'A');
    assert(rtp_trial_arm("42:9:15000:B", 42, 9, 10000) == 'B');
    assert(rtp_trial_arm("42:9:15000:C", 42, 9, 10000) == 'C');
    assert(rtp_trial_arm("42:9:15001:B", 42, 9, 10000) == 0);
    assert(rtp_trial_arm("42:9:9999:B", 42, 9, 10000) == 0);
    assert(rtp_trial_arm("42:9:10000:A", 43, 9, 10000) == 0);
    assert(rtp_trial_arm("42:9:10000:A", 42, 10, 10000) == 0);
    for (const auto* malformed : {"", "on", "42:9:10000", "42::10000:B", "42:9:10000:BB", "42:9:10000:D",
                                  "42:9:10000:B:", "42:9:-1:B", "42:9:18446744073709551616:B"}) {
        assert(rtp_trial_arm(malformed, 42, 9, 10000) == 0);
    }
}
