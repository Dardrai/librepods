// SPDX-License-Identifier: MIT
// Standalone synthetic signal meter. Numeric aggregates only.
#include "seal_observer.h"
#include "aacdecoder_lib.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <new>

namespace {
constexpr int rate = 48000, block = 480, tile = 240, maxBlocks = 600, period = 80;
constexpr double tau = 6.2831853071795864769, scale = 1. / 2147483648.;
constexpr int pulseCount = 3, lag = 1;  // 240 frames of delay in the matched codec pair.
static_assert(sizeof(INT_PCM) == 4 && tile * 2 == block, "Use the Q31 FDK build");

struct Stats {
    double sum = 0, energy = 0, sinSum = 0, cosSum = 0, peak = 0;
    void sample(double x, double s, double c) {
        sum += x;
        energy += x * x;
        sinSum += x * s;
        cosSum += x * c;
        peak = std::max(peak, std::abs(x));
    }
    void add(const Stats& a) {
        sum += a.sum;
        energy += a.energy;
        sinSum += a.sinSum;
        cosSum += a.cosSum;
        peak = std::max(peak, a.peak);
    }
};
struct Basis {
    double s = 0, c = 0, ss = 0, cc = 0, sc = 0;
    void add(const Basis& b) {
        s += b.s;
        c += b.c;
        ss += b.ss;
        cc += b.cc;
        sc += b.sc;
    }
    // Fit sine, cosine and DC with no integer-cycle or phase assumption.
    double peak(const Stats& a, int frames) const {
        const double xx = ss - s * s / frames, yy = cc - c * c / frames, xy = sc - s * c / frames;
        const double x = a.sinSum - a.sum * s / frames, y = a.cosSum - a.sum * c / frames;
        return std::hypot(x * yy - y * xy, y * xx - x * xy) / (xx * yy - xy * xy);
    }
};
struct Tile {
    Basis basis;
    Stats stage[2][2];
};
struct Window {
    bool complete = false;
    double peak = 0, oppositePeak = 0, rms = 0, oppositeRms = 0;
};
double db(double n) { return n > 0 ? 20 * std::log10(n) : NAN; }
struct Writer {
    char* out;
    size_t left;
    template <class... T>
    void write(const char* fmt, T... args) {
        if (!left) return;
        const int n = std::snprintf(out, left, fmt, args...);
        if (n < 0 || static_cast<size_t>(n) >= left) {
            left = 0;
            return;
        }
        left -= n;
        out += n;
    }
    void num(double v) {
        if (!std::isfinite(v)) return literal("null");
        // Keep JSON's decimal point even when the host uses decimal commas.
        const auto micro = std::llround(std::abs(v) * 1000000.);
        write("%s%lld.%06lld", v < 0 && micro ? "-" : "", micro / 1000000, micro % 1000000);
    }
    void literal(const char* s) { write("%s", s); }
};
}  // namespace

struct HearingObserver {
    HANDLE_AACDECODER dec = nullptr;
    int hz = 0, channel = 0, hint = 4800, count = 0;
    bool invalid = false, finished = false;
    double target = 0;
    double oscillator[tile][2]{};
    Tile bins[maxBlocks * 2]{};
    double peaks[2][2]{};
    int rails[2][2]{};
    void accumulate(const int32_t* src, const INT_PCM* decoded) {
        Tile& b = bins[count];
        const double start = ((count * tile) % rate) * double(hz) * tau / rate;
        const double s0 = std::sin(start), c0 = std::cos(start);
        for (int i = 0; i < tile; i++) {
            const double s = s0 * oscillator[i][1] + c0 * oscillator[i][0];
            const double c = c0 * oscillator[i][1] - s0 * oscillator[i][0];
            b.basis.s += s;
            b.basis.c += c;
            b.basis.ss += s * s;
            b.basis.cc += c * c;
            b.basis.sc += s * c;
            for (int ch = 0; ch < 2; ch++) {
                const int32_t in = src[2 * i + ch], out = decoded[2 * i + ch];
                b.stage[0][ch].sample(in * scale, s, c);
                b.stage[1][ch].sample(out * scale, s, c);
                rails[0][ch] += (in == INT32_MIN || in == INT32_MAX);
                rails[1][ch] += (out == INT32_MIN || out == INT32_MAX);
            }
        }
        for (int k = 0; k < 2; k++)
            for (int ch = 0; ch < 2; ch++) peaks[k][ch] = std::max(peaks[k][ch], b.stage[k][ch].peak);
        ++count;
    }
    int onset() const {
        // Match the envelope on input only. Output may be missing altogether.
        // Penalize adjacent energy and normalize the template for clipped edges.
        const int center = int(std::lround(double(hint) / tile));
        double best = -INFINITY;
        int choice = center;
        for (int b = center - 20; b <= center + 20; b++) {
            double dot = 0, norm = 0;
            for (int p = 0; p < pulseCount; p++)
                for (int j = -12; j < 59; j++) {
                    const int t = b + p * period + j;
                    if (t < 0 || t >= count) continue;
                    const double u = j + .5;
                    const double ramp = std::clamp(std::min(u, 47. - u) / 7., 0., 1.);
                    const double weight = ramp * ramp - .5;
                    const auto& x = bins[t].stage[0];
                    dot += weight * (x[0].energy + x[1].energy);
                    norm += weight * weight;
                }
            const double score = norm > 0 ? dot / std::sqrt(norm) : 0;
            if (score > best || (score == best && std::abs(b - center) < std::abs(choice - center))) {
                best = score;
                choice = b;
            }
        }
        return best > 0 ? choice : center;
    }
    Window window(int stage, int start) const {
        const int begin = start + (stage ? lag : 0);
        constexpr int tiles = 20;
        if (begin < 0 || begin + tiles > count) return {};
        Basis basis;
        Stats a, b;
        for (int j = begin; j < begin + tiles; j++) {
            basis.add(bins[j].basis);
            a.add(bins[j].stage[stage][channel]);
            b.add(bins[j].stage[stage][1 - channel]);
        }
        constexpr int n = tile * tiles;
        return {true, basis.peak(a, n), basis.peak(b, n), std::sqrt(a.energy / n), std::sqrt(b.energy / n)};
    }
    void report(Writer& out) const {
        const int base = onset();
        out.write("{\"hz\":%d,\"channel\":%d,\"blocks\":%d,\"source_peak_dbfs\":", hz, channel, count / 2);
        out.num(target);
        out.write(",\"hint_frame\":%d,\"onset_frame\":%d,\"tile_frames\":%d,\"decode_lag_frames\":%d",
                  hint, base * tile, tile, lag * tile);
        for (int k = 0; k < 2; k++) {
            out.write(",\"%s\":{\"peak_dbfs_lr\":[", k ? "decoded" : "input");
            out.num(db(peaks[k][0]));
            out.literal(",");
            out.num(db(peaks[k][1]));
            out.write("],\"rail_samples_lr\":[%d,%d],\"pulses\":[", rails[k][0], rails[k][1]);
            int incomplete = 0, zeros = 0, other = 0, noGap = 0, belowGap = 0;
            for (int i = 0; i < pulseCount; i++) {
                const int t = base + i * period;
                const auto a = window(k, t + 10), gap = window(k, t + 50);
                const auto reference = window(0, t + 10);
                if (i) out.literal(",");
                if (!a.complete) {
                    ++incomplete;
                    out.literal("null");
                    continue;
                }
                zeros += (a.rms == 0);
                other += (a.oppositeRms > 0);
                if (!gap.complete)
                    ++noGap;
                else if (a.peak <= gap.peak)
                    ++belowGap;
                const double gain = db(a.peak) - target;
                out.literal("{\"tone_peak_dbfs\":");
                out.num(db(a.peak));
                out.literal(",\"vs_source_db\":");
                out.num(gain);
                if (k) {
                    out.literal(",\"vs_input_db\":");
                    out.num(db(a.peak) - db(reference.peak));
                }
                out.literal(",\"opposite_peak_dbfs\":");
                out.num(db(a.oppositePeak));
                out.literal(",\"opposite_rms_dbfs\":");
                out.num(db(a.oppositeRms));
                out.literal(",\"opposite_rms_db_re_active\":");
                out.num(db(a.oppositeRms) - db(a.rms));
                out.literal(",\"gap_tone_peak_dbfs\":");
                out.num(db(gap.peak));
                out.literal(",\"gap_rms_dbfs\":");
                out.num(db(gap.rms));
                out.literal("}");
            }
            out.write(
                "],\"incomplete_centers\":%d,\"zero_centers\":%d,\"opposite_nonzero_centers\":%d,"
                "\"incomplete_gaps\":%d,\"at_or_below_gap_tone\":%d}",
                incomplete, zeros, other, noGap, belowGap);
        }
        out.literal("}");
    }
};

extern "C" HearingObserver* ho_create(int hz, int channel, double target) {
    if (hz < 250 || hz > 8000 || channel < 0 || channel > 1 || !std::isfinite(target) || target > 0 ||
        target < -160)
        return nullptr;
    auto* a = new (std::nothrow) HearingObserver;
    if (!a) return nullptr;
    a->hz = hz;
    a->channel = channel;
    a->target = target;
    a->dec = aacDecoder_Open(TT_MP4_RAW, 1);
    UCHAR config[4] = {0xf8, 0xe6, 0x50, 0};
    UCHAR* asc = config;
    const UINT length = sizeof(config);
    if (!a->dec || aacDecoder_ConfigRaw(a->dec, &asc, &length) != AAC_DEC_OK) {
        ho_destroy(a);
        return nullptr;
    }
    for (int i = 0; i < tile; i++) {
        const double angle = tau * hz * i / rate;
        a->oscillator[i][0] = std::sin(angle);
        a->oscillator[i][1] = std::cos(angle);
    }
    return a;
}
extern "C" bool ho_set_onset(HearingObserver* a, int first) {
    if (!a || a->count || a->invalid || a->finished || first < -4800 || first >= maxBlocks * block)
        return false;
    a->hint = first;
    return true;
}
extern "C" bool ho_push(HearingObserver* a, const int32_t* pcm, const uint8_t* au, size_t bytes) {
    if (!a || a->invalid || a->finished) return false;
    a->invalid = true;
    if (!pcm || !au || bytes < 1 || bytes > 321 || a->count > maxBlocks * 2 - 2) return false;
    UCHAR data[321];
    std::memcpy(data, au, bytes);
    UCHAR* ptr = data;
    UINT len = UINT(bytes), remaining = len;
    if (aacDecoder_Fill(a->dec, &ptr, &len, &remaining) != AAC_DEC_OK || remaining != 0) return false;
    INT_PCM decoded[2 * block];
    if (aacDecoder_DecodeFrame(a->dec, decoded, 2 * block, 0) != AAC_DEC_OK) return false;
    auto* info = aacDecoder_GetStreamInfo(a->dec);
    if (!info || info->numChannels != 2 || info->frameSize != block || info->sampleRate != rate) return false;
    a->accumulate(pcm, decoded);
    a->accumulate(pcm + 2 * tile, decoded + 2 * tile);
    a->invalid = false;
    return true;
}
extern "C" bool ho_finish(HearingObserver* a, char* output, size_t capacity) {
    if (!output || !capacity) return false;
    output[0] = '\0';
    if (!a || a->invalid || !a->count) return false;
    a->finished = true;
    Writer writer{output, capacity};
    a->report(writer);
    if (!writer.left) {
        output[0] = '\0';
        return false;
    }
    return true;
}
extern "C" void ho_destroy(HearingObserver* a) {
    if (a && a->dec) aacDecoder_Close(a->dec);
    delete a;
}
