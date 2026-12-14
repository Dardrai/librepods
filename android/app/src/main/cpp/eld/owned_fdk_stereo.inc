// SPDX-License-Identifier: MIT
// Replaces only the long-window threshold clamp in the private Q31 build.
// FDK stores log2(energy)/64. A shared stereo scale can round every linear
// masking threshold in the quieter ear to zero while its spectrum is live.
// Spending extra bits here is counterproductive against broadband noise.
const FIXP_DBL ordinaryFloor = FL2FXCONST_DBL(-33.0f / 64);
const FIXP_DBL quietFloor = FL2FXCONST_DBL(-45.0f / 64);
FIXP_DBL floorLd = ordinaryFloor;
const int bands = psyData[ch]->sfbActive;
if (channels == 2 && hPsyConfLong->sparseStereo && bands == psyData[1 - ch]->sfbActive) {
    FIXP_DBL peak = FL2FXCONST_DBL(-1.0f);
    int partnerBands = 0;
    for (i = 0; i < bands; ++i) {
        if (psyData[ch]->sfbThreshold.Long[i] != 0) break;
        peak = fixMax(peak, pSfbEnergyLdData[ch][i]);
        // Count spectral energy, including bands whose linear thresholds
        // rounded away. This keeps the normal budget for mixed tone/noise.
        partnerBands += pSfbEnergyLdData[1 - ch][i] > FL2FXCONST_DBL(-24.0f / 64);
    }
    if (i == bands && peak > quietFloor && partnerBands > 0 && 2 * partnerBands < bands) {
        // Also reject diffuse quiet input. Otherwise preserving the noise
        // diverts bits from the louder channel. Count within ~30 dB of peak.
        int quietBands = 0;
        for (i = 0; i < bands; ++i)
            quietBands += pSfbEnergyLdData[ch][i] > peak - FL2FXCONST_DBL(10.0f / 64);
        if (2 * quietBands < bands) floorLd = quietFloor;
    }
}
for (i = 0; i < bands; ++i) {
    auto& threshold = psyOutChannel[ch]->sfbThresholdLdData[i];
    threshold = fixMax(threshold, floorLd);
}
