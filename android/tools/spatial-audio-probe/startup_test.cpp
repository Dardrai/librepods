// Exercise the real stream loop against a delayed, partial-write AAudio endpoint.
#define _Nonnull
#define _Nullable
#define _Null_unspecified
#define __INTRODUCED_IN(api)
#include <aaudio/AAudio.h>
#include <algorithm>
#include <cassert>

static int64_t simulatedNow = 1000000000;
static int simulatedClock(clockid_t, timespec* value) {
    value->tv_sec = simulatedNow / 1000000000;
    value->tv_nsec = simulatedNow % 1000000000;
    return 0;
}
static int simulatedSleep(const timespec* duration, timespec*) {
    simulatedNow += int64_t(duration->tv_sec) * 1000000000 + duration->tv_nsec;
    return 0;
}
#define clock_gettime simulatedClock
#define nanosleep simulatedSleep
#define main unusedProbeMain
#include "probe.cpp"
#undef main
#undef nanosleep
#undef clock_gettime

struct AAudioStreamStruct {
    int64_t written = 0;
    int64_t start = 0;
    int64_t prefilled = 0;
    bool stopped = false;
    bool stalled = false;
    bool tones = false;
    bool stereo = false;
    bool baseline = false;
    int64_t routeLostAt = 0;
};

#define GETTER(name, type, value) extern "C" type name(AAudioStream*) { return value; }
GETTER(AAudioStream_getSampleRate, int32_t, kRate)
GETTER(AAudioStream_getFormat, aaudio_format_t, AAUDIO_FORMAT_PCM_FLOAT)
GETTER(AAudioStream_getSharingMode, aaudio_sharing_mode_t, AAUDIO_SHARING_MODE_SHARED)
GETTER(AAudioStream_getDirection, aaudio_direction_t, AAUDIO_DIRECTION_OUTPUT)
GETTER(AAudioStream_getUsage, aaudio_usage_t, AAUDIO_USAGE_MEDIA)
GETTER(AAudioStream_isContentSpatialized, bool, false)
GETTER(AAudioStream_getPerformanceMode, aaudio_performance_mode_t, AAUDIO_PERFORMANCE_MODE_NONE)
GETTER(AAudioStream_getFramesPerBurst, int32_t, 3615)
GETTER(AAudioStream_getBufferSizeInFrames, int32_t, 4000)
GETTER(AAudioStream_getBufferCapacityInFrames, int32_t, 7230)
GETTER(AAudioStream_getXRunCount, int32_t, 0)
#undef GETTER
extern "C" int32_t AAudioStream_getDeviceId(AAudioStream* stream) {
    return stream->routeLostAt && simulatedNow >= stream->routeLostAt ? 42 : 4791;
}
extern "C" int32_t AAudioStream_getChannelCount(AAudioStream* stream) { return stream->stereo ? 2 : kChannels; }
extern "C" aaudio_channel_mask_t AAudioStream_getChannelMask(AAudioStream* stream) {
    return stream->stereo ? AAUDIO_CHANNEL_STEREO : AAUDIO_CHANNEL_5POINT1;
}
extern "C" aaudio_content_type_t AAudioStream_getContentType(AAudioStream* stream) {
    return stream->stereo ? AAUDIO_CONTENT_TYPE_MUSIC : AAUDIO_CONTENT_TYPE_MOVIE;
}
extern "C" aaudio_spatialization_behavior_t AAudioStream_getSpatializationBehavior(AAudioStream* stream) {
    return stream->baseline ? AAUDIO_SPATIALIZATION_BEHAVIOR_NEVER : AAUDIO_SPATIALIZATION_BEHAVIOR_AUTO;
}
extern "C" const char* AAudio_convertResultToText(aaudio_result_t) { return "simulated"; }
extern "C" int64_t AAudioStream_getFramesWritten(AAudioStream* stream) { return stream->written; }
extern "C" int64_t AAudioStream_getFramesRead(AAudioStream*) { return 0; }
extern "C" aaudio_result_t AAudioStream_getTimestamp(AAudioStream*, clockid_t, int64_t*, int64_t*) {
    return AAUDIO_ERROR_INVALID_STATE;
}
extern "C" aaudio_stream_state_t AAudioStream_getState(AAudioStream* stream) {
    if (!stream->start) return AAUDIO_STREAM_STATE_OPEN;
    return !stream->stalled && simulatedNow >= stream->start + 900000000 ?
        AAUDIO_STREAM_STATE_STARTED : AAUDIO_STREAM_STATE_STARTING;
}
extern "C" aaudio_result_t AAudioStream_requestStart(AAudioStream* stream) {
    stream->start = simulatedNow;
    stream->prefilled = stream->written;
    return AAUDIO_OK;
}
extern "C" aaudio_result_t AAudioStream_waitForStateChange(AAudioStream* stream,
        aaudio_stream_state_t, aaudio_stream_state_t* next, int64_t timeout) {
    assert(timeout > 0 && timeout <= 50000000);
    simulatedNow += timeout;
    *next = AAudioStream_getState(stream);
    return *next == AAUDIO_STREAM_STATE_STARTED ? AAUDIO_OK : AAUDIO_ERROR_TIMEOUT;
}
extern "C" aaudio_result_t AAudioStream_write(AAudioStream* stream, const void* input, int32_t frames, int64_t timeout) {
    assert(timeout >= 0 && timeout <= 50000000);
    assert(!stream->routeLostAt || simulatedNow < stream->routeLostAt);
    int32_t accepted = std::min(frames, 137);
    if (!stream->start) {
        assert(timeout == 0);
        accepted = static_cast<int32_t>(std::min<int64_t>(accepted, 4000 - stream->written));
    } else {
        assert(AAudioStream_getState(stream) == AAUDIO_STREAM_STATE_STARTED);
        simulatedNow += int64_t(accepted) * 1000000000 / kRate;
    }
    const float* samples = static_cast<const float*>(input);
    const int32_t channels = AAudioStream_getChannelCount(stream);
    for (int32_t i = 0; i < accepted; ++i) {
        float expected[kChannels]{};
        if (stream->tones) fillFrames(expected, stream->written + i, 1, true);
        for (int channel = 0; channel < channels; ++channel) {
            assert(samples[size_t(i) * channels + channel] == expected[channel]);
            if (!stream->start) assert(expected[channel] == 0);
        }
    }
    stream->written += accepted;
    return accepted;
}
extern "C" aaudio_result_t AAudioStream_requestStop(AAudioStream* stream) {
    stream->stopped = true;
    return AAUDIO_OK;
}

int main() {
    Options options;
    options.deviceId = 4791;
    for (bool tones : {false, true}) {
        AAudioStream stream;
        stream.tones = tones;
        options.tones = tones;
        const int64_t before = simulatedNow;
        assert(runStream(&stream, options) == 0);
        assert(stream.prefilled == 4000 && stream.written == int64_t(kRate) * kDefaultSeconds && stream.stopped);
        assert(simulatedNow - before >= kDefaultSeconds * 1000000000LL + 900000000);
        assert(simulatedNow - before < kDefaultSeconds * 1000000000LL + 905000000);
    }
    AAudioStream stalled;
    stalled.stalled = true;
    const int64_t before = simulatedNow;
    assert(runStream(&stalled, options) == 1);
    assert(stalled.written == 4000 && stalled.stopped);
    assert(simulatedNow - before == 3000000000LL);

    options.tones = false;
    options.stereo = true;
    options.durationSeconds = 25;
    for (bool baseline : {false, true}) {
        AAudioStream stereo;
        stereo.stereo = true;
        stereo.baseline = baseline;
        options.baseline = baseline;
        const int64_t stereoBefore = simulatedNow;
        assert(runStream(&stereo, options) == 0);
        assert(stereo.prefilled == 4000 && stereo.written == int64_t(kRate) * 25 && stereo.stopped);
        assert(simulatedNow - stereoBefore >= 25900000000LL && simulatedNow - stereoBefore < 25905000000LL);
    }

    AAudioStream wrongFormat;
    wrongFormat.baseline = options.baseline;
    assert(runStream(&wrongFormat, options) == 1 && wrongFormat.written == 0 && wrongFormat.start == 0);

    AAudioStream lostRoute;
    lostRoute.stereo = true;
    lostRoute.baseline = options.baseline;
    lostRoute.routeLostAt = simulatedNow + 2000000000LL;
    assert(runStream(&lostRoute, options) == 1 && lostRoute.stopped);
    assert(lostRoute.written > lostRoute.prefilled && lostRoute.written < int64_t(kRate) * 25);
    std::puts("Real stream loop: exact stereo AUTO/NEVER and 5.1 patterns, deadlines, short writes and route loss: passed");
}
