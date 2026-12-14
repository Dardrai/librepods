// SPDX-License-Identifier: MIT
// Standalone synthetic signal meter. The caller supplies every input.
// No audio capture, output, file or platform service APIs.
#pragma once
#include <stddef.h>
#include <stdbool.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct HearingObserver HearingObserver;

// One synthetic pulse train per observer. 250..8000 Hz, channel 0=L, 1=R.
// target_peak_dbfs is the intended sine peak in the digital source model.
HearingObserver* ho_create(int hz, int channel, double target_peak_dbfs);
// Optional before the first block. The default expected first ramp starts at 4800.
// Search tolerance ±4800 frames in 240-frame increments. Using a negative hint
// permits an input stream that starts during the first pulse.
bool ho_set_onset(HearingObserver*, int first_frame);
// One 10 ms Q31 stereo interleaved block and its AAC-ELD payload (no transport
// headers). At most 600 paired blocks, sequentially. False marks invalid input.
bool ho_push(HearingObserver*, const int32_t* pcm960, const uint8_t* au, size_t bytes);
// Write aggregate results. No JSON on failure. Allow at least 4096 bytes.
// Missing windows are flagged incomplete, never counted as observed silence.
bool ho_finish(HearingObserver*, char* json, size_t capacity);
void ho_destroy(HearingObserver*);

#ifdef __cplusplus
}
#endif
