// SPDX-License-Identifier: MIT
// Synthetic numeric test. No Android media, microphone, Bluetooth or file APIs.
#include "owned_fdk_encoder.h"
#include "aacdecoder_lib.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

namespace {
#define CHECK(condition) do { if (!(condition)) { \
    std::fprintf(stderr, "check failed at line %d: %s\n", __LINE__, #condition); \
    std::exit(1); \
} } while (false)

constexpr int Rate = 48000, Block = 480, Pre = 4800, Ramp = 1681, Pulse = 9600, Period = 19200;
constexpr int Budget = Pre + 2 * Period + Pulse + Ramp + Rate;
constexpr int Total = (Budget + Block - 1) / Block * Block;
constexpr double Scale = 2147483648., Pi = 3.14159265358979323846;
constexpr std::array<int, 8> Frequencies{250, 500, 1000, 2000, 3000, 4000, 6000, 8000};
using Buffer = std::vector<EldOwnedPcm>;
enum class Mix { Isolated, OppositeTone, SameFrequency, OppositeNoise, QuietNoise, LoudNoise };
static_assert(sizeof(INT_PCM) == 4 && sizeof(EldOwnedPcm) == 4 && Budget == 102481);

// Same timing as IPhoneStimulusReference at 48 kHz, before EQ or route gain.
// The 35 ms duration rounds up to 1,681 frames in the reference. Oscillator
// phase advances through the pauses. Each train starts a fresh codec pair.
void measure(const EldFdkApi& api, int hz, int ear, double peak, Mix mix = Mix::Isolated) {
    Buffer input(Total * 2), output(Total * 2);
    int s16Nonzero = 0;
    const double amplitude = std::pow(10., peak * 0.05);
    const bool noisyPartner = mix == Mix::OppositeNoise || mix == Mix::LoudNoise;
    const double partnerPeak = mix == Mix::LoudNoise ? .9 : .25;
    uint32_t seed = 991213;
    auto noise = [&] {
        seed = seed * 1664525u + 1013904223u;
        return double(int32_t(seed)) / Scale;
    };
    for (int i = Pre; i < Pre + 2 * Period + Pulse + Ramp; ++i) {
        const int position = (i - Pre) % Period + 1;
        const int height = std::min({position, Ramp, Pulse + Ramp - position});
        if (height <= 0) continue;
        const double phase = (double(hz) / Rate) * (i + 1) * 2. * Pi;
        const double wave = mix == Mix::QuietNoise ? noise() : std::sin(phase);
        const float value = float(amplitude * wave * (double(height) / Ramp));
        input[2 * i + ear] = EldOwnedPcm(std::llround(Scale * value));
        if (mix != Mix::Isolated) {
            const double partner = noisyPartner ? noise() :
                std::sin(mix == Mix::SameFrequency ? phase : (1370. / Rate) * (i + 1) * 2. * Pi);
            input[2 * i + 1 - ear] = EldOwnedPcm(std::llround(Scale * partnerPeak * partner * height / Ramp));
        }
        s16Nonzero += std::lround(32768. * value) != 0;
    }

    EldFdkEncoder* encoder = nullptr;
    EldFdkConfig cfg{};
    CHECK(eld_fdk_open(&api, 256000, &encoder, &cfg) == ELD_FDK_OK);
    CHECK(cfg.channels == 2 && cfg.frame_samples == Block && cfg.sample_rate == Rate &&
          cfg.max_au_bytes == 321 && cfg.pcm_sample_bytes == 4 && cfg.delay_samples == 240);
    auto decoder = aacDecoder_Open(TT_MP4_RAW, 1);
    UCHAR* asc = cfg.asc;
    const UINT ascBytes = sizeof(cfg.asc);
    CHECK(decoder && aacDecoder_ConfigRaw(decoder, &asc, &ascBytes) == AAC_DEC_OK);
    for (int i = 0; i < Total; i += Block) {
        std::array<uint8_t, 321> au{};
        size_t used = 0;
        CHECK(eld_owned_fdk_encode(encoder, &input[2 * i], Block, au.data(), au.size(), &used) == ELD_FDK_OK);
        CHECK(used && used <= au.size());
        UCHAR* packet = au.data();
        UINT count = UINT(used), remaining = count;
        CHECK(aacDecoder_Fill(decoder, &packet, &count, &remaining) == AAC_DEC_OK && remaining == 0);
        std::array<INT_PCM, Block * 2> decoded{};
        CHECK(aacDecoder_DecodeFrame(decoder, decoded.data(), decoded.size(), 0) == AAC_DEC_OK);
        const auto info = aacDecoder_GetStreamInfo(decoder);
        CHECK(info && info->sampleRate == Rate && info->numChannels == 2 && info->frameSize == Block);
        std::copy(decoded.begin(), decoded.end(), output.begin() + 2 * i);
    }
    aacDecoder_Close(decoder);
    eld_fdk_close(&encoder);

    double reference = 0., decoded = 0., other = 0., error = 0., projection = 0., gap = 0.;
    double partnerReference = 0., partnerError = 0.;
    int liveCenters = 0;
    // Middle 100 ms of each 200 ms pulse and 100 ms of the following pause.
    for (int p = 0; p < 3; ++p) {
        const int start = Pre + p * Period + Rate / 20;
        double power = 0.;
        for (int i = start; i < start + Rate / 10; ++i) {
            const int j = i + cfg.delay_samples;
            const double a = input[2 * i + ear], b = output[2 * j + ear], c = output[2 * j + 1 - ear];
            const double q = output[2 * (j + Pulse) + ear];
            reference += a * a;
            power += b * b;
            other += c * c;
            const double d = input[2 * i + 1 - ear];
            partnerReference += d * d;
            partnerError += (c - d) * (c - d);
            gap += q * q;
            error += (a - b) * (a - b);
            projection += a * b;
        }
        liveCenters += power > 0.;
        decoded += power;
    }
    CHECK(reference > 0.);
    const auto db = [](double ratio) { return 10. * std::log10(ratio); };
    const double gain = db(decoded / reference);
    const double coherent = 20. * std::log10(std::abs(projection / reference));
    const double snr = db(reference / error);
    if (mix != Mix::Isolated) {
        const double partnerSnr = db(partnerReference / partnerError);
        std::printf("%d,%c,%.0f,%d,%.5f,%.5f,%.5f\n", hz, ear ? 'R' : 'L', peak, int(mix),
                    snr, partnerSnr, db(gap / reference));
        // Check the opposite channel's error too. Full-band noise extends
        // beyond the codec's 20 kHz passband and has a lower baseline.
        if (!noisyPartner) CHECK(partnerSnr > 51.);
        if (mix == Mix::QuietNoise) return;
        CHECK(projection > 0. && liveCenters == 3 && gap < reference * .01);
        if (mix == Mix::LoudNoise) {
            CHECK(partnerSnr > 7.5);
            // A 1 dB bound on each aligned tone keeps the 5 dB steps ordered.
            if (hz == 1000) CHECK(std::abs(coherent) < 1. && snr > 18.);
            else if (hz == 4000) CHECK(std::abs(coherent) < 2. && snr > 7.);
            else CHECK(hz == 8000 && snr > 11.5); // Broad threshold changes degrade this control.
        } else if (mix == Mix::OppositeNoise) CHECK(snr > 21.);
        else CHECK(std::abs(gain) < .6 && snr > (peak == -110. ? 19. : 26.));
        return;
    }
    const bool silent = std::all_of(output.begin(), output.end(), [](auto v) { return !v; });
    // Moderate-level positive control only. At the quiet end, loss is a result.
    if (peak == -40.) {
        CHECK(liveCenters == 3 && projection > 0. && std::abs(gain) < .3 && snr > 30.);
        CHECK(other < reference * .0001 && gap < reference * .0001);
    }
    std::printf("%d,%c,%.12g,%d,%d,%d,%.5f,%.5f,%.5f,%.5f,%.5f\n", hz, ear ? 'R' : 'L',
                peak, s16Nonzero, liveCenters, int(silent), gain, coherent, snr,
                db(other / reference), db(gap / reference));
}
} // namespace

int main(int argc, char** argv) {
    const bool precision = argc > 1 && !std::strcmp(argv[1], "--precision");
    const int next = precision ? 2 : 1;
    const bool custom = argc == next + 1 && !std::strcmp(argv[next], "--levels");
    const bool stereo = argc == next + 1 && !std::strcmp(argv[next], "--stereo");
    if (argc != next && !custom && !stereo) return 2;
    const auto api = precision ? eld_owned_hearing_fdk_api() : eld_owned_fdk_api();
    if (stereo) {
        std::puts("hz,ear,peak_dbfs,mix,snr_db,partner_snr_db,gap_db_re_input");
        for (int ear : {0, 1}) {
            measure(api, 1000, ear, -90., Mix::OppositeTone);
            measure(api, 6000, ear, -100., Mix::OppositeTone);
            measure(api, 8000, ear, -110., Mix::OppositeTone);
            measure(api, 6000, ear, -100., Mix::SameFrequency);
            measure(api, 6000, ear, -90., Mix::OppositeNoise);
            measure(api, 1000, ear, -90., Mix::QuietNoise);
            for (double level : {-90., -95., -100.})
                measure(api, 1000, ear, level, Mix::LoudNoise);
            measure(api, 4000, ear, -110., Mix::LoudNoise);
            measure(api, 8000, ear, -100., Mix::LoudNoise);
        }
        return 0;
    }
    std::puts("hz,ear,peak_dbfs,s16_nonzero,nonzero_centers,silent,rms_gain_db,coherent_gain_db,snr_db,other_db_re_input,gap_db_re_input");
    if (!custom) {
        for (int level : {-40, -60, -80, -90, -100, -106, -110, -120})
            for (int hz : Frequencies)
                for (int ear : {0, 1}) measure(api, hz, ear, level);
        return 0;
    }
    // Optional bounded grid of synthetic numeric levels only. No PCM input.
    char row[100], extra;
    int rows = 0, hz;
    double level;
    while (std::fgets(row, sizeof(row), stdin)) {
        if (++rows > 256 || std::sscanf(row, "%5d,%lf %c", &hz, &level, &extra) != 2 ||
            std::find(Frequencies.begin(), Frequencies.end(), hz) == Frequencies.end() ||
            !std::isfinite(level) || level > -1 || level < -140) return 2;
        for (int ear : {0, 1}) measure(api, hz, ear, level);
    }
    return rows && !std::ferror(stdin) ? 0 : 2;
}
