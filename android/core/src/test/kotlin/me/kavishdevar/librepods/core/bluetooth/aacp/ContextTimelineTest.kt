/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import org.junit.Assert.*
import org.junit.Test

class ContextTimelineTest {
    private val trace = ContextTimeline()
    private val flag = byteArrayOf(4, 0, 4, 0, 0x52, 0, 3, 0, 2, 1, 1)
    private val activity = byteArrayOf(4, 0, 4, 0, 0x4b, 0, 2, 0, 1, 9)
    private val role = byteArrayOf(4, 0, 4, 0, 8, 0, 2, 0, 1, 0)
    private val entries get() = trace.state.value.events

    @Test fun noCaptureByDefaultAndNoCrossSessionStage() {
        trace.observe(flag, 400)
        assertTrue(entries.isEmpty())
        trace.start(500)
        trace.observe(activity, 510)
        trace.observe(flag, 92_066)
        assertEquals(91_556L, entries.last().sinceStageMs)
        assertEquals(9, entries.last().priorStage)
        trace.stop()
        trace.mark(92_070)
        trace.observe(flag, 92_071)
        assertEquals(2, entries.size)
        trace.start(93_000)
        trace.observe(flag, 93_002)
        assertNull(entries.single().priorStage)
        trace.clear()
        assertTrue(entries.isEmpty())
    }

    @Test fun onlyExactContextAndActivityShapesAreEligible() {
        trace.start(10)
        for (frame in listOf(flag, activity)) {
            for (size in 0 until frame.size) trace.observe(frame.copyOf(size), 50)
            trace.observe(frame + 0, 60)
            for (i in frame.indices) trace.observe(frame.copyOf().apply { this[i] = -1 }, 80)
        }
        trace.observe(flag.copyOf().apply { this[10] = 2 }, 100)
        assertTrue(entries.isEmpty())
    }

    @Test fun unknownActivityCannotReplaceTheLastReviewedStage() {
        trace.start(10)
        trace.observe(activity, 20)
        for (stage in listOf(0, 5, 10, 255)) {
            trace.observe(activity.copyOf().apply { this[9] = stage.toByte() }, 22)
        }
        trace.observe(flag, 30)
        assertEquals(2, entries.size)
        assertEquals(9, entries.last().priorStage)
        assertEquals(10L, entries.last().sinceStageMs)
    }

    @Test fun markerDuringDispatchDoesNotHideThePacket() {
        trace.start(10)
        trace.mark(30)
        trace.observe(activity.copyOf().apply { this[9] = 8 }, 23)
        trace.observe(flag.copyOf().apply { this[10] = 0 }, 25)
        assertEquals(listOf(13L, 15L, 20L), entries.map { it.offsetMs })
        assertEquals(2L, entries[1].sinceStageMs)
        assertTrue(trace.state.value.csv().contains("15,CONTEXT,0,,8,2"))
    }

    @Test fun changingPrimaryOrStartingSwapDiscardsTimingLink() {
        trace.start(10)
        trace.observe(role, 15)
        trace.observe(activity, 25)
        trace.observe(role.copyOf().apply { this[6] = 1 }, 35)
        trace.observe(flag, 40)
        assertNull(entries.last().priorStage)
        trace.observe(activity, 45)
        trace.roleChanged()
        trace.observe(flag, 50)
        assertNull(entries.last().priorStage)
    }

    @Test fun boundedEvenWithRepeatedEventsAndNoDevicePayloadInExport() {
        trace.start(10)
        repeat(150) { trace.mark(11L + it) }
        trace.observe(byteArrayOf(4, 0, 4, 0, 6, 0, 0, 3), 200)
        trace.observe(byteArrayOf(4, 0, 4, 0, 9, 0, 0x28, 1, 0, 0, 0), 201)
        trace.observe(byteArrayOf(4, 0, 4, 0, 9, 0, 13, 3, 0, 0, 0), 202)
        trace.observe(byteArrayOf(4, 0, 4, 0, 9, 0, 13, 3, 1, 0, 0), 203)
        assertEquals(128, entries.size)
        assertEquals(listOf(SignalKind.WEAR, SignalKind.AWARENESS, SignalKind.MODE), entries.takeLast(3).map { it.kind })
        assertEquals(129, trace.state.value.csv().trim().lines().size)
    }
}
