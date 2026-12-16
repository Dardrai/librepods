// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the capability-bound scheduler with the existing ordered PCM fixture.
#define main encoder_fixture_main
#include "eld_encoder_test.cpp"
#undef main

namespace {
const uint8_t target_peer[]{1, 2, 3, 4, 5, 6};
bool empty_recovery_encode = false;
uint32_t read_with_empty_recovery(eld::ReadPcm source, uint8_t* out, uint32_t capacity) {
    const auto count = try_read_pcm(source, out, capacity);
    if (empty_recovery_encode) {
        empty_encodes = 1;
        empty_recovery_encode = false;
    }
    return count;
}

void begin_case(ProducerModel* source = nullptr, unsigned ticks = 21) {
    encoder->cleanup();
    defaults();
    monotonic_now = 1000000;
    payloads.clear(); timestamps.clear(); enqueue_times.clear();
    producer_model = source;
    start();
    for (unsigned i = 0; i < ticks; ++i) {
        if (source) source->produce_until(uint64_t(i) * 10000);
        tick(i);
    }
    const auto status = eld::encoder_status();
    assert(status.active && !status.failed && status.packets == ticks);
    assert(status.underflows == 0 && status.primer_remaining == 0);
}

void generic_backlog_cases() {
    begin_case();
    pcm_available = 3 * kTestPcmBytes;
    auto normal = reads, tries = try_reads;
    auto packets = eld::encoder_status().packets;
    send_at(1230000);
    assert(reads == normal + 1 && try_reads == tries + 2);
    assert(eld::encoder_status().packets == packets + 3 && pcm_available == 0);
    assert(eld::encoder_status().underflows == 0);
    tick(23); send_at(1231000);
    assert(reads == normal + 1 && try_reads == tries + 2);
    pcm_available = kTestPcmBytes; tick(24);
    assert(reads == normal + 2 && try_reads == tries + 2);

    // Four-AU budget exhaustion does not grant another ordinary read on retry.
    begin_case();
    pcm_available = 5 * kTestPcmBytes;
    normal = reads; tries = try_reads; packets = eld::encoder_status().packets;
    tick(25);
    assert(reads == normal + 1 && try_reads == tries + 3);
    assert(eld::encoder_status().packets == packets + 4);
    tick(25);
    assert(reads == normal + 1 && try_reads == tries + 4);
    assert(eld::encoder_status().packets == packets + 5 && pcm_available == 0);
    tick(25);
    assert(reads == normal + 1 && try_reads == tries + 4);

    // Old, fully available timer backlog keeps the existing bounded burst drain.
    // The shortage window must not be applied to lateness before any try defers.
    begin_case();
    normal = reads; tries = try_reads; packets = eld::encoder_status().packets;
    send_at(1675000); send_at(1685000);
    assert(reads == normal + 2 && try_reads == tries + 6);
    assert(eld::encoder_status().packets == packets + 8);
    assert(eld::encoder_status().underflows == 0 && eld::encoder_status().clock_rebases == 0);

    // A consistently early native timer must repay the admitted slot as well.
    begin_case(); pcm_available = kTestPcmBytes; tick(22);
    normal = reads; tries = try_reads; packets = eld::encoder_status().packets;
    pcm_available = 2 * kTestPcmBytes; send_at(1229000);
    assert(reads == normal + 1 && try_reads == tries + 1);
    assert(eld::encoder_status().packets == packets + 2 && pcm_available == 0);
    for (unsigned i = 24; i <= 26; ++i) {
        pcm_available = kTestPcmBytes; normal = reads; tries = try_reads;
        send_at(1000000 + uint64_t(i) * 10000 - 1000);
        assert(reads == normal + 1 && try_reads == tries && pcm_available == 0);
        assert(timestamps.back() == i * 480);
    }

    // A late ordinary read retains the original native timer phase.
    begin_case(); pcm_available = kTestPcmBytes;
    normal = reads; tries = try_reads; send_at(1216000);
    pcm_available = kTestPcmBytes; tick(22);
    assert(reads == normal + 2 && try_reads == tries && pcm_available == 0);
}

void ordered_partial_cases() {
    ProducerModel source;
    begin_case(&source);
    const auto resident = source.resident();
    source.produce_until(230000);
    const auto normal = reads, tries = try_reads;
    const auto packets = eld::encoder_status().packets;
    try_read_limit = kTestPcmBytes / 2;
    tick(23);
    assert(reads == normal + 1 && try_reads == tries + 1);
    assert(eld::encoder_status().packets == packets + 1);
    assert(source.consumed == source.encoded + 240);
    assert(eld::encoder_status().underflows == 0 && eld::encoder_status().pcm_recovery_deferrals == 1);
    eld::EncoderClockAdmission admission;
    assert(!eld::encoder_clock_begin_checked(target_peer, 6, eld::encoder_status().generation, 9, 8, &admission));
    assert(admission.reason == eld::EncoderClockRejection::DueDebt);
    try_read_limit = 0; tick(23);
    assert(reads == normal + 1 && try_reads == tries + 2 && source.consumed == source.encoded + 240);
    try_read_limit = kTestPcmBytes; send_at(1231000);
    assert(reads == normal + 1 && try_reads == tries + 4);
    assert(eld::encoder_status().packets == packets + 3);
    assert(source.consumed == source.encoded && source.resident() == resident);
    assert(eld::encoder_status().pcm_read_bytes == source.consumed * 2 * kTestPcmWidth);
    source.produce_until(240000); tick(24);
    assert(reads == normal + 2 && try_reads == tries + 4);
    assert(source.consumed == source.encoded && source.resident() == resident);
    encoder->cleanup(); producer_model = nullptr;
}

void elapsed_budget_cases() {
    for (unsigned stage = 0; stage < 3; ++stage) {
        begin_case(); pcm_available = 3 * kTestPcmBytes;
        pcm_read_delay_us = stage == 0 ? 15000 : stage == 1 ? 9000 : 0;
        encode_delay_us = stage == 1 ? 1000 : 0;
        enqueue_delay_us = stage == 2 ? 10000 : 0;
        const auto normal = reads, tries = try_reads;
        const auto packets = eld::encoder_status().packets;
        const auto calls = eld::encoder_status().pcm_read_calls;
        tick(23);
        auto status = eld::encoder_status();
        assert(reads == normal + 1 && try_reads == tries && status.packets == packets + 1);
        assert(status.pcm_read_calls == calls + 1 && status.pcm_budget_deferrals == 1 && status.underflows == 0);
        assert(monotonic_now >= 1240000);
        pcm_read_delay_us = encode_delay_us = enqueue_delay_us = 0;
        // Keep real time monotonic while retrying the same callback argument.
        encoder->send_frames(1230000);
        status = eld::encoder_status();
        assert(reads == normal + 1 && try_reads == tries + 2);
        assert(status.packets == packets + 3 && pcm_available == 0);
    }

    // Invalid elapsed clocks suppress only extra reads; they cannot cause a
    // fallback ordinary wait or inflate the number of actual read calls.
    for (unsigned fault = 1; fault <= 2; ++fault) {
        begin_case(); pcm_available = 3 * kTestPcmBytes; read_clock_fault = fault;
        const auto normal = reads, tries = try_reads;
        const auto calls = eld::encoder_status().pcm_read_calls;
        tick(23);
        const auto status = eld::encoder_status();
        assert(reads == normal + 1 && try_reads == tries && status.pcm_read_calls == calls + 1);
        assert(status.pcm_budget_deferrals == 1 && status.active && !status.failed && status.underflows == 0);
    }
    begin_case(); pcm_available = 3 * kTestPcmBytes;
    const auto normal = reads, tries = try_reads;
    monotonic_now = 0; encoder->send_frames(1230000);
    assert(reads == normal + 1 && try_reads == tries && eld::encoder_status().pcm_budget_deferrals == 1);
}

void startup_shortage_cases() {
    for (unsigned misses : {1U, 3U, 6U, 7U}) {
        for (auto initial : {size_t(0), kTestPcmBytes / 2}) {
            ProducerModel source;
            begin_case(nullptr, primer_frames);
            producer_model = &source;
            const auto tries = try_reads;
            for (unsigned i = 0; i < misses + 12; ++i) {
                source.produce_until(i * 10000);
                read_limit = i >= misses ? kTestPcmBytes : (i ? 0 : initial);
                const auto normal = reads;
                tick(primer_frames + i);
                assert(reads == normal + 1);
            }
            const auto status = eld::encoder_status();
            assert(status.underflows == misses && status.burst_max <= 4 && !status.host_discards);
            assert(!status.pcm_shortage_expirations && !status.pcm_shortage_expired_aus);
            // Once the first complete music AU arrives, use only resident PCM
            // within the existing recovery window, retaining the partial AU.
            assert(try_reads == tries + (misses <= 6 ? misses : 0));
            assert(source.encoded == source.consumed && source.resident() == (misses <= 6 ? 0 : misses * 480));
            producer_model = nullptr;
        }

        // A genuinely cold player never produced the missing blocks. Do not
        // repeat unsuccessful tries, charge a loss, or delay Game Mode.
        begin_case(nullptr, primer_frames);
        pcm_available = 0;
        const auto tries = try_reads;
        for (unsigned i = 0; i < misses; ++i) tick(primer_frames + i);
        for (unsigned i = 0; i < 12; ++i) {
            pcm_available = kTestPcmBytes;
            tick(primer_frames + misses + i);
            const auto status = eld::encoder_status();
            assert(status.packets == primer_frames + i + 1 && !pcm_available);
            assert(!status.pcm_shortage_expirations && !status.pcm_catch_up_expirations);
            assert(try_reads == tries + unsigned(misses <= 6));
            if (!i) {
                const auto serial = eld::encoder_clock_begin(target_peer, 6, status.generation, 9, 8);
                assert(serial && eld::encoder_clock_cancel(serial));
            }
        }
    }
    // A nonblocking startup try can return a partial second AU. Retire
    // speculation immediately but keep those bytes for the next regular read.
    begin_case(nullptr, primer_frames);
    ProducerModel source;
    producer_model = &source;
    tick(primer_frames);
    const auto tries = try_reads;
    source.produce_until(5000);
    tick(primer_frames + 1);
    assert(source.encoded == 480 && source.consumed == 720);
    source.produce_until(10000);
    tick(primer_frames + 2);
    assert(source.encoded == 960 && !source.resident() && try_reads == tries + 1);
    producer_model = nullptr;
}

void first_complete_read_cases() {
    // Time spent waiting inside the read counts just like late timer delivery.
    // Keep the 60 ms boundary inclusive for both paths.
    for (unsigned delay : {0U, 1U, 1000U, 8000U}) {
        for (bool inside_read : {false, true}) {
            begin_case();
            pcm_available = 0;
            for (unsigned i = 21; i <= 26; ++i) tick(i);
            const auto tries = try_reads;
            pcm_available = 7 * kTestPcmBytes;
            pcm_read_delay_us = inside_read ? delay : 0;
            send_at(1270000 + (inside_read ? 0 : delay));
            assert(enqueue_times[21] == 1270000 + delay);
            pcm_read_delay_us = 0;
            pcm_available += kTestPcmBytes;
            tick(28);
            const auto status = eld::encoder_status();
            assert(status.underflows == 6 && status.pcm_shortage_expirations == unsigned(delay != 0));
            assert(status.pcm_shortage_expired_aus == (delay ? 6 : 0));
            assert(try_reads == tries + (delay ? 0 : 6));
            assert(pcm_available == (delay ? 6 * kTestPcmBytes : 0));
        }
    }
}

void delayed_shortage_cases() {
    // No implicit prefill. The first regular block can return before the
    // delayed blocks, which still belong to the same ordered 48 kHz feed.
    for (unsigned misses : {1U, 3U, 4U, 5U, 6U}) {
        for (unsigned lag = 0; lag <= 5; ++lag) {
            ProducerModel source;
            begin_case();
            producer_model = &source;
            for (unsigned i = 0; i < misses; ++i) tick(21 + i);
            unsigned blocks = 0;
            for (unsigned i = 0; i < 12; ++i) {
                blocks += 1 + (i == lag ? misses : 0);
                source.produce_until(uint64_t(blocks - 1) * 10000);
                const auto normal = reads, extra = try_reads;
                tick(21 + misses + i);
                assert(reads == normal + 1 && try_reads <= extra + 3);
                assert(source.consumed == source.encoded);
            }
            const auto status = eld::encoder_status();
            assert(status.underflows == misses && status.burst_max <= 4 && !status.host_discards);
            assert(source.resident() == 0 && source.encoded == blocks * 480);
            assert(status.packets == 21 + blocks && status.pcm_shortage_expirations == 0);
            for (size_t i = 21; i < timestamps.size(); ++i)
                assert(timestamps[i] == timestamps[i - 1] + 480);
            producer_model = nullptr;
        }
    }

    // An ordinary read admitted 1 ms early still owns its nominal deadline.
    begin_case(); pcm_available = 0; send_at(1209000);
    const auto normal = reads, extra = try_reads;
    pcm_available = 2 * kTestPcmBytes;
    tick(21);
    assert(reads == normal && try_reads == extra);
    tick(22);
    assert(reads == normal + 1 && try_reads == extra + 1 && pcm_available == 0);
    assert(eld::encoder_status().packets == 23);

    // A cancelled adjustment leaves media due 1 ms before or after native
    // PCM. Repay this slot without spending the following slot 9 ms early.
    for (unsigned interval : {9U, 11U}) {
        begin_case();
        const auto serial = eld::encoder_clock_begin(target_peer, 6, eld::encoder_status().generation, interval, 100);
        assert(serial); tick(21);
        assert(eld::encoder_clock_cancel(serial));
        pcm_available = 0; tick(22);
        pcm_available = 3 * kTestPcmBytes; tick(23);
        assert(eld::encoder_status().packets == 24 && pcm_available == kTestPcmBytes);
        tick(24);
        assert(eld::encoder_status().packets == 25 && pcm_available == 0);
    }
}

void late_shortage_cases() {
    // Tick 23 is too late to charge ticks 21-23 to PCM. Only the subsequent
    // on-time misses (24-30) can expire. A full transmit queue isn't a read.
    for (bool blocked : {false, true}) {
        begin_case();
        pcm_available = 0;
        if (blocked) encoder->queue_length(12);
        tick(23);
        if (blocked) encoder->queue_length(0);
        for (unsigned i = 24; i <= 30; ++i) tick(i);
        assert(eld::encoder_status().underflows == (blocked ? 7 : 8));
        assert(!eld::encoder_status().pcm_shortage_expirations);
        pcm_available = 10 * kTestPcmBytes;
        tick(31);
        const auto status = eld::encoder_status();
        if (blocked) {
            // The first actual read at 24 was late. The six remaining
            // misses are still within the bounded repayment window.
            assert(status.queue_deferrals == 1 && !status.pcm_shortage_expirations);
            assert(status.packets == 25 && pcm_available == 6 * kTestPcmBytes);
        } else {
            assert(status.pcm_shortage_expirations == 1 && status.pcm_shortage_expired_aus == 7);
            assert(status.packets == 22 && pcm_available == 9 * kTestPcmBytes);
        }
    }

    // With PCM already available, the late callback repays timer debt only.
    begin_case(); pcm_available = 3 * kTestPcmBytes; tick(23);
    assert(!pcm_available && !eld::encoder_status().underflows);
    assert(!eld::encoder_status().pcm_shortage_expirations && timestamps.back() == 23 * 480);

    // Pressure between reads retires the old timer even if credits return
    // before another callback. Only misses after pressure may be repaid.
    begin_case(); pcm_available = 0; tick(21); tick(22);
    encoder->queue_length(12); encoder->queue_length(0);
    tick(23); pcm_available = 4 * kTestPcmBytes; tick(24);
    assert(pcm_available == 2 * kTestPcmBytes && eld::encoder_status().packets == 23);
}

void full_read_after_missed_tick() {
    // Both a missing timer and one full transmit queue leave the input one
    // block ahead. An early callback should finish both slots in one pass.
    for (bool full_queue : {false, true}) {
        for (auto early : {1u, 1000u, 2000u}) {
            ProducerModel source;
            begin_case(&source, 20);
            source.produce_until(200000 - early);
            send_at(1200000 - early);
            const auto steady = source.resident();
            if (full_queue) {
                encoder->queue_length(12);
                send_at(1210000 - early);
                encoder->queue_length(0);
            }
            const auto normal = reads, extra = try_reads;
            source.produce_until(220000 - early);
            send_at(1220000 - early);
            assert(source.resident() == steady && eld::encoder_status().packets == 23);
            send_at(1220000 - early);
            assert(reads == normal + 1 && try_reads == extra + 1);
            for (unsigned i = 23; i <= 50; ++i) {
                source.produce_until(i * 10000 - early);
                send_at(1000000 + i * 10000 - early);
                assert(source.resident() == steady && timestamps.back() == i * 480);
            }
            assert(!eld::encoder_status().underflows && source.encoded == source.consumed);
            producer_model = nullptr;
        }
    }
}

void late_read_collision_cases() {
    // Two callbacks are missing and the first late read at 23 comes up short.
    // The following tick can serve the three skipped blocks plus its own block.
    for (size_t prefix : {size_t{0}, kTestPcmBytes / 4}) {
        for (auto early : {0u, 2000u}) {
            begin_case();
            ProducerModel source{};
            producer_model = &source;
            source.produce_until(30000);
            const auto normal = reads, extra = try_reads;
            read_limit = prefix;
            tick(23); tick(23);
            read_limit = kTestPcmBytes;
            send_at(1240000 - early);
            tick(24);
            assert(source.resident() == 0 && source.encoded == 4 * 480);
            assert(reads == normal + 2 && try_reads == extra + 3);
            const auto status = eld::encoder_status();
            assert(status.packets == 25 && !status.pcm_shortage_expired_aus && status.burst_max == 4);
            source.produce_until(40000);
            tick(25);
            assert(source.encoded == 5 * 480 && timestamps.back() == 25 * 480);
            producer_model = nullptr;
        }
    }

    // Both sides of the skipped tick can jitter. A callback arriving 2 ms
    // early still owns its nominal slot after one or two missed callbacks.
    for (unsigned skipped : {1u, 2u}) {
        for (auto late : {-2000, 0, 1000}) {
            begin_case(nullptr, 20);
            send_at(1202000);
            const auto prior = reads;
            const auto missing_at = 1210000 + 10000 * skipped + late;
            pcm_available = 0;
            send_at(missing_at); send_at(missing_at);
            pcm_available = (skipped + 2) * kTestPcmBytes;
            send_at(1218000 + 10000 * skipped);
            tick(22 + skipped);
            assert(reads == prior + 2 && !pcm_available);
            assert(eld::encoder_status().packets == 23 + skipped);
        }
    }

    // Only resident data may be repaid. A partial try keeps the prefix without
    // postponing the next normal deadline or granting a second burst.
    begin_case(); pcm_available = 0; tick(23);
    const auto extra = try_reads;
    pcm_available = kTestPcmBytes + kTestPcmBytes / 2;
    tick(24);
    assert(!pcm_available && try_reads == extra + 1);
    pcm_available = 4 * kTestPcmBytes; tick(24); tick(25);
    assert(try_reads == extra + 1 && pcm_available == 3 * kTestPcmBytes + kTestPcmBytes / 2);

    // Do not mistake backpressure for a missing timer, or extend an interrupted burst.
    for (unsigned queue : {10u, 11u, 12u}) {
        begin_case(); pcm_available = 0; tick(23);
        encoder->queue_length(queue);
        if (queue == 12) encoder->queue_length(0);
        pcm_available = 6 * kTestPcmBytes; tick(24);
        encoder->queue_length(0); tick(24); tick(25);
        assert(eld::encoder_status().packets == 22 + std::max(1u, 12 - queue));
    }
    begin_case(); encoder->queue_length(12); tick(21); tick(22);
    encoder->queue_length(0); pcm_available = 0; tick(23);
    pcm_available = 4 * kTestPcmBytes; tick(24);
    assert(eld::encoder_status().packets == 22);

    // The late opportunity cannot spill past a second missed read. That miss
    // can still be recovered as one ordinary shortage on its own merits.
    begin_case(); pcm_available = 0; tick(23); tick(24);
    pcm_available = 6 * kTestPcmBytes; tick(25); tick(26);
    assert(eld::encoder_status().packets == 24 && pcm_available == 3 * kTestPcmBytes);

    // A competing rate change must wait. A full callback of work exhausts
    // the opportunity even if the original 60 ms window is still open.
    begin_case(); pcm_available = 0; tick(23);
    eld::EncoderClockAdmission admission;
    assert(!eld::encoder_clock_begin_checked(target_peer, 6, eld::encoder_status().generation, 9, 8, &admission));
    assert(admission.reason == eld::EncoderClockRejection::MediaAge);
    const auto tries = try_reads;
    enqueue_delay_us = 10000; pcm_available = 6 * kTestPcmBytes; tick(24);
    enqueue_delay_us = 0; tick(25);
    assert(try_reads == tries && eld::encoder_status().pcm_budget_deferrals == 1);
    assert(eld::encoder_status().packets == 23 && pcm_available == 4 * kTestPcmBytes);

    // Reset and flush discard both the old deadline and the partial PCM.
    for (auto restart : {encoder->reset, encoder->flush}) {
        begin_case(); pcm_available = kTestPcmBytes / 2; tick(23);
        restart();
        const auto primer = eld::encoder_status().primer_remaining;
        const auto before = try_reads;
        pcm_available = 5 * kTestPcmBytes;
        for (unsigned i = 0; i < primer + 2; ++i) tick(24 + i);
        assert(try_reads == before && pcm_available == 3 * kTestPcmBytes);
    }

    // Time consumed within the returning ordinary read counts towards 60 ms.
    for (unsigned delay : {0u, 1u}) {
        begin_case(); pcm_available = 0; tick(26);
        pcm_read_delay_us = delay; pcm_available = 8 * kTestPcmBytes;
        tick(27);
        assert(eld::encoder_status().packets == (delay ? 22 : 25));
        assert(!eld::encoder_status().pcm_shortage_expired_aus);
    }
}

void late_clock_anchor_cases() {
    using namespace eld;
    // Same 48 kHz source and 200 ms reserve in the ordinary and adjusted
    // runs. A stalled first packet cannot substitute for a drift adjustment.
    for (bool inside_read : {false, true}) {
        for (unsigned delay : {0U, 11000U, 13000U}) {
            auto run = [=](unsigned interval, unsigned amount) {
                begin_case();
                ProducerModel source;
                producer_model = &source;
                const auto initial = encoder_status();
                if (interval != 10)
                    assert(encoder_clock_begin(target_peer, 6, initial.generation, interval, amount));
                const auto deadline = encoder_clock_status().deadline_us;
                for (uint64_t i = 0; i <= 180; ++i) {
                    source.produce_until(200000 + i * 10000);
                    pcm_read_delay_us = !i && inside_read ? delay : 0;
                    const auto planned = 1210000 + i * 10000 + (!i && !inside_read ? delay : 0);
                    send_at(std::max(planned, monotonic_now));
                    if (interval != 10 && delay == 11000 && i <= 1) {
                        const auto clock = encoder_clock_status();
                        assert(clock.phase == EncoderClockPhase::Armed && clock.deadline_us == deadline);
                        assert(!clock.actual_frames && !clock.started_us);
                    }
                }
                const auto status = encoder_status();
                assert(!status.underflows && !status.host_discards && !status.queue_deferrals);
                assert(source.encoded == source.consumed && source.encoded == 480 * (status.packets - initial.packets));
                for (size_t i = 1; i < timestamps.size(); ++i) assert(timestamps[i] == timestamps[i - 1] + 480);
                const auto progress = int64_t(9600) - int64_t(source.resident());
                if (interval != 10) {
                    const auto clock = encoder_clock_status();
                    assert(clock.deadline_us == deadline && clock.signed_progress_frames == progress);
                    if (delay == 13000)
                        assert(clock.phase == EncoderClockPhase::Cancelled && clock.stop_reason == EncoderClockStopReason::DueDebt);
                    else assert(clock.phase == EncoderClockPhase::Completed);
                }
                producer_model = nullptr;
                return progress;
            };
            const auto control = run(10, 0);
            assert(control == 0);
            assert(run(9, 1) - control == (delay == 13000 ? 0 : 480));
            assert(run(9, 129) - control == (delay == 13000 ? 0 : 13 * 480));
            assert(run(11, 8) - control == (delay == 13000 ? 0 : -480));
        }
    }
}

void timer_adjustment_jitter_cases() {
    using namespace eld;
    // Keep the 48 kHz producer and callbacks identical to a normal-speed run.
    // Compare settled reserve, since a late submission can look like a drain
    // and an early submission like a refill without moving an extra block.
    auto run = [](unsigned interval, unsigned amount, int offset, unsigned delayed_tick, bool in_read) {
        begin_case();
        ProducerModel source;
        producer_model = &source;
        if (interval != 10)
            assert(encoder_clock_begin(target_peer, 6, encoder_status().generation, interval, amount));
        for (unsigned i = 0; i <= 180; ++i) {
            source.produce_until(200000 + i * 10000);
            pcm_read_delay_us = in_read && i == delayed_tick ? offset : 0;
            const int jitter = !in_read && i == delayed_tick ? offset : 0;
            send_at(1210000 + int(i) * 10000 + jitter);
        }
        const auto status = encoder_status();
        assert(status.active && !status.underflows && !status.host_discards && !status.clock_rebases);
        assert(status.burst_max <= 4 && source.encoded == source.consumed);
        if (interval != 10) assert(encoder_clock_status().phase == EncoderClockPhase::Completed);
        for (size_t i = 1; i < timestamps.size(); ++i) assert(timestamps[i] == timestamps[i - 1] + 480);
        producer_model = nullptr;
        return int64_t(source.resident());
    };
    for (int offset : {-2000, 1000, 2000, 8000}) {
        for (bool in_read : {false, true}) {
            if (in_read && offset < 0) continue;
            for (unsigned tick : {0U, 1U, 2U, 117U}) {
                const auto control = run(10, 0, offset, tick, in_read);
                for (unsigned amount : {1U, 8U, 20U, 129U, 150U}) {
                    const int64_t shift = (amount + 9) / 10 * 480;
                    assert(control - run(9, amount, offset, tick, in_read) == shift);
                    assert(run(11, amount, offset, tick, in_read) - control == shift);
                }
            }
        }
    }
    // The final 9 ms slot can be repaid on the next timer tick. When both
    // callbacks arrive 1 ms early, that tick still owns a normal read. Do
    // not report a full refill while that normal block remains unpaid.
    for (unsigned reserve : {120000U, 130000U}) {
        begin_case();
        ProducerModel source;
        producer_model = &source;
        assert(encoder_clock_begin(target_peer, 6, encoder_status().generation, 9, 129));
        for (unsigned i = 0; i <= 118; ++i) {
            source.produce_until(reserve + i * 10000);
            send_at(1210000 + i * 10000 - (i >= 117 ? 1000 : 0));
        }
        const auto result = encoder_clock_status();
        if (reserve == 130000) {
            assert(result.phase == EncoderClockPhase::Completed);
        } else {
            assert(result.phase == EncoderClockPhase::Cancelled && result.stop_reason == EncoderClockStopReason::Underflow);
        }
        assert(!source.resident() && source.encoded == source.produced);
        producer_model = nullptr;
    }
}

void timer_after_cancel_cases() {
    using namespace eld;
    // A canceled correction leaves a sub-packet offset between media and PCM.
    // Compare the next correction to a run with just the cancellation.
    auto run = [](unsigned first, unsigned ticks, unsigned next, unsigned budget) {
        begin_case();
        const auto generation = encoder_status().generation;
        const auto serial = encoder_clock_begin(target_peer, 6, generation, first, 300);
        assert(serial);
        for (unsigned i = 0; i < ticks; ++i) tick(21 + i);
        assert(encoder_clock_cancel(serial));
        if (next != 10) assert(encoder_clock_begin(target_peer, 6, generation, next, budget));
        for (unsigned i = 0; i < 180; ++i) tick(21 + ticks + i);
        if (next != 10) assert(encoder_clock_status().phase == EncoderClockPhase::Completed);
        return int64_t(encoder_status().packets);
    };
    for (unsigned first : {9U, 11U}) {
        for (unsigned ticks = 1; ticks <= 11; ++ticks) {
            const auto normal = run(first, ticks, 10, 0);
            for (unsigned amount : {8U, 129U}) {
                const auto packets = (amount + 9) / 10;
                assert(run(first, ticks, 9, amount) - normal == packets);
                assert(normal - run(first, ticks, 11, amount) == packets);
            }
        }
    }
}

void clock_during_shortage_cases() {
    // 11 ms / 8 ms is also the normal-buffer correction for a 158 ms report.
    for (unsigned interval : {9U, 11U}) {
        auto run = [interval](size_t available) {
            begin_case();
            const auto generation = eld::encoder_status().generation;
            const bool miss = available < kTestPcmBytes;
            pcm_available = available;
            tick(21);
            eld::EncoderClockAdmission admission;
            monotonic_now = 1215000;
            auto serial = eld::encoder_clock_begin_checked(target_peer, 6, generation, interval, 8, &admission);
            if (miss) assert(!serial && admission.reason == eld::EncoderClockRejection::DueDebt);
            else assert(serial && admission.reason == eld::EncoderClockRejection::None);
            const auto before = opportunities;
            pcm_available = 2 * kTestPcmBytes - available;
            tick(22);
            assert(!pcm_available && opportunities == before + 1 && timestamps.back() == 22 * 480);
            if (miss) serial = eld::encoder_clock_begin_checked(target_peer, 6, generation, interval, 8, &admission);
            assert(serial && admission.reason == eld::EncoderClockRejection::None);
            assert(!eld::encoder_clock_begin_checked(target_peer, 6, generation, interval, 8, &admission));
            assert(admission.reason == eld::EncoderClockRejection::Pending);
            for (unsigned i = 23; i <= 100; ++i) {
                pcm_available += kTestPcmBytes;
                tick(i);
            }
            assert(eld::encoder_clock_cancel(serial));
            return pcm_available;
        };
        const auto control = run(kTestPcmBytes);
        assert(run(0) == control);
        assert(run(kTestPcmBytes / 2) == control);
    }
}

void full_read_during_clock_cases() {
    using namespace eld;
    for (unsigned interval : {9u, 11u}) {
        // A missed tick leaves just one block queued. A second callback for
        // this slot cannot spend another ordinary wait while the clock arms.
        begin_case();
        assert(encoder_clock_begin(target_peer, 6, encoder_status().generation, interval, 20));
        pcm_available = kTestPcmBytes;
        const auto initial = reads;
        send_at(1218000);
        assert(!pcm_available && reads == initial + 1);
        pcm_read_delay_us = 8000;
        send_at(1218500);
        assert(reads == initial + 1 && monotonic_now == 1218500);
        assert(!encoder_status().underflows && encoder_clock_status().phase == EncoderClockPhase::Armed);

        // Repeat callbacks across the active adjustment as well. A full
        // source must still deliver the exact two-block rate correction.
        for (unsigned skipped = 21; skipped <= 43; ++skipped) {
            begin_case();
            assert(encoder_clock_begin(target_peer, 6, encoder_status().generation, interval, 20));
            for (unsigned i = 21; i <= 80; ++i) {
                if (i == skipped) continue;
                const auto before = reads;
                const auto now = 1000000 + i * 10000 - (i > skipped ? 2000 : 0);
                send_at(now);
                send_at(now);
                assert(reads <= before + 1);
            }
            assert(encoder_clock_status().phase == EncoderClockPhase::Completed);
            assert(encoder_status().packets == (interval == 9 ? 83u : 79u));
        }
    }
}

void shortage_during_clock_cases() {
    using namespace eld;
    // Before the anchor, immediately after it, and after one packet of
    // real adjustment. An early timer and an 8 ms wait inside the same
    // timer must each charge exactly one missed ordinary input slot.
    struct Case { unsigned interval, elapsed, early_us; bool pace; };
    const Case cases[]{
        {9, 0, 0, false}, {9, 1, 0, false}, {9, 16, 0, false},
        {11, 0, 0, false}, {11, 1, 0, false}, {11, 16, 0, false},
        {11, 4, 2000, false}, {11, 8, 0, true}
    };
    for (auto [interval, elapsed, early_us, pace] : cases) {
        for (size_t partial : {size_t(0), kTestPcmBytes / 2}) {
            begin_case();
            const auto serial = encoder_clock_begin_checked(target_peer, 6, encoder_status().generation,
                                                             interval, 129, nullptr, pace);
            assert(serial);
            const unsigned miss = 21 + elapsed;
            for (unsigned i = 21; i < miss; ++i) tick(i);
            const auto before = encoder_status();
            assert(encoder_clock_status().phase ==
                   (elapsed ? EncoderClockPhase::Active : EncoderClockPhase::Armed));
            const auto ordinary = reads, extra = try_reads;
            pcm_available = partial;
            const auto callback = 1000000 + uint64_t(miss) * 10000 - early_us;
            send_at(callback);
            const auto stopped = encoder_clock_status();
            assert(stopped.phase == EncoderClockPhase::Cancelled &&
                   stopped.stop_reason == EncoderClockStopReason::Underflow);
            assert(stopped.effective_interval_tenths == 10 && reads == ordinary + 1);
            pcm_available = 2 * kTestPcmBytes - partial;
            encoder->send_frames(callback); // Replaying the same timer cannot spend the next ordinary slot.
            assert(reads == ordinary + 1 && try_reads == extra);
            tick(miss + 1);
            const auto after = encoder_status();
            assert(!pcm_available && reads == ordinary + 2 && try_reads == extra + 1);
            assert(after.packets == before.packets + 2 && after.underflows == before.underflows + 1);
            assert(after.pcm_shortage_expired_aus == 0 && after.host_discards == 0);
            assert(encoder_clock_status().signed_progress_frames == stopped.signed_progress_frames);
            for (unsigned i = 2; i <= 54; ++i) {
                pcm_available = kTestPcmBytes;
                tick(miss + i);
                assert(!pcm_available && encoder_status().packets == before.packets + i + 1);
            }
            assert(encoder_status().pcm_shortage_expired_aus == 0 && try_reads == extra + 1);
            for (size_t i = 1; i < timestamps.size(); ++i)
                assert(timestamps[i] == timestamps[i - 1] + 480);
        }
    }
}

void retirement_and_starvation_cases() {
    begin_case(); pcm_available = kTestPcmBytes; tick(23);
    const auto normal = reads, tries = try_reads;
    encoder->queue_length(12); tick(23);
    assert(reads == normal && try_reads == tries);
    encoder->queue_length(0); pcm_available = 2 * kTestPcmBytes; tick(23);
    assert(reads == normal && try_reads == tries + 2 && pcm_available == 0);

    // A full queue before any read must not consume the available ordinary slot.
    begin_case(); encoder->queue_length(12);
    auto ordinary = reads; auto additional = try_reads; tick(21);
    assert(reads == ordinary && try_reads == additional);
    encoder->queue_length(0); pcm_available = kTestPcmBytes; tick(21);
    assert(reads == ordinary + 1 && try_reads == additional);

    // Ordinary shortage recovery keeps its original 60 ms deadline.
    begin_case(); pcm_available = 0; tick(21);
    pcm_available = kTestPcmBytes; tick(22);
    ordinary = reads; additional = try_reads;
    pcm_available = 8 * kTestPcmBytes; send_at(1271000);
    assert(reads == ordinary + 1 && try_reads == additional);
    send_at(1271000);
    assert(reads == ordinary + 1 && try_reads == additional);
    tick(28);
    assert(reads == ordinary + 2 && try_reads == additional);

    // A generic source that only supplies its normal AU cannot defer forever.
    begin_case(); ordinary = reads; additional = try_reads;
    const auto packets = eld::encoder_status().packets;
    for (unsigned i = 0; i <= 10; ++i) {
        pcm_available = kTestPcmBytes; send_at(1300000 + uint64_t(i) * 10000);
        assert(reads == ordinary + i + 1 && eld::encoder_status().packets == packets + i + 1);
        assert(eld::encoder_status().underflows == 0);
        assert(try_reads == additional + std::min(i + 1, 7U));
    }
    assert(eld::encoder_status().pcm_catch_up_expirations == 1);
    eld::EncoderClockAdmission admission;
    auto clock = eld::encoder_clock_begin_checked(target_peer, 6, eld::encoder_status().generation, 9, 8, &admission);
    assert(clock && admission.reason == eld::EncoderClockRejection::None);
    assert(eld::encoder_clock_cancel(clock));

    // Servicing an old AU on an early callback must not renew the deferral
    // episode while its already-admitted native slot still lacks PCM.
    begin_case(); additional = try_reads;
    pcm_available = kTestPcmBytes; tick(22);
    for (unsigned i = 23; i <= 31; ++i) {
        pcm_available = kTestPcmBytes;
        send_at(1000000 + uint64_t(i) * 10000 - 1000);
        assert(eld::encoder_status().underflows == 0);
        if (i <= 28) {
            assert(!eld::encoder_clock_begin_checked(target_peer, 6, eld::encoder_status().generation,
                9, 8, &admission));
            assert(admission.reason == eld::EncoderClockRejection::DueDebt);
        }
    }
    assert(try_reads == additional + 7);
    assert(eld::encoder_status().pcm_catch_up_expirations == 1);

    // Retiring generic debt must keep the bytes from the final partial try.
    ProducerModel source; begin_case(&source);
    try_read_limit = kTestPcmBytes / 2;
    additional = try_reads;
    for (unsigned i = 0; i <= 7; ++i) {
        source.produce_until(300000 + uint64_t(i) * 10000);
        send_at(1300000 + uint64_t(i) * 10000);
        assert(source.consumed == source.encoded + (i < 7 ? 240 : 0));
        assert(eld::encoder_status().underflows == 0);
    }
    assert(try_reads == additional + 7 && eld::encoder_status().pcm_catch_up_expirations == 1);
    assert(eld::encoder_status().pcm_read_bytes == source.consumed * 2 * kTestPcmWidth);
    clock = eld::encoder_clock_begin_checked(target_peer, 6, eld::encoder_status().generation, 9, 8, &admission);
    assert(clock && admission.reason == eld::EncoderClockRejection::None);
    assert(eld::encoder_clock_cancel(clock));
    encoder->cleanup(); producer_model = nullptr;

    // Feeding reset retires partial PCM and the old ordinary-slot fence.
    begin_case(); pcm_available = kTestPcmBytes + kTestPcmBytes / 2; tick(23);
    const auto last_timestamp = timestamps.back();
    encoder->reset(); pcm_available = SIZE_MAX;
    ordinary = reads; additional = try_reads;
    for (unsigned i = 0; i < primer_frames; ++i) send_at(2000000 + uint64_t(i) * 10000);
    assert(reads == ordinary && try_reads == additional && eld::encoder_status().primer_remaining == 0);
    assert(timestamps.back() == last_timestamp + primer_frames * 480);
    send_at(2040000); send_at(2040000);
    assert(reads == ordinary + 1 && try_reads == additional);
}

void pair_and_clock_cases() {
    // Draining a previously staged AU consumes no ordinary PCM read slot.
    begin_case(); pair_packets = true; tick(21); pair_packets = false;
    auto normal = reads, tries = try_reads;
    auto packets = eld::encoder_status().packets;
    tick(22);
    assert(reads == normal + 1 && try_reads == tries && eld::encoder_status().packets == packets + 2);

    // A failed extra read releases the encoded first half of a pair immediately.
    for (size_t partial : {size_t(0), kTestPcmBytes / 2}) {
        begin_case(); pair_packets = true; pcm_available = kTestPcmBytes + partial;
        normal = reads; tries = try_reads; packets = eld::encoder_status().packets;
        tick(23);
        assert(reads == normal + 1 && try_reads == tries + 1);
        assert(eld::encoder_status().packets == packets + 1 && payloads.back().size() == 14);
        assert(eld::encoder_status().underflows == 0 && eld::encoder_status().pcm_recovery_deferrals == 1);
        pair_packets = false; pcm_available = 2 * kTestPcmBytes - partial; tick(23);
        assert(reads == normal + 1 && try_reads == tries + 3 && pcm_available == 0);
        assert(eld::encoder_status().packets == packets + 3);
    }

    begin_case(); pair_packets = true; pcm_available = 3 * kTestPcmBytes; pcm_read_delay_us = 10000;
    normal = reads; tries = try_reads; packets = eld::encoder_status().packets;
    tick(23);
    assert(reads == normal + 1 && try_reads == tries && eld::encoder_status().packets == packets + 1);
    assert(payloads.back().size() == 14 && eld::encoder_status().pcm_budget_deferrals == 1);

    // A native10ms fence must not authorize the next9ms media AU prematurely.
    begin_case();
    auto serial = eld::encoder_clock_begin(target_peer, 6, eld::encoder_status().generation, 9, 100);
    assert(serial); tick(21);
    assert(eld::encoder_clock_status().phase == eld::EncoderClockPhase::Active);
    normal = reads; tries = try_reads; packets = eld::encoder_status().packets;
    tick(22); tick(23);
    assert(reads == normal + 2 && try_reads == tries && eld::encoder_status().packets == packets + 2);
    normal = reads; tries = try_reads; packets = eld::encoder_status().packets;
    tick(26);
    assert(reads == normal + 1 && try_reads == tries + 2 && eld::encoder_status().packets == packets + 3);
    assert(eld::encoder_clock_status().phase == eld::EncoderClockPhase::Active);
    assert(eld::encoder_clock_cancel(serial));

    // Reuse the exact11ms pacing/ledger and unlocked lifecycle fixtures with
    // the capability supplied; their ordinary --clock mode has no try reader.
    eld::live_drain_timer_cases();
}

eld::EncoderEvent newest_event() {
    const auto history = eld::encoder_events();
    assert(history.count && history.events[history.count - 1].generation == eld::encoder_status().generation);
    return history.events[history.count - 1];
}
bool flagged(const eld::EncoderEvent& event, eld::EncoderEventFlag flag) {
    return (event.flags & eld::encoder_event_bit(flag)) != 0;
}

void clock_shortage_read_cases() {
    begin_case();
    const auto generation = eld::encoder_status().generation;
    eld::EncoderShortageRead current{generation, target_peer};
    auto expired = [](eld::EncoderShortageRead& read) {
        eld::encoder_clock_status(true, &read);
        return read.expired_aus;
    };
    assert(expired(current) == 0);
    pcm_available = 0; tick(21);
    assert(expired(current) == 0); // One pending source slot can still be repaid.
    pcm_available = 2 * kTestPcmBytes; tick(22);
    assert(!pcm_available && expired(current) == 0);

    for (unsigned i = 23; i <= 29; ++i) tick(i);
    pcm_available = 8 * kTestPcmBytes; tick(30);
    assert(expired(current) == 7); // Seven expired slots, one expiry event.
    const uint8_t other[]{1, 2, 3, 4, 5, 7};
    eld::EncoderShortageRead wrong_peer{generation, other};
    assert(expired(wrong_peer) == -1);
    for (auto restart : {encoder->reset, encoder->flush}) {
        restart();
        assert(expired(current) == -1); // Feeding resets retire the old generation.
        current.generation = eld::encoder_status().generation;
        assert(expired(current) == 7); // The cumulative counter survives until init.
    }

    start();
    assert(expired(current) == -1); // Same peer, replaced encoder.
    eld::EncoderShortageRead replacement{eld::encoder_status().generation, target_peer};
    assert(expired(replacement) == 0);
    encoder->cleanup();
    replacement.generation = eld::encoder_status().generation;
    assert(expired(replacement) == -1); // Even a matching inactive sender has no evidence.
}

void diagnostic_event_cases() {
    using Flag = eld::EncoderEventFlag;
    // A one-millisecond phase offset after cancelling a clock adjustment
    // must not turn a single missed PCM slot into two expired audio units.
    for (unsigned interval : {9U, 11U}) {
        begin_case();
        const auto serial = eld::encoder_clock_begin(target_peer, 6, eld::encoder_status().generation, interval, 100);
        assert(serial); tick(21);
        assert(eld::encoder_clock_cancel(serial));
        pcm_available = 0; tick(22);
        for (unsigned i = 23; i <= 31; ++i) {
            pcm_available = kTestPcmBytes; tick(i);
        }
        const auto status = eld::encoder_status();
        assert(status.pcm_shortage_expirations == 1 && status.pcm_shortage_expired_aus == 1);
    }
    // A feed delivering only the regular block must expire once. Count just
    // the still-unpaid units, even if part of the backlog arrived at the cap.
    for (unsigned returned : {0U, 3U}) {
        begin_case(); pcm_available = 0;
        for (unsigned i = 21; i <= 25; ++i) tick(i);
        for (unsigned i = 26; i <= 34; ++i) {
            pcm_available = (1 + (i == 31 ? returned : 0)) * kTestPcmBytes;
            const auto tries = try_reads;
            tick(i);
            assert(try_reads == tries + (i == 31 && returned ? 3 : unsigned(i <= (returned ? 32U : 31U))));
        }
        const auto status = eld::encoder_status();
        assert(status.pcm_shortage_expirations == 1 && status.pcm_shortage_expired_aus == 5 - returned);
        assert(status.underflows == 5 && status.pcm_catch_up_expirations == 0);
        assert(flagged(newest_event(), Flag::ShortageExpired));
    }
    // Seven misses exceed the original admission bound. Do not start a
    // recovery burst just because the next callback finds a full FIFO.
    begin_case(); pcm_available = 0;
    for (unsigned i = 21; i <= 27; ++i) tick(i);
    pcm_available = 8 * kTestPcmBytes; tick(28);
    assert(pcm_available == 7 * kTestPcmBytes && eld::encoder_status().pcm_shortage_expired_aus == 7);
    assert(flagged(newest_event(), Flag::ShortageExpired));

    // Empty-output streaks can reset and return to the same value inside one
    // callback. Record the actual occurrence, not the net change in that streak.
    begin_case(); empty_encodes = 1; tick(21);
    assert(flagged(newest_event(), Flag::EmptyOutput));
    const auto before_empty = eld::encoder_status().packets;
    empty_recovery_encode = true; tick(24);
    const auto recovered_empty = newest_event();
    assert(!empty_recovery_encode && !empty_encodes);
    assert(eld::encoder_status().packets == before_empty + 1);
    assert(recovered_empty.first_us == 1240000 && recovered_empty.ordinary_reads == 1 &&
           recovered_empty.recovery_reads == 1 && recovered_empty.returned_bytes == 2 * kTestPcmBytes);
    assert(flagged(recovered_empty, Flag::EmptyOutput));

    // A slow but complete ordinary read is audible-event evidence even though
    // neither the return count nor the encoder's underflow counter reports loss.
    begin_case();
    pcm_read_delay_us = 15000;
    const auto packets = eld::encoder_status().packets;
    tick(21);
    auto event = newest_event();
    assert(eld::encoder_status().underflows == 0);
    assert(flagged(event, Flag::SlowRead) && flagged(event, Flag::LongCallback));
    assert(!flagged(event, Flag::Underflow) && !flagged(event, Flag::InvalidClock));
    assert(event.first_us == 1210000 && event.last_us == 1225000);
    assert(event.read_max_us == 15000 && event.work_max_us == 15000); // Timer dies before trace.
    assert(event.ordinary_reads == 1 && event.recovery_reads == 0);
    assert(event.requested_bytes == kTestPcmBytes && event.returned_bytes == kTestPcmBytes);
    assert(event.packet_begin == packets && event.packet_end == packets + 1);
    assert(event.timestamp_end - event.timestamp_begin == 480 && event.au_end - event.au_begin == 1);
    assert(event.partial_begin == 0 && event.partial_end == 0);

    // The existing source clock can fail without another anomaly. Preserve that
    // distinction instead of silently reporting a healthy zero-duration read.
    for (unsigned fault = 1; fault <= 2; ++fault) {
        begin_case(); read_clock_fault = fault; tick(21);
        event = newest_event();
        assert(event.flags == eld::encoder_event_bit(Flag::InvalidClock));
        assert(eld::encoder_status().underflows == 0 && event.packet_end == event.packet_begin + 1);
        assert(event.first_us == 1210000 && event.last_us == (fault == 1 ? 0 : 1209999));
    }
    begin_case(); monotonic_now = 0; encoder->send_frames(1210000);
    event = newest_event();
    assert(flagged(event, Flag::InvalidClock) && event.first_us == 0 && event.last_us == 0);

    // Ordinary partial reads and optional recovery deferrals have different
    // meanings; the record must retain both the bytes and the reader selected.
    begin_case(); pcm_available = kTestPcmBytes / 2; tick(21);
    event = newest_event();
    assert(flagged(event, Flag::Underflow) && !flagged(event, Flag::RecoveryDeferred));
    assert(event.ordinary_reads == 1 && event.recovery_reads == 0);
    assert(event.requested_bytes == kTestPcmBytes && event.returned_bytes == kTestPcmBytes / 2);
    assert(event.partial_begin == 0 && event.partial_end == kTestPcmBytes / 2);
    assert(event.packet_begin == event.packet_end && event.au_begin == event.au_end);

    encoder->queue_length(12); tick(22);
    event = newest_event();
    assert(flagged(event, Flag::QueueFull) && event.host_queue == 12);
    assert(event.ordinary_reads == 0 && event.recovery_reads == 0 && event.returned_bytes == 0);
    assert(event.partial_begin == kTestPcmBytes / 2 && event.partial_end == kTestPcmBytes / 2);

    for (size_t partial : {size_t(0), kTestPcmBytes / 2}) {
        begin_case(); pcm_available = kTestPcmBytes + partial; tick(23);
        event = newest_event();
        assert(flagged(event, Flag::RecoveryDeferred) && !flagged(event, Flag::Underflow));
        assert(event.ordinary_reads == 1 && event.recovery_reads == 1);
        assert(event.requested_bytes == 2 * kTestPcmBytes && event.returned_bytes == kTestPcmBytes + partial);
        assert(event.partial_begin == 0 && event.partial_end == partial);
        assert(event.packet_end == event.packet_begin + 1 && eld::encoder_status().underflows == 0);
        tick(23); // Same ordinary slot: only the optional reader may run again.
        event = newest_event();
        assert(event.ordinary_reads == 0 && event.recovery_reads == 1);
        assert(event.requested_bytes == kTestPcmBytes - partial && event.returned_bytes == 0);
        assert(event.partial_begin == partial && event.partial_end == partial);
    }

    // Debt expiry is kept separately from repeated shortages, including the
    // source's resumed ordinary progress on the expiry callback itself.
    begin_case();
    for (unsigned i = 0; i <= 7; ++i) {
        pcm_available = kTestPcmBytes;
        send_at(1300000 + uint64_t(i) * 10000);
    }
    event = newest_event();
    assert(flagged(event, Flag::CatchUpExpired) && !flagged(event, Flag::Underflow));
    assert(event.first_us == 1370000 && event.callbacks == 1);
    assert(event.ordinary_reads == 1 && event.recovery_reads == 0);
    assert(event.packet_end == event.packet_begin + 1 && eld::encoder_status().pcm_catch_up_expirations == 1);

    // Feeding reset, cleanup and another init do not erase the old generation's
    // evidence. Their healthy primer callbacks add no anomalous entries.
    const auto retained = eld::encoder_events();
    const auto old_generation = event.generation;
    encoder->reset();
    assert(eld::encoder_events().anomalous_callbacks == retained.anomalous_callbacks);
    encoder->cleanup();
    assert(eld::encoder_events().anomalous_callbacks == retained.anomalous_callbacks);
    begin_case();
    auto history = eld::encoder_events();
    assert(history.count == retained.count && history.anomalous_callbacks == retained.anomalous_callbacks);
    assert(history.events[history.count - 1].generation == old_generation);
    pcm_available = 0; tick(21);
    history = eld::encoder_events();
    assert(history.anomalous_callbacks == retained.anomalous_callbacks + 1);
    assert(history.events[history.count - 2].generation == old_generation);
    assert(history.events[history.count - 1].generation != old_generation);
}
}

int main() {
    defaults();
    custom_codec = custom_peer = catch_up = finite_clock = true;
    primer_frames = 4;
    eld::EncoderHost host{{api_open, api_set, api_get, api_info, api_encode, api_close, kTestPcmWidth},
        allocate, release, failed, peer};
    host.codec_info = native_codec_info; host.peer_params = native_peer_params;
    host.pcm_sample_bytes = kTestPcmWidth; host.compact_silence_primer = true;
    host.catch_up_after_stall = true; host.monotonic_us = clock_us;
    host.clock_opportunity = clock_opportunity; host.wait_until_us = wait_until;
    host.pair_frames = [](uint64_t) { return pair_packets; };
    host.try_read_pcm = read_with_empty_recovery;
    assert(eld::encoder_prepare(host));
    generic_backlog_cases();
    ordered_partial_cases();
    elapsed_budget_cases();
    startup_shortage_cases();
    first_complete_read_cases();
    delayed_shortage_cases();
    late_shortage_cases();
    full_read_after_missed_tick();
    late_read_collision_cases();
    late_clock_anchor_cases();
    timer_adjustment_jitter_cases();
    timer_after_cancel_cases();
    clock_during_shortage_cases();
    full_read_during_clock_cases();
    shortage_during_clock_cases();
    retirement_and_starvation_cases();
    pair_and_clock_cases();
    clock_shortage_read_cases();
    diagnostic_event_cases();
    encoder->cleanup(); defaults();
    assert(allocations.empty());
}
