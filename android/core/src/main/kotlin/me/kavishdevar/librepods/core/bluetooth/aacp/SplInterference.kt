/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Silent estimate for a hypothetical 25 dB HL reference on Pro 3 (9B47).
 * SPL0 gives sums, so we bound the DSP's tone-weighted energy by placing each
 * band's power in its least or most sensitive bin. This assumes nonnegative
 * local powers and negligible DC. It cannot resolve the real bin distribution,
 * vent state, peer input or the DSP's intermediate smoothing.
 *
 * No tone is presented. Neither list measures hearing or controls room readiness.
 * The separate +41 scalar has no accompanying frequency in this report.
 */
internal class SplInterference {
    private val lowerVotes = IntArray(tones.size)
    private val upperVotes = IntArray(tones.size)
    private var count = 0
    private var elevated = 0
    private var possible = 0

    var elevatedHz: List<Int> = emptyList()
        private set
    var possibleHz: List<Int> = emptyList()
        private set

    fun reset() {
        lowerVotes.fill(0)
        upperVotes.fill(0)
        count = 0
        elevated = 0
        possible = 0
        elevatedHz = emptyList()
        possibleHz = emptyList()
    }

    fun update(powers: FloatArray) {
        if (powers.size != 8 || powers.any { !it.isFinite() || it <= 0f }) return reset()
        if (count < WINDOW) count++
        var nextElevated = 0
        var nextPossible = 0
        for (i in tones.indices) {
            val tone = tones[i]
            var low = 0.0
            var high = 0.0
            for (j in powers.indices) {
                low += powers[j] * tone.minWeight[j]
                high += powers[j] * tone.maxWeight[j]
            }
            lowerVotes[i] = vote(lowerVotes[i], low > tone.limit)
            upperVotes[i] = vote(upperVotes[i], high > tone.limit)
            if (lowerVotes[i].countOneBits() > WINDOW / 2) nextElevated = nextElevated or (1 shl i)
            else if (upperVotes[i].countOneBits() > WINDOW / 2) nextPossible = nextPossible or (1 shl i)
        }
        if (count < WINDOW) return
        if (nextElevated != elevated) elevatedHz = frequencies(nextElevated)
        if (nextPossible != possible) possibleHz = frequencies(nextPossible)
        elevated = nextElevated
        possible = nextPossible
    }

    private class Tone(val hz: Int, zeroHlLevel: Double) {
        // A margin below 5 dB for an unheard tone. Compare in linear power.
        val limit = 10.0.pow((zeroHlLevel + 25.0 - 5.0) / 10.0)
        val minWeight = DoubleArray(8) { 1.0 }
        val maxWeight = DoubleArray(8)

        init {
            var bin = 1
            for (band in minWeight.indices) {
                while (bin <= (1 shl band)) {
                    val grid = (12_000.0 * bin / 129).roundToInt()
                    val t = 4.0 * abs(grid - hz) / (24.7 + 0.107939 * hz)
                    val weight = (1 + t) * exp(-t)
                    minWeight[band] = minOf(minWeight[band], weight)
                    maxWeight[band] = maxOf(maxWeight[band], weight)
                    bin++
                }
            }
        }
    }

    private companion object {
        const val WINDOW = 10
        // B788 normal stimulus at zero HL plus product auditory correction, in frequency order.
        val tones = arrayOf(
            Tone(250, 20.5), Tone(500, 11.5), Tone(1_000, 2.75), Tone(2_000, 2.5),
            Tone(3_000, 0.75), Tone(4_000, 1.0), Tone(6_000, 4.25), Tone(8_000, 4.25),
        )

        fun vote(history: Int, flag: Boolean) =
            ((history shl 1) and ((1 shl WINDOW) - 1)) or (if (flag) 1 else 0)

        fun frequencies(mask: Int) = buildList {
            for (i in tones.indices) if (mask and (1 shl i) != 0) add(tones[i].hz)
        }
    }
}
