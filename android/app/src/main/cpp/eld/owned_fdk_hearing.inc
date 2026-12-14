// SPDX-License-Identifier: MIT
// Compiled at the end of the pinned, private Q31 aacenc_lib.cpp.
#include "pre_echo_control.h"

extern "C" AACENC_ERROR librepods_fdk_hearing_init(HANDLE_AACENCODER handle) {
    const auto status = aacEncEncode(handle, nullptr, nullptr, nullptr, nullptr);
    if (status != AACENC_OK) return status;
    if (!handle->hAacEnc || !handle->hAacEnc->psyKernel ||
        handle->aacConfig.nChannels != 2 || handle->aacConfig.sampleRate != 48000)
        return AACENC_INIT_ERROR;

    auto* psy = handle->hAacEnc->psyKernel;
    auto& conf = psy->psyConf[0]; // 480-sample AAC-ELD has only long windows.
    if (conf.filterbank != FB_ELD || conf.granuleLength != 480 ||
        conf.sfbCnt <= 0 || conf.sfbCnt > MAX_SFB)
        return AACENC_INIT_ERROR;

    // Match the measured PCM_QUANT_NOISE >> 12 experiment. Shift the
    // per-line energy before multiplying by band width. PCM gain is unchanged.
    constexpr FIXP_DBL normal = 0x00547062;
    for (int i = 0; i < conf.sfbCnt; ++i) {
        const int lines = conf.sfbOffset[i + 1] - conf.sfbOffset[i];
        if (lines <= 0 || conf.sfbPcmQuantThreshold[i] != lines * normal)
            return AACENC_INIT_ERROR;
        conf.sfbPcmQuantThreshold[i] = lines * (normal >> 12);
    }

    // FDK cached these thresholds during initialization. Seed both histories
    // again before the first frame so onset and steady playback use one floor.
    for (int ch = 0; ch < 2; ++ch) {
        auto* channel = psy->pStaticChannels[ch];
        if (!channel) return AACENC_INIT_ERROR;
        FDKaacEnc_InitPreEchoControl(channel->sfbThresholdnm1, &channel->calcPreEcho,
            conf.sfbCnt, conf.sfbPcmQuantThreshold, &channel->mdctScalenm1);
    }
    return AACENC_OK;
}
