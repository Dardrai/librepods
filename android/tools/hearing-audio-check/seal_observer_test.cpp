// SPDX-License-Identifier: MIT
#include "seal_observer.h"
#include "owned_fdk_encoder.h"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <algorithm>
#include <array>

static void check(int hz, int ch, int first, double phase, double level, int blocks, int cut = -1,
                  bool invert = false, bool decodedZero = false, int hint = 4800, bool precision = false) {
    auto api = precision ? eld_owned_hearing_fdk_api() : eld_owned_fdk_api();
    EldFdkEncoder* enc = nullptr;
    EldFdkConfig cfg{};
    assert(eld_fdk_open(&api, 256000, &enc, &cfg) == ELD_FDK_OK && cfg.delay_samples == 240);
    auto* a = ho_create(hz, ch, -96.);
    assert(a && ho_set_onset(a, hint));
    constexpr int block = 480, period = 19200, ramp = 1681;
    for (int z = 0; z < blocks; ++z) {
        std::array<int32_t, 960> pcm{}, silence{};
        for (int i = 0; i < block; i++) {
            const int pos = z * block + i - first;
            if (pos < 0 || pos / period >= 3 || pos / period == cut) continue;
            int local = pos % period + 1;
            double height = std::clamp(std::min(local, 9600 + ramp - local) / double(ramp), 0., 1.);
            int32_t x =
                int32_t(std::llround(2147483648. * height * std::pow(10., level / 20) *
                                     std::sin((pos + 4801) * 6.283185307179586 * hz / 48000. + phase)));
            pcm[2 * i + (invert ? 1 - ch : ch)] = x;
        }
        uint8_t bytes[321];
        size_t used = 0;
        assert(eld_owned_fdk_encode(enc, decodedZero ? silence.data() : pcm.data(), block, bytes,
                                    sizeof(bytes), &used) == ELD_FDK_OK);
        assert(ho_push(a, pcm.data(), bytes, used));
        assert(!ho_set_onset(a, 0));
    }
    char result[4096];
    assert(!ho_finish(a, result, 16) && result[0] == 0);
    assert(ho_finish(a, result, sizeof(result)));
    std::puts(result);
    assert(!ho_push(a, nullptr, nullptr, 0));
    ho_destroy(a);
    eld_fdk_close(&enc);
}
int main() {
    assert(!ho_create(50, 0, -10));
    assert(!ho_create(2000, 2, -10));
    assert(!ho_create(2000, 1, NAN));
    auto* bad = ho_create(2000, 0, -90);
    assert(bad && !ho_push(bad, nullptr, nullptr, 322));
    char out[4096];
    assert(!ho_finish(bad, out, sizeof(out)));
    ho_destroy(bad);
    check(2000, 0, 4800 + 239, 1.9, -96, 175);
    check(6000, 1, 4800 - 1111, 2.4, -99, 166);
    check(1287, 0, 4800 + 2150, .75, -93, 177);
    check(250, 1, -800, .43, -90, 150, -1, false, false, 0);
    check(8000, 1, 5601, .35, -97, 102);
    check(1000, 0, 4940, .18, -96, 152, 1);
    check(6000, 1, 2600, 0, -120, 156);
    check(2000, 0, 4840, 0, -96, 152, -1, true);
    check(2000, 0, 5000, 0, -96, 152, -1, false, true);
    check(2000, 0, 14900, .1, -98, 170, -1, false, false, 14400);
    check(2000, 0, 4800, 0, -200, 156);
    check(6000, 1, 4800, 0, -97, 97);
    check(6000, 1, 2600, 0, -110, 156, -1, false, false, 4800, true);
}
