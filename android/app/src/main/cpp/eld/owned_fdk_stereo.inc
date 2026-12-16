// SPDX-License-Identifier: MIT
// Replaces only the long-window threshold clamp in the private Q31 build.
// FDK stores log2(energy)/64. A shared stereo scale can round every linear
// masking threshold in the quieter ear to zero while its spectrum is live.
// Be more conservative when broadband sound competes for the same bits.
const FIXP_DBL ordinaryFloor = FL2FXCONST_DBL(-33.0f / 64);
const FIXP_DBL quietFloor = FL2FXCONST_DBL(-45.0f / 64);
FIXP_DBL floorLd = ordinaryFloor;
const int bands = psyData[ch]->sfbActive;
if (channels == 2 && hPsyConfLong->sparseStereo && bands == psyData[1 - ch]->sfbActive) {
    FIXP_DBL peak = FL2FXCONST_DBL(-1.0f);
    int peakBand = 0;
    int partnerBands = 0;
    for (i = 0; i < bands; ++i) {
        if (psyData[ch]->sfbThreshold.Long[i] != 0) break;
        if (pSfbEnergyLdData[ch][i] > peak) {
            peak = pSfbEnergyLdData[ch][i];
            peakBand = i;
        }
        // Count partner bands even if their linear thresholds rounded away.
        partnerBands += pSfbEnergyLdData[1 - ch][i] > FL2FXCONST_DBL(-24.0f / 64);
    }
    if (i == bands && peak > quietFloor && partnerBands > 0) {
        // Also reject diffuse quiet input. Otherwise preserving the noise
        // diverts bits from the louder channel. Count within ~30 dB of peak.
        int quietBands = 0;
        for (i = 0; i < bands; ++i)
            quietBands += pSfbEnergyLdData[ch][i] > peak - FL2FXCONST_DBL(10.0f / 64);
        if (2 * quietBands < bands) {
            if (2 * partnerBands < bands) {
                floorLd = quietFloor;
            } else {
                // At 48 kHz / 480 samples each spectral line spans 50 Hz.
                // Against broadband sound, preserve peaks below the ordinary
                // floor through 8 kHz. Up to 2 kHz even peaks 12 dB above
                // the floor can lose a level step. Wider boosts hurt high tones.
                const int upperHz = hPsyConfLong->sfbOffset[peakBand + 1] * 50;
                if ((upperHz <= 8000 && peak <= ordinaryFloor) ||
                    (upperHz <= 2000 && peak <= FL2FXCONST_DBL(-29.0f / 64)))
                    floorLd = FL2FXCONST_DBL(-41.0f / 64);
            }
        }
    }
}
for (i = 0; i < bands; ++i) {
    auto& threshold = psyOutChannel[ch]->sfbThresholdLdData[i];
    threshold = fixMax(threshold, floorLd);
}
