/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.att.types

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant

class HearingDiagnosticHistoryTest {
    private val now = Instant.ofEpochSecond(1_800_000_100)
    private val stamp = now.epochSecond - 100
    private val rear = 1 shl 10

    private fun saved(l: Int = 0, r: Int = 0, lt: Long = stamp, rt: Long = lt, product: Int = 0x2027) =
        parseSavedHearingDiagnostics(ByteBuffer.allocate(71).order(ByteOrder.LITTLE_ENDIAN).put(8)
            .putLong(lt).putLong(rt).putInt(l).putInt(r).array(), product)!!

    private fun next(previous: HearingDiagnosticHistory?, record: SavedHearingDiagnostics) =
        HearingDiagnosticHistory.observe(previous, record, now)

    @Test fun physicalSidesAndPairCountSurviveRepeatedReadsAndOneSideChanges() {
        val first = next(null, saved(rear))!!
        assertEquals(VentSelection.LEFT, first.estimate)
        assertTrue(first.needsRetest)
        assertSame(first, next(first, saved(rear)))
        assertSame(first, next(first, saved(rear or 8)))
        val second = next(first, saved(rear, rear, stamp, stamp + 1))!!
        assertEquals(2, second.updates)
        assertEquals(1, second.left.rearVent)
        assertEquals(VentSelection.BOTH, second.estimate)
        val third = next(second, saved(rear, rear, stamp + 2))!!
        assertEquals(3, third.updates)
        assertEquals(VentSelection.NORMAL, third.estimate)
        assertTrue(third.needsRetest)
        val fourth = next(third, saved(0, rear, stamp + 3))!!
        assertEquals(VentSelection.RIGHT, fourth.estimate)
        assertEquals(0, fourth.left.rearVent)
        assertFalse(fourth.needsRetest)
        val fifth = next(fourth, saved(0, rear, stamp + 4))!!
        assertEquals(3, fifth.right.rearVent)
        assertEquals(3, fifth.updates)
    }

    @Test fun repeatedFailuresBlockOnlyForRelevantComponents() {
        for (bit in listOf(7, 8, 9, 11, 14)) for (right in listOf(true, false)) {
            var history: HearingDiagnosticHistory? = null
            repeat(3) { i ->
                val problem = (1 shl bit) or rear
                history = next(history, if (right) saved(0, problem, stamp + i) else saved(problem, 0, stamp + i))
                assertEquals(if (i == 2) VentSelection.BLOCKED else VentSelection.INSUFFICIENT, history!!.estimate)
            }
        }
        val mics = 3 shl 12
        assertEquals(VentSelection.NORMAL, next(null, saved(mics, 1 shl 12))!!.estimate)
        assertEquals(VentSelection.INSUFFICIENT, next(null, saved(mics, mics))!!.estimate)
        assertEquals(VentSelection.NORMAL, next(null, saved(0x8001, 0))!!.estimate)
    }

    @Test fun rejectsAmbiguityAndNeverCommitsAHalfUpdate() {
        val first = next(null, saved())!!
        for (invalid in listOf(saved(lt = 0), saved(lt = stamp + 101), saved(lt = stamp - 400L * 86400),
            saved(2), saved(8), saved(16), saved(product = 0x201b))) assertNull(next(null, invalid))
        assertNull(next(first, saved(rear, 0, stamp, stamp + 1)))
        assertNull(next(first, saved(0, rear, stamp + 1, stamp - 1)))
        assertNull(next(first, saved(0, 8, stamp + 1)))
        assertSame(first, next(first, saved()))
    }
}
