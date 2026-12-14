/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import org.junit.Assert.*
import org.junit.Test

class ListeningSenderTest {
    private val window = ListeningSenderWindow()
    private val stream = Any()

    @Test fun repeatedNativePeakKeepsItsOriginalAgeAndOnlyCounterDifferencesAreReported() {
        window.observe(ListeningSenderSample(stream, 1000, expiredUnits = 5))
        assertNull(window.at(1000))
        window.observe(ListeningSenderSample(stream, 1100, 1_095_000, 20_000, 7))
        window.observe(ListeningSenderSample(stream, 1200, 1_095_000, 20_000, 7))
        window.observe(ListeningSenderSample(stream, 1300, 1_290_000, 16_000, 7))
        assertEquals(ListeningSenderEvidence(20_000, 205, 2, 300), window.at(1300))
        assertNull(window.at(1299))
        assertNull(window.at(1801))
    }

    @Test fun newStreamCounterResetMissingOrStaleSampleStartsAFreshBaseline() {
        for (next in listOf(null, ListeningSenderSample(Any(), 1200, expiredUnits = 9),
            ListeningSenderSample(stream, 1200, expiredUnits = 4), ListeningSenderSample(stream, 1200),
            ListeningSenderSample(stream, 1601, expiredUnits = 9), ListeningSenderSample(stream, 1099, expiredUnits = 9))) {
            window.clear()
            window.observe(ListeningSenderSample(stream, 1000, expiredUnits = 5))
            window.observe(ListeningSenderSample(stream, 1100, 1_095_000, 20_000, 7))
            assertNotNull(window.at(1100))
            window.observe(next)
            assertNull(window.at(next?.elapsedMs ?: 1200))
        }
    }

    @Test fun peakMustFallEntirelyInsideTheCurrentWindowAndPrecedeItsOwnReceipt() {
        window.observe(ListeningSenderSample(stream, 1000))
        window.observe(ListeningSenderSample(stream, 1100, 1_010_000, 30_000))
        window.observe(ListeningSenderSample(stream, 1200, 1_250_000, 30_000))
        assertNull(window.at(1300))
        window.observe(ListeningSenderSample(stream, 1400, 1_395_000, 22_000))
        assertEquals(ListeningSenderEvidence(22_000, 105), window.at(1500))
        for (ms in 1500L..4500L step 100) window.observe(ListeningSenderSample(stream, ms))
        assertNull(window.at(4500))
    }

    @Test fun burstOfReceiptsKeepsAtMostFortyAndUnchangedCounterIsValidEvidence() {
        repeat(50) { window.observe(ListeningSenderSample(stream, 1000L + it, expiredUnits = 2)) }
        assertEquals(ListeningSenderEvidence(expiredUnitsDelta = 0, expiredWindowMs = 39), window.at(1050))
        window.clear()
        assertNull(window.at(1050))
    }

    @Test fun aPeakBetweenPollsAtTheWindowEdgeRetainsItsRealAgeAndExpiresAtItsOwnBoundary() {
        window.observe(ListeningSenderSample(stream, 1000, expiredUnits = 1))
        window.observe(ListeningSenderSample(stream, 1100, expiredUnits = 2))
        window.observe(ListeningSenderSample(stream, 1200, 1_180_000, 30_000, 3))
        for (ms in 1300L..4100L step 100) window.observe(ListeningSenderSample(stream, ms, expiredUnits = 4))
        assertEquals(ListeningSenderEvidence(30_000, 2970, 1, 2900), window.at(4150))
        assertEquals(ListeningSenderEvidence(expiredUnitsDelta = 1, expiredWindowMs = 2900), window.at(4151))
    }

    @Test fun aRepeatedPeakCannotReachBackAcrossABreakInVerifiedOwnership() {
        window.observe(ListeningSenderSample(stream, 1000))
        window.observe(ListeningSenderSample(stream, 1100, 1_080_000, 30_000))
        assertNotNull(window.at(1100))
        window.observe(null)
        window.observe(ListeningSenderSample(stream, 1200, 1_080_000, 30_000))
        assertNull(window.at(1200))
    }
}
