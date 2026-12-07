// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../main/cpp/eld/encoder_events.h"
#include <cassert>

namespace {
using eld::EncoderEvent;
using eld::EncoderEventFlag;
using eld::EncoderEventHistory;
constexpr auto underflow = eld::encoder_event_bit(EncoderEventFlag::Underflow);
constexpr auto invalid_clock = eld::encoder_event_bit(EncoderEventFlag::InvalidClock);

EncoderEvent sample(uint64_t start, uint64_t generation = 1) {
    EncoderEvent event;
    event.first_us = start;
    event.last_us = start + 1000;
    event.generation = generation;
    event.flags = underflow;
    return event;
}

void complete_spans() {
    EncoderEventHistory history;
    auto first = sample(1000000);
    first.packet_begin = 20; first.packet_end = 21;
    first.callback_gap_us = 30000; first.due_lag_us = 20000;
    first.read_max_us = 8000; first.work_max_us = 9000;
    first.ordinary_reads = 1; first.recovery_reads = 2;
    first.requested_bytes = 5760; first.returned_bytes = 4800;
    first.host_queue = 3;
    first.partial_begin = 0; first.partial_end = 960;
    first.staged_begin = 14; first.staged_end = 0;
    first.timestamp_begin = 9600; first.timestamp_end = 10080;
    first.au_begin = 20; first.au_end = 21;
    first.primer_begin = 1; first.primer_end = 0;
    auto next = sample(1010000);
    next.packet_begin = 21; next.packet_end = 23;
    next.callback_gap_us = 10000; next.due_lag_us = 30000;
    next.read_max_us = 1000; next.work_max_us = 11000;
    next.ordinary_reads = 1; next.recovery_reads = 1;
    next.requested_bytes = 2880; next.returned_bytes = 1920;
    next.host_queue = 5;
    next.partial_begin = 960; next.partial_end = 480;
    next.staged_begin = 0; next.staged_end = 14;
    next.timestamp_begin = 10080; next.timestamp_end = 11040;
    next.au_begin = 21; next.au_end = 23;
    history.observe(first);
    history.observe(next);
    auto snapshot = history.snapshot();
    assert(snapshot.count == 1 && snapshot.anomalous_callbacks == 2 && !snapshot.overwritten_spans);
    const auto& span = snapshot.events[0];
    assert(span.first_us == first.first_us && span.last_us == next.last_us && span.callbacks == 2);
    assert(span.packet_begin == 20 && span.packet_end == 23);
    assert(span.callback_gap_us == 30000 && span.due_lag_us == 30000);
    assert(span.read_max_us == 8000 && span.work_max_us == 11000 && span.host_queue == 5);
    assert(span.ordinary_reads == 2 && span.recovery_reads == 3);
    assert(span.requested_bytes == 8640 && span.returned_bytes == 6720);
    assert(span.partial_begin == 0 && span.partial_end == 480);
    assert(span.staged_begin == 14 && span.staged_end == 14);
    assert(span.timestamp_begin == 9600 && span.timestamp_end == 11040);
    assert(span.au_begin == 20 && span.au_end == 23 && span.primer_begin == 1 && span.primer_end == 0);

    // Returned snapshots are independent copies, with no mutable view into history.
    snapshot.events[0].returned_bytes = 0;
    assert(history.snapshot().events[0].returned_bytes == 6720);
}

void breaks_and_modes() {
    EncoderEventHistory history;
    history.observe(sample(1000000));
    history.observe(sample(1010000));
    history.observe(EncoderEvent{}); // A healthy callback separates two audible-event candidates.
    history.observe(sample(1020000));
    auto snapshot = history.snapshot();
    assert(snapshot.count == 2 && snapshot.anomalous_callbacks == 3);
    assert(snapshot.events[0].callbacks == 2 && snapshot.events[1].callbacks == 1);

    auto next = sample(1030000, 2);
    history.observe(next);
    next.first_us += 10000; next.last_us += 10000;
    next.clock_phase = 3;
    history.observe(next);
    next.first_us += 10000; next.last_us += 10000;
    next.interval_tenths = 11;
    history.observe(next);
    next.first_us += 10000; next.last_us += 10000;
    next.flags = eld::encoder_event_bit(EncoderEventFlag::RecoveryDeferred);
    history.observe(next);
    snapshot = history.snapshot();
    assert(snapshot.count == 6 && snapshot.anomalous_callbacks == 7);
    assert(snapshot.events[2].generation == 2 && snapshot.events[3].clock_phase == 3);
    assert(snapshot.events[4].interval_tenths == 11 && snapshot.events[5].flags != underflow);
}

void unreliable_time_never_coalesces() {
    for (unsigned fault = 0; fault != 6; ++fault) {
        EncoderEventHistory history;
        auto first = sample(1000000);
        auto second = sample(1010000);
        switch (fault) {
        case 0: first.first_us = 0; break; // Defensive: even if its producer omitted InvalidClock.
        case 1: first.last_us = first.first_us - 1; break;
        case 2: second.first_us = second.last_us = 0; break;
        case 3: second.last_us = second.first_us - 1; break;
        case 4: second.first_us = first.last_us - 1; break;
        case 5: first.flags |= invalid_clock; second.flags |= invalid_clock; break;
        }
        history.observe(first);
        history.observe(second);
        const auto snapshot = history.snapshot();
        assert(snapshot.count == 2 && snapshot.anomalous_callbacks == 2);
        assert(snapshot.events[0].callbacks == 1 && snapshot.events[1].callbacks == 1);
    }
    EncoderEventHistory history;
    auto first = sample(1000000);
    auto second = sample(first.last_us + 1000001);
    history.observe(first);
    history.observe(second);
    assert(history.snapshot().count == 2); // A long unobserved gap is not one continuous run.
}

void bounded_chronology() {
    EncoderEventHistory history;
    constexpr size_t total = eld::kEncoderEventCapacity + 9;
    for (size_t i = 0; i != total; ++i) {
        auto event = sample(1000000 + i * 10000, i + 1);
        event.packet_begin = i;
        event.packet_end = i + 1;
        history.observe(event);
    }
    auto snapshot = history.snapshot();
    assert(snapshot.count == eld::kEncoderEventCapacity);
    assert(snapshot.anomalous_callbacks == total && snapshot.overwritten_spans == 9);
    for (size_t i = 0; i != snapshot.count; ++i) {
        assert(snapshot.events[i].generation == i + 10);
        assert(snapshot.events[i].packet_begin == i + 9 && snapshot.events[i].packet_end == i + 10);
    }
    // Coalescing into the newest span does not consume another ring entry.
    history.observe(sample(1000000 + total * 10000, total));
    snapshot = history.snapshot();
    assert(snapshot.count == eld::kEncoderEventCapacity && snapshot.overwritten_spans == 9);
    assert(snapshot.anomalous_callbacks == total + 1 && snapshot.events.back().callbacks == 2);
    history.observe(EncoderEvent{});
    assert(history.snapshot().anomalous_callbacks == total + 1);
}
}

int main() {
    complete_spans();
    breaks_and_modes();
    unreliable_time_never_coalesces();
    bounded_chronology();
}
