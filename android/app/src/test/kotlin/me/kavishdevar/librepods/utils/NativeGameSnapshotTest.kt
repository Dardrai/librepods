/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.utils.NativeGameModeController.AudioRecoveryResult
import org.junit.Assert.*
import org.junit.Test

class NativeGameSnapshotTest {
    @Test fun packetAcknowledgementDoesNotProveRestoration() {
        val source = snapshot().copyOf(86).apply {
            this[0] = 2; this[9] = 1; this[11] = 1
            this[79] = 1; this[80] = 0xcc18; this[81] = 0xee1c
        }
        assertFalse(NativeGameSnapshot.parse(source)!!.restored)
        source[81] = source[80]; source[82] = 1
        assertFalse(NativeGameSnapshot.parse(source)!!.restored)
        source[82] = 0; source[83] = 1
        assertFalse(NativeGameSnapshot.parse(source)!!.restored)
        source[83] = 0
        assertTrue(NativeGameSnapshot.parse(source)!!.restored)
        for (index in listOf(79, 82, 83, 84)) assertNull(NativeGameSnapshot.parse(source.copyOf().apply { this[index] = 2 }))
        source[80] = 65536
        assertNull(NativeGameSnapshot.parse(source))
    }
    private fun snapshot() = LongArray(79).apply {
        this[0] = 1; this[4] = 1; this[17] = 65535; this[31] = 65535; this[45] = 10
        this[61] = 1; this[71] = 10; this[72] = 10
    }

    @Test fun retiredPacketAclResolvesOnlyItsOwnDebtWithoutInventingReadback() {
        val source = snapshot().copyOf(86).apply {
            this[0] = 2; this[9] = 1; this[11] = 1
            this[79] = 1; this[80] = 0xcc18; this[81] = 0xee1c; this[85] = 3
        }
        val retired = NativeGameSnapshot.parse(source)!!
        assertFalse(retired.restorePending)
        assertTrue(retired.restored)
        assertEquals(0xcc18, retired.packetBaseline)
        assertEquals(0xee1c, retired.packetCurrent)
        assertTrue(retired.summary().contains("packetOwnerRetired=true"))
        // A stale owner alone, without the native retirement flags, cannot erase debt.
        for ((index, value) in listOf(13 to 1L, 82 to 1L, 83 to 1L, 84 to 1L, 85 to 0L, 85 to 7L)) {
            val unresolved = NativeGameSnapshot.parse(source.copyOf().apply { this[index] = value })!!
            assertTrue("debt index $index value $value", unresolved.restorePending)
            assertFalse("restored index $index value $value", unresolved.restored)
        }
        // Retirement cannot substitute for flush readback or clear an active lease/clock.
        for ((index, value) in listOf(2 to 1L, 9 to 0L, 11 to 0L, 12 to 96L, 56 to 1L, 57 to 1L, 72 to 9L)) {
            assertFalse("index $index", NativeGameSnapshot.parse(source.copyOf().apply { this[index] = value })!!.restored)
        }
        val legacy = source.copyOf(79).apply { this[0] = 1 }
        assertTrue(NativeGameSnapshot.parse(legacy)!!.restored)
        legacy[13] = 1
        assertFalse(NativeGameSnapshot.parse(legacy)!!.restored)
    }

    @Test fun versionThreeAddsPolicyAndAdvertisementWithoutDroppingPacketDebt() {
        val raw = snapshot().copyOf(88).apply { this[0] = 3; this[82] = 1 }
        for (flag in listOf(0L, 1L)) {
            raw[86] = flag
            raw[87] = 1L - flag
            val parsed = NativeGameSnapshot.parse(raw)!!
            assertEquals(flag == 1L, parsed.keepFlushBaseline)
            assertEquals(flag == 0L, parsed.shortMotionPublished)
            assertTrue(parsed.restorePending)
        }
        for (index in 86..87) assertNull(NativeGameSnapshot.parse(raw.copyOf().apply { this[index] = 2 }))
        assertNull(NativeGameSnapshot.parse(raw.copyOf(87)))
        val old = NativeGameSnapshot.parse(raw.copyOf(86).apply { this[0] = 2 })!!
        assertNull(old.keepFlushBaseline)
        assertFalse(old.shortMotionPublished)
        assertTrue(old.restorePending)
    }

    @Test fun fixedVersionAndBoundsAreRequired() {
        assertNotNull(NativeGameSnapshot.parse(snapshot()))
        assertNull(NativeGameSnapshot.parse(snapshot().copyOf(52)))
        assertNull(NativeGameSnapshot.parse(snapshot().copyOf(56)))
        for ((index, value) in listOf(0 to 2L, 1 to 2L, 3 to 12L, 4 to 4L, 7 to 8L,
                10 to 2048L, 35 to 64L, 36 to 256L, 45 to 8L, 46 to 501L, 5 to -1L,
                56 to 2L, 57 to 2L, 58 to -1L, 59 to -1L, 60 to -1L, 61 to 0L,
                62 to 7L, 63 to -1L, 64 to -1L, 65 to 256L, 71 to 8L, 72 to 12L, 73 to 501L)) {
            assertNull("index $index", NativeGameSnapshot.parse(snapshot().apply { this[index] = value }))
        }
    }

    @Test fun bufferTelemetryRequiresBothGapFieldsAndAcceptsOlderSnapshots() {
        assertNull(NativeGameSnapshot.parse(snapshot())!!.senderGapEndUs)
        val old = snapshot().copyOf(90).apply { this[0] = 4; this[88] = 500_000L; this[89] = 15_000L }
        assertNull(NativeGameSnapshot.parse(old)!!.senderGapEndUs)
        val source = snapshot().copyOf(91).apply { this[0] = 5 }
        assertNull(NativeGameSnapshot.parse(source)!!.senderGapEndUs)
        source[90] = 1L
        assertEquals(0L, NativeGameSnapshot.parse(source)!!.senderGapEndUs)
        source[88] = 500_000L
        assertNull(NativeGameSnapshot.parse(source))
        source[89] = 14_999L
        assertNull(NativeGameSnapshot.parse(source))
        source[89] = 15_000L
        assertEquals(15_000L, NativeGameSnapshot.parse(source)!!.senderGapUs)
        source[90] = 0L
        assertNull(NativeGameSnapshot.parse(source))
    }

    @Test fun expiredSourceTimeIsOptionalAndSeparateFromTheObservedSubmissionGap() {
        val source = snapshot().copyOf(92).apply { this[0] = 6; this[91] = 13 }
        assertEquals(13L, NativeGameSnapshot.parse(source)!!.expiredSourceUnits)
        assertNull(NativeGameSnapshot.parse(source)!!.senderGapEndUs)
        assertNull(NativeGameSnapshot.parse(source.copyOf(91)))
        assertNull(NativeGameSnapshot.parse(source.copyOf(91).apply { this[0] = 5 })!!.expiredSourceUnits)
        source[91] = -1
        assertNull(NativeGameSnapshot.parse(source)!!.expiredSourceUnits)
        source[91] = -2
        assertNull(NativeGameSnapshot.parse(source))
    }

    @Test fun completedCallCountIsOptionalAndCannotBeNegative() {
        val v6 = snapshot().copyOf(92).apply { this[0] = 6 }
        assertEquals(0L, NativeGameSnapshot.parse(v6)!!.scoResumes)
        val v7 = v6.copyOf(93).apply { this[0] = 7; this[92] = 3 }
        assertEquals(3L, NativeGameSnapshot.parse(v7)!!.scoResumes)
        assertNull(NativeGameSnapshot.parse(v7.copyOf(92)))
        v7[92] = -1
        assertNull(NativeGameSnapshot.parse(v7))
    }

    @Test fun negativeClockProgressIsPermittedAndInputIsCopied() {
        val source = snapshot().apply { this[47] = -480; this[76] = -480 }
        val parsed = NativeGameSnapshot.parse(source)!!
        source[1] = 1
        assertFalse(parsed.supported)
    }

    @Test fun writeAcknowledgementAloneCannotProveRestoration() {
        val source = snapshot().apply { this[9] = 1; this[10] = 0; this[11] = 1; this[12] = 0 }
        assertTrue(NativeGameSnapshot.parse(source)!!.restored)
        source[13] = 1
        assertFalse(NativeGameSnapshot.parse(source)!!.restored)
        source[13] = 0; source[11] = 0
        assertFalse(NativeGameSnapshot.parse(source)!!.restored)
        source[11] = 1; source[56] = 1
        assertFalse(NativeGameSnapshot.parse(source)!!.restored)
        source[56] = 0; source[57] = 1
        assertFalse(NativeGameSnapshot.parse(source)!!.restored)
        source[57] = 0; source[72] = 9
        assertFalse(NativeGameSnapshot.parse(source)!!.restored)
    }

    @Test fun stalePrepareBeforeAnyControllerOperationIsANoopRatherThanARestoration() {
        val source = snapshot().apply {
            this[1] = 1; this[3] = 9; this[4] = 3; this[5] = 29; this[6] = 7; this[7] = 3
            this[54] = 255; this[55] = 65535
        }
        val failed = NativeGameSnapshot.parse(source)!!
        assertTrue(failed.noControllerMutation)
        assertFalse(failed.restored)
        assertTrue(failed.summary().contains("restored=false noControllerMutation=true"))
        // A different operation/error, completed read, captured baseline, or clock activity
        // cannot use this narrow proof to discard potentially outstanding cleanup.
        for ((index, value) in listOf(1 to 0L, 2 to 1L, 3 to 10L, 4 to 1L, 5 to 0L, 6 to 0L,
                7 to 4L, 9 to 1L, 11 to 1L, 13 to 1L, 53 to 0xc27L, 54 to 0L, 55 to 64L,
                56 to 1L, 57 to 1L, 59 to 1L, 62 to 4L, 63 to 1L, 72 to 9L)) {
            assertFalse("index $index", NativeGameSnapshot.parse(source.copyOf().apply {
                this[index] = value
            })!!.noControllerMutation)
        }
    }

    @Test fun hostTupleRequiresExactSelectedPeerAndRoute() {
        val source = snapshot().apply {
            this[24] = 4; this[25] = 7; this[31] = 11; this[35] = 1
            for (i in 0..5) this[36 + i] = (i + 1).toLong()
        }
        val parsed = NativeGameSnapshot.parse(source)!!
        assertTrue(parsed.sameHost(byteArrayOf(1, 2, 3, 4, 5, 6)))
        assertFalse(parsed.sameHost(byteArrayOf(1, 2, 3, 4, 5, 7)))
        source[35] = 0
        assertFalse(NativeGameSnapshot.parse(source)!!.sameHost(parsed.peer))
    }

    @Test fun recoveryRequiresNewStartOnTheOriginalBluetoothChannel() {
        val source = snapshot().apply {
            this[1] = 1; this[24] = 4; this[25] = 7; this[26] = 100_000_000; this[31] = 11; this[35] = 7
            for (i in 0..5) this[36 + i] = (i + 1).toLong()
        }
        val before = NativeGameSnapshot.parse(source)!!
        val stopped = NativeGameSnapshot.parse(source.copyOf().apply { this[26] = 0; this[35] = 0 })!!
        assertTrue(stopped.sameMediaChannel(before))
        assertFalse(stopped.isFreshStartAfter(before))
        assertFalse(before.isFreshStartAfter(before))

        source[26] = 101_000_000
        assertTrue(NativeGameSnapshot.parse(source)!!.isFreshStartAfter(before))
        for ((index, value) in listOf(1 to 0L, 24 to 5L, 30 to 65L, 31 to 12L, 35 to 3L, 35 to 39L, 36 to 9L)) {
            val changed = NativeGameSnapshot.parse(source.copyOf().apply { this[index] = value })!!
            assertFalse("index $index value $value", changed.isFreshStartAfter(before))
        }
    }

    private inner class Restart {
        val peer = byteArrayOf(1, 2, 3, 4, 5, 6)
        var server = "original"
        var interruptions = 0
        var paused = false
        var resumed = false
        var queries = 0
        var admitRestart = true
        var staleStop = false
        var scoResumes = 0L

        fun report(started: Long, observed: Long) = NativeGameTransportClient.Reply(
            NativeGameTransportRules.OK, snapshot().copyOf(93).apply {
                this[0] = 7; this[92] = scoResumes
                this[1] = 1; this[24] = 4; this[25] = 7; this[26] = started * 1_000_000
                this[29] = observed * 1_000_000; this[30] = 64; this[31] = 11
                this[35] = if (started == 0L) 0L else 7L
                peer.forEachIndexed { index, byte -> this[36 + index] = byte.toLong() }
            }, server)

        suspend fun run(change: Restart.(Int) -> Unit = {}): AudioRecoveryResult {
            val epoch = interruptions
            return restartVerifiedAudio(peer, 110_000_000, query = {
                change(++queries)
                when (queries) {
                    1 -> report(100, 110)
                    2 -> report(0, if (staleStop) 110 else 200)
                    3 -> if (staleStop) report(0, 200) else report(150, 210)
                    4 -> report(220, 230)
                    else -> error("Unexpected query")
                }
            }, ownsServer = { it == server }, restartPlayback = { current, awaitSuspend ->
                paused = current()
                if (paused) awaitSuspend()
                resumed = paused && current()
                resumed
            }, preflight = { sample, process ->
                assertEquals(100L, sample.startedMs)
                assertEquals("original", process)
                admitRestart
            }, routeCurrent = { interruptions == epoch })
        }
    }

    @Test fun restartWaitsForStartAfterObservedStop() = runBlocking {
        val route = Restart()
        assertEquals(AudioRecoveryResult.RESTARTED, route.run())
        assertEquals(4, route.queries)
        assertTrue(route.resumed)
    }

    @Test fun clearingStreamingWithoutANewHostObservationCannotResumePlayback() = runBlocking {
        val route = Restart().apply { staleStop = true }
        assertEquals(AudioRecoveryResult.RESTARTED, route.run {
            if (it == 3) assertFalse(resumed)
        })
    }

    @Test fun restartRechecksTheFreshRouteBeforePausingPlayback() = runBlocking {
        val route = Restart()
        assertEquals(AudioRecoveryResult.NOT_AVAILABLE, route.run { admitRestart = false })
        assertEquals(1, route.queries)
        assertFalse(route.paused)
        assertFalse(route.resumed)
    }

    @Test fun callBetweenRestartQueriesInvalidatesThePlaybackCycle() = runBlocking {
        for (stage in listOf(2, 4)) {
            val route = Restart()
            val result = route.run { if (it == stage) scoResumes++ }
            assertEquals(AudioRecoveryResult.UNCONFIRMED, result)
            assertTrue(route.paused)
            assertEquals(stage == 4, route.resumed)
        }
    }

    @Test fun restartedBluetoothProcessCannotReuseTheSameChannelToResume() = runBlocking {
        val route = Restart()
        assertEquals(AudioRecoveryResult.UNCONFIRMED, route.run { if (it == 2) server = "replacement" })
        assertTrue(route.paused)
        assertFalse(route.resumed)
    }

    @Test fun handoverDuringAnyStatusQueryInvalidatesTheRestart() = runBlocking {
        for (stage in listOf(1, 2, 4)) {
            val route = Restart()
            val result = route.run { if (it == stage) interruptions++ }
            assertEquals(if (stage == 1) AudioRecoveryResult.NOT_AVAILABLE else AudioRecoveryResult.UNCONFIRMED, result)
            assertEquals(stage > 1, route.paused)
            assertEquals(stage == 4, route.resumed)
        }
    }

    @Test fun ownedClockTokenNeverReusesGlobalClockCompletion() {
        val source = snapshot().apply {
            this[43] = 4; this[44] = 900 // A previous/unrelated encoder clock completed.
            this[56] = 1; this[57] = 1; this[59] = 7
        }
        val queued = NativeGameSnapshot.parse(source)!!
        assertTrue(queued.clockAvailable)
        assertTrue(queued.clockPending)
        assertEquals(7L, queued.clockRequestSerial)
        assertEquals(0, queued.clockPhase)
        assertEquals(0L, queued.clockSerial)
        source[57] = 0; source[62] = 4; source[63] = 901; source[64] = 5
        source[72] = 10; source[73] = 90
        val complete = NativeGameSnapshot.parse(source)!!
        assertEquals(7L, complete.clockRequestSerial)
        assertEquals(901L, complete.clockSerial)
        assertEquals(5L, complete.clockEncoderGeneration)
        assertEquals(10, complete.clockInterval)
    }

    @Test fun requestAndClockOwnersAreIndependentImmutableTuples() {
        val source = snapshot().apply {
            this[15] = 4; this[16] = 5; this[17] = 11
            this[26] = 123_000_000; this[28] = 124_000_000
            this[29] = 125_000_000; this[58] = 126_000_000
            for (i in 0..5) { this[18 + i] = (i + 1).toLong(); this[65 + i] = (i + 10).toLong() }
        }
        val parsed = NativeGameSnapshot.parse(source)!!
        assertEquals(4L, parsed.requestMediaGeneration)
        assertEquals(5L, parsed.requestEncoderGeneration)
        assertEquals(11, parsed.requestAclHandle)
        assertEquals(123L, parsed.startedMs)
        assertEquals(124L, parsed.delayReceivedMs)
        assertEquals(125L, parsed.observedMs)
        assertEquals(126L, parsed.leaseDeadlineMs)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), parsed.requestPeer)
        assertArrayEquals(byteArrayOf(10, 11, 12, 13, 14, 15), parsed.clockPeer)
        parsed.requestPeer[0] = 99; parsed.clockPeer[0] = 99
        assertEquals(1, parsed.requestPeer[0].toInt())
        assertEquals(10, parsed.clockPeer[0].toInt())
    }

    @Test fun summaryExplainsStreamingWithoutTimingAndExcludesPeerIdentifiers() {
        val source = snapshot().apply {
            this[24] = 12; this[25] = 15; this[35] = 15; this[43] = 1
            for (i in 0..5) this[36 + i] = (160 + i).toLong()
        }
        val summary = NativeGameSnapshot.parse(source)!!.summary()
        assertTrue(summary.contains("streaming=true"))
        assertTrue(summary.contains("hostFlags=15 reporting=true delayValid=false encoderReady=true"))
        assertTrue(summary.contains("clockAvailable=true mediaGeneration=12 encoderGeneration=15"))
        assertTrue(summary.contains("delay=0 delaySerial=0"))
        assertFalse(summary.contains("peer", ignoreCase = true))
        assertFalse(summary.contains("160"))
        assertFalse(summary.contains("a0", ignoreCase = true))
    }

    @Test fun summaryDistinguishesRawDebtAndHistoricalOwnerWithoutIdentifiers() {
        val source = snapshot().copyOf(86).apply {
            this[0] = 2; this[4] = 3; this[6] = 987654321
            this[15] = 4; this[16] = 5; this[17] = 11
            this[24] = 6; this[25] = 7; this[31] = 12
            this[43] = 4; this[44] = 900; this[45] = 10
            this[79] = 1; this[80] = 0xcc18; this[81] = 0xee1c; this[85] = 7
            for (i in 0..5) { this[18 + i] = 160 + i.toLong(); this[36 + i] = 170 + i.toLong() }
        }
        val summary = NativeGameSnapshot.parse(source)!!.summary()
        assertTrue(summary.contains("restorePending=true"))
        assertTrue(summary.contains("snapshotVersion=2 operation=3 nativeRestorePending=0 cancelled=false"))
        assertTrue(summary.contains("requestMediaGeneration=4 requestEncoderGeneration=5 requestAclHandle=11 aclHandle=12"))
        assertTrue(summary.contains("packetBaselineKnown=true packetReady=0 packetError=7"))
        assertTrue(summary.contains("globalClockPhase=4 globalClockSerial=900 globalClockInterval=10"))
        assertFalse(summary.contains("987654321"))
        assertFalse(summary.contains("peer", ignoreCase = true))
        assertFalse(summary.contains("160"))
        assertFalse(summary.contains("170"))
        val legacy = NativeGameSnapshot.parse(snapshot())!!.summary()
        assertTrue(legacy.contains("packetReady=null packetError=null"))
    }
}
