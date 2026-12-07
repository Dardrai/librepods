/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils
import org.junit.Assert.*
import org.junit.Test
class NativeGameModePolicyTest {
    private val peer = listOf(1,2,3,4,5,6)
    private val owner = NativeGameModePolicy.Owner(peer, 3, 4)
    private val host = NativeGameModePolicy.Host(peer, 3, 1000, 2, 1500, 1500, true, true, true, true, true, false)
    @Test fun receiverTargetPreferenceHonorsTheRangeOrUsesTheBuildDefault() {
        assertEquals(15, NativeGameModePolicy.configuredTargetMs(15))
        assertEquals(60, NativeGameModePolicy.configuredTargetMs(60))
        for (invalid in listOf(14, 61, 150, null))
            assertEquals(me.kavishdevar.librepods.BuildConfig.GAME_RECEIVER_TARGET_MS,
                NativeGameModePolicy.configuredTargetMs(invalid))
    }
    @Test fun missingControllerFlushKeepsApplyUnavailableWithoutPreventingOwnedCleanup() {
        assertFalse(NativeGameModePolicy.canApply(owner,4,host.copy(flushReady=false),1500))
        assertTrue(NativeGameModePolicy.canRestore(owner,4,host.copy(flushReady=false)))
    }
    @Test fun originalOwnerCleanupSurvivesPauseScoAndMissingEncoderButNeverChangesSession() {
        val stopped = host.copy(streaming=false, encoderReady=false, clockReady=false,
            flushReady=false, scoOrMicrophone=true)
        assertTrue(NativeGameModePolicy.canRestore(owner,4,stopped))
        assertFalse(NativeGameModePolicy.canApply(owner,4,stopped,1600))
        assertFalse(NativeGameModePolicy.canRestore(owner,5,stopped))
        assertFalse(NativeGameModePolicy.canRestore(owner,4,stopped.copy(mediaGeneration=99)))
        assertTrue(NativeGameModePolicy.freshRestoreReport(owner,4,stopped,1,1400,1600))
        assertFalse(NativeGameModePolicy.freshRestoreReport(owner,4,stopped,2,1400,1600))
    }
    @Test fun startSessionPeerAndScoGuardsCannotBeBypassedByAnEncoderBeingReady() {
        assertFalse(NativeGameModePolicy.canApply(owner,4,host,1499))
        assertTrue(NativeGameModePolicy.canApply(owner,4,host,1500))
        assertFalse(NativeGameModePolicy.canApply(owner,5,host,1500))
        assertFalse(NativeGameModePolicy.canRestore(owner,4,host.copy(peer=peer.reversed())))
        assertFalse(NativeGameModePolicy.canApply(owner,4,host.copy(scoOrMicrophone=true),1500))
    }
    @Test fun onlyFreshSameOwnerDelayReportsWithinTheDeadlineCanDriveTheClock() {
        assertFalse(NativeGameModePolicy.freshReport(owner,4,host,2,1400,1600))
        assertTrue(NativeGameModePolicy.freshReport(owner,4,host,1,1400,1600))
        assertFalse(NativeGameModePolicy.freshReport(owner,4,host,1,1600,1700))
        assertTrue(NativeGameModePolicy.freshReport(owner,4,host,1,1400,3401))
        val late = host.copy(delayReceivedMs = 3400, delayReceivedNs = 3_400_000_001)
        assertFalse(NativeGameModePolicy.freshReport(owner,4,late,1,1400,3401))
        assertFalse(NativeGameModePolicy.freshReport(owner,4,host,1,1400,1499))
        assertFalse(NativeGameModePolicy.freshReport(owner,4,host.copy(delayTenths=0),1,1400,1600))
    }
    @Test fun exactGameTargetIsAdmittedButLowerAndInvalidReportsAreNot() {
        val target = host.copy(delayTenths = 600)
        assertTrue(NativeGameModePolicy.canApply(owner,4,target,1500))
        for (delay in listOf(1, 599, 65535))
            assertFalse(NativeGameModePolicy.canApply(owner,4,target.copy(delayTenths = delay),1500))
        assertFalse(NativeGameModePolicy.canApply(owner,5,target,1500))
        assertFalse(NativeGameModePolicy.canApply(owner,4,target.copy(mediaGeneration = 99),1500))
        assertFalse(NativeGameModePolicy.canApply(owner,4,target.copy(streaming = false),1500))
        assertFalse(NativeGameModePolicy.canApply(owner,4,target.copy(scoOrMicrophone = true),1500))
        assertFalse(NativeGameModePolicy.canApply(owner,4,target.copy(flushReady = false),1500))
        assertFalse(NativeGameModePolicy.canApply(owner,4,target.copy(clockReady = false),1500))
        assertFalse(NativeGameModePolicy.canApply(owner,4,target,1499))
        assertEquals(NativeGameModePolicy.Clock(10,0),NativeGameModePolicy.clock(600,60))
    }
    @Test fun clockUsesPostWriteReportAndTheExplicit150RestoreException() {
        assertEquals(NativeGameModePolicy.Clock(9,22),NativeGameModePolicy.clock(280,60))
        assertEquals(NativeGameModePolicy.Clock(9,60),NativeGameModePolicy.clock(900,150))
        assertEquals(NativeGameModePolicy.Clock(11,80),NativeGameModePolicy.clock(1500,60))
        assertEquals(NativeGameModePolicy.Clock(10,0),NativeGameModePolicy.clock(1500,150))
        assertNull(NativeGameModePolicy.clock(65535,60))
        assertNull(NativeGameModePolicy.clock(1500,14))
    }
    @Test fun lowerTargetUsesTheSameReportAndClockGuards() {
        val baseline = host.copy(delayTenths = 450)
        assertFalse(NativeGameModePolicy.canApply(owner, 4, baseline, 1500))
        assertTrue(NativeGameModePolicy.canApply(owner, 4, baseline, 1500, targetMs = 45))
        assertFalse(NativeGameModePolicy.canApply(owner, 4, baseline.copy(delayTenths = 449), 1500, targetMs = 45))
        assertEquals(NativeGameModePolicy.Clock(9, 7), NativeGameModePolicy.clock(280, 45))
    }
    @Test fun onlyTheFifteenMillisecondTargetSkipsTheSenderDrain() {
        for (delay in listOf(150, 160, 1210, 1360, 1480, 5259, 5260, 65534))
            assertEquals(NativeGameModePolicy.Clock(10, 0), NativeGameModePolicy.clock(delay, 15))
        assertEquals(NativeGameModePolicy.Clock(9, 1), NativeGameModePolicy.clock(140, 15))
        assertEquals(NativeGameModePolicy.Clock(11, 113), NativeGameModePolicy.clock(1480, 25))
        assertEquals(NativeGameModePolicy.Clock(11, 125), NativeGameModePolicy.clock(2750, 150))
        for (invalid in listOf(0, 65535, -1))
            assertNull(NativeGameModePolicy.clock(invalid, 15))
        // The 500 ms cap still bounds finite work at every other target and on restore.
        assertEquals(NativeGameModePolicy.Clock(11, 500), NativeGameModePolicy.clock(5700, 60))
        assertNull(NativeGameModePolicy.clock(5710, 60))
        assertEquals(NativeGameModePolicy.Clock(11, 500), NativeGameModePolicy.clock(6500, 150))
        assertNull(NativeGameModePolicy.clock(6510, 150))
        assertNull(NativeGameModePolicy.clock(65534, 25))
    }
    @Test fun anOldLowReportCanReenterButCannotConfirmTheNewReceiverTarget() {
        val low = host.copy(delayTenths = 150, delayReceivedMs = 1500, delayReceivedNs = 1_500_000_000L)
        for (target in NativeGameModePolicy.TARGET_RANGE_MS) {
            assertFalse(NativeGameModePolicy.canApply(owner, 4, low.copy(delayTenths = 70), 3500, target))
            assertTrue(NativeGameModePolicy.canApply(owner, 4, low.copy(delayTenths = 70), 3501, target))
        }
        assertFalse(NativeGameModePolicy.freshReport(owner, 4, low, 1, 3501, 3600))
        assertFalse(NativeGameModePolicy.canApply(owner, 4, low.copy(delayTenths = 65535), 3501, targetMs = 25))
    }
    @Test fun fifteenMillisecondRequestWaitsForAnExpiredValidLowReport() {
        val low = host.copy(delayTenths = 70)
        // A report may come from the current Start or survive a later Start on the same connection.
        for (start in listOf(1000L, 2000L)) {
            val route = low.copy(startedMs = start)
            assertFalse(NativeGameModePolicy.canApply(owner, 4, route, 3500, targetMs = 15))
            assertTrue(NativeGameModePolicy.canApply(owner, 4, route, 3501, targetMs = 15))
            assertFalse(NativeGameModePolicy.canApply(owner, 5, route, 3501, targetMs = 15))
        }
        for (invalid in listOf(low.copy(delaySerial = 0), low.copy(delayReceivedMs = 0),
            low.copy(delayReceivedMs = 4000), low.copy(delayTenths = 65535)))
            assertFalse(NativeGameModePolicy.canApply(owner, 4, invalid, 3501, targetMs = 15))
    }
    @Test fun unreportedSessionCanPrepareButCannotDriveAClockWithoutFreshTiming() {
        val missing = host.copy(delaySerial = 0, delayReceivedMs = 0, delayReceivedNs = 0, delayTenths = 0)
        assertTrue(NativeGameModePolicy.canApply(owner, 4, missing, 1500))
        assertFalse(NativeGameModePolicy.freshReport(owner, 4, missing, 0, 1400, 1600))
        for (invalid in listOf(missing.copy(reporting = false), missing.copy(delayTenths = 65535),
            missing.copy(streaming = false), missing.copy(scoOrMicrophone = true),
            missing.copy(encoderReady = false), missing.copy(clockReady = false)))
            assertFalse(NativeGameModePolicy.canApply(owner, 4, invalid, 1500))
        assertFalse(NativeGameModePolicy.canApply(owner, 5, missing, 1500))
    }
    @Test fun historicalZeroTimingCanPrepareButStillNeedsFreshValidOwnedTiming() {
        val zero = host.copy(delayTenths = 0)
        assertTrue(NativeGameModePolicy.canApply(owner, 4, zero, 1500))
        assertFalse(NativeGameModePolicy.freshReport(owner, 4, zero, 1, 1400, 1600))
        assertNull(NativeGameModePolicy.clock(0, 60))
        for (invalid in listOf(zero.copy(reporting = false), zero.copy(encoderReady = false),
            zero.copy(flushReady = false), zero.copy(clockReady = false), zero.copy(streaming = false),
            zero.copy(scoOrMicrophone = true), zero.copy(peer = peer.reversed()), zero.copy(mediaGeneration = 99)))
            assertFalse(NativeGameModePolicy.canApply(owner, 4, invalid, 1500))
        assertFalse(NativeGameModePolicy.canApply(owner, 5, zero, 1500))
        assertFalse(NativeGameModePolicy.canApply(owner, 4, zero, 1499))
    }
    @Test fun sameMillisecondPrewriteReportCannotConfirmEitherTarget() {
        val boundary = 1_500_000_500L
        val before = host.copy(delayReceivedMs = 1500, delayReceivedNs = boundary - 1)
        val after = before.copy(delayReceivedNs = boundary + 1)
        assertFalse(NativeGameModePolicy.freshReport(owner,4,before,1,1500,1600,boundary))
        assertFalse(NativeGameModePolicy.freshRestoreReport(owner,4,before,1,1500,1600,boundary))
        assertTrue(NativeGameModePolicy.freshReport(owner,4,after,1,1500,1600,boundary))
        assertTrue(NativeGameModePolicy.freshRestoreReport(owner,4,after,1,1500,1600,boundary))
    }
}
