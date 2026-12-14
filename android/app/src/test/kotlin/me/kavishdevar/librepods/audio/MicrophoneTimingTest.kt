/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.audio

import org.junit.Assert.*
import org.junit.Test

class MicrophoneTimingTest {
    private fun units(vararg positions: Long) =
        positions.map { MicrophonePacket.AccessUnit(it, byteArrayOf(42)) }

    @Test fun delayedArrivalAtOneBoundaryDoesNotImplyAClockJump() {
        val timing = MicrophoneTimingRecorder()
        assertNull(timing.snapshot())
        timing.record(units(0, 180, 360, 540), 500, 0, 2_000_000)
        assertNull(timing.snapshot()?.longestInterval)
        timing.record(units(720, 900, 1080, 1260), 530, 90_000_000, 91_500_000)
        timing.record(units(1440, 1620, 1800, 1980), 560, 91_000_000, 151_000_000)
        val snapshot = checkNotNull(timing.snapshot())
        assertEquals(3L, snapshot.packets)
        assertEquals(3L, snapshot.fourUnitPackets)
        assertEquals(60_000L, snapshot.maxWaitUs)
        assertEquals(MicrophoneTiming.Interval(90_000, 30, 180, 1_500), snapshot.longestInterval)
        assertEquals(2L, snapshot.header.nominal)
        assertEquals(9L, snapshot.withinPacket.nominal)
        assertEquals(2L, snapshot.acrossPackets.nominal)
    }

    @Test fun rebaseIsVisibleAtTheNextPacketEvenWithSteadyArrivalAndHeaderClock() {
        val timing = MicrophoneTimingRecorder()
        timing.record(units(0, 180, 360, 540), 0, 0, 0)
        timing.record(units(1440, 1620, 1800, 1980), 30, 30_000_000, 30_000_000)
        timing.record(units(2160, 2340, 2520, 2700), 60, 60_000_000, 60_000_000)
        val snapshot = checkNotNull(timing.snapshot())
        assertEquals(2L, snapshot.header.nominal)
        assertEquals(9L, snapshot.withinPacket.nominal)
        assertEquals(MicrophoneTiming.Steps(2, 1, 0, 0, 900, 1080), snapshot.acrossPackets)
        assertEquals(900, snapshot.longestInterval?.boundaryStep)
    }

    @Test fun deviceClockWrapIsForwardAndBackstepsReanchorOnTheirOwnPacket() {
        val timing = MicrophoneTimingRecorder()
        timing.record(units(0xffff_fff5), 0xffff_fff5, 0, 0)
        timing.record(units(169, 169, 100, 280), 19, 30_000_000, 30_000_000)
        timing.record(units(280), 19, 30_000_000, 31_000_000)
        timing.record(units(0), 0, 90_000_000, 94_000_000)
        timing.record(units(180, 540), 30, 120_000_000, 120_000_000)
        val snapshot = checkNotNull(timing.snapshot())
        assertEquals(MicrophoneTiming.Interval(60_000, -19, -280, 4_000), snapshot.longestInterval)
        assertEquals(MicrophoneTiming.Steps(4, 2, 1, 1, 30, 60), snapshot.header)
        assertEquals(MicrophoneTiming.Steps(4, 2, 1, 1, 180, 360), snapshot.acrossPackets)
        assertEquals(MicrophoneTiming.Steps(4, 1, 1, 1, 360, 540), snapshot.withinPacket)
        assertEquals(1L, snapshot.fourUnitPackets)
    }

    @Test fun freshSessionNeverInheritsPreviousCounters() {
        val old = MicrophoneTimingRecorder()
        old.record(units(999_999), 98765, 20_000_000, 21_000_000)
        val next = MicrophoneTimingRecorder()
        next.record(emptyList(), 76543, 40_000_000, 41_000_000)
        next.record(units(5), 13, 50_000_000, 50_000_000)
        val snapshot = checkNotNull(next.snapshot())
        assertEquals(0L, snapshot.header.count)
        assertEquals(0L, snapshot.acrossPackets.count)
        assertEquals(0L, snapshot.withinPacket.count)
        assertEquals(0L, snapshot.maxWaitUs)
        assertNull(snapshot.longestInterval)
    }
}
