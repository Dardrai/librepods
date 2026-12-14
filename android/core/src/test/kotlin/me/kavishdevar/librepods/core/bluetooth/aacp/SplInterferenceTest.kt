/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SplInterferenceTest {
    // 9B47 stage 23 replay with the synthetic zero-input floor, then an extra
    // 10,000 power units in either bin 11 or bin 16. Both yield the same sums.
    private val floor = floatArrayOf(2992.73f, 467.55f, 172.82f, 70.08f, 39.18f, 40.37f, 26.70f, 41.35f)
    private val fifth = floor.copyOf().apply { this[4] += 10_000f }
    private val second = floor.copyOf().apply { this[1] += 1_000_000f }
    private val model = SplInterference()

    @Test fun ambiguousEnergyAroundOneKilohertzCannotEstablishMasking() {
        repeat(10) { model.update(floor) }
        assertTrue(model.elevatedHz.isEmpty())
        assertTrue(model.possibleHz.isEmpty())
        repeat(5) { model.update(fifth) }
        assertTrue(model.possibleHz.isEmpty())
        model.update(fifth)
        assertEquals(listOf(1_000), model.possibleHz)
        assertTrue(model.elevatedHz.isEmpty())
        repeat(4) { model.update(floor) }
        assertEquals(listOf(1_000), model.possibleHz)
        model.update(floor)
        assertTrue(model.possibleHz.isEmpty())
    }

    @Test fun requireTenFreshReportsAfterResetAndNeverShowTheSameFrequencyTwice() {
        val both = fifth.copyOf().apply { this[1] = second[1] }
        repeat(2) {
            repeat(9) { model.update(both) }
            assertTrue(model.elevatedHz.isEmpty())
            assertTrue(model.possibleHz.isEmpty())
            model.update(both)
            assertEquals(listOf(250), model.elevatedHz)
            assertEquals(listOf(1_000), model.possibleHz)
            model.reset()
        }
    }

    @Test fun upperBandsCanAffectSeveralFrequenciesAndPublishedListsStayStable() {
        val high = floor.copyOf().apply { this[6] += 100_000f }
        repeat(10) { model.update(high) }
        val published = model.possibleHz
        repeat(10) { model.update(second) }
        assertEquals(listOf(3_000, 4_000, 6_000), published)
        assertEquals(listOf(250), model.elevatedHz)
        assertTrue(model.possibleHz.isEmpty())
    }

    @Test fun invalidInputClearsBothVotesAndResults() {
        for (invalid in listOf(floatArrayOf(), FloatArray(8), floor.copyOf().apply { this[7] = Float.NaN })) {
            repeat(10) { model.update(second) }
            assertEquals(listOf(250), model.elevatedHz)
            model.update(invalid)
            assertTrue(model.elevatedHz.isEmpty())
            repeat(9) { model.update(second) }
            assertTrue(model.elevatedHz.isEmpty())
        }
    }
}
