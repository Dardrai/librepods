/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata
import org.junit.Assert.*
import org.junit.Test

class NativeGameModeEngineTest {
    @Test fun effectiveNativeFlushPolicyOverridesTheLegacyBuildDefault() {
        val receipt = Fixture().value.copy(baselineKnown = true, baseline = 320, currentKnown = true, current = 96)
        assertTrue(receipt.copy(keepFlushBaseline = false).hasExpectedFlush(true))
        assertFalse(receipt.copy(keepFlushBaseline = true).hasExpectedFlush(false))
        assertTrue(receipt.copy(current = 320, keepFlushBaseline = true).hasExpectedFlush(false))
        assertFalse(receipt.copy(current = 320, keepFlushBaseline = false).hasExpectedFlush(true))
        assertFalse(receipt.hasExpectedFlush(true))
        assertTrue(receipt.hasExpectedFlush(false))
    }

    @Test fun shortMotionCapabilityFollowsTheConnectedControlSessionWithGameModeOff() = runBlocking {
        val f = Fixture()
        f.value = f.value.copy(shortMotionPublished = true)
        assertTrue(f.step(desired = false).shortMotionPublished)
        assertFalse(f.engine.tick(false, true, false, null).shortMotionPublished)
        f.snapshotAvailable = false
        assertFalse(f.step(desired = false).shortMotionPublished)
        assertTrue(f.effects.isEmpty())
    }

    @Test fun regainingEligibilityWhileOffRechecksSupportOnceOnTheSameControlSession() = runBlocking {
        val f = Fixture()
        f.value = f.value.copy(shortMotionPublished = true)
        assertTrue(f.step(desired = false).available)
        assertFalse(f.step(desired = false, eligible = false).available)
        f.snapshotAvailable = false
        assertFalse(f.step(desired = false).shortMotionPublished)
        f.snapshotAvailable = true
        assertTrue(f.step(desired = false).available)
        repeat(5) { assertTrue(f.step(desired = false).shortMotionPublished) }
        assertEquals(3, f.queries)
        assertTrue(f.effects.isEmpty())
    }

    private class Fixture(private val keepFlushBaseline: Boolean = false,
        val gameTargetMs: Int = NativeGameModePolicy.DEFAULT_TARGET_MS) : NativeGameModePorts {
        val peer = listOf(1, 2, 3, 4, 5, 6)
        var prefills = 0
        var control = GameControlOwner(peer, 4, Any())
        var now = 1000L
        var value = GameNativeReceipt(NativeGameModePolicy.Host(peer, 7, 0, 1, 900, 1500,
            true, true, true, true, true, false), supported = true, encoderGeneration = 9, acl = 64, clockSettled = true)
        val effects = mutableListOf<String>()
        val clocks = mutableListOf<NativeGameModePolicy.Clock>()
        val dirtyBeforeWrites = mutableListOf<Boolean>()
        var failTarget = false
        var targetResult: ((Int) -> GameTargetWrite)? = null
        var request = 20L
        var queries = 0
        var snapshotAvailable = true
        var originalBaseline = 320
        var refusePrepare = false
        var refuseRestoreClock = false
        var failPrepareBeforeController = false
        var savedRestore: NativeGameRestoreRecord? = null
        var failJournal = false
        var replacedWritePossible = true
        var cancelDuringReplacement = false
        val engine = NativeGameModeEngine(this, keepFlushBaseline, gameTargetMs)
        override fun nowMs() = now
        override fun owns(owner: GameControlOwner) = sameGameControl(owner, control)
        override suspend fun snapshot(heartbeat: GameNativeHold?): GameNativeReceipt? {
            queries++
            if (heartbeat != null && heartbeat.server == value.server) effects += "heartbeat:${heartbeat.serial}"
            return value.takeIf { snapshotAvailable }
        }
        override suspend fun prepare(owner: GameControlOwner, route: GameNativeReceipt,
            recovering: NativeGameRestoreRecord?): GameNativeReceipt {
            if (recovering != null) {
                assertEquals(savedRestore, recovering)
                assertTrue(recovering.canRestoreReceiver(route))
            }
            effects += "prepare"
            if (refusePrepare) return value.copy(submittedSerial = 0)
            val target = if (keepFlushBaseline) originalBaseline else 96
            val serial = if (recovering != null) maxOf(value.serial, recovering.serial) + 1 else 12L
            value = value.copy(serial = serial, submittedSerial = serial, phase = 11, holding = true,
                baselineKnown = true, baseline = originalBaseline, currentKnown = true, current = target,
                restorePending = originalBaseline != target,
                requestPeer = owner.peer, requestMedia = route.host.mediaGeneration,
                requestEncoder = route.encoderGeneration, requestAcl = route.acl, noControllerMutation = false)
            if (failPrepareBeforeController) value = unchangedPrepare(value)
            return value
        }
        fun unchangedPrepare(receipt: GameNativeReceipt = value) = receipt.copy(phase = 9, busy = false,
            holding = false, baselineKnown = false, currentKnown = false, restorePending = false,
            clockRequest = 0, clockPending = false, clockPhase = 0, clockSerial = 0, clockInterval = 10,
            noControllerMutation = true)
        override suspend fun target(owner: GameControlOwner, route: GameNativeReceipt,
            serial: Long, targetMs: Int, prefill: Boolean): GameTargetWrite {
            if (prefill) {
                prefills++
                assertEquals(150, targetMs)
                assertTrue(value.holding && route.sameReceiverRoute(value))
            }
            effects += "target:$targetMs"
            if (value.server != null && targetMs != NativeGameModePolicy.RESTORE_TARGET_MS)
                assertEquals(value.serial, savedRestore?.serial)
            dirtyBeforeWrites += engine.remoteRestorePending
            return targetResult?.invoke(targetMs) ?: GameTargetWrite(!failTarget, now, preflight = value)
        }
        override suspend fun receiverRestoreRecord(peer: List<Int>) = savedRestore?.takeIf { it.peer == peer }
        override suspend fun rememberReceiverWrite(record: NativeGameRestoreRecord,
            replacing: NativeGameRestoreRecord?): Boolean {
            if (failJournal) return false
            if (replacing != null) assertEquals(savedRestore, replacing)
            savedRestore = record
            return true
        }
        override suspend fun forgetReceiverWrite(record: NativeGameRestoreRecord) {
            if (savedRestore == record) savedRestore = null
        }
        override suspend fun restoreReplacedReceiver(owner: GameControlOwner,
            record: NativeGameRestoreRecord, route: GameNativeReceipt): GameTargetWrite {
            assertEquals(record.peer, owner.peer)
            assertTrue(route.sameReceiverRoute(value))
            effects += "replace:150"
            if (cancelDuringReplacement) throw kotlinx.coroutines.CancellationException("Interrupted restore")
            return GameTargetWrite(replacedWritePossible, now, mayHaveReachedRemote = replacedWritePossible,
                preflight = value)
        }
        fun enableJournal() {
            value = value.copy(server = "01234567-89ab-cdef-0123-456789abcdef", lease = 7,
                operation = 3, routeValid = true, mediaCid = 70, startedNs = 500, clockSettled = true)
        }
        override suspend fun beginClock(serial: Long, owner: GameControlOwner, route: GameNativeReceipt,
            clock: NativeGameModePolicy.Clock, restoring: Boolean): GameNativeReceipt {
            effects += "clock:$serial"
            clocks += clock
            if (restoring && refuseRestoreClock) return value.copy(clockRequest = 0)
            value = value.copy(clockRequest = ++request, clockPending = true)
            return value
        }
        override suspend fun cancelClock(hold: GameNativeHold): GameNativeReceipt {
            effects += "cancel:${hold.serial}"
            value = value.copy(clockPending = false, clockInterval = 10,
                clockPhase = if (value.clockPhase in 2..3) 5 else value.clockPhase)
            return value
        }
        override suspend fun restore(hold: GameNativeHold): GameNativeReceipt {
            effects += "restore:${hold.serial}"
            value = value.copy(phase = 8, holding = false, busy = false,
                currentKnown = true, current = value.baseline, restorePending = false)
            return value
        }
        fun report(delayTenths: Int) {
            value = value.copy(host = value.host.copy(delaySerial = value.host.delaySerial + 1,
                delayReceivedMs = now, delayReceivedNs = now * 1_000_000, delayTenths = delayTenths))
        }
        fun completeClock() {
            value = value.copy(clockPending = false, clockPhase = 4, clockSerial = value.clockSerial + 1,
                clockEncoder = value.encoderGeneration, clockPeer = peer, clockInterval = 10)
        }
        suspend fun step(desired: Boolean = true, blocked: Boolean = false,
            eligible: Boolean = true, targetMs: Int = gameTargetMs,
            adaptive: Boolean = false): NativeGameModeController.State {
            now += 100
            return engine.tick(desired, eligible, blocked, control, targetMs, adaptive)
        }
        suspend fun start(): NativeGameModeController.State {
            assertFalse(step().active)
            assertFalse(step().active)
            report(280)
            assertFalse(step().active)
            completeClock()
            return step()
        }
    }

    private fun Fixture.freshStart() {
        now += 30_000
        value = value.copy(startedNs = now * 1_000_000, routeValid = true,
            host = value.host.copy(streaming = true, encoderReady = true, startedMs = now))
    }

    private suspend fun Fixture.awaitNormal() {
        repeat(6) { assertFalse(step().active) } // 500 ms of media + verified hold
        assertEquals("target:150", effects.last())
        assertTrue(engine.remoteRestorePending)
    }

    private suspend fun Fixture.acceptFullBufferAfterOffProbe() {
        step(desired = false)
        step(); step()
        assertEquals("target:150", effects.last())
        report(1500)
        repeat(6) { assertFalse(step().active) }
        assertEquals("target:$gameTargetMs", effects.last())
        effects.clear() // The caller counts subsequent Off attempts.
    }

    private suspend fun Fixture.pauseAndResume() {
        step(); step(); report(1500)
        assertTrue(step().active)
        value = value.copy(holding = false, encoderGeneration = 10, startedNs = 0, routeValid = false,
            host = value.host.copy(streaming = false, encoderReady = false, startedMs = 0))
        step(); step()
        effects.clear()
        clocks.clear()
        freshStart()
    }

    @Test fun longPauseRebuildsNormalBeforeEverySelectedGameTarget() = runBlocking {
        for (target in listOf(15, 30, 60)) {
            val f = Fixture(gameTargetMs = target).apply { enableJournal(); pauseAndResume() }
            f.report(1500) // From the new Start, but before the new write.
            f.awaitNormal()
            val resumed = f.savedRestore!!
            assertEquals(13L, resumed.serial)
            assertEquals(10L, resumed.encoder)
            assertFalse(f.step().active)
            f.report(130)
            assertTrue(f.step().restoring)
            assertEquals(NativeGameModePolicy.Clock(9, 137), f.clocks.single())
            f.now += 1_500
            assertFalse(f.step().active) // Time alone cannot finish the clock.
            f.completeClock()
            repeat(5) { assertFalse(f.step().active) }
            assertFalse(f.effects.contains("target:$target"))
            assertFalse(f.step().active)
            assertEquals("target:$target", f.effects.last())
            assertFalse(f.step().active)
            f.report(1470)
            assertTrue(f.step().active)
            assertEquals(1, f.clocks.size)
            assertEquals(1, f.effects.count { it == "prepare" })
            assertEquals(resumed, f.savedRestore)
        }
    }

    @Test fun stopAndStartBetweenPollsNeverUsesTheOldHoldToRefillTheNewStream() = runBlocking {
        val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
        f.effects.clear()
        f.clocks.clear()
        f.freshStart()
        f.value = f.value.copy(encoderGeneration = 10)
        repeat(4) { assertFalse(f.step().active) }
        assertTrue(f.effects.contains("restore:12"))
        assertFalse(f.effects.any { it.startsWith("target:") })
        f.step(); f.step()
        assertEquals(13L, f.savedRestore?.serial)
        assertEquals(listOf("target:150"), f.effects.filter { it.startsWith("target:") })
        f.report(210)
        assertTrue(f.step().restoring)
        assertEquals(NativeGameModePolicy.Clock(9, 129), f.clocks.single())
    }

    @Test fun aFastTakeoverAndReturnOnAnOpenChannelRequiresANewNormalBaseline() = runBlocking {
        val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
        f.effects.clear()
        f.now += 30_000
        assertTrue(f.step().active) // The player alone paused. The transport never stopped.
        assertTrue(f.effects.all { it.startsWith("heartbeat:") })
        f.control = f.control.copy(remoteMediaGeneration = 1)
        assertFalse(f.step().active)
        f.step(); f.step()
        assertEquals(listOf("target:150"), f.effects.filter { it.startsWith("target:") })
        f.report(1570)
        repeat(6) { assertFalse(f.step().active) }
        assertEquals("target:60", f.effects.last())
        f.report(1510)
        assertTrue(f.step().active)
    }

    @Test fun anOffCapabilityProbeCannotConsumeTheInitialNormalRefill() = runBlocking {
        for (offPolls in listOf(0, 1, 5)) {
            val f = Fixture().apply { enableJournal(); freshStart(); report(0); now += 5_000 }
            repeat(offPolls) { f.step(desired = false) }
            assertTrue(f.effects.isEmpty())
            f.step(); f.step()
            assertEquals("target:150", f.effects.last())
            f.report(130)
            assertFalse(f.step().active)
            assertEquals(NativeGameModePolicy.Clock(9, 137), f.clocks.single())
            f.now += 1_500
            f.completeClock()
            repeat(6) { assertFalse(f.step().active) }
            assertEquals("target:60", f.effects.last())
            f.report(1500)
            assertTrue(f.step().active)

            // Same Start, a complete manual Off and then On. Do not prefill twice.
            f.step(desired = false)
            f.report(1500)
            repeat(3) { f.step(desired = false) }
            f.step(); f.step()
            assertEquals(listOf("target:150", "target:60", "target:150", "target:60"),
                f.effects.filter { it.startsWith("target:") })
        }
    }

    @Test fun ownershipLossAloneRetiresTheHoldAndRequiresANewRefill() = runBlocking {
        val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
        f.effects.clear()
        f.control = f.control.copy(ownerGeneration = 1) // Lost and regained before the next poll.
        assertFalse(f.step().active)
        f.step(); f.step()
        assertEquals(listOf("target:150"), f.effects.filter { it.startsWith("target:") })
        assertEquals(1, f.prefills)
    }

    @Test fun delayedColdAttachStillRefillsAndAZeroNeedsASecondFreshReceipt() = runBlocking {
        for (initial in listOf(0, 110, 1500)) {
            val f = Fixture().apply { enableJournal(); freshStart(); report(initial); now += 5_000 }
            f.step(); f.step()
            assertEquals("target:150", f.effects.last())
            assertFalse(f.step().active)
            assertTrue(f.clocks.isEmpty())
            f.report(0)
            assertFalse(f.step().active)
            assertEquals(NativeGameModePolicy.Clock(9, 150), f.clocks.single())
            repeat(15) { assertFalse(f.step().active) }
            f.completeClock()
            assertFalse(f.step().active)
            assertEquals(2, f.effects.count { it == "target:150" })
            f.report(1450)
            f.step()
            assertEquals(NativeGameModePolicy.Clock(9, 5), f.clocks.last())
            f.completeClock()
            repeat(6) { assertFalse(f.step().active) }
            assertEquals("target:60", f.effects.last())
            f.report(1500)
            assertTrue(f.step().active)
        }
    }

    @Test fun coldZeroIsProvisionalOnlyOnceAndSilenceNeverAuthorizesAClock() = runBlocking {
        for (first in listOf(0, 65535, null)) {
            val f = Fixture().apply { enableJournal(); freshStart(); awaitNormal() }
            assertFalse(f.engine.canRequestRestart())
            if (first != null) f.report(first)
            f.step()
            if (first == 0) f.completeClock() else f.now += 2_100
            f.step()
            f.report(0)
            repeat(100) { assertFalse(f.step().active) }
            assertEquals(if (first == 0) 1 else 0, f.clocks.size)
            assertEquals(listOf("target:150", "target:150"), f.effects.filter { it.startsWith("target:") })
            assertTrue(f.engine.remoteRestorePending)
            assertNotNull(f.savedRestore)
            assertFalse(f.value.holding)
            assertTrue(f.engine.canRequestRestart())
            f.value = f.value.copy(clockSettled = false)
            f.step()
            assertFalse(f.engine.canRequestRestart())
        }
    }

    @Test fun interruptedRefillRemeasuresOnceAndNeverAssumesRequestedGain() = runBlocking {
        val f = Fixture().apply { enableJournal(); freshStart(); awaitNormal() }
        for (delay in listOf(0, 400)) {
            f.report(delay)
            f.step()
            assertEquals(NativeGameModePolicy.Clock(9, 150 - delay / 10), f.clocks.last())
            f.completeClock()
            f.value = f.value.copy(clockPhase = 5)
            assertFalse(f.step().active)
        }
        repeat(100) { assertFalse(f.step().active) }
        assertEquals(2, f.clocks.size)
        assertEquals(2, f.effects.count { it == "target:150" })
        assertFalse(f.effects.contains("target:60"))
        assertFalse(f.value.holding)
    }

    @Test fun freshNormalReceiptUsesArrivalTimeAndRejectsLateOrCrossStartZeros() = runBlocking {
        for (age in listOf(1999L, 2001L)) {
            val f = Fixture().apply { enableJournal(); freshStart(); awaitNormal() }
            f.now += age
            f.report(210)
            f.step()
            if (age < 2000) assertEquals(NativeGameModePolicy.Clock(9, 129), f.clocks.single())
            else assertTrue(f.clocks.isEmpty())
        }
        val f = Fixture().apply { enableJournal(); freshStart(); awaitNormal() }
        f.value = f.value.copy(startedNs = f.value.startedNs + 1)
        f.report(0)
        assertFalse(f.step().active)
        assertTrue(f.clocks.isEmpty())
    }

    @Test fun microphoneOrNewControlSessionCancelsRefillBeforeLowTarget() = runBlocking {
        for (mic in listOf(true, false)) {
            val f = Fixture().apply { enableJournal(); freshStart(); awaitNormal(); report(130); step() }
            if (!mic) f.control = f.control.copy(session = 5, socket = Any())
            assertFalse(f.step(blocked = mic).active)
            assertFalse(f.value.clockPending)
            assertFalse(f.value.holding)
            assertFalse(f.effects.contains("target:60"))
            if (!mic) assertEquals(1, f.effects.count { it == "target:150" })
        }
    }

    @Test fun aFreshZeroOnManualOffCanFillButMustRecheckBeforeFinishing() = runBlocking {
        val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
        f.step(desired = false)
        f.report(0)
        assertTrue(f.step(desired = false).remoteRestorePending)
        assertEquals(NativeGameModePolicy.Clock(9, 150), f.clocks.last())
        f.completeClock()
        assertTrue(f.step(desired = false).remoteRestorePending)
        assertEquals(2, f.effects.count { it == "target:150" })
        f.report(1500)
        f.step(desired = false)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertFalse(f.value.holding)
        assertNull(f.savedRestore)
    }

    @Test fun lossWhileSettlingRepairsBeforeEntryOnlyOncePerHold() = runBlocking {
        for (delay in listOf(1500, 130)) {
            val f = Fixture().apply { enableJournal(); freshStart(); awaitNormal() }
            f.value = f.value.copy(expiredSourceUnits = 6)
            f.report(delay)
            f.step()
            if (delay < 1500) {
                f.value = f.value.copy(expiredSourceUnits = 12)
                f.completeClock()
                f.step()
            }
            val baseline = f.value.expiredSourceUnits!!
            f.value = f.value.copy(expiredSourceUnits = baseline + 2)
            repeat(4) { assertTrue(f.step().restoring) }
            assertEquals(1, f.effects.count { it == "target:150" })
            f.value = f.value.copy(expiredSourceUnits = baseline + 3)
            assertTrue(f.step().restoring)
            assertEquals(2, f.effects.count { it == "target:150" })
            assertFalse("target:60" in f.effects)
            f.report(1500)
            f.step()
            f.value = f.value.copy(expiredSourceUnits = baseline + 6)
            repeat(5) { f.step() }
            assertEquals("target:60", f.effects.last())
            f.report(1490)
            assertTrue(f.step().active)
            assertEquals(2, f.effects.count { it == "target:150" })
            assertEquals(1, f.effects.count { it == "prepare" })
        }
    }

    @Test fun expiredSourceFromAReplacementEncoderCannotRepairTheOldHold() = runBlocking {
        val f = Fixture().apply { enableJournal(); freshStart(); awaitNormal() }
        f.value = f.value.copy(expiredSourceUnits = 0)
        f.report(1500)
        f.step()
        f.value = f.value.copy(encoderGeneration = f.value.encoderGeneration + 1, expiredSourceUnits = 4)
        assertFalse(f.step().active)
        assertEquals(1, f.prefills) // An ordinary restore can also request 150 ms.
        assertFalse("target:60" in f.effects)
    }

    @Test fun onlyIrrecoverableSourceLossStartsOneRepairEvenAfterSendTimingHasRecovered() = runBlocking {
        val f = Fixture().apply {
            enableJournal()
            value = value.copy(expiredSourceUnits = 43)
            assertTrue(start().active)
        }
        f.effects.clear()
        f.value = f.value.copy(senderGapEndUs = f.now * 1000, senderGapUs = 90_000)
        assertTrue(f.step().active)
        f.value = f.value.copy(senderGapEndUs = 0, senderGapUs = 0, expiredSourceUnits = 45)
        assertTrue(f.step().active)
        f.value = f.value.copy(expiredSourceUnits = 56)
        assertTrue(f.step().restoring)
        assertEquals("target:150", f.effects.last())
        f.report(210)
        f.step()
        assertEquals(NativeGameModePolicy.Clock(9, 129), f.clocks.last())
        f.completeClock()
        f.now += 1_300
        repeat(8) { assertFalse(f.step().active) }
        f.report(1490)
        assertTrue(f.step().active)
        f.value = f.value.copy(expiredSourceUnits = 69)
        repeat(40) { assertTrue(f.step().active) }
        assertEquals(listOf("target:150", "clock:12", "target:60"), f.effects.filterNot { it.startsWith("heartbeat:") })
    }

    @Test fun repairKeepsTheAdaptiveTargetAndCountsAGapOnTheRepairPoll() = runBlocking {
        for (priorBoost in listOf(false, true)) {
            val f = Fixture(gameTargetMs = 15).apply {
                enableJournal()
                value = value.copy(expiredSourceUnits = 0, senderGapEndUs = 0)
                step(); step(); report(1500)
                assertTrue(step().active)
            }
            f.value = f.value.copy(senderGapEndUs = f.now * 1000, senderGapUs = 56_000)
            if (priorBoost) {
                assertTrue(f.step(adaptive = true).receiverTargetFeedbackPending)
                f.report(650)
                assertEquals(60, f.step(adaptive = true).receiverTargetMs)
                f.now += 5_000
                f.value = f.value.copy(senderGapEndUs = 0, senderGapUs = 0)
            }
            f.effects.clear()
            f.value = f.value.copy(expiredSourceUnits = 3)
            assertTrue(f.step(adaptive = true).restoring)
            f.report(210)
            f.step(adaptive = true)
            assertEquals(NativeGameModePolicy.Clock(9, 129), f.clocks.single())
            f.now += 1_300 // The gap has aged out before the sender finishes refilling.
            f.completeClock()
            f.value = f.value.copy(senderGapEndUs = 0, senderGapUs = 0)
            repeat(10) { assertFalse(f.step(adaptive = true).active) }
            assertEquals(listOf("target:150", "clock:12", "target:60"),
                f.effects.filterNot { it.startsWith("heartbeat:") })
            f.report(1410)
            val active = f.step(adaptive = true)
            assertTrue(active.active)
            assertEquals(60, active.receiverTargetMs)
            f.now += 60_000
            assertEquals(55, f.step(adaptive = true).requestedReceiverTargetMs)
        }
    }

    @Test fun automaticAdjustmentCanBeDisabledDuringARepair() = runBlocking {
        val f = Fixture(gameTargetMs = 15).apply {
            enableJournal()
            value = value.copy(expiredSourceUnits = 0)
            step(); step(); report(1500)
            assertTrue(step().active)
        }
        f.value = f.value.copy(expiredSourceUnits = 3, senderGapEndUs = f.now * 1000, senderGapUs = 56_000)
        assertTrue(f.step(adaptive = true).restoring)
        f.report(1500)
        repeat(6) { f.step(adaptive = false) }
        assertEquals(listOf("target:15", "target:150", "target:15"), f.effects.filter { it.startsWith("target:") })
        f.report(1450)
        assertTrue(f.step().active)
    }

    @Test fun aLiveSliderZeroRepairsTheSameHoldWithoutClaimingTheNewTarget() = runBlocking {
        val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
        f.report(600)
        assertTrue(f.step(targetMs = 30).receiverTargetFeedbackPending)
        f.report(0)
        val waiting = f.step(targetMs = 30)
        assertTrue(waiting.restoring)
        assertFalse(waiting.active)
        assertEquals("target:150", f.effects.last())
        f.report(1500)
        repeat(6) { assertFalse(f.step(targetMs = 30).active) }
        assertEquals("target:30", f.effects.last())
        f.report(1400)
        assertTrue(f.step(targetMs = 30).active)
        assertEquals(1, f.effects.count { it == "prepare" })
    }

    @Test fun inheritedPrepareCanBeCancelledBeforeReplacingTheOriginalRecord() = runBlocking {
        val f = Fixture().apply { enableJournal(); pauseAndResume() }
        repeat(5) { f.step() }
        assertEquals(13L, f.engine.holdSerial)
        assertEquals(12L, f.savedRestore?.serial)
        f.step(desired = false)
        f.report(1500)
        repeat(5) { assertFalse(f.step(desired = false).remoteRestorePending) }
        assertNull(f.savedRestore)
        assertEquals(0L, f.engine.holdSerial)
        assertEquals(1, f.effects.count { it == "target:150" })
    }

    @Test fun inheritedPrepareWithoutControllerMutationCannotStrandANewerRoute() = runBlocking {
        val f = Fixture().apply { enableJournal(); pauseAndResume(); failPrepareBeforeController = true }
        repeat(7) { assertFalse(f.step().active) }
        assertEquals(0L, f.engine.holdSerial)
        assertEquals(12L, f.savedRestore?.serial)
        assertEquals(1, f.effects.count { it == "prepare" })
        val restarted = Fixture().apply {
            savedRestore = f.savedRestore
            now = f.now
            value = f.value
        }
        restarted.step(desired = false)
        assertEquals("replace:150", restarted.effects.last())
        restarted.report(1500)
        assertFalse(restarted.step(desired = false).remoteRestorePending)
        assertNull(restarted.savedRestore)
        f.value = f.value.copy(host = f.value.host.copy(mediaGeneration = 8))
        f.failPrepareBeforeController = false
        repeat(4) { f.step() }
        assertEquals(2, f.effects.count { it == "prepare" })
    }

    @Test fun failedHandoffPrepareAllowsOnlyAManualRestartOnTheSameStart() = runBlocking {
        val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
        val original = f.savedRestore!!
        f.control = f.control.copy(ownerGeneration = 1)
        f.effects.clear()
        f.failPrepareBeforeController = true
        repeat(10) { assertTrue(f.step().remoteRestorePending) }
        assertEquals(original.serial + 1, f.value.serial)
        assertTrue(f.value.noControllerMutation)
        assertFalse(original.canRestoreReceiver(f.value))
        assertTrue(f.engine.canRequestRestart())
        assertFalse(f.effects.any { it.startsWith("target:") || it == "replace:150" })

        val proof = f.value
        for (invalid in listOf(proof.copy(noControllerMutation = false), proof.copy(lease = 0),
            proof.copy(serial = proof.serial + 1), proof.copy(lease = proof.lease + 1),
            proof.copy(operation = 1), proof.copy(serial = original.serial), proof.copy(holding = true),
            proof.copy(requestPeer = f.peer.reversed()), proof.copy(requestEncoder = original.encoder + 1),
            proof.copy(requestMedia = 8), proof.copy(requestAcl = 65), proof.copy(clockSettled = false),
            proof.copy(host = proof.host.copy(scoOrMicrophone = true)), proof.copy(mediaCid = 71),
            proof.copy(encoderGeneration = original.encoder + 1))) {
            assertFalse(f.engine.canRequestRestart(f.control, invalid))
        }
        assertFalse(f.engine.canRequestRestart(f.control.copy(ownerGeneration = 2)))
        assertEquals(original, f.savedRestore)
        f.failPrepareBeforeController = false
        val recreated = Fixture().apply { now = f.now; savedRestore = original; value = proof }
        for (current in listOf(f, recreated)) {
            val desired = current === f
            current.effects.clear()
            repeat(40) { assertTrue(current.step(desired = !desired).remoteRestorePending) }
            repeat(40) { assertTrue(current.step(desired = desired).remoteRestorePending) }
            assertTrue(current.engine.canRequestRestart())
            assertTrue(current.effects.isEmpty())
            assertEquals(original, current.savedRestore)

            current.verifyRestartRestore(desired, replaceEncoder = desired)
        }
    }

    @Test fun normalPrefillNeedsLiveProofEvenThoughItUsesTheCleanupTarget() {
        val f = Fixture().apply { enableJournal() }
        val ready = f.value.copy(serial = 12, requestPeer = f.peer, requestMedia = 7, requestEncoder = 9,
            requestAcl = 64, holding = true, currentKnown = true, current = 96, observedMs = f.now,
            leaseDeadlineMs = f.now + 1000)
        fun allowed(value: GameNativeReceipt) =
            NativeGameTargetGuard.preflight(f.control, ready, 12, value, 150, f.now, prefill = true)
        assertTrue(allowed(ready))
        assertFalse(allowed(ready.copy(startedNs = ready.startedNs + 1)))
        assertFalse(allowed(ready.copy(holding = false)))
        assertFalse(allowed(ready.copy(host = ready.host.copy(scoOrMicrophone = true))))
        assertFalse(NativeGameTargetGuard.finalWrite(true, 150, 1000, 1000, 5, 6, true, 2000, prefill = true))
        assertFalse(NativeGameTargetGuard.finalWrite(true, 150, 1000, 1000, 5, 5, false, 2000, prefill = true))
    }

    @Test fun fifteenMillisecondTargetKeepsTheSenderSteadyAndRestoresNormally() = runBlocking {
        val f = Fixture(gameTargetMs = 15).apply { enableJournal() }
        f.step()
        f.step()
        assertFalse(f.step().active)
        f.report(1400)
        assertTrue(f.step().active)
        assertTrue(f.clocks.isEmpty())
        assertEquals(96, f.value.current)
        assertTrue(f.engine.remoteRestorePending)

        assertTrue(f.step(desired = false).restoring)
        assertEquals(listOf("target:15", "target:150"), f.effects.filter { it.startsWith("target:") })
        f.report(900)
        f.step(desired = false)
        assertEquals(listOf(NativeGameModePolicy.Clock(9, 60)), f.clocks)
        f.completeClock()
        f.step(desired = false)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertEquals(f.originalBaseline, f.value.current)
    }

    @Test fun cachedSevenMillisecondReportCanStartFifteenWithoutReconnecting() = runBlocking {
        val f = Fixture(gameTargetMs = 15).apply { enableJournal() }
        f.report(70)
        f.now += 130_000
        assertFalse(f.step().active)
        val ready = f.value.copy(observedMs = f.now, leaseDeadlineMs = f.now + 3000)
        assertTrue(NativeGameTargetGuard.preflight(f.control, ready, 12, ready, 15, f.now, gameTargetMs = 15))
        val freshLow = ready.copy(host = ready.host.copy(delaySerial = ready.host.delaySerial + 1,
            delayReceivedMs = f.now, delayReceivedNs = f.now * 1_000_000))
        assertFalse(NativeGameTargetGuard.preflight(f.control, ready, 12, freshLow, 15, f.now, gameTargetMs = 15))

        assertFalse(f.step().active)
        assertEquals(1, f.effects.count { it == "target:15" })
        assertFalse(f.step().active)
        f.report(150)
        assertTrue(f.step().active)
        assertTrue(f.clocks.isEmpty())
    }

    @Test fun freshHighReportAtFifteenDoesNotInventClockWorkOrForceRestore() = runBlocking {
        for (delay in listOf(5260, 65534)) {
            val f = Fixture(gameTargetMs = 15).apply { enableJournal(); report(delay) }
            f.step()
            f.step()
            assertFalse(f.step().active) // The cached high report still predates this write.
            f.report(delay)
            val active = f.step()
            assertTrue(active.active)
            assertEquals(delay, active.receiverReportTenths)
            assertEquals(NativeGameModeController.Issue.NONE, active.issue)
            assertTrue(f.clocks.isEmpty())
            assertEquals(listOf("target:15"), f.effects.filter { it.startsWith("target:") })

            repeat(30) { assertTrue(f.step().active) }
            assertFalse(f.effects.any { it.startsWith("restore:") || it.startsWith("cancel:") })
            // An explicit Off still owns the ordinary receiver and controller cleanup.
            f.step(desired = false)
            f.report(1500)
            f.step(desired = false)
            assertFalse(f.step(desired = false).remoteRestorePending)
            assertEquals(listOf("target:15", "target:150"), f.effects.filter { it.startsWith("target:") })
            assertTrue(f.clocks.isEmpty())
        }
    }

    @Test fun fortyFiveMillisecondTargetRequiresAReportAfterItsOwnWriteAndRestoresNormally() = runBlocking {
        val f = Fixture(gameTargetMs = 45)
        f.enableJournal()
        f.report(450)
        assertFalse(f.step().active)
        assertFalse(f.step().active)
        assertTrue(f.effects.contains("target:45"))
        assertFalse(f.step().active)
        f.report(450)
        val active = f.step()
        assertTrue(active.active)
        assertEquals(45, active.receiverTargetMs)
        assertEquals(450, active.receiverReportTenths)
        assertTrue(f.clocks.isEmpty())
        f.step(desired = false)
        assertEquals(listOf("target:45", "target:150"), f.effects.filter { it.startsWith("target:") })
        f.report(1500)
        f.step(desired = false)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertNull(f.savedRestore)
    }

    @Test fun liveTargetsKeepTheSameHoldAndSenderClock() = runBlocking {
        val f = Fixture(gameTargetMs = 15)
        f.enableJournal()
        f.step()
        f.step()
        f.report(1500)
        assertTrue(f.step().active)

        var applied = 15
        val targets = listOf(25, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 15)
        for (target in targets) {
            val waiting = f.step(targetMs = target)
            assertTrue(waiting.active)
            assertEquals(applied, waiting.receiverTargetMs)
            f.report(1500)
            val confirmed = f.step(targetMs = target)
            assertTrue(confirmed.active)
            assertEquals(target, confirmed.receiverTargetMs)
            applied = target
        }
        assertEquals(listOf("prepare", "target:15") + targets.map { "target:$it" },
            f.effects.filterNot { it.startsWith("heartbeat:") })
        assertEquals(12L, f.savedRestore?.serial)
    }

    @Test fun unconfirmedLiveTargetLeavesTheHoldAndCanBeReplaced() = runBlocking {
        val f = Fixture(gameTargetMs = 15).apply { enableJournal() }
        f.step()
        f.step()
        f.report(1500)
        assertTrue(f.step().active)
        f.step(targetMs = 25)
        f.now += NativeGameModePolicy.REPORT_WINDOW_MS
        val unconfirmed = f.step(targetMs = 25)
        assertTrue(unconfirmed.active)
        assertEquals(15, unconfirmed.receiverTargetMs)
        assertEquals(25, unconfirmed.requestedReceiverTargetMs)
        assertEquals(NativeGameModeController.Issue.RETARGET_UNCONFIRMED, unconfirmed.issue)
        f.step(targetMs = 25)
        f.step(targetMs = 15)
        f.report(1500)
        assertEquals(NativeGameModeController.Issue.NONE, f.step(targetMs = 15).issue)
        assertEquals(listOf("prepare", "target:15", "target:25", "target:15"),
            f.effects.filterNot { it.startsWith("heartbeat:") })
    }

    @Test fun anAutomaticBoostRetriesOnceWhileTheSameHoldRemainsActive() = runBlocking {
        val f = Fixture(gameTargetMs = 15).apply { enableJournal() }
        f.step(adaptive = true)
        f.step(adaptive = true)
        f.report(1500)
        assertTrue(f.step(adaptive = true).active)
        f.value = f.value.copy(senderGapEndUs = f.now * 1_000, senderGapUs = 20_000)
        val pending = f.step(adaptive = true)
        assertTrue(pending.receiverTargetFeedbackPending)
        assertEquals(25, pending.requestedReceiverTargetMs)
        f.now += NativeGameModePolicy.REPORT_WINDOW_MS
        assertEquals(NativeGameModeController.Issue.RETARGET_UNCONFIRMED, f.step(adaptive = true).issue)
        f.step(adaptive = true)
        assertEquals(1, f.effects.count { it == "target:25" })
        f.now += 1_000
        assertTrue(f.step(adaptive = true).receiverTargetFeedbackPending)
        f.now += NativeGameModePolicy.REPORT_WINDOW_MS
        f.step(adaptive = true)
        repeat(30) {
            f.now += 800
            f.value = f.value.copy(senderGapEndUs = f.now * 1_000, senderGapUs = 20_000)
            assertTrue(f.step(adaptive = true).active)
        }
        assertEquals(listOf("prepare", "target:15", "target:25", "target:25"),
            f.effects.filterNot { it.startsWith("heartbeat:") })
    }

    @Test fun adaptiveBufferRaisesForFreshSenderGapsAndStepsBackToTheMinimum() = runBlocking {
        val f = Fixture(gameTargetMs = 15).apply { enableJournal() }
        f.step(adaptive = true)
        f.step(adaptive = true)
        f.report(1500)
        assertTrue(f.step(adaptive = true).active)
        f.now += 3_000
        f.value = f.value.copy(senderGapEndUs = (f.now - 2_000) * 1_000, senderGapUs = 25_000)
        assertEquals(15, f.step(adaptive = true).receiverTargetMs)
        f.value = f.value.copy(senderGapEndUs = f.now * 1_000, senderGapUs = 15_000)
        assertEquals(15, f.step(adaptive = true).receiverTargetMs)
        f.report(250)
        assertEquals(25, f.step(adaptive = true).receiverTargetMs)
        f.now += NativeGameModePolicy.REPORT_WINDOW_MS
        f.value = f.value.copy(senderGapEndUs = f.now * 1_000, senderGapUs = 70_000)
        assertEquals(25, f.step(adaptive = true).receiverTargetMs)
        f.report(600)
        assertEquals(60, f.step(adaptive = true).receiverTargetMs)
        f.now += 59_000
        f.step(adaptive = true)
        assertFalse(f.effects.contains("target:55"))
        f.now += 1_000
        f.step(adaptive = true)
        f.report(550)
        assertEquals(55, f.step(adaptive = true).receiverTargetMs)
        f.step(adaptive = false)
        f.report(150)
        assertEquals(15, f.step(adaptive = false).receiverTargetMs)
        assertEquals(listOf("prepare", "target:15", "target:25", "target:60", "target:55", "target:15"),
            f.effects.filterNot { it.startsWith("heartbeat:") })
    }

    @Test fun hostSupportNeedsNativeProofAndSurvivesRouteLossButNotExplicitRevocation() = runBlocking {
        val f = Fixture()
        f.snapshotAvailable = false
        val unknown = f.step(desired = false)
        assertFalse(unknown.hostSupported)
        assertFalse(unknown.available)
        f.snapshotAvailable = true
        val supported = f.step(desired = false)
        assertTrue(supported.hostSupported)
        assertTrue(supported.available)

        f.snapshotAvailable = false
        val disconnected = f.engine.tick(false, true, false, null)
        assertTrue(disconnected.hostSupported)
        assertFalse(disconnected.available)
        assertTrue(f.engine.tick(false, true, false, null).hostSupported)
        assertTrue(f.engine.tick(false, false, false, null).hostSupported)

        f.value = f.value.copy(supported = false)
        f.snapshotAvailable = true
        f.control = f.control.copy(session = f.control.session + 1, socket = Any())
        val revoked = f.step(desired = false)
        assertFalse(revoked.hostSupported)
        assertFalse(revoked.available)
        assertTrue(f.effects.isEmpty())
    }

    @Test fun explicitUnsupportedHostNeverGainsPresentationSupportFromAnEligibleDevice() = runBlocking {
        val f = Fixture()
        f.value = f.value.copy(supported = false)
        assertFalse(f.step(desired = false).hostSupported)
        assertFalse(f.step().hostSupported)
        assertTrue(f.effects.isEmpty())
    }

    @Test fun activeRequiresVerifiedHoldFreshReportAndTheNewOwnedClockCompletion() = runBlocking {
        val f = Fixture()
        f.step()
        assertEquals(listOf("prepare"), f.effects)
        f.step()
        assertEquals(listOf(true), f.dirtyBeforeWrites)
        assertEquals(listOf("target:60"), f.effects.filter { it.startsWith("target:") })
        // A late report received before the write is not confirmation, even with a new serial.
        f.value = f.value.copy(host = f.value.host.copy(delaySerial = 2, delayReceivedMs = 1))
        assertFalse(f.step().active)
        assertTrue(f.clocks.isEmpty())
        f.report(280)
        f.value = f.value.copy(clockSerial = 40, clockPhase = 4, clockEncoder = 9, clockPeer = f.peer)
        assertFalse(f.step().active)
        assertEquals(listOf(NativeGameModePolicy.Clock(9, 22)), f.clocks)
        assertFalse(f.step().active) // Pending token cannot borrow old Completed state.
        f.value = f.value.copy(clockPending = false)
        assertFalse(f.step().active) // Old actual clock serial is still not this request.
        f.completeClock()
        assertTrue(f.step().active)
    }

    @Test fun outOfRangeTimingWaitsForUsableReportsOnBothTransitions() = runBlocking {
        val f = Fixture()
        f.step()
        f.step()
        f.report(65535)
        val waiting = f.step()
        assertFalse(waiting.active)
        assertFalse(waiting.restoring)
        assertTrue(f.clocks.isEmpty())
        f.report(280)
        f.step()
        f.completeClock()
        assertTrue(f.step().active)

        assertTrue(f.step(desired = false).restoring)
        f.report(26540)
        assertTrue(f.step(desired = false).remoteRestorePending)
        assertEquals(1, f.clocks.size)
        f.report(1500)
        f.step(desired = false)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertEquals(listOf("target:60", "target:150"), f.effects.filter { it.startsWith("target:") })
    }

    @Test fun normalOffAfterLongPlaybackGetsItsOwnDeadlineAndRestoresTheExactBaseline() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.now += 60_000
        val stopping = f.step(desired = false)
        assertTrue(stopping.restoring)
        assertFalse(stopping.active)
        assertEquals(listOf("target:60", "target:150"), f.effects.filter { it.startsWith("target:") })
        f.report(900)
        f.step(desired = false)
        assertEquals(NativeGameModePolicy.Clock(9, 60), f.clocks.last())
        f.completeClock()
        f.step(desired = false)
        val finished = f.step(desired = false)
        assertFalse(finished.active)
        assertFalse(finished.restoring)
        assertFalse(finished.remoteRestorePending)
        assertEquals(320, f.value.current)
        assertTrue(f.effects.contains("restore:12"))
    }

    @Test fun privateFlushComparisonKeepsZeroAndNonzeroBaselinesThroughOnAndOff() = runBlocking {
        for (baseline in listOf(0, 320)) {
            val f = Fixture(keepFlushBaseline = true).apply { originalBaseline = baseline }
            assertTrue(f.start().active)
            assertEquals(baseline, f.value.current)
            assertFalse(f.value.restorePending)
            assertFalse(f.value.restored) // Matching values do not release the owned lease.
            val afterWrite = f.value.copy(observedMs = f.now, leaseDeadlineMs = f.now + 3000)
            val proof = afterWrite.copy(host = afterWrite.host.copy(delayTenths = 1500))
            assertTrue(NativeGameTargetGuard.preflight(f.control, proof, 12, proof, 60, f.now, true))
            assertFalse(NativeGameTargetGuard.preflight(f.control, proof, 12, proof, 60, f.now))
            assertFalse(NativeGameTargetGuard.preflight(f.control, proof, 12, afterWrite, 60, f.now, true))
            assertTrue(f.step(desired = false).restoring)
            f.report(1500)
            f.step(desired = false)
            val off = f.step(desired = false)
            assertFalse(off.active)
            assertFalse(off.restoring)
            assertFalse(off.remoteRestorePending)
            assertTrue(f.value.restored)
            assertEquals(baseline, f.value.current)
            assertEquals(listOf("target:60", "target:150"), f.effects.filter { it.startsWith("target:") })
            assertTrue(f.effects.contains("restore:12"))
        }
    }

    @Test fun privateFlushComparisonRejectsUnknownChangedAndUnownedBaselines() = runBlocking {
        val f = Fixture(keepFlushBaseline = true).apply { originalBaseline = 0 }
        f.step()
        val proof = f.value.copy(observedMs = f.now, leaseDeadlineMs = f.now + 3000)
        for (invalid in listOf(proof.copy(baselineKnown = false), proof.copy(currentKnown = false),
                proof.copy(current = 96), proof.copy(baseline = 320), proof.copy(holding = false),
                proof.copy(requestEncoder = 99), proof.copy(leaseDeadlineMs = f.now))) {
            assertFalse(NativeGameTargetGuard.preflight(f.control, proof, 12, invalid, 60, f.now, true))
        }
        f.value = f.value.copy(baselineKnown = false)
        assertFalse(f.step().active)
        assertFalse(f.effects.contains("target:60"))
        f.value = proof
        f.step(); f.report(600)
        assertTrue(f.step().active)
        f.value = f.value.copy(current = 96)
        assertFalse(f.step().active)
        assertTrue(f.effects.contains("target:150"))
    }

    @Test fun privateFlushComparisonCancelsItsLeaseWithoutWritingToAReplacementSession() = runBlocking {
        val f = Fixture(keepFlushBaseline = true).apply { originalBaseline = 0 }
        assertTrue(f.start().active)
        f.control = GameControlOwner(f.peer, 5, Any())
        val stopped = f.step()
        assertFalse(stopped.active)
        assertTrue(f.effects.contains("cancel:12"))
        assertTrue(f.effects.contains("restore:12"))
        assertEquals(0, f.value.current)
        assertEquals(listOf("target:60"), f.effects.filter { it.startsWith("target:") })
        assertTrue(stopped.remoteRestorePending)
    }

    @Test fun startingAt60msStillRequiresOwnedFlushAndFreshReportBeforeActiveAndRestoresOnOff() = runBlocking {
        val f = Fixture()
        f.value = f.value.copy(host = f.value.host.copy(delayTenths = 600))
        assertFalse(f.step().active)
        assertEquals(listOf("prepare"), f.effects)
        assertFalse(f.step().active)
        assertTrue(f.effects.contains("target:60"))
        assertFalse(f.step().active) // Existing 60ms report predates this target write.
        f.report(600)
        assertTrue(f.step().active)
        assertEquals(96, f.value.current)
        assertTrue(f.clocks.isEmpty()) // An identity adjustment must not change the sender clock.
        assertTrue(f.step(desired = false).restoring)
        assertTrue(f.effects.contains("target:150"))
        f.report(1500)
        f.step(desired = false)
        val off = f.step(desired = false)
        assertFalse(off.active)
        assertFalse(off.restoring)
        assertFalse(off.remoteRestorePending)
        assertEquals(320, f.value.current)
        assertTrue(f.effects.contains("restore:12"))
    }

    @Test fun sessionWithoutInitialTimingRequiresOwnedPreparationAndFreshPostTargetReport() = runBlocking {
        val f = Fixture()
        f.value = f.value.copy(host = f.value.host.copy(delayTenths = 0, delaySerial = 0,
            delayReceivedMs = 0, delayReceivedNs = 0))
        assertFalse(f.step().active)
        assertEquals(listOf("prepare"), f.effects)
        assertFalse(f.step().active)
        assertEquals(listOf("prepare", "heartbeat:12", "target:60"), f.effects)
        assertFalse(f.step().active)
        assertTrue(f.clocks.isEmpty())
        f.report(600)
        assertTrue(f.step().active)
        assertTrue(f.clocks.isEmpty())
    }

    @Test fun missingPostTargetTimingTimesOutAndRestoresInsteadOfClaimingActive() = runBlocking {
        val f = Fixture()
        f.value = f.value.copy(host = f.value.host.copy(delayTenths = 0, delaySerial = 0,
            delayReceivedMs = 0, delayReceivedNs = 0))
        f.step(); f.step()
        f.now += 2100
        val timeout = f.step()
        assertFalse(timeout.active)
        assertEquals(NativeGameModeController.Issue.REPORT_UNCONFIRMED, timeout.issue)
        assertEquals(listOf("target:60", "target:150"), f.effects.filter { it.startsWith("target:") })
        assertTrue(f.clocks.isEmpty())
        f.report(1500)
        f.step(); f.step()
        assertTrue(f.value.restored)
        assertFalse(f.engine.remoteRestorePending)
    }

    @Test fun invalidTimingAndFreshBelowTargetTimingDoNotStartGameMode() = runBlocking {
        val f = Fixture()
        f.value = f.value.copy(host = f.value.host.copy(delayTenths = 65535, delaySerial = 0))
        assertEquals(NativeGameModeController.Issue.WAITING_FOR_TIMING, f.step().issue)
        assertTrue(f.effects.isEmpty())
        f.report(599)
        assertEquals(NativeGameModeController.Issue.WAITING_FOR_TIMING, f.step().issue)
        assertTrue(f.effects.isEmpty())
        f.value = f.value.copy(host = f.value.host.copy(streaming = false, delayTenths = 0))
        assertEquals(NativeGameModeController.Issue.WAITING_FOR_AUDIO, f.step().issue)
        assertTrue(f.effects.isEmpty())
        f.value = f.value.copy(host = f.value.host.copy(streaming = true))
        f.report(600)
        assertFalse(f.step().active)
        assertEquals(listOf("prepare"), f.effects)
    }

    @Test fun anExpiredFortyMillisecondReportCanStartSixtyWithoutReconnecting() = runBlocking {
        val f = Fixture().apply { enableJournal(); report(400) }
        assertEquals(NativeGameModeController.Issue.WAITING_FOR_TIMING, f.step().issue)
        f.now += 2_000
        assertFalse(f.step().active)
        val ready = f.value.copy(observedMs = f.now, leaseDeadlineMs = f.now + 3_000)
        assertTrue(NativeGameTargetGuard.preflight(f.control, ready, 12, ready, 60, f.now))
        assertFalse(f.step().active)
        assertEquals(listOf("target:60"), f.effects.filter { it.startsWith("target:") })
        assertFalse(f.step().active)
        f.report(600)
        assertTrue(f.step().active)
    }

    @Test fun historicalZeroTimingRequiresANewValidPostWriteReportBeforeActivation() = runBlocking {
        val f = Fixture()
        f.value = f.value.copy(host = f.value.host.copy(delayTenths = 0, delaySerial = 20))
        f.step(); f.step()
        assertEquals(listOf("prepare", "heartbeat:12", "target:60"), f.effects)
        f.value = f.value.copy(host = f.value.host.copy(delayTenths = 600)) // Same historical serial/time.
        assertFalse(f.step().active)
        f.report(600)
        f.value = f.value.copy(host = f.value.host.copy(delayReceivedMs = 900, delayReceivedNs = 900_000_000))
        assertFalse(f.step().active) // Changed serial alone cannot confirm a pre-write report.
        f.report(0); assertFalse(f.step().active)
        f.report(65535); assertFalse(f.step().active)
        assertTrue(f.clocks.isEmpty())
        f.report(600)
        assertTrue(f.step().active)
        assertTrue(f.clocks.isEmpty())
    }

    @Test fun historicalZeroWithoutAResponseTimesOutAndDoesNotRepeatTheSameAttempt() = runBlocking {
        val f = Fixture()
        f.value = f.value.copy(host = f.value.host.copy(delayTenths = 0, delaySerial = 20))
        f.step(); f.step(); f.now += 2100
        assertEquals(NativeGameModeController.Issue.REPORT_UNCONFIRMED, f.step().issue)
        assertTrue(f.engine.remoteRestorePending)
        assertTrue(f.value.restored)
        assertTrue(f.clocks.isEmpty())
        f.report(1500); f.step(); f.step()
        assertFalse(f.engine.remoteRestorePending)
        repeat(8) {
            val failed = f.step()
            assertFalse(failed.active)
            assertEquals(NativeGameModeController.Issue.REPORT_UNCONFIRMED, failed.issue)
        }
        assertEquals(1, f.effects.count { it == "prepare" })
        assertEquals(listOf("target:60", "target:150"), f.effects.filter { it.startsWith("target:") })
    }

    @Test fun aHistoricalZeroTargetFailureRetainsPossibleRemoteDebt() = runBlocking {
        val f = Fixture().apply { failTarget = true }
        f.value = f.value.copy(host = f.value.host.copy(delayTenths = 0, delaySerial = 20))
        f.step()
        val failed = f.step()
        assertFalse(failed.active)
        assertEquals(NativeGameModeController.Issue.REQUEST_FAILED, failed.issue)
        assertTrue(failed.remoteRestorePending)
        assertTrue(f.value.restored)
        assertEquals(listOf("target:60", "target:150"), f.effects.filter { it.startsWith("target:") })
        assertTrue(f.clocks.isEmpty())
    }

    @Test fun pauseOrMicrophoneAfterLongPlaybackRestoresLocallyWithoutWaitingForAReport() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.now += 60_000
        f.value = f.value.copy(host = f.value.host.copy(streaming = false, encoderReady = false,
            scoOrMicrophone = true))
        val stopping = f.step(blocked = true)
        assertFalse(stopping.active)
        assertTrue(f.effects.contains("cancel:12"))
        assertTrue(f.effects.contains("target:150"))
        assertTrue(f.effects.contains("restore:12"))
        val waiting = f.step(blocked = true)
        assertTrue(waiting.restoring)
        assertTrue(f.value.restored) // Local cleanup is not delayed by the remote wait.
        f.now += 2501
        val finished = f.step(blocked = true)
        assertTrue(finished.remoteRestorePending) // Missing remote report is not a successful receipt.
        assertFalse(finished.restoring)
        assertEquals(NativeGameModeController.Issue.RESTORE_UNCONFIRMED, finished.issue)
        assertEquals(320, f.value.current)
    }

    @Test fun aStoppedActiveStreamWaitsWithoutHidingRemoteDebtAndResumesWithOnSelected() = runBlocking {
        val f = Fixture(keepFlushBaseline = true, gameTargetMs = 15).apply { originalBaseline = 0 }
        f.step(); f.step(); f.report(1400)
        assertTrue(f.step().active)
        f.value = f.value.copy(holding = false, phase = 9, encoderGeneration = 10,
            host = f.value.host.copy(streaming = false, startedMs = 0))
        f.step()
        f.now += 2501
        val paused = f.step()
        assertTrue(paused.desiredOn)
        assertFalse(paused.active)
        assertFalse(paused.restoring)
        assertTrue(paused.remoteRestorePending)
        assertFalse(f.engine.nativeObligation)
        assertEquals(NativeGameModeController.Issue.WAITING_FOR_AUDIO, paused.issue)
        val writes = f.effects.count { it == "target:150" }
        repeat(3) { assertEquals(NativeGameModeController.Issue.WAITING_FOR_AUDIO, f.step().issue) }
        assertEquals(writes, f.effects.count { it == "target:150" })
        f.value = f.value.copy(host = f.value.host.copy(streaming = true, startedMs = f.now))
        f.step()
        assertEquals(writes + 1, f.effects.count { it == "target:150" })
        f.report(1500); f.step(); f.step()
        assertFalse(f.engine.remoteRestorePending)
        f.now += 501
        f.step(); f.step()
        assertEquals(writes + 2, f.effects.count { it == "target:150" })
        f.report(1500)
        repeat(6) { assertFalse(f.step().active) }
        assertEquals(2, f.effects.count { it == "target:15" })
        assertFalse(f.step().active)
        f.report(1420)
        val resumed = f.step()
        assertTrue(resumed.desiredOn)
        assertTrue(resumed.active)
        assertEquals(NativeGameModeController.Issue.NONE, resumed.issue)
        assertEquals(10L, f.value.requestEncoder)
        assertTrue(f.clocks.isEmpty())
    }

    @Test fun aPauseDoesNotHideUnsettledNativeCleanup() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.value = f.value.copy(holding = false, phase = 9,
            host = f.value.host.copy(streaming = false, startedMs = 0))
        f.step()
        f.value = f.value.copy(current = 96, restorePending = true)
        f.now += 2501
        val paused = f.step()
        assertFalse(paused.active)
        assertTrue(paused.remoteRestorePending)
        assertTrue(f.engine.nativeObligation)
        assertEquals(NativeGameModeController.Issue.RESTORE_UNCONFIRMED, paused.issue)
    }

    @Test fun aPausedWaitDoesNotMaskNewBlockingOrLostEligibility() = runBlocking {
        for (blocked in listOf(true, false)) {
            val f = Fixture()
            assertTrue(f.start().active)
            f.value = f.value.copy(holding = false, phase = 9,
                host = f.value.host.copy(streaming = false, startedMs = 0))
            f.step(); f.now += 2501
            assertEquals(NativeGameModeController.Issue.WAITING_FOR_AUDIO, f.step().issue)
            val unavailable = f.step(blocked = blocked, eligible = blocked)
            assertFalse(unavailable.active)
            assertTrue(unavailable.remoteRestorePending)
            assertEquals(NativeGameModeController.Issue.RESTORE_UNCONFIRMED, unavailable.issue)
        }
    }

    @Test fun aPausedWaitDoesNotHideAnArmedClockAtNormalInterval() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.value = f.value.copy(holding = false, phase = 9,
            host = f.value.host.copy(streaming = false, startedMs = 0))
        f.step(); f.now += 2501
        assertEquals(NativeGameModeController.Issue.WAITING_FOR_AUDIO, f.step().issue)
        f.value = f.value.copy(clockPhase = 2, clockPending = false, clockInterval = 10)
        assertTrue(f.value.restored) // This coarse receipt alone cannot establish that the clock is settled.
        val armed = f.step()
        assertFalse(armed.active)
        assertTrue(armed.remoteRestorePending)
        assertTrue(f.engine.nativeObligation)
        assertEquals(NativeGameModeController.Issue.RESTORE_UNCONFIRMED, armed.issue)
    }

    @Test fun aPausedFailedStartRemainsAFailure() = runBlocking {
        val f = Fixture().apply { failTarget = true }
        f.step(); f.step()
        f.value = f.value.copy(host = f.value.host.copy(streaming = false, startedMs = 0))
        f.now += 2501
        val paused = f.step()
        assertFalse(paused.active)
        assertTrue(paused.remoteRestorePending)
        assertEquals(NativeGameModeController.Issue.REQUEST_FAILED, paused.issue)
    }

    @Test fun aPausedOwnerReplacementCannotMasqueradeAsWaitingForPlayback() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.value = f.value.copy(holding = false, phase = 9,
            host = f.value.host.copy(streaming = false, startedMs = 0))
        f.step(); f.now += 2501
        assertEquals(NativeGameModeController.Issue.WAITING_FOR_AUDIO, f.step().issue)
        f.control = f.control.copy(session = f.control.session + 1, socket = Any())
        val replaced = f.step()
        assertFalse(replaced.active)
        assertTrue(replaced.remoteRestorePending)
        assertEquals(NativeGameModeController.Issue.RESTORE_UNCONFIRMED, replaced.issue)
    }

    @Test fun aFreshOffReportAfterNativeRestorationSettlesTheOriginalPausedOwner() = runBlocking {
        val f = Fixture(keepFlushBaseline = true).apply { originalBaseline = 0 }
        assertTrue(f.start().active)
        f.value = f.value.copy(holding = false, phase = 9, encoderGeneration = 10,
            host = f.value.host.copy(streaming = false, encoderReady = false))
        f.step() // Stop invalidated the active lease; target150 and native cleanup still use the original owner.
        val waiting = f.step()
        assertTrue(waiting.restoring)
        assertTrue(waiting.remoteRestorePending)
        assertTrue(f.value.restored)
        assertFalse(f.engine.nativeObligation)
        assertTrue(f.step(desired = false).restoring) // Explicit Off during the wait must not replay150 ahead of its reply.
        f.report(1500) // After the first restored snapshot, but within the original2s report window.
        val finished = f.step(desired = false)
        assertFalse(finished.remoteRestorePending)
        assertFalse(finished.restoring)
        assertEquals(1, f.effects.count { it == "target:150" })
        assertEquals(0, f.value.current)
    }

    @Test fun aRapidStartCannotConfirmTheStoppedOwnersRestore() = runBlocking {
        for (incoming in listOf(70, 390, 1500, null)) {
            val f = Fixture(gameTargetMs = 15).apply {
                enableJournal()
                value = value.copy(host = value.host.copy(startedMs = 500), startedNs = 500_000_000)
            }
            f.acceptFullBufferAfterOffProbe()
            f.report(1400)
            assertTrue(f.step().active)
            val original = f.value
            f.value = original.copy(holding = false, phase = 9, encoderGeneration = 10,
                startedNs = 0, routeValid = false, observedMs = f.now + 100,
                host = original.host.copy(streaming = false, encoderReady = false, startedMs = 0))
            assertTrue(NativeGameTargetGuard.preflight(f.control, original, original.serial,
                f.value, 150, f.now + 100))
            f.step(desired = false); f.step(desired = false)
            assertEquals(1, f.effects.count { it == "target:150" })
            // Same media channel and request. The new Start falls inside the old 2 s window.
            f.now += 400
            f.value = f.value.copy(startedNs = f.now * 1_000_000, routeValid = true,
                host = f.value.host.copy(streaming = true, encoderReady = true, startedMs = f.now))
            f.now += 50
            if (incoming != null) f.report(incoming)
            repeat(30) { assertTrue(f.step(desired = false).remoteRestorePending) }
            assertNotNull(f.savedRestore)
            assertEquals(2, f.effects.count { it == "target:150" })
            f.report(390)
            f.step(desired = false); f.step(desired = false)
            assertFalse(f.engine.remoteRestorePending)
            assertNull(f.savedRestore)
            assertTrue(f.clocks.isEmpty())
        }
    }

    @Test fun aNewStartWhileAwaitingOffCannotConfirmTheOldWriteOrStartAClock() = runBlocking {
        val f = Fixture().apply { enableJournal() }
        assertTrue(f.start().active)
        f.step(desired = false)
        f.value = f.value.copy(startedNs = f.value.startedNs + 1)
        f.report(390)
        assertTrue(f.step(desired = false).remoteRestorePending)
        assertNotNull(f.savedRestore)
        assertEquals(1, f.clocks.size)
    }

    @Test fun anOnReportCannotCrossAStartOrMediaChannelBoundary() = runBlocking {
        for (change in listOf<(GameNativeReceipt) -> GameNativeReceipt>(
            { it.copy(startedNs = it.startedNs + 1) }, { it.copy(mediaCid = it.mediaCid + 1) })) {
            val f = Fixture().apply { enableJournal() }
            f.step(); f.step()
            f.value = change(f.value)
            f.report(600)
            assertFalse(f.step().active)
            assertTrue(f.engine.remoteRestorePending)
            assertTrue(f.clocks.isEmpty())
        }
    }

    @Test fun offUsesTheRouteAndReportSerialAtWritePreflight() = runBlocking {
        val f = Fixture().apply { enableJournal() }
        assertTrue(f.start().active)
        f.targetResult = {
            // Stop races the native query. Its report is already visible at final preflight.
            f.value = f.value.copy(startedNs = 0, routeValid = false, encoderGeneration = 10,
                host = f.value.host.copy(streaming = false, encoderReady = false))
            f.report(1500)
            GameTargetWrite(true, f.now, preflight = f.value)
        }
        f.step(desired = false)
        assertTrue(f.step(desired = false).remoteRestorePending)
        f.report(1500)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertEquals(1, f.effects.count { it == "target:150" })
        assertNull(f.savedRestore)
    }

    @Test fun offSentAfterARacingStartCanSettleWithoutUsingThePreviousClock() = runBlocking {
        val f = Fixture().apply { enableJournal() }
        assertTrue(f.start().active)
        f.targetResult = {
            f.value = f.value.copy(startedNs = f.value.startedNs + 1)
            GameTargetWrite(true, f.now, preflight = f.value)
        }
        f.step(desired = false)
        f.report(390)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertEquals(1, f.clocks.size)
        assertFalse(f.step(desired = false).restoring)
        assertNull(f.savedRestore)
    }

    @Test fun theNativeCleanupWaitDoesNotExtendOffReportFreshness() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.step(blocked = true)
        f.step(blocked = true)
        f.now += 2001
        f.report(1500) // Too late even though the native cleanup deadline has not elapsed yet.
        assertTrue(f.step(blocked = true).remoteRestorePending)
        f.now += 500
        val finished = f.step(blocked = true)
        assertTrue(finished.remoteRestorePending)
        assertFalse(finished.restoring)
        assertEquals(1, f.effects.count { it == "target:150" })
    }

    private suspend fun activePlaybackWithStart() = Fixture().apply {
        enableJournal()
        value = value.copy(host = value.host.copy(startedMs = 300), startedNs = 300_000_000)
        acceptFullBufferAfterOffProbe()
        report(280)
        step()
        completeClock()
        assertTrue(step().active)
        effects.clear()
    }

    @Test fun settingsWorkCannotRearmAnExhaustedLiveRestore() = runBlocking {
        for (duringFirstWait in listOf(false, true)) {
            val f = activePlaybackWithStart()
            f.step(desired = false)
            if (duringFirstWait) {
                f.step(desired = false, blocked = true)
                f.step(desired = false)
            }
            repeat(140) { f.step(desired = false) }
            assertEquals(2, f.effects.count { it == "target:150" })
            repeat(4) {
                f.step(desired = false, blocked = true)
                repeat(70) { f.step(desired = false) }
            }
            assertEquals(2, f.effects.count { it == "target:150" })
            assertEquals(1, f.effects.count { it == "restore:12" })
            assertTrue(f.engine.canRequestRestart())
            assertNotNull(f.savedRestore)

            // A completed Bluetooth call is a real interruption even without a new Start.
            f.value = f.value.copy(scoResumes = f.value.scoResumes + 1)
            assertTrue(f.step(desired = false).restoring)
            assertEquals(3, f.effects.count { it == "target:150" })
            f.report(1500)
            repeat(3) { f.step(desired = false) }
            assertNull(f.savedRestore)
        }
    }

    @Test fun locallyRefusedLiveRetryWaitsForAdmissionButDoesNotSpendTheWireRetry() = runBlocking {
        val f = activePlaybackWithStart()
        f.step(desired = false)
        f.targetResult = { GameTargetWrite(false, f.now, mayHaveReachedRemote = false) }
        repeat(140) { f.step(desired = false) }
        assertEquals(2, f.effects.count { it == "target:150" })
        f.targetResult = null
        f.step(desired = false, blocked = true)
        f.step(desired = false)
        assertEquals(3, f.effects.count { it == "target:150" })
        f.report(1500)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertNull(f.savedRestore)
    }

    @Test fun anUnconfirmedRestoreRetriesOnceOnTheSamePlayingRoute() = runBlocking {
        for (confirmRetry in listOf(false, true)) {
            val f = activePlaybackWithStart()
            assertTrue(f.step(desired = false).restoring)
            f.now += NativeGameModePolicy.REPORT_WINDOW_MS + 1
            f.step(desired = false)
            assertEquals(1, f.effects.count { it == "target:150" })
            f.now += 2501
            assertTrue(f.step(desired = false).remoteRestorePending)
            assertTrue(f.step(desired = false).remoteRestorePending)
            assertEquals(2, f.effects.count { it == "target:150" })
            if (confirmRetry) f.report(1500)
            repeat(3) {
                f.now += if (confirmRetry) 0 else 3000
                assertEquals(!confirmRetry, f.step(desired = false).remoteRestorePending)
            }
            assertEquals(2, f.effects.count { it == "target:150" })
            assertEquals(1, f.effects.count { it == "restore:12" })
            assertEquals(!confirmRetry, f.savedRestore != null)
        }
    }

    @Test fun anOnTimeRestoreReceiptSurvivesAMissedPollAndCleanupTimeout() = runBlocking {
        val f = Fixture().apply { enableJournal() }
        assertTrue(f.start().active)
        f.step(blocked = true)
        f.now += 1999
        f.report(740)
        f.snapshotAvailable = false
        f.now += 1000
        assertTrue(f.step(blocked = true).remoteRestorePending)
        f.snapshotAvailable = true
        val settled = f.step(blocked = true)
        assertFalse(settled.remoteRestorePending)
        assertFalse(settled.restoring)
        assertNull(f.savedRestore)
        assertEquals(1, f.effects.count { it == "target:150" })
    }

    @Test fun anOnTimeOffReceiptSeenAfterTheDeadlineCannotStartAClock() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.step(desired = false)
        f.now += 1999
        f.report(740)
        val settled = f.step(desired = false)
        assertFalse(settled.remoteRestorePending)
        assertEquals(NativeGameModeController.Issue.CLOCK_UNCONFIRMED, settled.issue)
        assertEquals(1, f.clocks.size) // Only the original Game Mode adjustment.
        assertFalse(f.step(desired = false).restoring)
    }

    @Test fun aReplacementControlCannotConfirmThePausedOwnersLateOffReport() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.step(blocked = true)
        f.step(blocked = true)
        f.control = GameControlOwner(f.peer, 5, Any())
        f.report(1500)
        assertTrue(f.step(blocked = true).remoteRestorePending)
        f.now += 2501
        val finished = f.step(blocked = true)
        assertTrue(finished.remoteRestorePending)
        assertFalse(finished.restoring)
        assertEquals(1, f.effects.count { it == "target:150" })
    }

    @Test fun aPossiblySentTargetIsOwnedBeforeTheWriteAndFailureStillRestores() = runBlocking {
        val f = Fixture()
        f.step()
        f.failTarget = true
        assertFalse(f.step().active)
        assertEquals(listOf(true, true), f.dirtyBeforeWrites)
        assertEquals(listOf("target:60", "target:150"), f.effects.filter { it.startsWith("target:") })
        assertTrue(f.effects.contains("restore:12"))
        assertTrue(f.engine.remoteRestorePending)
        assertTrue(f.step().remoteRestorePending)
    }

    @Test fun aRejectedOnWithoutIoRestoresOnlyNativeStateAndAllowsAnExplicitRetry() = runBlocking {
        val f = Fixture()
        f.targetResult = { GameTargetWrite(false, f.now, mayHaveReachedRemote = false) }
        f.step(); f.step()
        assertEquals(listOf(true), f.dirtyBeforeWrites) // Dirty before IO, cleared only by a definite no-write receipt.
        assertEquals(listOf("target:60"), f.effects.filter { it.startsWith("target:") })
        assertTrue(f.effects.contains("restore:12"))
        assertEquals(320, f.value.current)
        val stopped = f.step()
        assertFalse(stopped.remoteRestorePending)
        assertFalse(stopped.restoring)
        assertEquals(NativeGameModeController.Issue.REQUEST_FAILED, stopped.issue)
        repeat(5) { f.step() }
        assertEquals(1, f.effects.count { it == "prepare" })
        f.step(desired = false)
        f.targetResult = null
        assertTrue(f.start().active)
        assertEquals(2, f.effects.count { it == "prepare" })
    }

    @Test fun ownerLostBeforeOnIoCannotCreateARemoteCleanupObligation() = runBlocking {
        val f = Fixture()
        f.step()
        f.targetResult = {
            f.control = GameControlOwner(f.peer, 5, Any())
            GameTargetWrite(false, f.now, mayHaveReachedRemote = false)
        }
        f.step()
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertEquals(listOf("target:60"), f.effects.filter { it.startsWith("target:") })
        assertTrue(f.effects.contains("cancel:12"))
        assertTrue(f.effects.contains("restore:12"))
    }

    @Test fun anOffRejectedBeforeIoRetainsItsObligationAndRetriesOncePerExplicitChange() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.targetResult = { GameTargetWrite(false, f.now, mayHaveReachedRemote = false) }
        f.step(desired = false)
        f.report(1500) // An unrelated fresh report cannot confirm an Off command that was never written.
        assertTrue(f.step(desired = false).remoteRestorePending)
        repeat(4) { f.step(desired = false) }
        assertEquals(1, f.effects.count { it == "target:150" })
        f.now += 2501
        assertFalse(f.step(desired = false).restoring)
        f.targetResult = null
        assertTrue(f.step(desired = true).remoteRestorePending)
        repeat(3) { f.step(desired = true) }
        assertEquals(2, f.effects.count { it == "target:150" })
        assertEquals(1, f.effects.count { it == "target:60" })
        f.report(1500)
        f.step(); f.step()
        assertFalse(f.engine.remoteRestorePending)
    }

    @Test fun cancellingBeforeAnyOnWriteNeedsNoRemoteReadback() = runBlocking {
        val f = Fixture()
        f.step() // Native hold acquired, no AACP write yet.
        val off = f.step(desired = false)
        assertFalse(off.remoteRestorePending)
        assertTrue(off.restoring) // Still wait for the owned native restoration receipt.
        assertFalse(f.step(desired = false).restoring)
        assertFalse(f.effects.any { it.startsWith("target:") })
        assertTrue(f.effects.contains("restore:12"))
    }

    @Test fun replacementSocketAndControlSessionNeverReceiveOldCleanup() = runBlocking {
        val f = Fixture()
        f.step(); f.step() // Remote60 may now be in force.
        f.control = GameControlOwner(f.peer, 5, Any())
        f.step()
        assertEquals(listOf("target:60"), f.effects.filter { it.startsWith("target:") })
        assertTrue(f.effects.contains("restore:12"))
        val stopped = f.step()
        assertFalse(stopped.active)
        assertTrue(stopped.remoteRestorePending)
    }

    @Test fun equalNumericDelayIsFreshBySerialAndUnavailableOffOnlyQueriesOnce() = runBlocking {
        val f = Fixture()
        val off = f.step(desired = false)
        assertTrue(off.available)
        f.step(desired = false)
        assertEquals(1, f.queries)
        assertTrue(f.effects.isEmpty())
        f.step(); f.step()
        f.report(1500)
        assertTrue(f.step().active)
        assertTrue(f.clocks.isEmpty())
    }

    @Test fun noAacpOwnerWhileOffDoesNotContinuouslyQueryOrAcquireAudio() = runBlocking {
        val f = Fixture()
        repeat(5) { f.engine.tick(false, true, false, null) }
        assertEquals(1, f.queries)
        assertTrue(f.effects.isEmpty())
    }

    @Test fun missingFreshReportNeverBecomesActiveAndExpiredRestorationStopsHeartbeat() = runBlocking {
        val f = Fixture()
        f.step(); f.step()
        f.now += 2001
        assertFalse(f.step().active)
        assertTrue(f.effects.contains("target:150"))
        assertTrue(f.effects.contains("restore:12"))
        f.step()
        val before = f.effects.count { it.startsWith("heartbeat:") }
        repeat(5) { assertFalse(f.step().active) }
        assertEquals(before, f.effects.count { it.startsWith("heartbeat:") })
    }

    @Test fun onTimeActivationReportCanStartTheClockWhenThePollIsBrieflyLate() = runBlocking {
        for (arrival in listOf(1990L, 2010L)) {
            val f = Fixture()
            f.step(); f.step()
            f.now += arrival
            f.report(280)
            f.step()
            assertEquals(arrival < 2_000, f.clocks.isNotEmpty())
            if (arrival < 2_000) {
                f.completeClock()
                assertTrue(f.step().active)
            } else assertTrue(f.effects.contains("target:150"))
        }
    }

    @Test fun staleClockGenerationOrRequestTokenCannotCompleteTheTransition() = runBlocking {
        val f = Fixture()
        f.step(); f.step(); f.report(280); f.step(); f.completeClock()
        val complete = f.value
        f.value = complete.copy(clockEncoder = 99)
        assertFalse(f.step().active)
        f.value = complete.copy(clockRequest = complete.clockRequest - 1)
        assertFalse(f.step().active)
        f.value = complete.copy(clockPeer = f.peer.reversed())
        assertFalse(f.step().active)
        f.value = complete
        assertTrue(f.step().active)
    }

    @Test fun queuedTargetRequiresCurrentExactHoldingProofAndFinalCancellationFence() = runBlocking {
        val f = Fixture()
        f.step()
        val ready = f.value.copy(observedMs = f.now, leaseDeadlineMs = f.now + 3000)
        assertTrue(NativeGameTargetGuard.preflight(f.control, ready, 12, ready, 60, f.now))
        assertFalse(NativeGameTargetGuard.preflight(f.control, ready, 12, ready.copy(holding = false), 60, f.now))
        assertFalse(NativeGameTargetGuard.preflight(f.control, ready, 12,
            ready.copy(host = ready.host.copy(scoOrMicrophone = true)), 60, f.now))
        assertFalse(NativeGameTargetGuard.preflight(f.control, ready, 12,
            ready.copy(requestEncoder = 100), 60, f.now))
        assertFalse(NativeGameTargetGuard.preflight(f.control, ready, 12,
            ready.copy(leaseDeadlineMs = f.now), 60, f.now))
        assertFalse(NativeGameTargetGuard.preflight(f.control, ready, 12, ready, 60, f.now + 101))
        assertTrue(NativeGameTargetGuard.preflight(f.control, ready, 12,
            ready.copy(holding = false, host = ready.host.copy(streaming = false, encoderReady = false,
                scoOrMicrophone = true)), 150, f.now))
        assertTrue(NativeGameTargetGuard.finalWrite(true, 60, 1000, 1000, 5, 5, true, 2000))
        assertFalse(NativeGameTargetGuard.finalWrite(true, 60, 1000, 1000, 5, 6, true, 2000))
        assertFalse(NativeGameTargetGuard.finalWrite(true, 60, 1101, 1000, 5, 5, true, 2000))
        assertFalse(NativeGameTargetGuard.finalWrite(false, 150, 1000, 1000, 5, 5, false, 0))
        assertTrue(NativeGameTargetGuard.finalWrite(true, 150, 1000, 1000, 5, 6, false, 0))
    }

    @Test fun sameSessionResumeRetriesUnconfirmed150OnceBeforeApplyingAgain() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.value = f.value.copy(host = f.value.host.copy(streaming = false, startedMs = 0))
        f.step(); f.step()
        assertTrue(f.engine.remoteRestorePending)
        assertFalse(f.engine.nativeObligation)
        val before = f.effects.count { it == "target:150" }
        repeat(3) { f.step() }
        assertEquals(before, f.effects.count { it == "target:150" })
        f.value = f.value.copy(host = f.value.host.copy(streaming = true, startedMs = f.now))
        f.step()
        assertEquals(before, f.effects.count { it == "target:150" })
        f.now += 2501
        f.step(); f.step()
        assertEquals(before + 1, f.effects.count { it == "target:150" })
        f.report(900)
        f.step(); f.step()
        assertFalse(f.engine.remoteRestorePending)
        assertEquals(0, f.engine.holdSerial.toInt())
    }

    @Test fun aSecondUnselectedControllerCannotCancelTheSelectedControllersHold() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        val second = NativeGameModeEngine(f)
        val another = GameControlOwner(f.peer.reversed(), 90, Any())
        val before = f.effects.toList()
        assertFalse(second.tick(false, true, false, another).active)
        assertFalse(second.tick(true, true, false, another).active)
        second.shutdown(another)
        assertEquals(before, f.effects)
        assertEquals(96, f.value.current)
        assertTrue(f.step().active)
    }

    @Test fun originalBaseline96StillHoldsAndCannotMasqueradeAsARestoredReceipt() = runBlocking {
        val f = Fixture().apply { originalBaseline = 96 }
        assertTrue(f.start().active)
        assertFalse(f.value.restorePending)
        assertFalse(f.value.restored)
        assertTrue(f.step(desired = false).restoring)
        f.report(1500) // A fresh150ms report needs no finite clock adjustment.
        f.step(desired = false); val off = f.step(desired = false)
        assertFalse(off.restoring)
        assertFalse(off.remoteRestorePending)
        assertEquals(96, f.value.current)
        assertTrue(f.value.restored)
    }

    @Test fun manualRestartRechecksTheActiveHoldAgainstTheFreshQuery() = runBlocking {
        for (retarget in listOf(false, true)) {
            val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
            if (retarget) {
                f.report(1500)
                assertTrue(f.step(targetMs = 30).receiverTargetFeedbackPending)
            }
            val current = f.value
            assertTrue(f.engine.canRequestRestart(f.control, current))
            for (changed in listOf(current.copy(scoResumes = 1), current.copy(startedNs = current.startedNs + 1),
                current.copy(mediaCid = 71), current.copy(lease = current.lease + 1),
                current.copy(holding = false), current.copy(serial = current.serial + 1),
                current.copy(host = current.host.copy(scoOrMicrophone = true)))) {
                assertFalse(f.engine.canRequestRestart(f.control, changed))
            }
            assertFalse(f.engine.canRequestRestart(f.control.copy(ownerGeneration = 2), current))
        }
    }

    @Test fun feedingResetDuringSuccessorRestoreAllowsOnlyManualRecoveryOnThatStream() = runBlocking {
        val f = replacedFixture()
        val saved = f.savedRestore
        f.freshStart()
        assertTrue(f.step(desired = false).restoring)
        f.value = f.value.copy(encoderGeneration = f.value.encoderGeneration + 1)
        f.report(1500)
        assertTrue(f.step(desired = false).remoteRestorePending)
        assertFalse(f.engine.canRequestRestart())
        repeat(30) { assertTrue(f.step(desired = false).remoteRestorePending) }
        assertEquals(saved, f.savedRestore)
        assertEquals(listOf("replace:150"), f.effects)
        assertTrue(f.engine.canRequestRestart())
        val current = f.value
        for (changed in listOf(current.copy(mediaCid = 71), current.copy(lease = current.lease + 1),
            current.copy(encoderGeneration = current.encoderGeneration + 1),
            current.copy(host = current.host.copy(scoOrMicrophone = true)))) {
            assertFalse(f.engine.canRequestRestart(f.control, changed))
        }
        f.verifyRestartRestore(desired = false)
    }

    @Test fun nativeCallEntirelyBetweenPollsRebuildsTheBufferBeforeResuming() = runBlocking {
        val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
        f.effects.clear()
        f.clocks.clear()
        // The SCO link opened and closed. A2DP never stopped, but Bluetooth released the hold.
        f.value = f.value.copy(scoResumes = 1, holding = false, phase = 9,
            current = f.value.baseline, restorePending = false)
        f.report(1500)
        repeat(5) { assertFalse(f.step().active) }
        assertEquals(1, f.prefills)
        assertEquals(listOf("target:150"), f.effects.filter { it.startsWith("target:") })
        f.report(210)
        assertTrue(f.step().restoring)
        assertEquals(listOf(NativeGameModePolicy.Clock(9, 129)), f.clocks)
        f.now += 1_200
        f.completeClock()
        repeat(8) { f.step() }
        assertEquals("target:60", f.effects.last())
        f.report(1450)
        assertTrue(f.step().active)
        repeat(10) { assertTrue(f.step().active) }
        assertEquals(1, f.prefills)
    }

    @Test fun replacementRestoreNeedsANewReportAfterAnUnobservedNativeCall() = runBlocking {
        val f = replacedFixture()
        assertTrue(f.step(desired = false).restoring)
        f.report(1500)
        f.value = f.value.copy(scoResumes = 1)
        repeat(3) { assertTrue(f.step(desired = false).remoteRestorePending) }
        assertEquals(listOf("replace:150", "replace:150"), f.effects)
        f.report(1450)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertNull(f.savedRestore)
    }

    @Test fun nativeCallBeforeTheAppCallbackDoesNotLatchAHoldFailure() = runBlocking {
        for (appAlreadyBlocked in listOf(false, true)) {
            val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
            f.effects.clear()
            f.value = f.value.copy(holding = false, phase = 9, current = f.value.baseline, restorePending = false,
                host = f.value.host.copy(scoOrMicrophone = true))
            assertFalse(f.step(blocked = appAlreadyBlocked).active)
            f.report(1500)
            repeat(9) { assertFalse(f.step(blocked = true).active) }
            assertEquals(listOf("cancel:12", "target:150", "restore:12"),
                f.effects.filterNot { it.startsWith("heartbeat:") })
            f.value = f.value.copy(host = f.value.host.copy(scoOrMicrophone = false))
            f.step(); f.step()
            assertEquals(1, f.prefills)
            f.report(1500)
            repeat(6) { assertFalse(f.step().active) }
            assertEquals("target:60", f.effects.last())
            f.report(1470)
            assertTrue(f.step().active)
        }
    }

    @Test fun aCallInterruptingPrepareCanRetryOnceTheCallIsOver() = runBlocking {
        val f = Fixture().apply { enableJournal(); failPrepareBeforeController = true }
        f.step()
        f.value = f.value.copy(host = f.value.host.copy(scoOrMicrophone = true))
        repeat(5) { assertFalse(f.step().active) }
        assertEquals(0L, f.engine.holdSerial)
        assertEquals(1, f.effects.count { it == "prepare" })
        assertNull(f.savedRestore)
        f.failPrepareBeforeController = false
        f.value = f.value.copy(host = f.value.host.copy(scoOrMicrophone = false))
        f.step(); f.step()
        assertEquals("target:150", f.effects.last())
        f.report(1500)
        repeat(6) { f.step() }
        f.report(1470)
        assertTrue(f.step().active)
    }

    @Test fun unexpectedHoldLossStillRequiresExplicitRetryAfterAnAdaptiveBoost() = runBlocking {
        val f = Fixture(gameTargetMs = 15).apply {
            enableJournal()
            step(); step(); report(1500)
            assertTrue(step().active)
        }
        f.value = f.value.copy(senderGapEndUs = f.now * 1000, senderGapUs = 56_000)
        f.step(adaptive = true)
        f.report(700)
        assertEquals(60, f.step(adaptive = true).receiverTargetMs)
        f.value = f.value.copy(holding = false, phase = 9, current = f.value.baseline, restorePending = false)
        f.step(adaptive = true)
        f.report(1500)
        repeat(100) { assertFalse(f.step(adaptive = true).active) }
        assertEquals(NativeGameModeController.Issue.REQUEST_FAILED, f.step(adaptive = true).issue)
        assertEquals(1, f.effects.count { it == "prepare" })
    }

    @Test fun overlappingMicrophoneCleanupKeepsTheOriginalNormalWriteAndReport() = runBlocking {
        for (off in listOf(false, true)) {
            val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
            val hold = checkNotNull(f.engine.hold)
            f.effects.clear()
            f.step(desired = !off, blocked = !off)
            f.report(1500) // The reply is queued before the microphone worker takes the engine lock.
            f.now += 20
            f.engine.shutdown(f.control, hold)
            assertEquals(1, f.effects.count { it == "target:150" })
            assertEquals(1, f.effects.count { it == "restore:12" })
            assertFalse(f.step(desired = !off, blocked = true).remoteRestorePending)
            assertNull(f.savedRestore)
        }
    }

    @Test fun aMicrophoneInterruptingPrefillPreservesTheInFlightNormalWrite() = runBlocking {
        for (blockedPollFirst in listOf(false, true)) {
            val f = Fixture().apply { enableJournal(); freshStart(); awaitNormal() }
            val hold = checkNotNull(f.engine.hold)
            if (blockedPollFirst) f.step(blocked = true)
            f.engine.shutdown(f.control, hold)
            assertEquals(1, f.effects.count { it == "target:150" })
            assertEquals(1, f.effects.count { it == "restore:12" })
            f.report(210)
            assertFalse(f.step(blocked = true).remoteRestorePending)
            assertTrue(f.clocks.isEmpty())
        }
    }

    @Test fun aMicrophoneSessionBetweenPollsStillRefillsBeforeReapplyingGameMode() = runBlocking {
        val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
        val hold = checkNotNull(f.engine.hold)
        f.engine.shutdown(f.control, hold)
        f.report(210) // Receiver answered, but the microphone prevented clock correction.
        f.step()
        f.effects.clear()
        f.now += 3_000
        f.step(); f.step()
        assertEquals("target:150", f.effects.last())
        f.report(210)
        assertTrue(f.step().restoring)
        assertEquals(NativeGameModePolicy.Clock(9, 129), f.clocks.last())
        f.now += 1_200
        f.completeClock()
        repeat(8) { f.step() } // The low estimate expires after two seconds.
        assertEquals("target:60", f.effects.last())
        f.report(1450)
        assertTrue(f.step().active)
        f.effects.clear()
        f.engine.shutdown(f.control, hold) // Another queued cleanup cannot take the successor lease.
        assertTrue(f.effects.isEmpty())
        assertTrue(f.step().active)
    }

    @Test fun microphoneRecoveryRetriesSameOwnerCleanupEvenWithoutANewStart() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.value = f.value.copy(host = f.value.host.copy(scoOrMicrophone = true))
        f.step(blocked = true); f.step(blocked = true)
        val attempts = f.effects.count { it == "target:150" }
        f.value = f.value.copy(host = f.value.host.copy(scoOrMicrophone = false))
        f.step(blocked = false)
        assertEquals(attempts, f.effects.count { it == "target:150" })
        f.now += 2501
        f.step(); f.step()
        assertEquals(attempts + 1, f.effects.count { it == "target:150" })
        f.report(900)
        f.step(); f.step()
        assertFalse(f.engine.remoteRestorePending)
    }

    @Test fun anExplicitOffDuringCleanupWaitRetriesOnceAfterTheDeadline() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.value = f.value.copy(holding = false, current = f.value.baseline, restorePending = false)
        f.step() // The native hold ended; begin forced remote cleanup on the same running channel.
        f.step(desired = false)
        assertEquals(1, f.effects.count { it == "target:150" })
        f.now += 2501
        f.step(desired = false); f.step(desired = false)
        assertEquals(2, f.effects.count { it == "target:150" })
        // No reply to either write: the retained edge cannot become a polling retry loop.
        repeat(8) { f.now += 1000; f.step(desired = false) }
        assertEquals(2, f.effects.count { it == "target:150" })
        assertTrue(f.engine.remoteRestorePending)
    }

    @Test fun aControlReplacementDiscardsTheRetryRequestedDuringCleanup() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.step(blocked = true); f.step(blocked = false)
        val original = f.control
        f.control = GameControlOwner(f.peer, 5, Any())
        f.step()
        f.control = original
        f.now += 2501
        repeat(4) { f.step() }
        assertEquals(1, f.effects.count { it == "target:150" })
        assertTrue(f.engine.remoteRestorePending)
    }

    @Test fun anExpiredHoldCannotBorrowAZeroAdjustmentReportToBecomeActive() = runBlocking {
        val f = Fixture()
        f.step(); f.step()
        f.value = f.value.copy(holding = false, current = 320, restorePending = false)
        f.report(600)
        val expired = f.step()
        assertFalse(expired.active)
        assertTrue(f.effects.contains("target:150"))
        assertTrue(f.effects.contains("restore:12"))
        assertTrue(f.clocks.isEmpty())
    }

    @Test fun missingStatusAndAStillRunningEncoderCannotReleaseTheMicrophoneGate() = runBlocking {
        val f = Fixture()
        f.step()
        f.step()
        f.report(280)
        f.step()
        assertTrue(f.value.clockPending)
        f.snapshotAvailable = false
        f.step()
        assertTrue(f.engine.nativeObligation)
        f.snapshotAvailable = true
        f.value = f.value.copy(clockSettled = false)
        f.step(blocked = true)
        assertTrue(f.engine.nativeObligation)
        f.value = f.value.copy(clockSettled = true)
        f.step(blocked = true)
        assertFalse(f.engine.nativeObligation)
    }

    @Test fun offWithVerifiedReceiverStillOwesClockCleanupAfterTimeout() = runBlocking {
        for (missingStatus in listOf(true, false)) {
            val f = Fixture().apply { enableJournal(); assertTrue(start().active) }
            f.step(desired = false)
            f.report(740)
            f.step(desired = false)
            f.snapshotAvailable = !missingStatus
            f.value = f.value.copy(clockSettled = false)
            f.step(desired = false, blocked = !missingStatus)
            f.now += 2_600
            val state = f.step(desired = false)
            assertEquals(NativeGameModeController.Issue.RESTORE_UNCONFIRMED, state.issue)
            assertFalse(state.remoteRestorePending)
            assertTrue(f.engine.nativeObligation)
            f.snapshotAvailable = true
            f.value = f.value.copy(clockSettled = true)
            f.step(desired = false)
            assertFalse(f.engine.nativeObligation)
        }
    }

    @Test fun equalFlushBaselineDoesNotRetireAnInFlightClockCancellation() = runBlocking {
        val f = Fixture().apply { originalBaseline = 96 }
        assertTrue(f.start().active)
        f.step(blocked = true)
        f.value = f.value.copy(clockPending = true)
        assertFalse(f.value.restored)
        f.step(blocked = true)
        assertEquals(12, f.engine.holdSerial.toInt())
        assertTrue(f.engine.nativeObligation)
        f.value = f.value.copy(clockPending = false, clockInterval = 11)
        assertFalse(f.value.restored)
        f.value = f.value.copy(clockInterval = 10)
        assertTrue(f.value.restored)
    }

    @Test fun prepareFailureDoesNotHammerTheControllerUntilDeliberateRetry() = runBlocking {
        val f = Fixture().apply { refusePrepare = true }
        repeat(8) { assertFalse(f.step().active) }
        assertEquals(1, f.effects.count { it == "prepare" })
        f.step(desired = false)
        f.step(desired = true)
        assertEquals(2, f.effects.count { it == "prepare" })
    }

    @Test fun prepareRejectedBeforeControllerIoNeedsNeitherRestorationNorRemoteReadback() = runBlocking {
        val f = Fixture().apply { failPrepareBeforeController = true }
        f.step()
        assertEquals(12L, f.engine.holdSerial)
        val stopped = f.step()
        assertFalse(stopped.active)
        assertFalse(stopped.restoring)
        assertFalse(stopped.remoteRestorePending)
        assertFalse(f.engine.nativeObligation)
        assertEquals(0L, f.engine.holdSerial)
        assertEquals(NativeGameModeController.Issue.REQUEST_FAILED, stopped.issue)
        assertFalse(f.value.restored) // No controller readback is invented to release this failed request.
        repeat(8) { f.step() }
        assertEquals(listOf("prepare", "heartbeat:12"), f.effects)
        f.step(desired = false)
        f.failPrepareBeforeController = false
        assertTrue(f.start().active)
        assertEquals(2, f.effects.count { it == "prepare" })
    }

    @Test fun aNewEncoderCanRetryAfterTheExactOldPrepareWasRejectedWithoutIo() = runBlocking {
        val f = Fixture().apply { failPrepareBeforeController = true }
        f.step()
        f.value = f.value.copy(encoderGeneration = 10) // Request still names the original encoder9.
        f.failPrepareBeforeController = false
        f.step()
        assertEquals(2, f.effects.count { it == "prepare" })
        assertEquals(10L, f.value.requestEncoder)
        assertFalse(f.effects.any { it.startsWith("cancel:") || it.startsWith("restore:") || it.startsWith("target:") })
    }

    @Test fun unrelatedNoopReceiptsCannotSettleAnOutstandingPrepare() = runBlocking {
        for (replace in listOf<(GameNativeReceipt) -> GameNativeReceipt>(
                { it.copy(serial = 13) }, { it.copy(requestPeer = it.requestPeer.reversed()) },
                { it.copy(requestMedia = 99) }, { it.copy(requestEncoder = 99) },
                { it.copy(requestAcl = 65) })) {
            val f = Fixture().apply { failPrepareBeforeController = true }
            f.step()
            f.value = replace(f.value)
            f.step(desired = false)
            f.now += 3001
            val unresolved = f.step(desired = false)
            assertEquals(12L, f.engine.holdSerial)
            assertFalse(unresolved.active)
            assertEquals(NativeGameModeController.Issue.RESTORE_UNCONFIRMED, unresolved.issue)
            assertFalse(f.value.restored)
        }
    }

    @Test fun aDelayedNoopProofSettlesOnlyItsNativeRequestWithoutAReadbackClaim() = runBlocking {
        val f = Fixture().apply { failPrepareBeforeController = true }
        f.step()
        val proof = f.value
        f.value = proof.copy(noControllerMutation = false)
        f.step(desired = false)
        f.now += 3001
        assertEquals(NativeGameModeController.Issue.RESTORE_UNCONFIRMED, f.step(desired = false).issue)
        f.value = proof
        val settled = f.step(desired = false)
        assertFalse(settled.restoring)
        assertFalse(settled.remoteRestorePending)
        assertEquals(0L, f.engine.holdSerial)
        assertFalse(f.value.restored)
    }

    @Test fun aNoopReceiptCannotDiscardAnUnconfirmedRemoteTarget() = runBlocking {
        val f = Fixture()
        f.step(); f.step() // The60ms target may have reached the AirPods.
        f.value = f.unchangedPrepare()
        f.step(desired = false)
        f.now += 3001
        val unresolved = f.step(desired = false)
        assertTrue(unresolved.remoteRestorePending)
        assertEquals(12L, f.engine.holdSerial)
        assertFalse(unresolved.active)
        assertEquals(listOf("target:60", "target:150"), f.effects.filter { it.startsWith("target:") })
    }

    @Test fun successfulCleanupAfterMissingReportDoesNotAutomaticallyResend60() = runBlocking {
        val f = Fixture()
        f.step(); f.step()
        f.now += 2001
        f.step() // Missing On report; cancel,150,exact native restore.
        f.report(900)
        f.step()
        repeat(8) {
            val stopped = f.step()
            assertFalse(stopped.active)
            assertEquals(NativeGameModeController.Issue.REPORT_UNCONFIRMED, stopped.issue)
        }
        assertEquals(1, f.effects.count { it == "target:60" })
        assertEquals(1, f.effects.count { it == "prepare" })
        f.value = f.value.copy(host = f.value.host.copy(startedMs = f.now))
        f.now += 500
        f.step()
        assertEquals(2, f.effects.count { it == "prepare" })
    }

    @Test fun settledOnClockRefusalImmediatelyRollsBackInsteadOfWaitingForDeadline() = runBlocking {
        val f = Fixture()
        f.step(); f.step(); f.report(340); f.step()
        f.value = f.value.copy(clockPending = false, clockPhase = 0, clockSerial = 0)
        val rejected = f.step()
        assertFalse(rejected.active)
        assertEquals(NativeGameModeController.Issue.CLOCK_UNCONFIRMED, rejected.issue)
        assertTrue(f.effects.contains("target:150"))
        assertTrue(f.effects.contains("restore:12"))
        assertTrue(rejected.remoteRestorePending)
    }

    @Test fun usableOffReportSettlesRemoteTimingEvenWhenTheClockRefusesOrCancels() = runBlocking {
        // Submission refusal, encoder admission refusal, and cancellation after admission.
        for (phase in listOf(null, 0, 5)) {
            val f = Fixture().apply { refuseRestoreClock = phase == null }
            assertTrue(f.start().active)
            f.step(desired = false)
            f.report(740)
            val reported = f.step(desired = false)
            assertFalse(reported.remoteRestorePending)
            if (phase != null) {
                assertTrue(reported.restoring)
                f.value = f.value.copy(clockPending = false, clockPhase = phase,
                    clockSerial = if (phase == 0) 0 else f.value.clockSerial + 1)
                f.step(desired = false)
            }
            assertTrue(f.effects.contains("restore:12"))
            assertEquals(320, f.value.current)
            val stopped = f.step(desired = false)
            assertFalse(stopped.active)
            assertFalse(stopped.restoring)
            assertFalse(stopped.remoteRestorePending)
            assertEquals(0L, f.engine.holdSerial)
            assertEquals(NativeGameModeController.Issue.CLOCK_UNCONFIRMED, stopped.issue)
        }
    }

    @Test fun offClockDeadlineExplicitlyReleasesHoldingInsteadOfWaitingForLeaseExpiry() = runBlocking {
        val f = Fixture()
        assertTrue(f.start().active)
        f.step(desired = false); f.report(740); f.step(desired = false)
        // A clock can be armed at the normal interval. The local receipt must still show that it has settled.
        f.value = f.value.copy(clockPending = false, clockPhase = 2,
            clockSerial = f.value.clockSerial + 1, clockInterval = 10)
        f.now += 15_001
        val timedOut = f.step(desired = false)
        assertFalse(timedOut.active)
        assertTrue(f.effects.contains("restore:12"))
        assertFalse(timedOut.remoteRestorePending)
        f.step(desired = false)
        assertTrue(f.engine.nativeObligation)
        assertEquals(12L, f.engine.holdSerial)
        f.value = f.value.copy(clockPhase = 5)
        val stopped = f.step(desired = false)
        assertFalse(stopped.restoring)
        assertEquals(0L, f.engine.holdSerial)
        assertEquals(NativeGameModeController.Issue.CLOCK_UNCONFIRMED, stopped.issue)
    }

    @Test fun receiverTargetRequiresDurableIntentBeforeTheFirstWrite() = runBlocking {
        val f = Fixture().apply { enableJournal(); failJournal = true }
        f.step(); f.step()
        assertTrue(f.effects.contains("restore:12"))
        assertFalse(f.effects.contains("target:60"))
        assertNull(f.savedRestore)

        val refused = Fixture().apply {
            enableJournal()
            targetResult = { GameTargetWrite(false, now, mayHaveReachedRemote = false) }
        }
        refused.step(); refused.step()
        assertNull(refused.savedRestore)
    }

    private suspend fun replacedFixture(): Fixture {
        val old = Fixture().apply { enableJournal() }
        assertTrue(old.start().active)
        old.report(570)
        return Fixture().apply {
            now = old.now + 3_000
            savedRestore = old.savedRestore
            value = old.value.copy(holding = false, current = old.value.baseline, restorePending = false,
                phase = 9, clockPhase = 5)
        }
    }

    @Test fun rejectedPrepareRechecksForAnOutstandingRestoreOnceOnTheSamePair() = runBlocking {
        val f = replacedFixture()
        val saved = f.savedRestore
        f.savedRestore = null // Initial lookup had no record. The atomic prepare check disagrees.
        f.report(1500)
        f.refusePrepare = true
        f.step()
        assertEquals(listOf("prepare"), f.effects)
        f.savedRestore = saved
        f.refusePrepare = false
        repeat(5) { assertTrue(f.step(desired = false).remoteRestorePending) }
        assertEquals(listOf("prepare", "replace:150"), f.effects)
        f.report(1500)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertNull(f.savedRestore)
        f.step()
        assertEquals(listOf("prepare", "replace:150", "prepare"), f.effects)
    }

    @Test fun replacementRestoresTheExactReceiverBeforePreparingANewNativeLease() = runBlocking {
        val f = replacedFixture()
        f.value = f.value.copy(clockSettled = false)
        assertTrue(f.step().remoteRestorePending)
        assertTrue(f.effects.isEmpty())
        f.value = f.value.copy(clockSettled = true)
        val waiting = f.step()
        assertTrue(waiting.restoring)
        assertEquals(listOf("replace:150"), f.effects)
        f.report(65535)
        assertTrue(f.step().remoteRestorePending)
        f.report(1500)
        assertFalse(f.step().remoteRestorePending)
        assertNull(f.savedRestore)
        assertEquals(listOf("replace:150", "prepare"), f.effects)
    }

    @Test fun unknownFirmwareTextDoesNotStrandAPro3ReceiverRestoreAfterReconnect() = runBlocking {
        val metadata = AppleMetadata(model = AirPodsModel.AIRPODS_PRO_3, modelNumber = "A3063",
            version1 = "124.9876.1000")
        val f = replacedFixture()
        val eligible = NativeGameModePolicy.supportsReceiver(metadata)
        assertNull(metadata.firmwareMajor)
        val restoring = f.step(desired = false, eligible = eligible)
        assertTrue(restoring.remoteRestorePending)
        assertFalse(restoring.active)
        assertEquals(listOf("replace:150"), f.effects)
        f.report(1500)
        assertFalse(f.step(desired = false, eligible = eligible).remoteRestorePending)
        assertNull(f.savedRestore)
        assertEquals(listOf("replace:150"), f.effects)
    }

    @Test fun aReplacementRestoreUsesTheArrivalTimeEvenWhenPolledLate() = runBlocking {
        for (arrival in listOf(1999L, 2001L)) {
            val f = replacedFixture()
            f.step(desired = false)
            f.now += arrival
            f.report(740)
            val polled = f.step(desired = false)
            assertEquals(arrival > 2000, polled.remoteRestorePending)
            assertEquals(arrival > 2000, f.savedRestore != null)
            assertEquals(if (arrival > 2000) listOf("replace:150", "replace:150") else listOf("replace:150"), f.effects)
        }
    }

    @Test fun replacedReceiverNeverWritesBasedOnALowReportOrMismatchedReceipt() = runBlocking {
        val noJournal = replacedFixture().apply { savedRestore = null; report(570) }
        assertEquals(NativeGameModeController.Issue.WAITING_FOR_TIMING, noJournal.step().issue)
        assertTrue(noJournal.effects.isEmpty())

        val wrongReceipts: List<(GameNativeReceipt) -> GameNativeReceipt> = listOf(
            { it.copy(serial = it.serial + 1) }, { it.copy(lease = it.lease + 1) },
            { it.copy(operation = 1) }, { it.copy(mediaCid = it.mediaCid + 1) },
            { it.copy(acl = it.acl + 1) }, { it.copy(encoderGeneration = it.encoderGeneration + 1) },
            { it.copy(startedNs = it.startedNs - 1) },
            { it.copy(startedNs = it.startedNs + 1, requestEncoder = it.requestEncoder + 1) })
        for (change in wrongReceipts) {
            val f = replacedFixture()
            f.value = change(f.value)
            assertTrue(f.step().remoteRestorePending)
            assertTrue(f.effects.isEmpty())
        }
    }

    @Test fun aFeedingResetAllowsOnlyManualRestartUntilANewStartConfirmsTheRestore() = runBlocking {
        for (desired in listOf(false, true)) {
            val f = replacedFixture()
            val old = f.savedRestore!!.copy(startedNs = 100_000_000L)
            f.savedRestore = old
            f.value = f.value.copy(encoderGeneration = old.encoder + 1, startedNs = old.startedNs,
                host = f.value.host.copy(startedMs = 100L))
            repeat(60) { assertTrue(f.step(desired = desired).remoteRestorePending) }
            assertTrue(f.engine.canRequestRestart())
            assertFalse(old.canRestoreReceiver(f.value))
            assertTrue(f.effects.isEmpty())
            assertEquals(old, f.savedRestore)

            val reset = f.value
            for (invalid in listOf(reset.copy(serial = reset.serial + 1), reset.copy(lease = reset.lease + 1),
                reset.copy(requestEncoder = reset.encoderGeneration), reset.copy(acl = reset.acl + 1),
                reset.copy(mediaCid = reset.mediaCid + 1), reset.copy(server = null),
                reset.copy(encoderGeneration = old.encoder), reset.copy(encoderGeneration = old.encoder + 2),
                reset.copy(host = reset.host.copy(peer = f.peer.reversed())),
                reset.copy(host = reset.host.copy(scoOrMicrophone = true)), reset.copy(holding = true),
                reset.copy(current = 96), reset.copy(clockSettled = false), reset.copy(restorePending = true))) {
                assertFalse(f.engine.canRequestRestart(f.control, invalid))
            }
            assertFalse(f.engine.canRequestRestart(f.control.copy(ownerGeneration = 1)))
            f.step(desired = desired, blocked = true)
            assertFalse(f.engine.canRequestRestart())
            f.step(desired = desired)
            assertTrue(f.engine.canRequestRestart())

            f.verifyRestartRestore(desired)
        }
    }

    private suspend fun Fixture.verifyRestartRestore(desired: Boolean, replaceEncoder: Boolean = false) {
        value = value.copy(startedNs = 0, routeValid = false,
            host = value.host.copy(streaming = false, encoderReady = false, startedMs = 0))
        step(desired = desired)
        assertFalse(engine.canRequestRestart())
        if (replaceEncoder) value = value.copy(encoderGeneration = value.encoderGeneration + 1)
        freshStart()
        report(1500) // From the new Start, but before the restore.
        if (desired) awaitNormal() else step(desired = false)
        assertEquals(if (desired) "target:150" else "replace:150", effects.last())
        assertFalse(engine.canRequestRestart())
        assertTrue(step(desired = desired).remoteRestorePending)
        report(1500)
        if (desired) {
            repeat(6) { assertFalse(step().active) }
            assertEquals("target:60", effects.last())
            report(1470)
            assertTrue(step().active)
        } else {
            assertFalse(step(desired = false).remoteRestorePending)
            assertNull(savedRestore)
        }
    }

    @Test fun liveNativeReplacementRestoresTheSameReceiverBeforeReapplyingTheRequestedMode() = runBlocking {
        val f = Fixture().apply { enableJournal() }
        assertTrue(f.start().active)
        val saved = f.savedRestore
        f.effects.clear()
        f.value = f.value.copy(server = "11234567-89ab-cdef-0123-456789abcdef", holding = false,
            restorePending = false, baselineKnown = false, currentKnown = false)
        // The new process can reuse every native number. They grant no authority over the old hold.
        val waiting = f.step()
        assertTrue(waiting.desiredOn)
        assertFalse(waiting.active)
        assertTrue(waiting.remoteRestorePending)
        assertEquals(13L, f.engine.holdSerial)
        assertEquals(listOf("prepare"), f.effects)
        assertEquals(saved, f.savedRestore)
        assertTrue(f.step().remoteRestorePending)
        assertEquals(f.value.server, f.savedRestore?.server)
        assertFalse(f.step().active) // Existing timing cannot confirm this write.
        f.report(1500)
        repeat(6) { assertFalse(f.step().active) }
        assertEquals(listOf("target:150", "target:60"), f.effects.filter { it.startsWith("target:") })
        f.report(1490)
        assertTrue(f.step().active)
    }

    @Test fun liveAacpReplacementUsesTheExactSettledNativeReceipt() = runBlocking {
        val f = Fixture().apply { enableJournal() }
        assertTrue(f.start().active)
        f.control = GameControlOwner(f.peer, 5, Any())
        val expired = f.step(desired = false)
        assertTrue(expired.remoteRestorePending)
        assertFalse(f.effects.contains("replace:150"))
        f.effects.clear()
        assertTrue(f.step(desired = false).restoring)
        assertEquals(listOf("replace:150"), f.effects)
        f.report(1500)
        assertFalse(f.step(desired = false).remoteRestorePending)
    }

    @Test fun retiredMediaNeverDropsTheReceiverDebtOrWritesToADifferentPeer() = runBlocking {
        val f = replacedFixture()
        val samePeer = f.value
        val otherPeer = listOf(2, 2, 3, 4, 5, 6)
        val successor = samePeer.host.copy(mediaGeneration = samePeer.host.mediaGeneration + 1)
        f.value = samePeer.copy(host = successor.copy(peer = otherPeer))
        f.control = GameControlOwner(otherPeer, 5, Any())
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertNotNull(f.savedRestore)
        assertTrue(f.effects.isEmpty())
        f.control = GameControlOwner(f.peer, 6, Any())
        f.value = samePeer.copy(host = successor.copy(streaming = false))
        assertTrue(f.step(desired = false).remoteRestorePending)
        assertTrue(f.effects.isEmpty())
        f.value = samePeer.copy(host = successor, mediaCid = samePeer.mediaCid + 1)
        assertTrue(f.step(desired = false).restoring)
        assertEquals(listOf("replace:150"), f.effects)
        f.report(1500)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertNull(f.savedRestore)
        assertEquals(listOf("replace:150"), f.effects)
    }

    @Test fun anotherPairCanPrepareWhileThePreviousPairStillOwesARestore() = runBlocking {
        val f = replacedFixture()
        val original = f.savedRestore
        f.step(desired = false)
        f.effects.clear()
        val otherPeer = f.peer.reversed()
        f.control = GameControlOwner(otherPeer, 5, Any())
        f.value = f.value.copy(host = f.value.host.copy(peer = otherPeer, mediaGeneration = 8))
        f.report(1500)
        assertFalse(f.step().remoteRestorePending)
        assertEquals(listOf("prepare"), f.effects)
        assertEquals(original, f.savedRestore)
    }

    @Test fun replacementCanRestoreAfterANewerStartOnTheSameMediaGeneration() = runBlocking {
        val f = replacedFixture()
        f.value = f.value.copy(startedNs = f.value.startedNs + 1, encoderGeneration = f.value.encoderGeneration + 1,
            host = f.value.host.copy(startedMs = 1, streaming = false))
        assertTrue(f.step(desired = false).remoteRestorePending)
        assertTrue(f.effects.isEmpty())
        f.value = f.value.copy(host = f.value.host.copy(streaming = true))
        assertTrue(f.step(desired = false).restoring)
        f.report(1500)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertEquals(listOf("replace:150"), f.effects)
        assertNull(f.savedRestore)
    }

    @Test fun replacementRequiresNewControlOwnershipAndDoesNotRepeatAnUnconfirmedWrite() = runBlocking {
        val f = replacedFixture()
        f.step(desired = false, blocked = true)
        assertTrue(f.effects.isEmpty())
        f.step(desired = false)
        f.control = f.control.copy(session = f.control.session + 1, socket = Any())
        f.report(1500)
        assertTrue(f.step(desired = false).remoteRestorePending)
        f.now += 3_000
        repeat(5) { assertTrue(f.step(desired = false, blocked = it % 2 == 0).remoteRestorePending) }
        assertEquals(listOf("replace:150"), f.effects)
        assertNotNull(f.savedRestore)
    }

    @Test fun replacementAutomaticallyRetriesOneUnconfirmedRestoreOnTheSameRoute() = runBlocking {
        val f = replacedFixture()
        assertTrue(f.step().restoring)
        f.report(0)
        f.now += 2_100
        assertTrue(f.step().restoring)
        assertEquals(listOf("replace:150", "replace:150"), f.effects)
        f.now += 2_100
        assertTrue(f.step().remoteRestorePending)
        assertEquals(listOf("replace:150", "replace:150"), f.effects)
    }

    @Test fun offAllowsManualRestartOnlyAfterTheFinalReplacementDeadlineOnTheSameIdleRoute() = runBlocking {
        val f = replacedFixture()
        val saved = f.savedRestore
        assertTrue(f.step(desired = false).restoring)
        f.now += NativeGameModePolicy.REPORT_WINDOW_MS + 1
        assertFalse(f.engine.canRequestRestart()) // Retry has not happened yet.
        assertTrue(f.step(desired = false).restoring)
        assertFalse(f.engine.canRequestRestart())
        f.now += NativeGameModePolicy.REPORT_WINDOW_MS
        assertFalse(f.engine.canRequestRestart())
        f.now++
        assertTrue(f.engine.canRequestRestart())
        val expired = f.step(desired = false)
        assertFalse(expired.restoring)
        assertTrue(expired.remoteRestorePending)
        assertTrue(f.engine.canRequestRestart())
        assertEquals(saved, f.savedRestore)
        assertEquals(listOf("replace:150", "replace:150"), f.effects)

        // The controller repeats admission using its fresh host query just before playback is paused.
        for (invalid in listOf(f.value.copy(busy = true), f.value.copy(restorePending = true),
            f.value.copy(clockSettled = false), f.value.copy(mediaCid = f.value.mediaCid + 1),
            f.value.copy(startedNs = f.value.startedNs + 1),
            f.value.copy(host = f.value.host.copy(scoOrMicrophone = true)))) {
            assertFalse(f.engine.canRequestRestart(f.control, invalid))
        }
        assertTrue(f.step(desired = false, blocked = true).remoteRestorePending)
        assertFalse(f.engine.canRequestRestart())
        f.step(desired = false)
        assertTrue(f.engine.canRequestRestart())
        f.control = f.control.copy(session = f.control.session + 1, socket = Any())
        assertFalse(f.engine.canRequestRestart())
        assertTrue(f.step(desired = false).remoteRestorePending)
        assertFalse(f.engine.canRequestRestart())
        assertEquals(saved, f.savedRestore)
        assertEquals(2, f.effects.size)
    }

    @Test fun aFreshStartAfterTheRestartStillRequiresItsOwnReceiverConfirmation() = runBlocking {
        val f = replacedFixture()
        val saved = f.savedRestore
        repeat(2) {
            f.step(desired = false)
            f.now += NativeGameModePolicy.REPORT_WINDOW_MS + 1
        }
        assertTrue(f.engine.canRequestRestart())
        f.freshStart()
        assertTrue(f.step(desired = false).restoring)
        assertFalse(f.engine.canRequestRestart())
        assertEquals(saved, f.savedRestore)
        assertEquals(List(3) { "replace:150" }, f.effects)
        f.report(1500)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertNull(f.savedRestore)
    }

    @Test fun locallyRefusedRetryWaitsForAdmissionAndKeepsTheLastWireAttempt() = runBlocking {
        for (change in listOf("toggle", "unblock", "target")) {
            val f = replacedFixture()
            f.step(desired = false)
            f.now += NativeGameModePolicy.REPORT_WINDOW_MS + 1
            f.replacedWritePossible = false
            f.step(desired = false)
            assertFalse(f.engine.canRequestRestart())
            f.replacedWritePossible = true
            repeat(30) { f.step(desired = false) }
            assertEquals(List(2) { "replace:150" }, f.effects)
            if (change == "unblock") f.step(desired = false, blocked = true)
            val target = if (change == "target") 30 else f.gameTargetMs
            val desired = change == "toggle"
            assertTrue(f.step(desired, targetMs = target).restoring)
            assertEquals(List(3) { "replace:150" }, f.effects)
            assertFalse(f.engine.canRequestRestart())
            f.report(1500)
            assertFalse(f.step(desired, targetMs = target).remoteRestorePending)
            assertNull(f.savedRestore)
        }
    }

    @Test fun rejectedRetryCannotMoveToAnotherOwnerOrSpendAnotherWireRetry() = runBlocking {
        for (changedOwner in listOf(false, true)) {
            val f = replacedFixture()
            f.step(desired = false)
            f.now += NativeGameModePolicy.REPORT_WINDOW_MS + 1
            f.replacedWritePossible = false
            f.step(desired = false)
            f.replacedWritePossible = true
            if (changedOwner) f.control = f.control.copy(session = f.control.session + 1, socket = Any())
            repeat(3) {
                f.step(desired = false, blocked = true)
                f.step(desired = false)
                f.now += NativeGameModePolicy.REPORT_WINDOW_MS + 1
            }
            assertEquals(List(if (changedOwner) 2 else 3) { "replace:150" }, f.effects)
            assertEquals(!changedOwner, f.engine.canRequestRestart())
            assertNotNull(f.savedRestore)
        }
    }

    @Test fun interruptedFirstRestoreWaitsAndRequiresProofFromItsOwnRetry() = runBlocking {
        val f = replacedFixture()
        f.cancelDuringReplacement = true
        try {
            f.step(desired = false)
            fail("Expected the interrupted write to cancel this poll")
        } catch (_: kotlinx.coroutines.CancellationException) {
            f.cancelDuringReplacement = false
        }
        f.report(1500)
        assertTrue(f.step(desired = false).restoring)
        assertEquals(listOf("replace:150"), f.effects)
        assertNotNull(f.savedRestore)
        f.now += NativeGameModePolicy.REPORT_WINDOW_MS + 1
        assertTrue(f.step(desired = false).restoring)
        assertEquals(List(2) { "replace:150" }, f.effects)
        assertFalse(f.engine.canRequestRestart())
        f.report(1500)
        assertFalse(f.step(desired = false).remoteRestorePending)
        assertNull(f.savedRestore)
    }

    @Test fun interruptedRetryWithoutProofOfRefusalDoesNotSendAgain() = runBlocking {
        val f = replacedFixture()
        f.step(desired = false)
        f.now += NativeGameModePolicy.REPORT_WINDOW_MS + 1
        f.cancelDuringReplacement = true
        try {
            f.step(desired = false)
            fail("Expected the interrupted write to cancel this poll")
        } catch (_: kotlinx.coroutines.CancellationException) {
            f.cancelDuringReplacement = false
        }
        assertFalse(f.engine.canRequestRestart())
        f.now += NativeGameModePolicy.REPORT_WINDOW_MS + 1
        assertTrue(f.engine.canRequestRestart())
        f.step(desired = false, blocked = true)
        repeat(30) { f.step(desired = false) }
        assertEquals(List(2) { "replace:150" }, f.effects)
        assertNotNull(f.savedRestore)
    }

    @Test fun noWireReplacementRefusalCanRetryOnAnOwnershipOrAdmissionChange() = runBlocking {
        for (change in listOf("toggle", "new control session", "unblock")) {
            val f = replacedFixture().apply { replacedWritePossible = false }
            assertTrue(f.step(desired = false, blocked = true).remoteRestorePending)
            assertTrue(f.effects.isEmpty())
            f.step(desired = false)
            repeat(3) { f.step(desired = false) }
            assertEquals(listOf("replace:150"), f.effects)
            f.replacedWritePossible = true
            if (change == "new control session")
                f.control = f.control.copy(session = f.control.session + 1, socket = Any())
            if (change == "unblock") f.step(desired = false, blocked = true)
            val desired = change == "toggle"
            f.step(desired = desired)
            assertEquals(listOf("replace:150", "replace:150"), f.effects)
            f.report(1500)
            assertFalse(f.step(desired = desired).remoteRestorePending)
            assertNull(f.savedRestore)
        }
    }
}
