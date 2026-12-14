/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import me.kavishdevar.librepods.core.bluetooth.aacp.RoomLevel.HIGH
import me.kavishdevar.librepods.core.bluetooth.aacp.RoomLevel.LOW
import me.kavishdevar.librepods.core.bluetooth.aacp.RoomLevel.MODERATE
import org.junit.Assert.*
import org.junit.Test

class SplRoomTest {
    private val room = SplRoom()
    private val bands = List(8) { it * 10.0 }
    private var now = 0L

    private fun feed(count: Int, instant: Double = 18.0, steady: Double = 18.0) {
        repeat(count) {
            room.update(bands, instant, steady, now)
            now += 100
        }
    }

    @Test fun requiresBothAFullWindowAndTheReadinessTimerAfterReset() {
        feed(49)
        assertNull(room.level)
        feed(1)
        assertEquals(LOW, room.level)
        room.reset()
        assertNull(room.level)
        assertTrue(room.spectrumDb.isEmpty())
        repeat(50) { room.update(bands, 18.0, 38.0, now) }
        room.update(bands, 18.0, 38.0, now + 3_499)
        assertNull(room.level)
        room.update(bands, 18.0, 38.0, now + 3_500)
        assertEquals(HIGH, room.level)
    }

    @Test fun strictLimitsAndEitherInputCanWin() {
        fun check(instant: Double, steady: Double, expected: RoomLevel) {
            room.reset()
            feed(50, instant, steady)
            assertEquals(expected, room.level)
        }
        check(25.0, 23.0, LOW)
        check(25.01, 23.0, MODERATE)
        check(25.0, 23.01, MODERATE)
        check(33.0, 33.0, MODERATE)
        check(33.01, 18.0, HIGH)
        check(18.0, 33.01, HIGH)
    }

    @Test fun disjointSpikesCannotBeCombinedAcrossHistories() {
        feed(60)
        repeat(10) {
            feed(2, instant = 38.0)
            feed(2, steady = 38.0)
            feed(1)
            assertEquals(LOW, room.level)
        }
    }

    @Test fun nativeReplayIsolatedAndRepeatedBursts() {
        feed(60)
        feed(10, instant = 38.0)
        repeat(50) {
            feed(1)
            assertEquals(LOW, room.level)
        }
        // 24A446 replay, a 0.6 s burst every second. The 42nd update crosses the limit.
        repeat(60) { index ->
            feed(1, instant = if (index % 10 < 6) 38.0 else 18.0)
            assertEquals("update ${index + 1}", if (index < 41) LOW else HIGH, room.level)
        }
        feed(13)
        assertEquals(HIGH, room.level)
        feed(1)
        assertEquals(LOW, room.level)
    }

    @Test fun transitionsUseAgeOfPublishedLevelAndHysteresis() {
        feed(60)
        feed(25, instant = 32.0)
        assertEquals(LOW, room.level)
        feed(1, instant = 32.0)
        assertEquals(MODERATE, room.level)
        // At 26 reports the new candidate is high, but moderate is too young to change.
        feed(29, instant = 36.0)
        assertEquals(MODERATE, room.level)
        feed(1, instant = 36.0)
        assertEquals(HIGH, room.level)
        feed(20, instant = 36.0)
        feed(29, instant = 33.0)
        assertEquals(HIGH, room.level)
        feed(1, instant = 33.0)
        assertEquals(MODERATE, room.level)
        feed(29)
        assertEquals(MODERATE, room.level)
        feed(1)
        assertEquals(LOW, room.level)
    }

    @Test fun spectrumUsesLogMidpointsAndPreviousSmoothedVectorWithoutAffectingRoomDecision() {
        feed(1)
        val first = room.spectrumDb
        val expanded = DoubleArray(16) { minOf(it * 5.0, 70.0) }
        assertArrayEquals(expanded.map { it * 0.95 }.toDoubleArray(), first.toDoubleArray(), 1e-10)
        room.update(List(8) { -10.0 }, 18.0, 18.0, now)
        assertArrayEquals(expanded.map { it * 0.95 * 0.05 - 9.5 }.toDoubleArray(),
            room.spectrumDb.toDoubleArray(), 1e-10)
        assertEquals(66.5, first.last(), 1e-10)
        repeat(50) { room.update(List(8) { 90.0 }, 18.0, 18.0, now + it * 100) }
        assertEquals(LOW, room.level)
    }

    @Test fun invalidInputsClearReadinessAndSpectrumHistory() {
        val bad = listOf(
            Triple(bands.drop(1), 18.0, 18.0),
            Triple(bands.drop(1) + Double.NaN, 18.0, 18.0),
            Triple(bands, Double.NEGATIVE_INFINITY, 18.0),
            Triple(bands, 18.0, Double.NaN),
        )
        for ((invalid, instant, steady) in bad) {
            feed(50)
            assertEquals(LOW, room.level)
            room.update(invalid, instant, steady, now)
            assertNull(room.level)
            assertTrue(room.spectrumDb.isEmpty())
            feed(1)
            assertEquals(66.5, room.spectrumDb.last(), 1e-10)
            assertNull(room.level)
        }
    }
}
