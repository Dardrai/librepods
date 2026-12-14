/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import kotlin.math.abs
import kotlin.math.log10
import org.junit.Assert.*
import org.junit.Test

class HearingBenchTest {
    @Test fun onlyThreeFixedQuietBurstsReachTheSelectedEar() {
        listOf(-66.0, -104.668527, -109.75).forEachIndexed { index, peak ->
            val pcm = HearingBench.pulses(index)
            val ear = if (index == 2) 1 else 0
            val onset = 4800 + if (ear == 1) 0 else 239
            val maxima = DoubleArray(3)
            assertEquals(86400 * 2, pcm.size)
            for (i in 0 until pcm.size / 2) {
                val relative = i - onset
                val burst = relative / 19200
                val sample = abs(pcm[2*i+ear].toDouble())
                assertEquals(0f, pcm[2*i+1-ear], 0f)
                if (relative < 0 || burst >= 3 || relative % 19200 >= 11280) {
                    assertEquals(0.0, sample, 0.0)
                } else maxima[burst] = maxOf(maxima[burst], sample)
            }
            maxima.forEach { assertEquals(peak, 20 * log10(it), 0.0001) }
        }
        assertThrows(IllegalArgumentException::class.java) { HearingBench.pulses(3) }
    }
}
