/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.hearing

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.sin

/**
 * Numerical reference for the iOS 27.0.1 (24A446) source node, before EQ or route gain.
 * The level is synthetic digital peak dBFS. This model has no acoustic calibration.
 * The selected channel models the intended ear in the offline stereo fixture.
 */
internal class IPhoneStimulusReference(
    sampleRateHz: Int,
    frequencyHz: Double,
    peakDbfs: Double,
    private val ear: Channel,
    extendedPostStimulus: Boolean = false,
) {
    enum class Channel { LEFT, RIGHT }

    init {
        require(sampleRateHz == 44_100 || sampleRateHz == 48_000)
        require(frequencyHz in 250.0..8_000.0)
        require(peakDbfs in -160.0..4.0)
    }

    // Dividing before multiplying matters. At 48 kHz the 35 ms ramp rounds up to 1,681.
    private fun frames(ms: Int) = ceil(rate * (ms / 1000.0)).toInt()

    private val rate = sampleRateHz
    private val cyclesPerFrame = frequencyHz / rate
    private val peak = 10.0.pow(peakDbfs * 0.05)
    private val before = frames(100)
    private val pulse = frames(200)
    private val period = pulse + frames(200)
    private val after = frames(if (extendedPostStimulus) 2_000 else 1_000)
    val rampFrames = frames(35)

    // Apple's three-pulse presentation (support.apple.com/en-us/120991).
    // This is the generator budget only. Delivery and response timing are separate.
    private val lastPulse = before + 2 * period
    val frameCount = lastPulse + pulse + rampFrames + after

    fun sample(frame: Int, channel: Channel): Float {
        if (channel != ear || frame !in before until lastPulse + pulse + rampFrames) return 0f
        val position = (frame - before) % period + 1
        // Release extends into the nominal pause. The oscillator advances through silence.
        val height = minOf(position, rampFrames, pulse + rampFrames - position)
        if (height <= 0) return 0f
        val phase = cyclesPerFrame * (frame + 1) * 2.0 * PI
        return (peak * sin(phase) * (height.toDouble() / rampFrames)).toFloat()
    }
}
