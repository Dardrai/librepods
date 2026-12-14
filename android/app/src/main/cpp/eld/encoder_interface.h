// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include "fdk_encoder.h"
#include "encoder_events.h"
#include <array>
#include <cstddef>
#include <cstdint>

namespace eld {
struct PacketHeader {
    uint16_t event;
    uint16_t len;
    uint16_t offset;
    uint16_t layer_specific;
};
static_assert(sizeof(PacketHeader) == 8);
using ReadPcm = uint32_t (*)(uint8_t*, uint32_t);
using EnqueuePacket = bool (*)(PacketHeader*, size_t frames, uint32_t pcm_bytes);

struct EncoderInterface {
    void (*init)(const void* peer, void* codec, ReadPcm read, EnqueuePacket enqueue);
    void (*cleanup)();
    void (*reset)();
    void (*flush)();
    uint64_t (*interval_ms)();
    int (*effective_frame_size)();
    void (*send_frames)(uint64_t now_us);
    void (*queue_length)(size_t);
};
static_assert(sizeof(EncoderInterface) == sizeof(void*) * 8);
static_assert(offsetof(EncoderInterface, interval_ms) == sizeof(void*) * 4);

struct EncoderHost {
    EldFdkApi fdk;
    void* (*allocate)(size_t);
    void (*release)(void*);
    void (*failed)(uint64_t generation);
    bool (*peer)(uint8_t* out, size_t size);
    // A host adapter copies its validated native codec storage and decodes its own peer ABI.
    // Called under the encoder lock. Failure never falls back to a different platform reader;
    // null retains the Note8 backend.
    bool (*codec_info)(const void* codec, uint8_t* out, size_t size) = nullptr;
    bool (*peer_params)(const void* peer, uint16_t* mtu) = nullptr;
    // Private, measured source-scheduler experiment; legacy hosts retain one AU per callback.
    bool catch_up_after_stall = false;
    // Trusted CLOCK_BOOTTIME microseconds, sampled after native enqueue completion.
    // Null leaves finite clock adjustment unavailable on legacy hosts.
    uint64_t (*monotonic_us)() = nullptr;
    // Optional opportunity after a real accepted non-primer AU callback. Called
    // outside the encoder mutex; never on underflow, flush, failure or queue12.
    void (*clock_opportunity)() = nullptr;
    // Actual software-HAL feeding format; independently matched to the encoder ABI.
    uint32_t pcm_sample_bytes = 2;
    bool compact_silence_primer = false;
    void (*wait_until_us)(uint64_t deadline_us) = nullptr;
    bool (*pair_frames)(uint64_t generation) = nullptr;
    // Optional PCM reader for additional catch-up/recovery attempts. Called under
    // the encoder mutex: do not re-enter encoder APIs, call source, wait (including
    // for locks), or fall back to a blocking reader. source identifies the init
    // callback ABI, not a session. Verified native route/lifetime guards must ensure
    // this reads the same active feed source would read, never a cached or replaced
    // session's FMQ. Return only available, ordered, stereo-frame-aligned bytes, at
    // most bytes; zero means unavailable. Partial reads are retained.
    // The Pixel adapter binds this only on a verified native FMQ ABI.
    uint32_t (*try_read_pcm)(ReadPcm source, uint8_t* out, uint32_t bytes) = nullptr;
};
inline constexpr size_t kEncoderCodecStorage = 45;
inline constexpr size_t kPcmReadDurationBuckets = 7;
struct FeedingContinuity {
    uint64_t last_media_us; // CLOCK_BOOTTIME after an accepted, non-primer AU.
    uint64_t max_gap_us;
    uint64_t max_gap_end_us;
    uint64_t last_underflow_us;
    uint64_t last_underflow_read_us;
    uint64_t last_underflow_due_lag_us;
    uint64_t last_underflow_next_due_us;
    uint64_t underflow_run; // Consecutive incomplete PCM reads, including zero reads.
    uint64_t max_underflow_run;
};
struct EncoderStatus {
    uint64_t generation;
    uint64_t packets;
    uint64_t underflows;
    uint64_t host_discards;
    uint32_t bitrate;
    bool active;
    bool failed;
    uint8_t peer[6];
    // Per-init counters survive feeding reset and cleanup. No audio samples are retained.
    uint64_t send_calls;
    uint64_t max_gap_us;
    uint64_t max_due_lag_us;
    uint64_t clock_rebases;
    uint64_t rebased_periods;
    uint64_t queue_deferrals;
    uint64_t pcm_read_calls;
    uint64_t pcm_read_bytes;
    uint64_t catch_up_aus; // Additional accepted AUs beyond the first in a callback.
    uint32_t burst_max; // Complete AUs transferred to the host in one callback, including discards.
    // Optional host-clock timing. Callback work starts after acquiring our mutex;
    // it excludes the out-of-lock recovery/opportunity callback and host timer wait.
    uint64_t pcm_read_max_us;
    uint64_t pcm_read_slow_calls; // Full or partial PCM reads taking at least 1 ms.
    uint64_t encode_max_us;
    uint64_t enqueue_max_us;
    uint64_t callback_max_us;
    // Per-init aggregates, retained across feeding reset/flush and cleanup.
    // Disjoint read durations: <100, <500, <1000, <5000, <10000, <20000, >=20000 us.
    // Only valid host-clock samples count; these do not measure upstream queue age.
    std::array<uint64_t, kPcmReadDurationBuckets> pcm_read_duration_counts;
    uint64_t primer_aus; // Accepted silence AUs; rejected/empty outputs do not count.
    uint64_t feeding_resets; // Successful reset/flush calls, excluding initial init.
    uint64_t pcm_zero_reads;
    uint64_t pcm_short_reads; // Nonzero, valid reads smaller than the requested remainder.
    // Incomplete optional nonblocking reads while catching up media deadlines.
    // These are admission deferrals, not another scheduled PCM underflow.
    uint64_t pcm_recovery_deferrals;
    // Extra reads deferred because this callback already spent 10 ms or its
    // elapsed-time clock was invalid. The first ordinary read is not time-bounded.
    uint64_t pcm_budget_deferrals;
    // Generic catch-up stopped finding available PCM/work budget for 60 ms.
    // Retiring that deadline preserves partial PCM and the ordinary-read phase.
    uint64_t pcm_catch_up_expirations;
    // Separate from generic catch-up. Count missed source deadlines retired
    // without repayment, not samples discarded or known to be in the FMQ.
    uint64_t pcm_shortage_expirations;
    uint64_t pcm_shortage_expired_aus;
    // Since the latest feeding start; these clear on init or successful reset/flush.
    uint64_t feeding_read_calls;
    uint64_t feeding_read_bytes;
    FeedingContinuity continuity;
    uint32_t primer_remaining; // Current accepted-AU remainder, zero while inactive.
};

struct EncoderHealth {
    uint64_t generation = 0;
    bool active = false;
    bool failed = false;
    uint8_t peer[6]{};
    bool resetting = false; // Inactive during feeding reset/flush, never during teardown.
};

enum class EncoderClockPhase : uint32_t {
    Unavailable, Idle, Armed, Active, Completed, Cancelled, Expired
};
enum class EncoderClockStopReason : uint32_t {
    None, InvalidTime, Deadline, MediaGap, QueueFull, DueDebt, Retired,
    FeedingReset, Underflow, EmptyOutput, HostDiscard, Requested
};
struct EncoderClockStatus {
    uint32_t version = 1;
    EncoderClockPhase phase = EncoderClockPhase::Unavailable;
    uint64_t serial = 0;
    uint64_t encoder_generation = 0;
    uint8_t peer[6]{};
    uint32_t requested_interval_tenths = 10;
    uint32_t effective_interval_tenths = 10;
    uint32_t target_drift_ms = 0;
    uint64_t actual_frames = 0;
    uint64_t nominal_frames = 0;
    // Positive means submitted media leads nominal time. Completion is AU-quantized.
    int64_t signed_progress_frames = 0;
    uint64_t started_us = 0;
    uint64_t deadline_us = 0;
    // Diagnostic only; no timing/admission change and no audio or peer data.
    EncoderClockStopReason stop_reason = EncoderClockStopReason::None;
    uint64_t stop_media_age_us = 0;
    size_t stop_host_queue_length = 0;
};
enum class EncoderClockRejection : uint32_t {
    None, Unavailable, Inactive, Priming, Pending, Owner, Parameters,
    MediaAge, NoDeadline, DueDebt, QueueFull, Range
};
struct EncoderClockAdmission {
    EncoderClockRejection reason = EncoderClockRejection::None;
    size_t queued = 0;
    uint64_t media_age_us = 0, due_lag_us = 0;
};

bool encoder_prepare(const EncoderHost& host);
bool encoder_ready();
const EncoderInterface* encoder_interface();
EncoderStatus encoder_status();
// Bounded, coherent history of recent anomalous callbacks. Copies under the
// encoder mutex; callers must format/output the returned snapshot after release.
EncoderEventSnapshot encoder_events();
// Coherent lifecycle snapshot, using only a separate short-copy mutex. Event
// observers never wait behind PCM reads, encoding, enqueue or codec teardown.
// Transitions publish inactive before touching the codec; commands must still
// validate current ownership through the checked encoder APIs.
EncoderHealth encoder_health();
#if LIBREPODS_RTP_TRIAL
void encoder_rtp_trial_dump(int fd);
#endif
// Version1: only9/11 with a1..500ms budget. Normal10 is restored by cancellation.
// The actual peer/generation, completed priming and settled source deadline must match.
uint64_t encoder_clock_begin(const uint8_t* peer, size_t size, uint64_t encoder_generation,
                             uint32_t interval_tenths, uint32_t drift_ms);
uint64_t encoder_clock_begin_checked(const uint8_t* peer, size_t size, uint64_t encoder_generation,
                                     uint32_t interval_tenths, uint32_t drift_ms,
                                     EncoderClockAdmission* admission, bool pace_drain = false);
bool encoder_clock_cancel(uint64_t serial);
// Optional read under the same lock as the clock. The active encoder can
// differ from the owner of the last (already completed) clock adjustment.
struct EncoderShortageRead {
    uint64_t generation;
    const uint8_t (&peer)[6];
    int64_t expired_aus = -1;
};
EncoderClockStatus encoder_clock_status(bool refresh = true, EncoderShortageRead* shortage = nullptr);
// A validated selected-ELD HAL setup can fail before encoder.init is reached.
// Record that failure against the actual native source peer for ordinary-codec recovery.
void encoder_fail_route();
}
