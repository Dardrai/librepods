// SPDX-License-Identifier: GPL-3.0-or-later
#include "encoder_interface.h"
#include "note8_adapter.h"
#include "wire.h"
#include <algorithm>
#include <array>
#include <cstring>
#include <mutex>
#if LIBREPODS_HEARING_BENCH
#include "owned_fdk_encoder.h"
#include "seal_observer.h"
#include <atomic>
#include <chrono>
#include <memory>
#include <thread>
#include <pthread.h>
#include <android/log.h>
#include <jni.h>
#endif
#if LIBREPODS_RTP_TRIAL
#include "pixel17_rtp_trial.h"
#include "rtp_overwait.h"
#include "rtp_trial_control.h"
#include <cinttypes>
#include <cstdio>
#include <sys/system_properties.h>
#include <unistd.h>
#endif

namespace eld {
namespace {
constexpr size_t kHeadroom = 32; // Stock AAC reserves 23; RTP/L2CAP prepend into this space.
constexpr uint64_t kPeriodUs = 10000;
constexpr uint64_t kEarlyToleranceUs = 2000;
constexpr uint64_t kPcmRecoveryWindowUs = 6 * kPeriodUs;
constexpr uint64_t kClockSafeguardUs = 10000000;
constexpr unsigned kPrimerFrames = 10;
constexpr unsigned kCatchUpFrames = 4;
struct AccessUnit {
    std::array<uint8_t, kMaximumAu> data{};
    size_t size = 0;
};
struct State {
    EncoderHost host{};
    EldFdkEncoder* encoder = nullptr;
    EldFdkConfig config{};
    ReadPcm read = nullptr;
    EnqueuePacket enqueue = nullptr;
    EncoderStatus status{};
    std::array<int16_t, kFrameSamples * kChannels> pcm{};
    std::array<int32_t, kFrameSamples * kChannels> pcm_q31{};
    size_t filled = 0;
    size_t queued = 0;
    AccessUnit staged{};
    uint64_t staged_at_us = 0;
    uint64_t due_us = 0;
    uint64_t pcm_stall_due_us = 0;
    // One callback may recover timer slots lost when a late ordinary read also came up short.
    uint64_t late_read_due_us = 0;
    // Last missed slot in an admitted shortage. Extra reads stay nonblocking
    // on subsequent callbacks. Empty reads never renew the window.
    uint64_t pcm_recovery_due_us = 0;
    bool pcm_recovery_full_burst = false;
    bool pcm_startup_recovery = false;
    // Independent 10 ms native PCM phase. With an optional reader, consuming a
    // regular slot fences further blocking reads even across duplicate callbacks,
    // recovery cancellation and finite media-clock changes.
    uint64_t pcm_next_read_us = 0;
    // A full read can claim an early input slot during a clock change.
    // Keep this limit separate from the phase used by shortage recovery.
    uint64_t pcm_blocking_due_us = 0;
    uint64_t pcm_catch_up_deferred_us = 0;
    uint64_t last_send_us = 0;
    uint64_t clock_serial = 0;
    EncoderClockStatus clock{};
    bool pace_drain = false;
    uint32_t timestamp = 0;
    uint16_t sequence = 0;
    unsigned primer = kPrimerFrames;
    unsigned empty_outputs = 0;
    uint16_t mtu = 0;
    bool prepared = false;
};
std::mutex mutex;
State state;
EncoderEventHistory event_history;
std::mutex health_mutex;
EncoderHealth health;
// Writers own mutex first; readers never acquire mutex while holding health_mutex.
// Keep native calls and codec work outside this short publication lock.
void publish_health_locked(bool resetting = false) {
    EncoderHealth next{state.status.generation, state.status.active && !resetting, state.status.failed, {}, resetting};
    std::memcpy(next.peer, state.status.peer, sizeof(next.peer));
    std::lock_guard<std::mutex> lock(health_mutex);
    health = next;
}
#if LIBREPODS_RTP_TRIAL
struct TrialProperty {
    const prop_info* info = nullptr;
    uint32_t serial = 0;

    bool read(char (&value)[PROP_VALUE_MAX]) {
        if (!info || __system_property_serial(info) == serial) return false;
        struct Read { char* value; uint32_t serial; } result{value, 0};
        __system_property_read_callback(info, [](void* out, const char*, const char* text, uint32_t version) {
            auto& read = *static_cast<Read*>(out);
            std::strncpy(read.value, text, PROP_VALUE_MAX - 1);
            read.value[PROP_VALUE_MAX - 1] = '\0';
            read.serial = version;
        }, &result);
        serial = result.serial;
        return true;
    }
};
struct RtpTrial {
    TrialProperty policy, command;
    uint32_t area_serial = 0;
    bool available = false, enabled = false;
    char arm = 0;
    uint64_t last_ready_us = 0, release_us = 0;
    bool awaiting_packet = false;
    uint64_t fired = 0, gap_us = 0, end_us = 0;
    uint16_t candidate = 0, requested = 0, au = 0;
    uint32_t timestamp = 0;
    unsigned arm_policy = 0;
    uint64_t natural_candidates = 0, natural_suppressed = 0;
    RtpNaturalGapRejection natural_rejection = RtpNaturalGapRejection::None;
};
RtpTrial trial;

void queue_blocked_rtp() {
    // Buffered packets can still be leaving the phone while the encoder waits for space.
    trial.last_ready_us = trial.release_us = 0;
    trial.arm = 0;
    trial.awaiting_packet = false;
}
#endif

bool clock_pending() {
    return state.clock.phase == EncoderClockPhase::Armed || state.clock.phase == EncoderClockPhase::Active;
}
#if LIBREPODS_RTP_TRIAL
char poll_trial_control(uint64_t now_us, bool reset = false) {
    const uint32_t serial = __system_property_area_serial();
    if (reset || serial != trial.area_serial) {
        trial.area_serial = serial;
        if (!trial.policy.info) trial.policy.info = __system_property_find("log.tag.LibrePodsRtpTrial");
        if (!trial.command.info) trial.command.info = __system_property_find("log.tag.LibrePodsRtpArm");
    } else return 0;
    char value[PROP_VALUE_MAX]{};
    if (trial.policy.read(value)) {
        if (std::string_view(value) == "on") trial.enabled = true;
        if (std::string_view(value) == "off") trial.enabled = false;
    }
    // Consume an existing one-shot when a feed starts. Only a new command can arm it.
    if (!trial.command.read(value) || reset) return 0;
    return rtp_trial_arm(value, getpid(), state.status.generation, now_us / 1000);
}
// One private test build, one short source gap. Platform audio threads never sleep here.
bool trial_holds_source(uint64_t now_us, uint64_t callback_us) {
    if (!trial.available || !pixel17_rtp_ready()) return false;
    const char arm = poll_trial_control(now_us);
    const auto previous = trial.last_ready_us;
    if (trial.arm && (!previous || now_us < previous ||
        now_us - previous > kRtpArmedGapUs + kRtpArmedGapToleranceUs)) {
        // A missed release must not keep disabling ordinary PCM recovery while
        // waiting for an eventual AU. Resume under the persistent policy.
        trial.arm = 0;
        trial.release_us = 0;
        trial.awaiting_packet = false;
    }
    if (arm && !trial.arm && !state.primer && !clock_pending() && !state.filled && state.queued < 12 &&
        previous && now_us >= previous && now_us - previous < 20000) {
        trial.arm = arm;
        // Release between callbacks so a normal 10 ms cadence reaches the 90 ms slot.
        trial.release_us = previous + kRtpArmedGapUs - kRtpTrialPacketUs / 2;
    }
    if (!trial.release_us) return false;
    if (clock_pending() || state.primer) {
        trial.release_us = 0;
        trial.arm = 0;
        return false;
    }
    if (now_us < trial.release_us) return true;
    trial.release_us = 0;
    trial.awaiting_packet = true;
    state.due_us = callback_us;
    return false;
}
#endif
uint64_t real_us() { return state.host.monotonic_us ? state.host.monotonic_us() : 0; }
#if LIBREPODS_HEARING_BENCH
#include "hearing_bench.inc"
#endif
struct StageTiming {
    uint64_t& maximum;
    uint64_t* slow_calls;
    std::array<uint64_t, kPcmReadDurationBuckets>* durations;
    uint64_t* observed_max;
    uint64_t* observed_end;
    const uint64_t started = real_us();
    explicit StageTiming(uint64_t& max, uint64_t* slow = nullptr,
                         std::array<uint64_t, kPcmReadDurationBuckets>* buckets = nullptr,
                         uint64_t* sample_max = nullptr, uint64_t* sample_end = nullptr)
        : maximum(max), slow_calls(slow), durations(buckets), observed_max(sample_max), observed_end(sample_end) {}
    ~StageTiming() {
        const auto finished = real_us();
        if (observed_end) *observed_end = finished;
        if (!started || !finished || finished < started) return;
        const auto elapsed = finished - started;
        maximum = std::max(maximum, elapsed);
        if (observed_max) *observed_max = std::max(*observed_max, elapsed);
        if (slow_calls && elapsed >= 1000) ++*slow_calls;
        if (durations) {
            constexpr uint64_t limits[] = {100, 500, 1000, 5000, 10000, 20000};
            size_t bucket = 0;
            while (bucket < kPcmReadDurationBuckets - 1 && elapsed >= limits[bucket]) ++bucket;
            ++(*durations)[bucket];
        }
    }
};
// Reuse existing timing samples and counters. No extra clock reads, allocation,
// logging or locks are added to the audio callback. Construct before its timing
// guard so the final duration is available before recording under mutex.
struct CallbackTrace {
    EncoderEvent event;
    uint64_t finished_us = 0;
    const uint64_t underflows = state.status.underflows;
    const uint64_t recovery_deferrals = state.status.pcm_recovery_deferrals;
    const uint64_t budget_deferrals = state.status.pcm_budget_deferrals;
    const uint64_t catch_up_expirations = state.status.pcm_catch_up_expirations;
    const uint64_t shortage_expirations = state.status.pcm_shortage_expirations;
    const uint64_t queue_deferrals = state.status.queue_deferrals;
    const uint64_t discards = state.status.host_discards;
    const uint64_t rebases = state.status.clock_rebases;

    CallbackTrace(uint64_t now_us, uint64_t gap_us) {
        event.generation = state.status.generation;
        event.packet_begin = state.status.packets;
        event.callback_gap_us = gap_us;
        event.due_lag_us = state.due_us && now_us >= state.due_us ? now_us - state.due_us : 0;
        event.host_queue = state.queued;
        event.partial_begin = static_cast<uint32_t>(state.filled);
        event.staged_begin = static_cast<uint32_t>(state.staged.size);
        event.timestamp_begin = state.timestamp;
        event.au_begin = state.sequence;
        event.primer_begin = static_cast<uint16_t>(state.primer);
        event.clock_phase = static_cast<uint32_t>(state.clock.phase);
        event.interval_tenths = state.clock.effective_interval_tenths;
    }
    void read(bool recovery, uint32_t requested, uint32_t returned) {
        if (recovery) ++event.recovery_reads;
        else ++event.ordinary_reads;
        event.requested_bytes += requested;
        event.returned_bytes += returned;
    }
    ~CallbackTrace() {
        auto flag = [&](bool changed, EncoderEventFlag value) {
            if (changed) event.flags |= encoder_event_bit(value);
        };
        flag(state.status.underflows != underflows, EncoderEventFlag::Underflow);
        flag(state.status.pcm_recovery_deferrals != recovery_deferrals, EncoderEventFlag::RecoveryDeferred);
        flag(state.status.pcm_budget_deferrals != budget_deferrals, EncoderEventFlag::WorkBudget);
        flag(state.status.pcm_catch_up_expirations != catch_up_expirations, EncoderEventFlag::CatchUpExpired);
        flag(state.status.pcm_shortage_expirations != shortage_expirations, EncoderEventFlag::ShortageExpired);
        flag(state.status.queue_deferrals != queue_deferrals, EncoderEventFlag::QueueFull);
        flag(state.status.host_discards != discards, EncoderEventFlag::HostDiscard);
        flag(event.read_max_us >= kPeriodUs, EncoderEventFlag::SlowRead);
        flag(event.work_max_us >= kPeriodUs, EncoderEventFlag::LongCallback);
        flag(event.callback_gap_us > 2 * kPeriodUs || event.due_lag_us > kPeriodUs,
             EncoderEventFlag::LateCallback);
        flag(state.status.clock_rebases != rebases, EncoderEventFlag::DeadlineRebased);
        flag(state.status.failed, EncoderEventFlag::EncoderFailure);
        flag(state.host.monotonic_us && (!event.first_us || !finished_us || finished_us < event.first_us),
             EncoderEventFlag::InvalidClock);
        event.last_us = finished_us;
        event.packet_end = state.status.packets;
        event.partial_end = static_cast<uint32_t>(state.filled);
        event.staged_end = static_cast<uint32_t>(state.staged.size);
        event.timestamp_end = state.timestamp;
        event.au_end = state.sequence;
        event.primer_end = static_cast<uint16_t>(state.primer);
        event_history.observe(event);
    }
};
uint64_t period_us() { return uint64_t(state.clock.effective_interval_tenths) * 1000; }
uint64_t following_period(uint64_t time_us, uint64_t period = kPeriodUs) {
    return time_us > UINT64_MAX - period ? UINT64_MAX : time_us + period;
}
uint64_t next_pcm_slot(uint64_t slot_us, uint64_t now_us) {
    if (!slot_us) return following_period(now_us);
    if (now_us >= slot_us) slot_us += (now_us - slot_us) / kPeriodUs * kPeriodUs;
    return following_period(slot_us);
}
bool due_this_tick(uint64_t deadline_us, uint64_t now_us) {
    return deadline_us <= now_us || deadline_us - now_us <= kEarlyToleranceUs;
}
bool recovery_slot_admitted(uint64_t now_us) {
    // Cancelled 9/11 ms pacing can leave the two phases offset. The next
    // media deadline may precede the next native read yet still be in the future.
    return state.due_us < state.pcm_next_read_us && due_this_tick(state.due_us, now_us);
}
// The stock 10 ms timer can change the steady reserve only by whole AUs.
// Both supported rates shift the schedule by 1 ms per accepted AU. Ten
// adjusted intervals advance or defer one 480-sample block.
// A separately paced drain sleeps to exact deadlines and can adjust in 1 ms steps.
bool timer_adjustment_complete(uint64_t frames) {
    constexpr uint64_t block_ms = kPeriodUs / 1000;
    const auto blocks = (state.clock.target_drift_ms + block_ms - 1) / block_ms;
    return !state.pace_drain && frames >= blocks * block_ms * kFrameSamples;
}
bool early_pcm_slot_admitted(uint64_t now_us) {
    // A native callback may own its exact 10 ms slot up to 2 ms early. Catch-up
    // may finish that slot too, but cannot spend a future 9/11 ms media deadline.
    const bool normal = !clock_pending() || (state.clock.phase == EncoderClockPhase::Active &&
        timer_adjustment_complete(state.clock.actual_frames));
    return normal && state.pcm_next_read_us >= kPeriodUs &&
        state.due_us == state.pcm_next_read_us - kPeriodUs && state.due_us > now_us &&
        due_this_tick(state.due_us, now_us);
}
void clock_progress(uint64_t now_us) {
    if (state.clock.phase != EncoderClockPhase::Active || now_us < state.clock.started_us) return;
    const auto elapsed = std::min(now_us, state.clock.deadline_us) - state.clock.started_us;
    state.clock.nominal_frames = elapsed / 1000 * 48 + elapsed % 1000 * 48 / 1000;
    state.clock.signed_progress_frames = static_cast<int64_t>(state.clock.actual_frames) -
        static_cast<int64_t>(state.clock.nominal_frames);
}
void stop_clock(EncoderClockPhase phase, uint64_t now_us,
                EncoderClockStopReason reason = EncoderClockStopReason::None) {
    if (!clock_pending()) return;
    clock_progress(now_us);
    state.clock.phase = phase;
    state.clock.stop_reason = reason;
    const auto last_media = state.status.continuity.last_media_us;
    state.clock.stop_media_age_us = last_media && now_us >= last_media ? now_us - last_media : 0;
    state.clock.stop_host_queue_length = state.queued;
    state.clock.effective_interval_tenths = 10;
    // Keep the next actual AU deadline: normalization must not erase queue debt.
}
void refresh_clock(uint64_t now_us) {
    if (!clock_pending()) return;
    const auto requested_us = state.clock.deadline_us - kClockSafeguardUs;
    const auto last_media = state.status.continuity.last_media_us;
    if (!now_us || now_us < requested_us || now_us < last_media) {
        stop_clock(EncoderClockPhase::Cancelled, now_us, EncoderClockStopReason::InvalidTime);
    } else if (now_us >= state.clock.deadline_us) {
        stop_clock(EncoderClockPhase::Expired, state.clock.deadline_us, EncoderClockStopReason::Deadline);
    } else if (last_media && now_us - last_media > kCatchUpFrames * std::max(kPeriodUs, period_us())) {
        // Accept only gaps within the source's bounded catch-up capacity.
        stop_clock(EncoderClockPhase::Cancelled, now_us, EncoderClockStopReason::MediaGap);
    } else clock_progress(now_us);
}
void commit_clock(uint64_t now_us, uint64_t served_due_us, size_t queued) {
    refresh_clock(now_us);
    if (state.clock.phase == EncoderClockPhase::Armed) {
        if (queued >= 12 || (now_us > state.due_us && now_us - state.due_us > kEarlyToleranceUs)) {
            stop_clock(EncoderClockPhase::Cancelled, now_us,
                queued >= 12 ? EncoderClockStopReason::QueueFull : EncoderClockStopReason::DueDebt);
            return;
        }
        // Check the slot just serviced. Never anchor on an overdue slot or
        // its catch-up burst. After a previous 9/11 ms adjustment, a steady
        // 10 ms timer can have a fixed offset from the old media phase.
        const auto gap = now_us - state.status.continuity.last_media_us;
        const bool late = now_us > served_due_us && now_us - served_due_us > kEarlyToleranceUs;
        if (now_us >= state.due_us || gap < kPeriodUs - kEarlyToleranceUs ||
            (late && gap > kPeriodUs + kEarlyToleranceUs)) return;
        // This AU ran at the normal rate; subsequent accepted media AUs spend the budget.
        state.clock.phase = EncoderClockPhase::Active;
        state.clock.started_us = now_us;
        state.clock.effective_interval_tenths = state.clock.requested_interval_tenths;
        // A canceled correction can leave media and PCM out of phase. Use
        // the admitted read slot for sub-period offsets only. A whole
        // missed slot must remain catch-up debt, even on an early callback.
        auto anchor = state.pace_drain ? now_us : served_due_us;
        if (!state.pace_drain && state.pcm_next_read_us >= kPeriodUs) {
            const auto slot = state.pcm_next_read_us - kPeriodUs;
            if (due_this_tick(anchor, slot) && (anchor >= slot || slot - anchor < kPeriodUs)) anchor = slot;
        }
        state.due_us = following_period(anchor, period_us());
    } else if (state.clock.phase == EncoderClockPhase::Active) {
        state.clock.actual_frames += kFrameSamples;
        clock_progress(now_us);
        if (queued >= 12) stop_clock(EncoderClockPhase::Cancelled, now_us, EncoderClockStopReason::QueueFull);
    }
}
void finish_clock_callback(uint64_t now_us, unsigned produced, unsigned budget) {
    refresh_clock(now_us);
    if (state.clock.phase != EncoderClockPhase::Active) return;
    if (state.due_us <= now_us || early_pcm_slot_admitted(now_us)) {
        // A producer stall is not deliberate drift. Keep measuring until its
        // debt is paid, or cancel if the entire catch-up budget could not pay it.
        if (produced == budget)
            stop_clock(EncoderClockPhase::Cancelled, now_us, EncoderClockStopReason::DueDebt);
        return;
    }
    // On the regular timer, elapsed time includes read and callback jitter.
    // Keep that diagnostic, but only count actual scheduled shifts as paid.
    // The exact 11 ms drain still measures elapsed time across the entire burst.
    const bool paid = state.pace_drain
        ? -state.clock.signed_progress_frames >= int64_t(state.clock.target_drift_ms) * 48
        : timer_adjustment_complete(state.clock.actual_frames);
    if (paid) stop_clock(EncoderClockPhase::Completed, now_us);
}

void capture_peer_locked() {
    std::memset(state.status.peer, 0, sizeof(state.status.peer));
    uint8_t peer[sizeof(state.status.peer)]{};
    if (state.prepared && state.host.peer && state.host.peer(peer, sizeof(peer)))
        std::memcpy(state.status.peer, peer, sizeof(peer));
}
bool default_peer_params(const void* peer, uint16_t* mtu) {
    Note8PeerParams decoded{};
    if (!note8_peer_params(peer, &decoded)) return false;
    *mtu = decoded.peer_mtu;
    return true;
}
void retire_locked(bool failed) {
#if LIBREPODS_HEARING_BENCH
    HearingTrial::invalidate();
#endif
    state.status.active = false;
    state.status.failed = failed;
    publish_health_locked();
    stop_clock(EncoderClockPhase::Cancelled, real_us(), EncoderClockStopReason::Retired);
    eld_fdk_close(&state.encoder);
    state.read = nullptr;
    state.enqueue = nullptr;
    state.filled = state.queued = 0;
    state.staged.size = 0;
    state.due_us = state.pcm_stall_due_us = state.pcm_recovery_due_us = state.pcm_next_read_us = 0;
    state.pcm_blocking_due_us = 0;
    state.late_read_due_us = 0;
    state.pcm_catch_up_deferred_us = 0;
}
bool compact_primer() {
    return state.host.compact_silence_primer && state.config.bitrate == kDefaultBitrate;
}
void restart_clock_locked(bool new_transport = false) {
#if LIBREPODS_HEARING_BENCH
    HearingTrial::invalidate();
#endif
    stop_clock(EncoderClockPhase::Cancelled, real_us(), EncoderClockStopReason::FeedingReset);
    state.filled = state.queued = 0;
    state.staged.size = 0;
    state.due_us = state.pcm_stall_due_us = state.pcm_recovery_due_us = state.pcm_next_read_us = 0;
    state.pcm_blocking_due_us = 0;
    state.late_read_due_us = 0;
    state.pcm_catch_up_deferred_us = 0;
    state.last_send_us = 0;
    state.status.continuity = {};
#if LIBREPODS_RTP_TRIAL
    trial = {};
    trial.available = state.host.catch_up_after_stall && state.host.monotonic_us;
    if (trial.available) poll_trial_control(0, true);
#endif
    if (!new_transport) ++state.status.feeding_resets;
    state.status.feeding_read_calls = state.status.feeding_read_bytes = 0;
    // Feeding reset/flush is not a new RTP stream. Preserve AU/timestamp continuity.
    if (new_transport) {
        state.timestamp = 0;
        state.sequence = 0;
    }
    state.primer = compact_primer() ? kCompactPrimerFrames : kPrimerFrames;
    state.empty_outputs = 0;
    state.pcm.fill(0);
    state.pcm_q31.fill(0);
}
void init(const void* peer, void* codec, ReadPcm read, EnqueuePacket enqueue) {
    void (*failed)(uint64_t) = nullptr;
    uint64_t generation = 0;
    {
        std::lock_guard<std::mutex> lock(mutex);
        retire_locked(false);
        const auto next_generation = state.status.generation + 1;
        state.status = {};
        state.status.generation = next_generation;
        capture_peer_locked();
        uint8_t info[kEncoderCodecStorage]{};
        uint16_t mtu = 0;
        const auto codec_info = state.host.codec_info ? state.host.codec_info : note8_codec_info;
        const auto peer_params = state.host.peer_params ? state.host.peer_params : default_peer_params;
        bool valid = state.prepared && read && enqueue &&
            codec_info(codec, info, sizeof(info)) &&
            peer_params(peer, &mtu) && valid_configuration(info, sizeof(info));
        const auto rate = bitrate(info, sizeof(info));
        valid = valid && max_au_bytes(rate) + kAuHeaderSize <= mtu;
        if (valid && eld_fdk_open(&state.host.fdk, rate, &state.encoder, &state.config) == ELD_FDK_OK &&
            state.config.sample_rate == kSampleRate && state.config.channels == kChannels &&
            state.config.frame_samples == kFrameSamples && state.config.pcm_sample_bytes == state.host.pcm_sample_bytes &&
            state.config.max_au_bytes == max_au_bytes(rate)) {
            restart_clock_locked(true);
            state.mtu = mtu;
            state.read = read;
            state.enqueue = enqueue;
            state.status.active = true;
            state.status.bitrate = rate;
            publish_health_locked();
        } else {
            retire_locked(true);
            failed = state.host.failed;
            generation = state.status.generation;
        }
    }
    if (failed) failed(generation);
}
void cleanup() {
    std::lock_guard<std::mutex> lock(mutex);
    retire_locked(false);
    ++state.status.generation;
    publish_health_locked();
}
void reset() {
    void (*failed)(uint64_t) = nullptr;
    uint64_t generation = 0;
    {
        std::lock_guard<std::mutex> lock(mutex);
        if (!state.status.active) return;
        ++state.status.generation;
        publish_health_locked(/*resetting=*/true);
        if (eld_fdk_reset(state.encoder) != ELD_FDK_OK) {
            retire_locked(true);
            failed = state.host.failed;
            generation = state.status.generation;
        } else {
            restart_clock_locked();
            publish_health_locked();
        }
    }
    if (failed) failed(generation);
}
uint64_t interval_ms() { return 10; }
int effective_frame_size() {
    std::lock_guard<std::mutex> lock(mutex);
    return state.status.active ? state.mtu : 0;
}
void rebase_clock_locked(uint64_t now_us, bool preserve_phase = false) {
    state.pcm_catch_up_deferred_us = 0;
    uint64_t interval_us = kPeriodUs;
    if (state.due_us) {
        ++state.status.clock_rebases;
        if (now_us >= state.due_us) {
            const auto late_us = now_us - state.due_us;
            state.status.rebased_periods += late_us / kPeriodUs + 1;
            if (preserve_phase) interval_us -= late_us % kPeriodUs;
        }
    }
    state.due_us = following_period(now_us, interval_us);
}
void abandon_pcm_recovery_locked() {
    if (!state.pcm_recovery_due_us) return;
    state.pcm_recovery_due_us = state.pcm_stall_due_us = 0;
    state.pcm_catch_up_deferred_us = 0;
    // Retire the overdue deadline together with its nonblocking provenance.
    // The next ordinary callback must not inherit it and make blocking extra reads.
    state.due_us = 0;
}
void record_shortage_expiry(uint64_t due_us, uint64_t next_us) {
    ++state.status.pcm_shortage_expirations;
    // Count only deadlines admitted through the last regular slot. After
    // 9 ms pacing the next media deadline can lead the next read by 1 ms.
    if (next_us < kPeriodUs) return;
    const auto last_admitted = next_us - kPeriodUs + kEarlyToleranceUs;
    if (due_us <= last_admitted)
        state.status.pcm_shortage_expired_aus += 1 + (last_admitted - due_us) / kPeriodUs;
}
// After a missed tick next_pcm_slot rounds down to the last elapsed deadline.
// The ordinary read may also own the current nominal slot up to 2 ms early.
// Claim it only when the input and media clocks share a regular 10 ms phase.
bool owns_early_input_slot(uint64_t now_us, uint64_t served_us) {
    const auto next = state.pcm_next_read_us;
    return due_this_tick(next, now_us) && next > served_us && !clock_pending() &&
        (next - served_us) % kPeriodUs == 0;
}
void remember_short_read_locked(uint64_t now_us, uint64_t missed_slot, uint64_t callback_gap_us, bool bounded) {
    // Two callbacks can each be up to 2 ms off phase. A single ordinary
    // interval is then at most 14 ms and two intervals are at least 16 ms.
    const bool missed_tick = callback_gap_us >= 2 * (kPeriodUs - kEarlyToleranceUs);
    const auto& continuity = state.status.continuity;
    if (now_us < missed_slot ? bounded : now_us - missed_slot <= kPeriodUs) {
        state.pcm_stall_due_us = state.due_us = missed_slot;
    } else {
        // Timer delay alone cannot establish a PCM shortage. Offer one
        // resident-only catch-up after a fresh gap on a warm stream.
        if (!bounded || !missed_tick || clock_pending() || !continuity.last_media_us ||
            continuity.underflow_run || state.pcm_catch_up_deferred_us ||
            now_us - missed_slot >= kPcmRecoveryWindowUs) return;
        state.late_read_due_us = missed_slot;
    }
    if (bounded && missed_tick && owns_early_input_slot(now_us, missed_slot)) {
        state.due_us = state.pcm_next_read_us;
        state.pcm_next_read_us = following_period(state.due_us);
    }
}
void resume_pcm_stall_locked(uint64_t now_us, bool recover_pcm_stall) {
    const auto first = state.pcm_stall_due_us;
    state.pcm_stall_due_us = 0;
    if (now_us < first || !recover_pcm_stall || clock_pending()) return;
    const bool bounded = state.host.try_read_pcm != nullptr;
    const bool startup = !state.status.continuity.last_media_us;
    if (now_us - first > kPcmRecoveryWindowUs) {
        if (bounded) {
            // This read pays its admitted ordinary slot. Retire older slots
            // without retrying them when the read itself crossed the cutoff.
            const auto admitted = state.pcm_next_read_us - kPeriodUs;
            if (!startup) record_shortage_expiry(first, admitted);
            state.due_us = next_pcm_slot(admitted, now_us) - kPeriodUs;
        }
        return;
    }
    if (bounded) {
        // Admit by the first miss. Bound repayment by the last missed slot,
        // so a late refill can span callbacks. Never move the native read phase.
        state.pcm_recovery_due_us = state.due_us > kPeriodUs
            ? std::max(first, state.due_us - kPeriodUs) : first;
        state.pcm_recovery_full_burst = false;
        state.pcm_startup_recovery = startup;
        state.pcm_catch_up_deferred_us = 0;
    } else if (state.status.continuity.underflow_run <= 1) return;
    state.due_us = first;
}
bool expire_pcm_recovery_locked(uint64_t now_us) {
    const auto since = state.pcm_recovery_due_us;
    // At most six missed units. If one full callback paid three, allow the
    // second batch one final tick. A full burst cannot extend this twice.
    const auto window = kPcmRecoveryWindowUs + (state.pcm_recovery_full_burst ? kPeriodUs : 0);
    if (!since || (now_us >= since && now_us - since <= window)) return false;
    if (!state.pcm_startup_recovery) record_shortage_expiry(state.due_us, state.pcm_next_read_us);
    abandon_pcm_recovery_locked();
    return true;
}
void defer_catch_up_locked(uint64_t now_us) {
    if (!state.pcm_recovery_due_us && !state.pcm_catch_up_deferred_us)
        state.pcm_catch_up_deferred_us = now_us;
}
bool expire_catch_up_locked(uint64_t now_us) {
    const auto since = state.pcm_catch_up_deferred_us;
    if (!since || (now_us >= since && now_us - since <= kPcmRecoveryWindowUs)) return false;
    // An empty extra read is not permission to keep an unpaid deadline forever.
    // Retire only the timing debt, retaining partial PCM and the blocking-read fence.
    stop_clock(EncoderClockPhase::Cancelled, now_us, EncoderClockStopReason::DueDebt);
    state.pcm_catch_up_deferred_us = state.pcm_stall_due_us = 0;
    state.due_us = 0;
    ++state.status.pcm_catch_up_expirations;
    return true;
}
void send_frames(uint64_t now_us) {
    void (*failed)(uint64_t) = nullptr;
    void (*opportunity)() = nullptr;
    uint64_t generation = 0;
    {
        std::unique_lock<std::mutex> lock(mutex);
        if (!state.status.active) return;
        refresh_clock(real_us());
        ++state.status.send_calls;
        const auto callback_gap_us = state.last_send_us && now_us >= state.last_send_us
            ? now_us - state.last_send_us : 0;
        state.status.max_gap_us = std::max(state.status.max_gap_us, callback_gap_us);
        state.last_send_us = now_us;
        if (state.pace_drain && state.clock.phase == EncoderClockPhase::Active) {
            now_us = real_us();
            const auto deadline = state.due_us;
            if (deadline > now_us) {
                // A later stock callback can serve that slot. Wait only within this 10 ms tick.
                if (deadline - now_us >= kPeriodUs) return;
                const auto serial = state.clock.serial;
                const auto wait_until = state.host.wait_until_us;
                lock.unlock();
                wait_until(deadline);
                lock.lock();
                now_us = real_us();
                refresh_clock(now_us);
                if (state.clock.phase != EncoderClockPhase::Active || state.clock.serial != serial ||
                    state.due_us != deadline || now_us < deadline) return;
            }
        }
        CallbackTrace trace(now_us, callback_gap_us);
        const StageTiming callback_timing(state.status.callback_max_us, nullptr, nullptr,
                                         &trace.event.work_max_us, &trace.finished_us);
        trace.event.first_us = callback_timing.started;
#if LIBREPODS_RTP_TRIAL
        if (trial_holds_source(callback_timing.started, now_us)) return;
#endif
        if (state.due_us && now_us >= state.due_us)
            state.status.max_due_lag_us = std::max(state.status.max_due_lag_us, now_us - state.due_us);
        if (!due_this_tick(state.due_us, now_us)) return;
        const bool catch_up = state.host.catch_up_after_stall;
        const bool bounded_reads = catch_up && state.host.try_read_pcm;
        const bool priming = state.primer != 0;
        const bool pair = catch_up && !priming && !clock_pending() && state.host.pair_frames &&
            state.mtu >= 13 + 2 * (kAuHeaderSize + state.config.max_au_bytes) &&
            state.host.pair_frames(state.status.generation);
        bool recover_pcm_stall = catch_up && !pair;
#if LIBREPODS_RTP_TRIAL
        // Keep the RTP experiment independent of PCM catch-up.
        recover_pcm_stall = recover_pcm_stall && !trial.enabled && !trial.arm;
#endif
        if (state.pcm_recovery_due_us) {
            if (!recover_pcm_stall || !bounded_reads || clock_pending()) abandon_pcm_recovery_locked();
            else expire_pcm_recovery_locked(now_us);
        }
        if (bounded_reads) expire_catch_up_locked(now_us);
        const auto next_ordinary = std::max(state.pcm_next_read_us, state.pcm_blocking_due_us);
        const bool normal_read_early = !due_this_tick(next_ordinary, now_us);
        if (normal_read_early && !state.pcm_recovery_due_us &&
            (!bounded_reads || !state.due_us || (state.due_us > now_us && !early_pcm_slot_admitted(now_us)))) return;
        if (catch_up) {
            if (!state.due_us) state.due_us = now_us;
        } else if (state.due_us && now_us >= state.due_us && now_us - state.due_us < 2 * kPeriodUs) {
            state.due_us = following_period(state.due_us);
        } else rebase_clock_locked(now_us);
        const unsigned budget = catch_up && !priming ? kCatchUpFrames : 1;
        // Keep the normal deadline. Extra resident PCM for the older slots
        // may only use this callback's spare nonblocking capacity.
        const auto late_due = state.late_read_due_us;
        state.late_read_due_us = 0;
        auto late_slots = late_due && state.due_us > late_due && recover_pcm_stall && !clock_pending()
            ? (state.due_us - late_due) / kPeriodUs : 0;
        size_t queued = state.queued;
        unsigned produced = 0;
        bool ordinary_read = false;
        bool accepted_media = false, opportunity_blocked = false;
        for (unsigned attempt = 0; attempt < budget; ++attempt) {
            // An ordinary read admitted within the phase tolerance owns that
            // nominal slot already. Nonblocking recovery may finish that slot,
            // but must not consume any later slot early.
            const bool admitted_recovery = state.pcm_recovery_due_us && recovery_slot_admitted(now_us);
            const bool extra_slot = attempt && state.due_us > now_us && !admitted_recovery &&
                !(bounded_reads && early_pcm_slot_admitted(now_us));
            if (extra_slot && !late_slots) break;
            if (queued >= 12) {
                state.pcm_stall_due_us = 0;
                abandon_pcm_recovery_locked();
#if LIBREPODS_RTP_TRIAL
                queue_blocked_rtp();
#endif
                opportunity_blocked = true;
                stop_clock(EncoderClockPhase::Cancelled, real_us(), EncoderClockStopReason::QueueFull);
                ++state.status.queue_deferrals;
                break; // Keep opt-in debt: the next callback may see a drained native queue.
            }
            bool fatal = false, draining = false, stop_after_packet = false;
#if LIBREPODS_RTP_TRIAL
            // Snapshot before a successful read clears underflow_run or consumes
            // retained PCM. Controlled holds have their own explicit trial path.
            RtpNaturalGapState natural_gap{
                state.status.continuity.underflow_run != 0, state.filled != 0,
                state.staged.size != 0, attempt != 0,
                state.pcm_recovery_due_us != 0 || state.pcm_catch_up_deferred_us != 0,
                now_us, state.due_us, callback_timing.started, 0};
#endif
            AccessUnit au;
            auto drain_staged = [&] {
                au = state.staged;
                state.staged.size = 0;
                draining = true;
            };
            const bool pair_expired = now_us < state.staged_at_us ||
                now_us - state.staged_at_us > kPeriodUs + 5000;
            if (state.staged.size && (!pair || pair_expired)) drain_staged();
            if (!draining && state.primer == 0) {
                const size_t remaining = kFrameSamples * kChannels * state.config.pcm_sample_bytes - state.filled;
                void* pcm = state.config.pcm_sample_bytes == 4 ? static_cast<void*>(state.pcm_q31.data()) : state.pcm.data();
                auto* destination = static_cast<uint8_t*>(pcm) + state.filled;
                uint32_t count;
                uint64_t read_started_us, read_finished_us;
                // A duplicate callback may still be repaying this same timer slot.
                // It must not get a fresh blocking read just because attempt is zero.
                const bool nonblocking = bounded_reads && (ordinary_read || normal_read_early);
                bool read_admitted = true;
                if (nonblocking) {
                    // Bound additional work even when lateness did not originate
                    // in an incomplete read. Never start another ordinary wait to
                    // repay media debt. The native timer can dispatch queued AUs
                    // once this callback returns.
                    const auto recovery_now = real_us();
                    if (extra_slot && (recovery_now < late_due || recovery_now - late_due > kPcmRecoveryWindowUs))
                        break;
                    if (expire_catch_up_locked(recovery_now)) {
                        opportunity_blocked = true;
                        read_admitted = false;
                    } else if (!callback_timing.started || recovery_now < callback_timing.started ||
                        recovery_now - callback_timing.started >= kPeriodUs) {
                        ++state.status.pcm_budget_deferrals;
                        if (!extra_slot) defer_catch_up_locked(now_us);
                        opportunity_blocked = true;
                        read_admitted = false;
                    }
                    // The ordinary read or enqueue may have consumed the remaining
                    // recovery window since the callback's entry-time snapshot.
                    else if (expire_pcm_recovery_locked(recovery_now)) {
                        opportunity_blocked = true;
                        read_admitted = false;
                    }
                }
                if (!read_admitted) {
                    if (!state.staged.size) break;
                    // A completed pair's first AU must not wait for another read
                    // budget. Deliver it alone, retaining any partial next PCM AU.
                    drain_staged();
                    stop_after_packet = true;
                } else {
                    if (!nonblocking) {
                        ordinary_read = true;
                        if (bounded_reads)
                            state.pcm_next_read_us = next_pcm_slot(
                                state.pcm_next_read_us ? state.pcm_next_read_us : state.due_us, now_us);
                    }
                    ++state.status.pcm_read_calls;
                    ++state.status.feeding_read_calls;
                    {
                        const StageTiming timing(state.status.pcm_read_max_us, &state.status.pcm_read_slow_calls,
                                                 &state.status.pcm_read_duration_counts, &trace.event.read_max_us,
                                                 &read_finished_us);
                        read_started_us = timing.started;
                        count = nonblocking
                            ? state.host.try_read_pcm(state.read, destination, static_cast<uint32_t>(remaining))
                            : state.read(destination, static_cast<uint32_t>(remaining));
                    }
                    trace.read(nonblocking, static_cast<uint32_t>(remaining), count);
                    if (count > remaining || count % (kChannels * state.config.pcm_sample_bytes) != 0) {
                        fatal = true;
                    } else {
                        state.status.pcm_read_bytes += count;
                        state.status.feeding_read_bytes += count;
                        if (!count) ++state.status.pcm_zero_reads;
                        else if (count < remaining) ++state.status.pcm_short_reads;
                        state.filled += count;
                        auto& continuity = state.status.continuity;
                        if (state.filled < kFrameSamples * kChannels * state.config.pcm_sample_bytes) {
                            opportunity_blocked = true;
                            if (nonblocking) {
                                // This did not consume another ordinary-read slot. Keep
                                // partial PCM and its media deadline for a bounded retry.
                                ++state.status.pcm_recovery_deferrals;
                                // At startup a missing slot can just mean the player had
                                // not started producing audio. Only take resident data.
                                if (state.pcm_recovery_due_us && state.pcm_startup_recovery) {
                                    abandon_pcm_recovery_locked();
                                    state.due_us = state.pcm_next_read_us;
                                } else if (!extra_slot) defer_catch_up_locked(now_us);
                                stop_clock(EncoderClockPhase::Cancelled, real_us(), EncoderClockStopReason::Underflow);
                            } else {
                                ++state.status.underflows;
                                continuity.last_underflow_due_lag_us = state.due_us && now_us >= state.due_us
                                    ? now_us - state.due_us : 0;
                                // Cancelling a 9/11 ms adjustment must repay the missed
                                // native read, without undoing previous pacing or charging
                                // a future media deadline. The ordinary read advanced this
                                // independent 10 ms phase immediately before calling out.
                                const bool adjusted = bounded_reads && state.clock.phase == EncoderClockPhase::Active;
                                // An 11 ms deadline may have skipped a native callback. An
                                // early callback still consumes the current slot. A deliberate
                                // wait inside a paced drain isn't an early callback.
                                if (adjusted && !state.pace_drain && due_this_tick(state.pcm_next_read_us, now_us))
                                    state.pcm_next_read_us = following_period(state.pcm_next_read_us);
                                const auto missed_slot = adjusted ? state.pcm_next_read_us - kPeriodUs : state.due_us;
                                // A late first read can increment the streak without admitting a
                                // shortage. Start the bounded window on the first eligible miss.
                                if (!attempt && !state.pcm_stall_due_us && (bounded_reads || !continuity.underflow_run) &&
                                    recover_pcm_stall && (continuity.last_media_us || bounded_reads) &&
                                    !state.pcm_recovery_due_us && (bounded_reads || !clock_pending()) && !state.staged.size) {
                                    remember_short_read_locked(now_us, missed_slot, callback_gap_us, bounded_reads);
                                }
                                continuity.last_underflow_us = real_us();
                                continuity.last_underflow_read_us = read_started_us && continuity.last_underflow_us >= read_started_us
                                    ? continuity.last_underflow_us - read_started_us : 0;
                                ++continuity.underflow_run;
                                continuity.max_underflow_run = std::max(continuity.max_underflow_run, continuity.underflow_run);
                                stop_clock(EncoderClockPhase::Cancelled, continuity.last_underflow_us, EncoderClockStopReason::Underflow);
                                // Keep the next normal timer slot even when this incomplete read started late.
                                if (catch_up && !state.pcm_recovery_due_us) {
                                    const bool retained = state.pcm_stall_due_us || state.late_read_due_us;
                                    rebase_clock_locked(retained ? std::max(now_us, state.due_us) : now_us,
                                                        /*preserve_phase=*/true);
                                }
                                continuity.last_underflow_next_due_us = state.due_us;
                            }
                            if (!state.staged.size) break;
                            drain_staged();
                            stop_after_packet = true;
                        } else {
                            // During 9/11 ms pacing only restrict the next blocking read.
                            // Moving the input phase as well would change the correction.
                            if (!nonblocking && bounded_reads) {
                                const auto next = state.pcm_next_read_us;
                                state.pcm_blocking_due_us = clock_pending() && due_this_tick(next, now_us)
                                    ? following_period(next) : 0;
                                if (!state.pcm_stall_due_us && !state.pcm_recovery_due_us &&
                                    owns_early_input_slot(now_us, state.due_us))
                                    state.pcm_next_read_us = following_period(next);
                            }
                            if (state.pcm_stall_due_us)
                                resume_pcm_stall_locked(bounded_reads ? read_finished_us : now_us, recover_pcm_stall);
                            continuity.underflow_run = 0;
                        }
                    }
                }
            } else if (priming) {
                // Prime the AirPods before consuming music; do not replace its first 100 ms.
                state.pcm.fill(0);
                state.pcm_q31.fill(0);
            }
            if (!fatal && !draining) {
                {
                    const StageTiming timing(state.status.encode_max_us);
                    auto* selected = state.encoder;
#if LIBREPODS_HEARING_BENCH
                    selected = HearingTrial::select(state.pcm_q31.data(), !priming && !pair &&
                        state.config.pcm_sample_bytes==4 && state.status.bitrate==HearingTrial::Rate);
#endif
                    fatal = (state.config.pcm_sample_bytes == 4 ?
                        eld_fdk_encode_q31(selected, state.pcm_q31.data(), kFrameSamples,
                            au.data.data(), au.data.size(), &au.size) :
                        eld_fdk_encode(state.encoder, state.pcm.data(), kFrameSamples,
                            au.data.data(), au.data.size(), &au.size)) != ELD_FDK_OK;
                }
                state.filled = 0;
            }
            if (!fatal && au.size == 0) {
#if LIBREPODS_HEARING_BENCH
                HearingTrial::invalidate();
#endif
                // This streak can reset after an earlier successful AU in the
                // same callback. Record the occurrence before any reset.
                trace.event.flags |= encoder_event_bit(EncoderEventFlag::EmptyOutput);
                opportunity_blocked = true;
#if LIBREPODS_RTP_TRIAL
                queue_blocked_rtp();
#endif
                // FDK may buffer during startup, but a broken encoder must not stay silent forever.
                if (++state.empty_outputs <= 16) {
                    stop_clock(EncoderClockPhase::Cancelled, real_us(), EncoderClockStopReason::EmptyOutput);
                    abandon_pcm_recovery_locked();
                    if (catch_up) rebase_clock_locked(now_us, /*preserve_phase=*/priming);
                    if (!state.staged.size) break;
                    drain_staged();
                    stop_after_packet = true;
                } else fatal = true;
            }
            if (!fatal) {
                if (!draining) state.empty_outputs = 0;
                if (priming && compact_primer()) {
                    // Encoding the silent PCM above also primes FDK for the first music frame.
                    std::copy(kStereoSilenceAu.begin(), kStereoSilenceAu.end(), au.data.begin());
                    au.size = kStereoSilenceAu.size();
                }
                if (pair && !draining && !state.staged.size && au.size <= state.config.max_au_bytes) {
                    // The next 10 ms source tick can coalesce this AU without changing the PCM cadence.
                    state.staged = au;
                    state.staged_at_us = now_us;
                    state.due_us = following_period(state.due_us, period_us());
                    if (state.due_us > now_us && !early_pcm_slot_admitted(now_us))
                        state.pcm_catch_up_deferred_us = 0;
                    continue;
                }
                const uint16_t frames = state.staged.size ? 2 : 1;
                const size_t payload_size = frames * kAuHeaderSize + state.staged.size + au.size;
                auto* packet = static_cast<PacketHeader*>(
                    state.host.allocate(sizeof(PacketHeader) + kHeadroom + payload_size));
                if (!packet) {
                    fatal = true; // The PCM frame was consumed; recover instead of replaying stale audio.
                } else {
                    *packet = {0, static_cast<uint16_t>(payload_size), static_cast<uint16_t>(kHeadroom), frames};
                    auto* data = reinterpret_cast<uint8_t*>(packet + 1);
                    std::memset(data, 0, kHeadroom);
                    std::memcpy(data, &state.timestamp, sizeof(state.timestamp));
                    auto* cursor = data + kHeadroom;
                    auto append = [&cursor](const AccessUnit& unit, uint16_t sequence) {
                        if (!write_au_header(cursor, kAuHeaderSize, sequence, unit.size)) return false;
                        std::memcpy(cursor + kAuHeaderSize, unit.data.data(), unit.size);
                        cursor += kAuHeaderSize + unit.size;
                        return true;
                    };
                    const bool staged_written = frames == 1 || append(state.staged, state.sequence);
                    state.staged.size = 0;
                    if (!staged_written || !append(au, (state.sequence + frames - 1) & 0xfff)) {
                        state.host.release(packet);
                        fatal = true;
                    } else {
                        // Both results transfer ownership. False is the native queue's normal
                        // tx-flush path during suspend, not an encoder/transport failure.
                        bool accepted;
#if LIBREPODS_RTP_TRIAL
                        const auto ready_us = real_us();
                        const bool warm = !state.primer && !clock_pending();
                        uint16_t candidate = warm ? rtp_overwait_skip(trial.last_ready_us, ready_us) : 0;
                        if (trial.awaiting_packet) {
                            const auto armed_candidate = warm && trial.last_ready_us && ready_us >= trial.last_ready_us
                                ? rtp_armed_gap_candidate(ready_us - trial.last_ready_us) : 0;
                            if (armed_candidate) candidate = armed_candidate;
                            else {
                                // Entry can meet the controlled window while a
                                // partial/slow read pushes the completed AU out.
                                trial.awaiting_packet = false;
                                trial.arm = 0;
                            }
                        }
                        const unsigned policy = trial.awaiting_packet ? trial.arm - 'A' : trial.enabled;
                        if (!trial.awaiting_packet && policy && candidate) {
                            ++trial.natural_candidates;
                            natural_gap.ready_us = ready_us;
                            trial.natural_rejection = rtp_natural_gap_rejection(natural_gap);
                            if (trial.natural_rejection != RtpNaturalGapRejection::None) {
                                ++trial.natural_suppressed;
                                candidate = 0;
                            }
                        }
                        // The receiver counts the next packet's ordinary RTP step as one interval.
                        const uint16_t requested = policy && candidate ? candidate - (policy == 2) : 0;
                        if (state.host.catch_up_after_stall)
                            pixel17_rtp_stamp(packet, requested, state.status.generation, warm);
#endif
                        {
                            const StageTiming timing(state.status.enqueue_max_us);
                            accepted = state.enqueue(packet, frames,
                                frames * kFrameSamples * kChannels * state.config.pcm_sample_bytes);
                        }
#if LIBREPODS_HEARING_BENCH
                        HearingTrial::accepted(au, accepted && frames==1 && !draining);
#endif
                        ++produced;
#if LIBREPODS_RTP_TRIAL
                        if (trial.awaiting_packet) {
                            if (accepted && warm && trial.last_ready_us && ready_us >= trial.last_ready_us) {
                                ++trial.fired;
                                trial.end_us = ready_us;
                                trial.gap_us = ready_us - trial.last_ready_us;
                                trial.candidate = candidate;
                                trial.requested = requested;
                                trial.arm_policy = policy;
                                trial.au = state.sequence;
                                trial.timestamp = state.timestamp;
                            }
                            trial.awaiting_packet = false;
                            trial.arm = 0;
                        }
                        trial.last_ready_us = accepted && warm ? ready_us : 0;
#endif
                        state.status.burst_max = std::max(state.status.burst_max, produced);
                        // The AUs were encoded even if the host discarded them. Never reuse their
                        // RTP time or sequence when a queued timer races with suspension.
                        state.timestamp += static_cast<uint32_t>(frames * kFrameSamples);
                        state.sequence = static_cast<uint16_t>((state.sequence + frames) & 0xfff);
                        const auto served_due_us = state.due_us;
                        if (extra_slot) {
                            --late_slots;
                        } else if (catch_up && !draining) {
                            // Include this AU. Remaining catch-up work runs at the normal rate.
                            const bool paid = state.clock.phase == EncoderClockPhase::Active &&
                                timer_adjustment_complete(state.clock.actual_frames + kFrameSamples);
                            state.due_us = following_period(state.due_us, paid ? kPeriodUs : period_us());
                        }
                        if (!state.filled && state.due_us > now_us && !early_pcm_slot_admitted(now_us))
                            state.pcm_catch_up_deferred_us = 0;
                        // An early ordinary tick already consumed its nominal slot.
                        // Repay through that slot before dropping the extra-read guard.
                        if (state.pcm_recovery_due_us && !recovery_slot_admitted(now_us))
                            state.pcm_recovery_due_us = 0;
                        if (accepted) {
                            if (state.pcm_recovery_due_us && produced == kCatchUpFrames)
                                state.pcm_recovery_full_burst = true;
                            ++state.status.packets;
                            ++queued; // Include this callback's packets in the queue12 snapshot.
                            if (produced > 1) ++state.status.catch_up_aus;
                            if (state.primer) { --state.primer; ++state.status.primer_aus; }
                            else {
                                const auto submitted_us = real_us();
                                commit_clock(submitted_us, served_due_us, queued);
                                auto& continuity = state.status.continuity;
                                if (continuity.last_media_us && submitted_us >= continuity.last_media_us) {
                                    const auto gap = submitted_us - continuity.last_media_us;
                                    if (gap > continuity.max_gap_us) {
                                        continuity.max_gap_us = gap;
                                        continuity.max_gap_end_us = submitted_us;
                                    }
                                }
                                continuity.last_media_us = submitted_us;
                                accepted_media = true;
                            }
                        } else {
                            opportunity_blocked = true;
                            ++state.status.host_discards;
                            stop_clock(EncoderClockPhase::Cancelled, real_us(), EncoderClockStopReason::HostDiscard);
                            abandon_pcm_recovery_locked();
                            if (catch_up) rebase_clock_locked(now_us, /*preserve_phase=*/priming);
                            break; // A normal suspension may race this timer; do not read another AU.
                        }
                        if (stop_after_packet) break;
                    }
                }
            }
            if (fatal) {
                retire_locked(true);
                failed = state.host.failed;
                generation = state.status.generation;
                break;
            }
            // Skip overdue primer slots without moving the next regular callback.
            if (catch_up && priming && state.due_us <= now_us)
                rebase_clock_locked(now_us, /*preserve_phase=*/true);
        }
        if(accepted_media && !opportunity_blocked && !failed && state.status.active && !state.filled && queued<12) {
            finish_clock_callback(real_us(), produced, budget);
            opportunity=state.host.clock_opportunity;
        }
    }
    // Recovery can re-enter the source lifecycle; never invoke it while holding our mutex.
    if (failed) failed(generation);
    else if(opportunity) opportunity();
}
void queue_length(size_t count) {
    std::lock_guard<std::mutex> lock(mutex);
    state.queued = count;
    if (count >= 12) {
        state.pcm_stall_due_us = state.late_read_due_us = 0;
        abandon_pcm_recovery_locked();
#if LIBREPODS_RTP_TRIAL
        queue_blocked_rtp();
#endif
        stop_clock(EncoderClockPhase::Cancelled, real_us(), EncoderClockStopReason::QueueFull);
    }
}
const EncoderInterface interface = {
    init, cleanup, reset, reset, interval_ms, effective_frame_size, send_frames, queue_length
};
}

bool encoder_prepare(const EncoderHost& host) {
    std::lock_guard<std::mutex> lock(mutex);
    if (state.prepared || state.status.active || !host.allocate || !host.release ||
        !host.fdk.open || !host.fdk.set || !host.fdk.get || !host.fdk.info ||
        !host.fdk.encode || !host.fdk.close ||
        (host.pcm_sample_bytes != 2 && host.pcm_sample_bytes != 4) ||
        host.fdk.pcm_sample_bytes != host.pcm_sample_bytes) return false;
    state.host = host;
    state.clock.phase = host.monotonic_us && host.catch_up_after_stall ?
        EncoderClockPhase::Idle : EncoderClockPhase::Unavailable;
    state.prepared = true;
    return true;
}
bool encoder_ready() {
    std::lock_guard<std::mutex> lock(mutex);
    return state.prepared;
}
const EncoderInterface* encoder_interface() { return &interface; }
EncoderStatus encoder_status() {
    std::lock_guard<std::mutex> lock(mutex);
    auto status = state.status;
    status.primer_remaining = status.active ? state.primer : 0;
    return status;
}
EncoderEventSnapshot encoder_events() {
    std::lock_guard<std::mutex> lock(mutex);
    return event_history.snapshot();
}
EncoderHealth encoder_health() {
    std::lock_guard<std::mutex> lock(health_mutex);
    return health;
}
#if LIBREPODS_RTP_TRIAL
bool encoder_rtp_can_adjust(uint32_t generation) {
    std::lock_guard<std::mutex> lock(mutex);
    return state.status.active && !state.status.failed && state.status.generation == generation &&
        state.host.catch_up_after_stall && state.queued < 12 && !state.primer && !clock_pending();
}

void encoder_rtp_trial_dump(int fd) {
    RtpTrial snapshot;
    {
        std::lock_guard<std::mutex> lock(mutex);
        snapshot = trial;
    }
    dprintf(fd, "  RTP trial: enabled=%d fired=%" PRIu64 " gap_us=%" PRIu64
        " end_us=%" PRIu64 " candidate=%u requested=%u au=%u timestamp=%u control=%d arm_enabled=%d"
        " arm_policy=%u nominal_gap_us=%" PRIu64
        " natural_candidates=%" PRIu64 " natural_suppressed=%" PRIu64 " natural_rejection=%s\n",
        snapshot.enabled, snapshot.fired, snapshot.gap_us, snapshot.end_us, snapshot.candidate,
        snapshot.requested, snapshot.au, snapshot.timestamp, snapshot.available,
        snapshot.arm_policy != 0, snapshot.arm_policy, kRtpArmedGapUs,
        snapshot.natural_candidates, snapshot.natural_suppressed,
        rtp_natural_gap_rejection_name(snapshot.natural_rejection));
}
#endif
uint64_t encoder_clock_begin(const uint8_t* peer, size_t size, uint64_t generation,
                             uint32_t interval, uint32_t drift_ms) {
    return encoder_clock_begin_checked(peer,size,generation,interval,drift_ms,nullptr);
}
uint64_t encoder_clock_begin_checked(const uint8_t* peer,size_t size,uint64_t generation,
                                     uint32_t interval,uint32_t drift_ms,EncoderClockAdmission* admission,
                                     bool pace_drain) {
    std::lock_guard<std::mutex> lock(mutex);
    const auto now_us = real_us();
    refresh_clock(now_us);
    EncoderClockAdmission result;
    result.queued=state.queued;
    const auto last_media=state.status.continuity.last_media_us;
    result.media_age_us=now_us>=last_media ? now_us-last_media : UINT64_MAX;
    result.due_lag_us=now_us>state.due_us ? now_us-state.due_us : 0;
    if(!state.prepared || !state.host.monotonic_us || !state.host.catch_up_after_stall)
        result.reason=EncoderClockRejection::Unavailable;
    else if(!state.status.active || state.status.failed) result.reason=EncoderClockRejection::Inactive;
    else if(state.primer) result.reason=EncoderClockRejection::Priming;
    else if(clock_pending() || state.staged.size) result.reason=EncoderClockRejection::Pending;
    else if(!peer || size != sizeof(state.status.peer) || !generation || generation != state.status.generation ||
        std::memcmp(peer, state.status.peer, size) != 0 ||
        !std::any_of(peer, peer + size, [](uint8_t value) { return value != 0; }) ||
        std::all_of(peer, peer + size, [](uint8_t value) { return value == 0xff; })) result.reason=EncoderClockRejection::Owner;
    else if((interval!=9 && interval!=11) || drift_ms<1 || drift_ms>500 ||
            (pace_drain && (interval!=11 || !state.host.wait_until_us))) result.reason=EncoderClockRejection::Parameters;
    else if(!last_media || now_us<last_media || now_us-last_media>2*kPeriodUs)
        result.reason=EncoderClockRejection::MediaAge;
    // Both partial and empty reads can be paid by the next media callback.
    // Retry only on accepted media, within the original request's deadline.
    else if(state.filled || state.pcm_recovery_due_us || state.late_read_due_us || state.pcm_catch_up_deferred_us ||
            (state.host.try_read_pcm && state.pcm_stall_due_us)) result.reason=EncoderClockRejection::DueDebt;
    else if(!state.due_us) result.reason=EncoderClockRejection::NoDeadline;
    else if((state.due_us < state.pcm_next_read_us && state.due_us <= now_us) ||
            (now_us>state.due_us && now_us-state.due_us>2000)) result.reason=EncoderClockRejection::DueDebt;
    else if(state.queued>=12) result.reason=EncoderClockRejection::QueueFull;
    else if(now_us>UINT64_MAX-kClockSafeguardUs || state.clock_serial==UINT64_MAX) result.reason=EncoderClockRejection::Range;
    if(admission) *admission=result;
    if(result.reason!=EncoderClockRejection::None) return 0;
    // The media cadence changes; the native ordinary-read phase remains owned.
    state.clock = {};
    state.pace_drain = pace_drain;
    state.clock.phase = EncoderClockPhase::Armed;
    state.clock.serial = ++state.clock_serial;
    state.clock.encoder_generation = generation;
    std::memcpy(state.clock.peer, peer, size);
    state.clock.requested_interval_tenths = interval;
    state.clock.target_drift_ms = drift_ms;
    state.clock.deadline_us = now_us + kClockSafeguardUs;
    return state.clock.serial;
}
bool encoder_clock_cancel(uint64_t serial) {
    std::lock_guard<std::mutex> lock(mutex);
    if (!serial || serial != state.clock.serial) return false;
    stop_clock(EncoderClockPhase::Cancelled, real_us(), EncoderClockStopReason::Requested);
    return true;
}
EncoderClockStatus encoder_clock_status(bool refresh, EncoderShortageRead* shortage) {
    std::lock_guard<std::mutex> lock(mutex);
    if (refresh) refresh_clock(real_us());
    if (shortage) {
        const auto& sender = state.status;
        const bool matches = sender.active && !sender.failed && sender.generation &&
            sender.generation == shortage->generation &&
            std::memcmp(sender.peer, shortage->peer, sizeof(sender.peer)) == 0;
        shortage->expired_aus = matches ? static_cast<int64_t>(sender.pcm_shortage_expired_aus) : -1;
    }
    return state.clock;
}
void encoder_fail_route() {
    void (*failed)(uint64_t) = nullptr;
    uint64_t generation = 0;
    {
        std::lock_guard<std::mutex> lock(mutex);
        if (!state.prepared) return;
        retire_locked(true);
        ++state.status.generation;
        capture_peer_locked();
        publish_health_locked();
        failed = state.host.failed;
        generation = state.status.generation;
    }
    if (failed) failed(generation);
}
}
#if LIBREPODS_HEARING_BENCH
extern "C" JNIEXPORT jlong JNICALL
Java_me_kavishdevar_librepods_utils_NativeBridge_hearingBench(JNIEnv* env,jobject,jlong owner,jbyteArray peer,jint trial) {
    uint8_t address[6]{};
    if (trial) {
        if(!peer || env->GetArrayLength(peer)!=6) return -1;
        env->GetByteArrayRegion(peer,0,6,reinterpret_cast<jbyte*>(address));
        if(env->ExceptionCheck()) return -1;
    }
    return eld::HearingTrial::request(owner,address,trial);
}
#endif
