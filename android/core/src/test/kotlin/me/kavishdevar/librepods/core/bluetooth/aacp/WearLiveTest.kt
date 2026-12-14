/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import org.junit.Assert.*
import org.junit.Test

class WearLiveTest {
    private val left = StemRoute.Primary(4, false, role = 1)
    private val out = "0400040006000101".hexToByteArray()
    private val follow = WearEvents(true)

    @Test fun coalesceBurstsButPreserveARepeatedSettlingNotice() {
        follow.note(out, left, 10)
        follow.note(out, left, 50)
        assertFalse(follow.takeDue(left, 349))
        assertTrue(follow.takeDue(left, 350))
        follow.note(out, left, 400)
        assertFalse(follow.takeDue(left, 700))
        assertTrue(follow.takeDue(left, 1350))
        assertFalse(follow.takeDue(left, 6000))
        follow.note(out, left, 7600)
        assertTrue(follow.takeDue(left, 7900))
        assertEquals(3, follow.snapshot(left).repeats)
    }

    @Test fun noPollingFromOtherSignalsLateEventsOrAnUnknownRole() {
        follow.note("0400040052000300020101".hexToByteArray(), left, 0)
        follow.note(out.copyOf(7), left, 1)
        follow.note(out + 0.toByte(), left, 2)
        follow.note(out.clone().apply { this[6] = 4 }, left, 3)
        assertFalse(follow.takeDue(left, 500))
        assertEquals(0, follow.snapshot(left).notices)
        assertEquals(1, follow.snapshot(left).flag)
        follow.note(out, left, 1_000)
        assertFalse(follow.takeDue(left, 3_000))
        val unknown = left.copy(role = null)
        follow.note(out, unknown, 4_000)
        assertFalse(follow.takeDue(unknown, 4_500))
        assertNull(follow.snapshot(unknown).flag)
    }

    @Test fun retireDelayedWorkAndClearOldEarButPreserveObservationCounts() {
        follow.note(out, left, 100)
        val right = left.copy(generation = 5, role = 2)
        assertFalse(follow.takeDue(right, 401))
        assertNull(follow.snapshot(right).primary)
        follow.note(out, right, 500)
        follow.cancel()
        assertFalse(follow.takeDue(right, 810))
        assertEquals(2, follow.snapshot(right).notices)
        assertEquals(0, follow.snapshot(right).repeats)
    }

    @Test fun gateTimeoutAndProviderLossEraseReadback() {
        val window = WearWindow(false)
        val pair = StemBinding(1, 9, 1, 1)
        val reader = WearReader(7, 2)
        window.bind(reader)
        val reply = "000010000c00080710035a0608011a028200".hexToByteArray()
        assertEquals("520708011002188201", window.gateRequest(pair, 0, true)?.toHexString())
        window.reply(pair, reader, reply, 1200)
        assertEquals(WearQuery.NO_REPLY, window.snapshot(left, StemTelemetry(), 1200).gateQuery)
        window.gateRequest(pair, 1300, true)
        window.reply(pair, reader, reply, 1330)
        assertEquals(0, window.snapshot(left, StemTelemetry(), 1330).gate)
        window.bind(WearReader(7, 3))
        assertNull(window.snapshot(left, StemTelemetry(), 1340).gate)
    }
}
