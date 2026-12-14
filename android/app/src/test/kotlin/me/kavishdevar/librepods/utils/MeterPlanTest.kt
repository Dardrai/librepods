/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import kotlin.math.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterReading
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CustomEq
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.utils.MeterPlan.Pattern
import me.kavishdevar.librepods.utils.MeterPlan.Answer
import org.junit.Assert.*
import org.junit.Test

class MeterPlanTest {
    @Test fun conversationMarkerCatchesCompletedSpeechAndUncertainEndpoints() {
        val first = AppleState(controlSession = 6, conversationAwarenessSequence = 12)
        assertEquals(12L, MeterPlan.quietMarker(first, 6))
        assertNull(MeterPlan.quietMarker(first, 7))
        for (stage in 1..3)
            assertNull(MeterPlan.quietMarker(first.copy(conversationAwarenessState = stage), 6))
        val finished = first.copy(conversationAwarenessState = 9, conversationAwarenessSequence = 13)
        assertNotEquals(MeterPlan.quietMarker(first, 6), MeterPlan.quietMarker(finished, 6))
    }

    @Test fun orderIsInterpretedOnlyAfterTwoAnswersAndBothRolesAreRetained() {
        val eq = CustomEq(1, 50, 50, 50)
        for (order in 0..1) {
            val first = MeterPlan.BlindTrials("pair", order).finish(6, "a", eq, eq, 1, true).answer(Answer.SECOND)
            val next = first.finish(7, "b", eq, eq, 2, true)
            assertNull(first.interpretation)
            assertNull(next.interpretation)
            val byMode = next.answer(Answer.FIRST)
            assertEquals(listOf(1, 2), byMode.revealed!!.map { it.primaryRole })
            assertTrue(byMode.interpretation!!.startsWith(if (order == 1) "Test mode" else "Ordinary playback"))
            assertTrue(next.answer(Answer.SECOND).interpretation!!.contains("second tone both times"))
            assertTrue(next.answer(Answer.MISSED).interpretation!!.contains("Inconclusive"))
            assertTrue(first.finish(7, "b", eq, eq, 1, false).answer(Answer.FIRST)
                .interpretation!!.contains("Conversation Awareness"))
            assertTrue(first.finish(7, "b", eq, null, 2, true).answer(Answer.FIRST)
                .interpretation!!.contains("couldn’t be verified"))
        }
    }

    @Test fun eqNeedsAReportFromThisSessionWithoutAPendingChange() {
        val eq = CustomEq(2, 55, 40, 70)
        val state = AppleState(controlSession = 7, customEqReported = true, customEq = eq)
        assertEquals(eq, MeterPlan.reportedEq(state, 7))
        assertNull(MeterPlan.reportedEq(AppleState(controlSession = 7), 7))
        assertNull(MeterPlan.reportedEq(state.copy(requestedCustomEq = eq.copy(high = 50)), 7))
        assertNull(MeterPlan.reportedEq(state, 8))
        assertNull(MeterPlan.reportedEq(state.copy(controlSession = 0), 0))
    }

    @Test fun blindComparisonDistinguishesEqChangesWithinAndBetweenTrials() {
        val eq = CustomEq(2, 55, 40, 70)
        val changed = eq.copy(high = 65)
        val first = MeterPlan.BlindTrials("pair", 0).finish(6, "a", eq, eq, 1, true).answer(Answer.FIRST)
        fun compare(before: CustomEq, after: CustomEq) =
            first.finish(7, "b", before, after, 1, true).answer(Answer.SECOND).interpretation
        assertEquals("Custom EQ changed during a trial.", compare(eq, changed))
        assertEquals("Custom EQ changed during a trial.", compare(changed, eq))
        assertEquals("Custom EQ differed between trials.", compare(changed, changed))
    }

    @Test fun blindTrialKeepsItsOwnEqEvidenceUntilBothAnswersAreGiven() {
        val eq = CustomEq(2, 55, 40, 70)
        val off = eq.copy(state = 1)
        val first = MeterPlan.BlindTrials("pair", 1).finish(7, "first", eq, eq).answer(MeterPlan.Answer.FIRST)
        val second = first.finish(8, "second", off, off)
        assertNull(first.revealed)
        assertNull(second.revealed)
        val revealed = second.answer(MeterPlan.Answer.UNSURE).revealed!!
        assertTrue(revealed.first().eqSummary().contains("Low 55, mid 40, high 70"))
        assertTrue(revealed.last().eqSummary().contains("Reported off"))
        fun summary(end: CustomEq?) = first.finish(8, "second", eq, end)
            .answer(MeterPlan.Answer.SECOND).revealed!!.last().eqSummary()
        assertTrue(summary(off).contains("changed"))
        assertTrue(summary(null).contains("verify"))
    }

    private val base = VolumeProof(9, 7, 1000, 81, -1, -1, -1, false)
    private val low = VolumeProof(9, 8, 2010, 46, 46, 46, 4, false)
    private val high = VolumeProof(9, 9, 3010, 61, 61, 61, 5, false)

    @Test fun fixedWaveformHasNoGainOvershootAndIsIdenticalOnBothSides() {
        assertThrows(IllegalArgumentException::class.java) { MeterPlan.tone(0) }
        for ((hz, db) in listOf(1000 to -42, 4000 to -42, 8000 to -42, 8000 to -48, 8000 to -60)) {
            val wave = MeterPlan.tone(hz, db)
            val limit = 10.0.pow(db / 20.0)
            assertEquals(48000 * 4 * 2, wave.size)
            var projection = 0.0
            repeat(wave.size / 2) { i ->
                val v = wave[2*i].toDouble()
                assertEquals(v, wave[2*i+1].toDouble(), 0.0)
                val envelope = minOf(i, 2400, wave.size/2 - i - 1) / 2400.0
                assertTrue(abs(v) <= limit * envelope + 1e-9)
                if (i in 48000 until 96000) projection += v * sin(2 * PI * hz * i / 48000)
            }
            assertEquals(limit, projection * 2 / 48000, 1e-9)
            // A six-sample cycle never reaches the analytic sine peak.
            if (hz == 8000) assertEquals(limit * sqrt(3.0) / 2, wave.max().toDouble(), 1e-9)
            if (db == -42) assertArrayEquals(wave, MeterPlan.tone(hz), 0f)
        }
    }

    @Test fun unsupportedFrequencyAndGainPairsAreRejected() {
        for ((hz, db) in listOf(1000 to -48, 4000 to -60, 2000 to -42, 8000 to -41,
            8000 to -49, 8000 to -61, 8000 to 0, 0 to 0)) {
            assertThrows(IllegalArgumentException::class.java) { MeterPlan.tone(hz, db) }
        }
    }

    @Test fun standardIsUnchangedAndEightReversesOnlyTheToneLevels() {
        for (pattern in listOf(Pattern.STANDARD, Pattern.EIGHT)) {
            assertEquals(5, pattern.blocksPerHalf)
            assertEquals(48_000 * 20, pattern.frames)
            assertEquals(listOf(9, 12), List(2, pattern::level))
        }
        assertEquals(listOf(0,1000,0,4000,0,0,4000,0,1000,0), List(10, Pattern.STANDARD::hz))
        assertEquals(listOf(0,-42,0,-42,0,0,-42,0,-42,0), List(10, Pattern.STANDARD::db))
        assertEquals(listOf(0,8000,0,8000,0,0,8000,0,8000,0), List(10, Pattern.EIGHT::hz))
        assertEquals(listOf(0,-42,0,-48,0,0,-48,0,-42,0), List(10, Pattern.EIGHT::db))
    }

    @Test fun modeAndOrdinaryHalvesUseIdenticalPcmVolumeAndTiming() {
        val plan = Pattern.MODE
        assertEquals(3, plan.blocksPerHalf)
        assertEquals(MeterPlan.RATE * 12, plan.frames)
        assertEquals(listOf(9,9), List(2, plan::level))
        assertEquals(listOf(0,8000,0,0,8000,0), List(6, plan::hz))
        assertEquals(listOf(0,-60,0,0,-60,0), List(6, plan::db))
        assertArrayEquals(MeterPlan.tone(plan.hz(1), plan.db(1)), MeterPlan.tone(plan.hz(4), plan.db(4)), 0f)
        val readings = MeterPlan.Readings(MeterSource.BANDS, plan)
        val r = MeterReading(3000, IntArray(16), IntArray(6))
        repeat(2) { half ->
            readings.add(half, 0, 3001, r)
            readings.add(half, MeterPlan.PERIOD + 960, 3020, r)
            readings.add(half, plan.frames - 1, 3000, r)
            readings.add(half, plan.frames, 3000, r)
        }
        assertEquals(4, readings.count())
        assertEquals(listOf("1,8000,9,0", "2,0,9,3999", "4,8000,9,0", "5,0,9,3999"),
            readings.csv().lines().drop(1).map { it.split(',').take(4).joinToString(",") })
    }

    @Test fun blindCoverageNeedsBothWindowsInEachToneAndQuietBlock() {
        val readings = MeterPlan.Readings(MeterSource.BANDS, Pattern.MODE)
        fun add(half: Int, block: Int, ms: Int, age: Long = 0) {
            val at = MeterPlan.PERIOD * block + (ms + age.toInt()) * 48
            val arrival = 12_000L * half + 4000L * block + ms
            readings.add(half, at, arrival + age, MeterReading(arrival, IntArray(16), IntArray(6)))
        }
        assertFalse(readings.settledHalf(0))
        repeat(2) { half ->
            repeat(3) { block ->
                add(half, block, 2699)
                add(half, block, 2700)
            }
            // A batch straddling the boundary does not represent either window.
            assertFalse(readings.settledHalf(half))
            repeat(3) { block ->
                add(half, block, 1599)
                add(half, block, 2300)
                add(half, block, 3099)
                add(half, block, 3800)
            }
            assertFalse(readings.settledHalf(half))
            add(half, 0, 1600)
            add(half, 0, 3100)
            add(half, 2, 2299)
            add(half, 2, 3799)
            assertFalse(readings.settledHalf(half))
            add(half, 1, 2299)
            add(half, 1, 3100, 201L)
            assertFalse(readings.settledHalf(half))
            add(half, 1, 3100, 200L)
            assertTrue(readings.settledHalf(half))
        }
    }

    @Test fun blindTailAbsorbsSlowOffInEitherOrderAndLeavesTheIdleGapIntact() = runBlocking {
        val end = 50_000L
        for (cleanup in listOf(25L, 750L, 1_500L, 1_600L)) {
            var clock = end + cleanup
            var checked = false
            MeterTail.await(end, { clock }, { clock += it }) {
                assertTrue(clock - (end + cleanup) >= 350L)
                clock += 35L // Verify the route and volume after release.
                checked = true
            }
            assertTrue(checked)
            assertEquals(end + 2_000L, clock)
            // After the second track, restoration has run before the timing guard.
            clock = end + cleanup + 400L
            MeterTail.await(end, { clock }, { clock += it })
            assertEquals(end + 2_000L, clock)
        }
    }

    @Test fun blindTailRejectsLateCleanupRechecksAndWakeupsAndHonorsStop() {
        fun runGap(cleanup: Long, recheck: Long = 0, late: Long = 0) = runBlocking {
            var clock = cleanup
            MeterTail.await(0, { clock }, { clock += it + late }) { clock += recheck }
        }
        assertThrows(IllegalStateException::class.java) { runGap(1_651) } // No room for idle gap.
        assertThrows(IllegalStateException::class.java) { runGap(200, recheck = 251) }
        assertThrows(IllegalStateException::class.java) { runGap(200, late = 51) }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { MeterTail.await(0, { 2_001L }, { fail("Already late") }) }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                MeterTail.await(0, { 0L }, { throw CancellationException("Stop") }) {
                    fail("Do not restart a cancelled comparison")
                }
            }
        }
    }

    @Test fun blindPrefixIncludesSetupWaitsAndNeverShiftsToneOnset() {
        val lead = MeterPlan.BLIND_LEAD_IN
        val chunk = MeterPlan.CHUNK
        for (setup in listOf(0, 24_000, 61_777, lead - chunk, lead - 1, lead)) {
            var queued = setup
            while (queued < lead) {
                val count = MeterPlan.leadInWriteFrames(queued)
                assertTrue(count in 1..minOf(chunk, lead - queued))
                queued += minOf(count, 307) // Simulate partial writes.
            }
            assertEquals(0, MeterPlan.leadInWriteFrames(queued))
            assertTrue(MeterPlan.blindReady(queued, queued - chunk, 0))
            assertEquals(336_000, queued + MeterPlan.PERIOD)
        }
        assertEquals(0, MeterPlan.leadInWriteFrames(lead + 1))
        assertFalse(MeterPlan.blindReady(lead - 1, 0, 0))
        assertFalse(MeterPlan.blindReady(lead + 1, 0, 0))
        assertFalse(MeterPlan.blindReady(lead, lead - chunk + 1, 0))
        assertFalse(MeterPlan.blindReady(lead, lead, 0))
        assertFalse(MeterPlan.blindReady(lead, lead - chunk, 1))
    }

    @Test fun partialSilentWritesNeverSkipTheStartOfTheNextTone() {
        val period = MeterPlan.PERIOD
        val chunk = MeterPlan.CHUNK
        assertEquals(0, MeterPlan.writeFrames(0, 0))
        assertEquals(17, MeterPlan.writeFrames(0, 17))
        assertEquals(chunk, MeterPlan.writeFrames(period, period))
        assertEquals(1, MeterPlan.writeFrames(period - 1, chunk))
        // A short write by Android can leave any number of frames before the boundary.
        for (edge in 1..5) {
            val boundary = edge * period
            for (remaining in 1..chunk) {
                assertEquals(remaining, MeterPlan.writeFrames(boundary - remaining, chunk))
                assertEquals(chunk, MeterPlan.writeFrames(boundary, chunk))
            }
        }
    }

    @Test fun blindSeriesRequiresSeparateSessionsAndWithholdsBothOrdersUntilAnswered() {
        for (order in 0..1) {
            val start = MeterPlan.BlindTrials("pair", order)
            assertFalse(start.ready(0))
            assertTrue(start.ready(10))
            assertEquals(order, start.modeHalf(10))
            assertThrows(IllegalStateException::class.java) { start.answer(MeterPlan.Answer.SAME) }
            val waiting = start.finish(10, "first")
            assertTrue(waiting.awaitingAnswer)
            assertNull(waiting.revealed)
            assertFalse(waiting.ready(11))
            val second = waiting.answer(MeterPlan.Answer.FIRST)
            assertFalse(second.ready(10))
            assertThrows(IllegalStateException::class.java) { second.finish(10, "repeated") }
            assertThrows(IllegalStateException::class.java) { second.answer(MeterPlan.Answer.SECOND) }
            assertNull(second.revealed)
            assertEquals(2, second.number)
            assertEquals(1 - order, second.modeHalf(11))
            val almost = second.finish(11, "second")
            assertNull(almost.revealed)
            val done = almost.answer(MeterPlan.Answer.SECOND)
            assertFalse(done.ready(12))
            val results = checkNotNull(done.revealed)
            assertEquals(listOf("first", "second"), results.map { it.csv })
            assertEquals(listOf(order, 1 - order), results.map { it.modeHalf })
            assertTrue(results.all { it.louder() == if (order == 0) "Test mode" else "Ordinary playback" })
        }
    }

    @Test fun uncertainAndEqualResponsesNeverPickAWinner() {
        val start = MeterPlan.BlindTrials("pair")
        val first = start.finish(7, "first").answer(MeterPlan.Answer.SAME)
        val done = first.finish(8, "second").answer(MeterPlan.Answer.UNSURE)
        assertEquals(listOf("Same loudness", "Couldn’t tell"), done.revealed?.map { it.louder() })
    }

    @Test fun sampleTimeUsesPlaybackPositionAndExcludesTheTransition() {
        val rows = MeterPlan.Readings()
        val r = MeterReading(1234, IntArray(16) { it - 5 }, intArrayOf(43,72,48,255,64,3))
        rows.add(0, 480, 1254, r)
        rows.add(1, Pattern.STANDARD.frames, 1234, r)
        rows.add(0, 100000, 1435, r)
        rows.add(0, MeterPlan.PERIOD, 1254, r)
        rows.add(1, MeterPlan.PERIOD + 960, 1254, r)
        assertEquals(2, rows.count())
        assertEquals("0,0,9,3980,-5,-4,-3,-2,-1,0,1,2,3,4,5,6,7,8,9,10,43,72,48,255,64,3", rows.csv().lines()[1])
        assertTrue(rows.csv().lines()[2].startsWith("6,4000,12,0,"))
    }

    @Test fun roomAndPlaybackKeepFastReadingsSeparateAndRespectPhaseBoundaries() {
        val room = MeterPlan.Readings(MeterSource.FAST)
        val r = MeterReading(3000, intArrayOf(), intArrayOf(255, 3))
        for (ms in listOf(-1,0,5999,6000,11999,12000,17999,18000))
            room.addRoom(3000,r.copy(atMs = 3000L + ms))
        assertEquals(6,room.count())
        assertTrue(room.roomComplete())
        assertEquals("block,hz,level,ms,fast,flags",room.csv().lines().first())
        assertEquals("1,0,0,0,255,3",room.csv().lines()[3])
        val tones = MeterPlan.Readings(MeterSource.FAST)
        repeat(80) { tones.add(0,2400 * it,3000,r) }
        assertEquals(80,tones.count())
        assertFalse(tones.roomComplete())
        assertThrows(IllegalStateException::class.java) { MeterPlan.Readings().addRoom(3000,r) }
    }

    @Test fun onlyTwoReducedChecksAndTheOriginalRestorationArePossible() {
        val v = MeterVolume(base)
        assertThrows(IllegalStateException::class.java) { v.issue(12, base, 2000) }
        assertThrows(IllegalStateException::class.java) { v.issue(20, base, 2000) }
        v.issue(9, base, 2000)
        assertFalse(v.matches(base))
        assertTrue(v.confirm(low, 2100))
        assertTrue(v.matches(low))
        assertFalse(v.matches(low.copy(serial = 9)))
        v.issue(12, low, 3000)
        assertTrue(v.confirm(high, 3100))
        assertTrue(v.canRestore(high, 12))
        assertFalse(v.canRestore(high, 11))
        assertFalse(v.canRestore(high.copy(serial = 10), 12))
        assertFalse(v.canRestore(null, 12))
        assertThrows(IllegalStateException::class.java) { v.issue(9, high, 4000) }
    }

    @Test fun unpairedRepliesAndChangedOwnersNeverAuthorizeTones() {
        for (bad in listOf(base.copy(level = 77), base.copy(pending = true), base.copy(confirmedMs = 0)))
            assertThrows(IllegalArgumentException::class.java) { MeterVolume(bad) }
        val v = MeterVolume(base)
        v.issue(9, base, 2000)
        for (p in listOf(low.copy(label = -1), low.copy(serial = 9), low.copy(generation = 10),
            low.copy(accepted = 45), low.copy(level = 45), low.copy(request = 45),
            low.copy(pending = true), low.copy(confirmedMs = 1999), low.copy(confirmedMs = 2101)))
            assertFalse(v.confirm(p, 2100))
        assertTrue(v.canRestore(low.copy(pending = true), 9))
        assertFalse(v.canRestore(low.copy(generation = 10), 9))
        assertFalse(v.canRestore(low.copy(request = 45), 9))
        assertFalse(v.canRestore(low, null))
        assertTrue(v.confirm(low, 2100))
    }
}
