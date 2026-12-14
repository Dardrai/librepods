/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SplWindowTest {
    private val before = SplNoise(service = 18, primaryGeneration = 3, primaryRole = 2,
        providerGeneration = 5, received = 9, ageMs = 0, bandsDb = List(8) { 2.0 })
    private val fresh = before.copy(received = 10, bandsDb = List(8) { 1.0 })

    private class Clock {
        var ms = 0L
        val beats = mutableListOf<Long>()
        val progress = mutableListOf<NoiseCheck>()
    }

    private fun Clock.measure(
        stopAt: Long = Long.MAX_VALUE,
        heartbeat: () -> Boolean = { true },
        sample: (Long) -> SplNoise?,
    ) = runBlocking {
        val window = SplWindow({ sample(ms) }, { ms < stopAt }, { ms }) { duration ->
            assertEquals(100L, duration)
            ms += duration
            assertTrue(ms <= 20_000)
        }
        val result = window.measure(before, { beats.add(ms); heartbeat() }) { progress.add(it) }
        assertEquals(NoisePhase.STARTING, progress.first().phase)
        assertEquals(NoisePhase.STOPPING, progress.last().phase)
        assertEquals(1, progress.count { it.phase == NoisePhase.STOPPING })
        result
    }

    @Test fun oldReadingsAndRejectedOrExpiredFramesCannotStandInForNewInput() {
        val clock = Clock()
        val result = clock.measure { ms ->
            if (ms < 500) before else fresh.copy(ageMs = null, rejected = 1, bandsDb = emptyList())
        }
        assertEquals(20_000L, clock.ms)
        assertEquals((1L..19L).map { it * 1_000 }, clock.beats)
        assertEquals(NoisePhase.NO_DATA, result.phase)
        assertFalse(result.varied)
        assertFalse(clock.progress.any { it.phase == NoisePhase.MEASURING })
    }

    @Test fun stableSequenceIsValidAndOneChangedBandStaysMarkedEvenAfterReturningToBaseline() {
        for (vary in listOf(false, true)) {
            val clock = Clock()
            val result = clock.measure { ms ->
                val bands = if (vary && ms == 500L) List(8) { if (it == 7) 1.5 else 1.0 } else fresh.bandsDb
                fresh.copy(received = 10 + ms / 100, bandsDb = bands)
            }
            assertEquals(NoisePhase.DONE, result.phase)
            assertEquals(vary, result.varied)
            assertTrue(clock.progress.any { it.phase == NoisePhase.MEASURING && !it.varied })
            assertEquals(vary, clock.progress.last().varied)
            assertNull(result.profileMatches)
            assertNull(result.mode)
        }
    }

    @Test fun finalRoomNeedsACompleteWindowWithTheSameLiveSource() {
        fun reading(ms: Long) = fresh.copy(bandsDb = List(8) { ms.toDouble() }, room = RoomLevel.LOW)
        assertEquals(RoomLevel.LOW, Clock().measure { reading(it) }.finalRoom)
        assertNull(Clock().measure(stopAt = 12_000) { reading(it) }.finalRoom)
        assertNull(Clock().measure { if (it >= 20_000) null else reading(it) }.finalRoom)
        assertNull(Clock().measure { if (it >= 20_000) reading(it).copy(primaryGeneration = 99) else reading(it) }.finalRoom)
        assertNull(Clock().measure { reading(0) }.finalRoom)
    }

    @Test fun failedHeartbeatStopsBeforeAcceptingTheConcurrentSampleOrRetrying() {
        val clock = Clock()
        val result = clock.measure(heartbeat = { false }) { if (it < 1_000) before else fresh }
        assertEquals(1_000L, clock.ms)
        assertEquals(listOf(1_000L), clock.beats)
        assertEquals(NoisePhase.NO_DATA, result.phase)
    }

    @Test fun changedProviderOrPrimaryCannotSupplyInputOrRenewThePreviousWindow() {
        for (replacement in listOf(null, fresh.copy(service = 17), fresh.copy(primaryGeneration = 4),
            fresh.copy(providerGeneration = 6), fresh.copy(primaryRole = 1), fresh.copy(primaryRole = null))) {
            val clock = Clock()
            val result = clock.measure { if (it < 1_000) before else replacement }
            assertEquals(NoisePhase.NO_DATA, result.phase)
            assertEquals(1_000L, clock.ms)
            assertTrue(clock.beats.isEmpty())
        }
    }

    @Test fun stoppingChecksPermissionBeforeAnotherReadOrHeartbeat() {
        for (stop in listOf(0L, 2_000L)) {
            val clock = Clock()
            val result = clock.measure(stopAt = stop) { ms ->
                assertTrue(ms < stop)
                fresh
            }
            assertEquals(stop, clock.ms)
            assertEquals(if (stop == 0L) NoisePhase.NO_DATA else NoisePhase.DONE, result.phase)
            assertEquals(if (stop == 0L) emptyList() else listOf(1_000L), clock.beats)
        }
    }
}
