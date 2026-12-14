package me.kavishdevar.librepods.core.devices

import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.StemCameraAction
import me.kavishdevar.librepods.core.data.StemPressBud
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.core.data.StemSwipeAction
import org.junit.Assert.*
import org.junit.Test

class StemGestureSessionTest {
    private val socket = Any()
    private val local = StemGestureContext(localControlConnection = true)
    private val choice = AppleSettings(leftSinglePressAction = StemAction.DO_NOTHING,
        leftLongPressAction = StemAction.DIGITAL_ASSISTANT)
    private val writes = mutableListOf<Int>()
    private val write: (Int) -> Boolean = { writes += it; true }

    @Test fun conflatedPeerTakeoverRearmsNonzeroMaskOnceAndRetriesFailedWrite() {
        val owner = StemGestureSession<Any>()
        owner.updateContext(socket, 1, local, choice, write)
        owner.configure(socket, 1, choice, write)
        val returned = local.copy(ownerGeneration = 1)
        assertFalse(owner.updateContext(socket, 1, returned, choice) { false })
        assertNull(owner.executionGeneration)
        repeat(2) { assertTrue(owner.updateContext(socket, 1, returned, choice, write)) }
        assertEquals(1L, owner.executionGeneration)
        assertEquals(listOf(15, 15), writes)
        assertTrue(owner.updateSettings(socket, 1, AppleSettings(), write))
        assertTrue(owner.updateContext(socket, 1, returned.copy(ownerGeneration = 2), AppleSettings(), write))
        assertEquals(listOf(15, 15, 0), writes)
    }

    @Test fun initializationCanClearDelegationBeforeEligibilityArrives() {
        val owner = StemGestureSession<Any>()
        assertTrue(owner.configure(socket, 1, choice, write))
        assertEquals(listOf(0), writes)
        assertNull(owner.action(socket, 1, StemPressType.LONG_PRESS, StemPressBud.LEFT))
        assertTrue(owner.updateContext(socket, 1, local, choice, write))
        assertEquals(listOf(0, 15), writes)
        assertEquals(15, owner.state.requestedMask)
        assertEquals(StemAction.DIGITAL_ASSISTANT, owner.action(socket, 1, StemPressType.LONG_PRESS, StemPressBud.LEFT))
    }

    @Test fun preInitializationContextCannotSendOrResolveAnAction() {
        val owner = StemGestureSession<Any>()
        assertTrue(owner.updateContext(socket, 1, local, choice, write))
        assertTrue(writes.isEmpty())
        assertNull(owner.state.requestedMask)
        assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertTrue(owner.configure(socket, 1, choice, write))
        assertEquals(listOf(15), writes)
    }

    @Test fun cameraOverrideUsesLatestSettingsWhenItEndsAndRetainsOtherOwners() {
        val owner = StemGestureSession<Any>()
        val camera = local.copy(foregroundCameraPackage = "example.camera")
        val original = AppleSettings(leftLongPressAction = StemAction.DIGITAL_ASSISTANT,
            cameraAction = StemCameraAction.SINGLE, cameraPackage = "example.camera")
        owner.updateContext(socket, 1, camera, original, write)
        owner.configure(socket, 1, original, write)
        val changed = original.copy(leftSinglePressAction = StemAction.DO_NOTHING,
            rightDoublePressAction = StemAction.PREVIOUS_TRACK)
        assertTrue(owner.updateSettings(socket, 1, changed, write))
        assertEquals(listOf(15), writes)
        assertEquals(StemAction.CAMERA_SHUTTER, owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertEquals(StemAction.PREVIOUS_TRACK, owner.action(socket, 1, StemPressType.DOUBLE_PRESS, StemPressBud.RIGHT))
        assertTrue(owner.updateContext(socket, 1, local, changed, write))
        assertEquals(listOf(15), writes)
        assertFalse(owner.state.cameraActive)
        assertEquals(StemAction.DO_NOTHING, owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertEquals(StemAction.DIGITAL_ASSISTANT, owner.action(socket, 1, StemPressType.LONG_PRESS, StemPressBud.LEFT))
    }

    @Test fun suspensionWritesZeroAndFailureCannotKeepExecutingTheOldHostPolicy() {
        val owner = StemGestureSession<Any>()
        owner.updateContext(socket, 1, local, choice, write)
        owner.configure(socket, 1, choice, write)
        assertFalse(owner.updateContext(socket, 1, local.copy(callActive = true), choice) { false })
        assertNull(owner.state.requestedMask)
        assertEquals(0, owner.state.desiredMask)
        assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertTrue(owner.updateContext(socket, 1, local.copy(callActive = true), choice, write))
        assertEquals(listOf(15, 0), writes)
        assertTrue(owner.updateContext(socket, 1, local, choice, write))
        assertEquals(listOf(15, 0, 15), writes)
        assertTrue(owner.updateContext(socket, 1, local.copy(localControlConnection = false), choice, write))
        assertEquals(listOf(15, 0, 15, 0), writes)
        assertNull(owner.action(socket, 1, StemPressType.LONG_PRESS, StemPressBud.LEFT))
    }

    @Test fun reconnectAndSameSocketNewSessionRetireEveryOldEventAndRequireFreshContext() {
        val owner = StemGestureSession<Any>()
        owner.updateContext(socket, 1, local, choice, write)
        owner.configure(socket, 1, choice, write)
        assertTrue(owner.configure(socket, 2, choice, write))
        assertEquals(listOf(15, 0), writes)
        assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertNull(owner.action(socket, 2, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        owner.updateContext(socket, 2, local, choice, write)
        assertEquals(StemAction.DO_NOTHING, owner.action(socket, 2, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        val replacement = Any()
        owner.updateContext(replacement, 3, local, choice, write)
        owner.configure(replacement, 3, choice, write)
        assertFalse(owner.retire(socket))
        assertNull(owner.action(socket, 2, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertEquals(StemAction.DO_NOTHING, owner.action(replacement, 3, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertTrue(owner.retire(replacement))
        assertNull(owner.state.requestedMask)
        assertNull(owner.action(replacement, 3, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
    }

    @Test fun retirementInsideAWriteCannotPublishItsCompletionOrReviveActions() {
        val owner = StemGestureSession<Any>()
        owner.updateContext(socket, 1, local, choice, write)
        assertFalse(owner.configure(socket, 1, choice) { owner.retire(socket); true })
        assertNull(owner.state.requestedMask)
        assertNull(owner.action(socket, 1, StemPressType.LONG_PRESS, StemPressBud.LEFT))
        assertFalse(owner.updateSettings(socket, 1, choice, write))
    }

    @Test fun retiredWriteCompletionCannotReplaceTheNextSessionsExecutionPolicy() {
        val owner = StemGestureSession<Any>()
        owner.updateContext(socket, 1, local, choice, write)
        owner.configure(socket, 1, choice, write)
        val replacement = Any()
        val nextChoice = choice.copy(leftSinglePressAction = StemAction.DIGITAL_ASSISTANT)
        assertFalse(owner.updateContext(socket, 1, local.copy(callActive = true), choice) { mask ->
            assertEquals(0, mask)
            assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
            owner.retire(socket)
            owner.updateContext(replacement, 2, local, nextChoice, write)
            assertTrue(owner.configure(replacement, 2, nextChoice, write))
            true
        })
        assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertEquals(15, owner.state.requestedMask)
        assertEquals(StemAction.DIGITAL_ASSISTANT,
            owner.action(replacement, 2, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertTrue(owner.retire(replacement))
        assertNull(owner.action(replacement, 2, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
    }

    private val reader = local.copy(foregroundAppPackage = "reader.app", scrollingAvailable = true)
    private val scrolling = choice.copy(stemSwipeAction = StemSwipeAction.SCROLL_SCREEN)

    @Test fun switchingSuspendsAllActionsAndDefersBothWritesUntilTheNewPrimarySettles() {
        val requests = mutableListOf<Pair<Int, Int>>()
        val owner = StemGestureSession<Any>(writeButtonSend = { _, _, on -> requests += 5 to if (on) 1 else 0; true })
        val mask: (Int) -> Boolean = { requests += 0x39 to it; true }
        owner.updateContext(socket, 1, reader, scrolling, mask)
        owner.configure(socket, 1, scrolling, mask)
        requests.clear()
        val pending = reader.copy(ownerGeneration = 1, primarySwitching = true)
        repeat(2) { assertTrue(owner.updateContext(socket, 1, pending, scrolling, mask)) }
        assertFalse(owner.updateSettings(socket, 1, choice, mask))
        assertNull(owner.executionGeneration)
        assertEquals(1L, owner.state.ownerGeneration)
        assertEquals(1L, owner.state.session)
        assertFalse(owner.state.eligible)
        assertNull(owner.state.requestedMask)
        assertNull(owner.state.requestedButtonSend)
        assertNull(owner.action(socket, 1, StemPressType.SWIPE_UP, StemPressBud.LEFT))
        assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.RIGHT))
        assertTrue(requests.isEmpty())
        val settled = pending.copy(primarySwitching = false)
        repeat(2) { assertTrue(owner.updateContext(socket, 1, settled, scrolling, mask)) }
        assertFalse(owner.updateContext(socket, 1, reader, choice, mask))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1), requests)
        assertEquals(1L, owner.executionGeneration)
        assertEquals(StemAction.SCROLL_UP, owner.action(socket, 1, StemPressType.SWIPE_UP, StemPressBud.LEFT))
        assertEquals(StemAction.PLAY_PAUSE, owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.RIGHT))
    }

    @Test fun conflatedPrimaryChangeRearmsScrollingOnceAndRetriesOnlyTheFailedStep() {
        val requests = mutableListOf<Pair<Int, Int>>()
        var failEnable = false
        val owner = StemGestureSession<Any>(writeButtonSend = { _, _, on ->
            requests += 5 to if (on) 1 else 0
            !(on && failEnable)
        })
        val mask: (Int) -> Boolean = { requests += 0x39 to it; true }
        owner.updateContext(socket, 1, reader, scrolling, mask)
        owner.configure(socket, 1, scrolling, mask)
        requests.clear()
        val next = reader.copy(ownerGeneration = 2)
        failEnable = true
        assertFalse(owner.updateContext(socket, 1, next, scrolling, mask))
        assertNull(owner.executionGeneration)
        assertFalse(owner.state.scrollingActive)
        assertNull(owner.state.requestedButtonSend)
        failEnable = false
        repeat(2) { assertTrue(owner.updateContext(socket, 1, next, scrolling, mask)) }
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1, 5 to 1), requests)
        assertEquals(2L, owner.executionGeneration)
    }

    @Test fun reconnectDuringSwitchForgetsOldOwnerAndRequiresFreshEligibility() {
        val owner = StemGestureSession<Any>()
        owner.updateContext(socket, 1, local.copy(ownerGeneration = 7), choice, write)
        owner.configure(socket, 1, choice, write)
        val replacement = Any()
        assertTrue(owner.configure(replacement, 2, choice, 1, true, write))
        assertEquals(2L, owner.state.session)
        assertEquals(1L, owner.contextOwnerGeneration)
        assertNull(owner.action(socket, 1, StemPressType.LONG_PRESS, StemPressBud.LEFT))
        assertFalse(owner.updateSettings(replacement, 2, AppleSettings(), write))
        assertEquals(listOf(15), writes)
        assertTrue(owner.configure(replacement, 2, choice, 1, false, write))
        assertNull(owner.executionGeneration)
        repeat(2) { assertTrue(owner.updateContext(replacement, 2, local.copy(ownerGeneration = 1), choice, write)) }
        assertEquals(listOf(15, 0, 15), writes)
        assertEquals(StemAction.DIGITAL_ASSISTANT, owner.action(replacement, 2, StemPressType.LONG_PRESS, StemPressBud.LEFT))
        assertTrue(owner.retire(replacement))
        assertEquals(StemGestureControlState(), owner.state)
    }

    @Test fun primaryChangeDuringMaskWriteCannotPublishAnUnfinishedPlan() {
        val owner = StemGestureSession<Any>()
        val pending = local.copy(primarySwitching = true, ownerGeneration = 1)
        owner.updateContext(socket, 1, local, choice, write)
        assertFalse(owner.configure(socket, 1, choice) {
            assertTrue(owner.updateContext(socket, 1, pending, choice, write))
            true
        })
        assertNull(owner.state.requestedMask)
        assertNull(owner.executionGeneration)
        assertTrue(writes.isEmpty())
        assertTrue(owner.updateContext(socket, 1, pending.copy(primarySwitching = false), choice, write))
        assertEquals(listOf(15), writes)
        assertEquals(1L, owner.executionGeneration)
    }

    @Test fun buttonSendEntryAndExitUseOrderedSeparateWritesAndPublishOnlyTheCompletePlan() {
        val requests = mutableListOf<Pair<Int, Int>>()
        lateinit var owner: StemGestureSession<Any>
        owner = StemGestureSession(writeButtonSend = { token, epoch, enabled ->
            assertSame(socket, token); assertEquals(1L, epoch)
            assertNull(owner.action(socket, 1, StemPressType.SWIPE_UP, StemPressBud.LEFT))
            requests += 5 to if (enabled) 1 else 0
            true
        })
        val mask: (Int) -> Boolean = { requests += 0x39 to it; true }
        owner.updateContext(socket, 1, reader, scrolling, mask)
        assertTrue(owner.configure(socket, 1, scrolling, mask))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1), requests)
        assertEquals(true, owner.state.requestedButtonSend)
        assertTrue(owner.state.scrollingActive)
        assertEquals(StemAction.SCROLL_UP, owner.action(socket, 1, StemPressType.SWIPE_UP, StemPressBud.LEFT, "reader.app"))
        assertTrue(owner.updateContext(socket, 1, reader.copy(scrollingAvailable = false), scrolling, mask))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1, 5 to 0, 0x39 to 15), requests)
        assertEquals(false, owner.state.requestedButtonSend)
        assertFalse(owner.state.scrollingActive)
        assertEquals(StemAction.DO_NOTHING, owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT, "reader.app"))
    }

    @Test fun aFailedButtonSendEntryStaysUnknownAndRetriesWithoutReplayingTheSuccessfulMask() {
        val requests = mutableListOf<Pair<Int, Int>>()
        var fail = true
        val owner = StemGestureSession<Any>(writeButtonSend = { _, _, enabled ->
            requests += 5 to if (enabled) 1 else 0
            !enabled || !fail
        })
        val mask: (Int) -> Boolean = { requests += 0x39 to it; true }
        owner.updateContext(socket, 1, reader, scrolling, mask)
        assertFalse(owner.configure(socket, 1, scrolling, mask))
        assertEquals(0, owner.state.requestedMask)
        assertNull(owner.state.requestedButtonSend)
        assertFalse(owner.state.scrollingActive)
        assertTrue(owner.needsButtonSendCleanup(socket))
        assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        fail = false
        assertTrue(owner.updateContext(socket, 1, reader, scrolling, mask))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1, 5 to 1), requests)
        assertTrue(owner.state.scrollingActive)
    }

    @Test fun failedButtonClearCannotRestoreTheMaskOrKeepAnyActionAlive() {
        val requests = mutableListOf<Pair<Int, Int>>()
        var failClear = false
        val owner = StemGestureSession<Any>(writeButtonSend = { _, _, enabled ->
            requests += 5 to if (enabled) 1 else 0
            enabled || !failClear
        })
        val mask: (Int) -> Boolean = { requests += 0x39 to it; true }
        owner.updateContext(socket, 1, reader, scrolling, mask)
        owner.configure(socket, 1, scrolling, mask)
        failClear = true
        assertFalse(owner.updateContext(socket, 1, reader.copy(callActive = true), scrolling, mask))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1, 5 to 0), requests)
        assertNull(owner.state.requestedButtonSend)
        assertNull(owner.action(socket, 1, StemPressType.SWIPE_UP, StemPressBud.LEFT))
        assertNull(owner.action(socket, 1, StemPressType.LONG_PRESS, StemPressBud.RIGHT))
        failClear = false
        assertTrue(owner.updateContext(socket, 1, reader.copy(scrollingAvailable = false), scrolling, mask))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1, 5 to 0, 5 to 0, 0x39 to 15), requests)
    }

    @Test fun failedMaskRestorationRetainsTheSuccessfulButtonClearForRetry() {
        val requests = mutableListOf<Pair<Int, Int>>()
        val owner = StemGestureSession<Any>(writeButtonSend = { _, _, enabled -> requests += 5 to if (enabled) 1 else 0; true })
        var failMask = false
        val mask: (Int) -> Boolean = { requests += 0x39 to it; !failMask }
        owner.updateContext(socket, 1, reader, scrolling, mask)
        owner.configure(socket, 1, scrolling, mask)
        failMask = true
        assertFalse(owner.updateContext(socket, 1, reader.copy(scrollingAvailable = false), scrolling, mask))
        assertEquals(false, owner.state.requestedButtonSend)
        assertNull(owner.state.requestedMask)
        assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        failMask = false
        assertTrue(owner.updateContext(socket, 1, reader.copy(scrollingAvailable = false), scrolling, mask))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1, 5 to 0, 0x39 to 15, 0x39 to 15), requests)
    }

    @Test fun aNewSessionClearsConfiguredScrollingBeforeItHasFreshForegroundContext() {
        val requests = mutableListOf<Pair<Int, Int>>()
        val owner = StemGestureSession<Any>(writeButtonSend = { _, _, enabled -> requests += 5 to if (enabled) 1 else 0; true })
        val mask: (Int) -> Boolean = { requests += 0x39 to it; true }
        owner.updateContext(socket, 1, reader, scrolling, mask)
        owner.configure(socket, 1, scrolling, mask)
        val replacement = Any()
        assertTrue(owner.configure(replacement, 2, scrolling, mask))
        assertEquals(listOf(5 to 0, 0x39 to 0, 5 to 1, 5 to 0, 0x39 to 0), requests)
        assertNull(owner.action(socket, 1, StemPressType.SWIPE_UP, StemPressBud.LEFT))
        assertNull(owner.action(replacement, 2, StemPressType.SWIPE_UP, StemPressBud.LEFT))
        assertFalse(owner.needsButtonSendCleanup(socket))
        assertTrue(owner.needsButtonSendCleanup(replacement))
    }

    @Test fun foregroundGuardRejectsOldAppEvenWhenTheDelegationMaskDoesNotChange() {
        val settings = AppleSettings(leftSinglePressAction = StemAction.DO_NOTHING,
            stemAppRules = mapOf("reader.app" to StemAppRule(leftSinglePressAction = StemAction.NEXT_TRACK),
                "other.app" to StemAppRule(leftSinglePressAction = StemAction.PREVIOUS_TRACK)))
        val owner = StemGestureSession<Any>()
        owner.updateContext(socket, 1, reader, settings, write)
        owner.configure(socket, 1, settings, write)
        assertEquals(StemAction.NEXT_TRACK, owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT, "reader.app"))
        assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT, "other.app"))
        owner.updateContext(socket, 1, reader.copy(foregroundAppPackage = "other.app"), settings, write)
        assertEquals(listOf(7), writes)
        assertNull(owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT, "reader.app"))
        assertEquals(StemAction.PREVIOUS_TRACK, owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT, "other.app"))
    }

    @Test fun retiringInsideButtonWriteCannotPublishAnOldPolicyOverTheReplacement() {
        val replacement = Any()
        lateinit var owner: StemGestureSession<Any>
        owner = StemGestureSession(writeButtonSend = { _, _, enabled ->
            if (enabled) {
                owner.retire(socket)
                owner.updateContext(replacement, 2, local, choice, write)
                assertTrue(owner.configure(replacement, 2, choice, write))
            }
            true
        })
        owner.updateContext(socket, 1, reader, scrolling, write)
        assertFalse(owner.configure(socket, 1, scrolling, write))
        assertEquals(15, owner.state.requestedMask)
        assertEquals(false, owner.state.requestedButtonSend)
        assertNull(owner.action(socket, 1, StemPressType.SWIPE_UP, StemPressBud.LEFT))
        assertEquals(StemAction.DO_NOTHING, owner.action(replacement, 2, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
    }

    @Test fun unsupportedScrollingRemainsInertWithoutTouchingButtonSendOrBreakingClicks() {
        val owner = StemGestureSession<Any>(writeButtonSend = { _, _, _ -> error("Unsupported Button Send write") },
            supportsScrolling = { false })
        owner.updateContext(socket, 1, reader, scrolling, write)
        assertTrue(owner.configure(socket, 1, scrolling, write))
        assertEquals(listOf(15), writes)
        assertFalse(owner.state.scrollingActive)
        assertNull(owner.state.requestedButtonSend)
        assertFalse(owner.needsButtonSendCleanup(socket))
        assertEquals(StemAction.DO_NOTHING, owner.action(socket, 1, StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
    }

    @Test fun aFailedReconnectBaselineMustSucceedBeforeAnyPolicyWrite() {
        val requests = mutableListOf<Pair<Int, Int>>()
        var fail = true
        val owner = StemGestureSession<Any>(writeButtonSend = { _, _, enabled ->
            requests += 5 to if (enabled) 1 else 0
            !fail
        })
        val mask: (Int) -> Boolean = { requests += 0x39 to it; true }
        owner.updateContext(socket, 1, reader, scrolling, mask)
        assertFalse(owner.configure(socket, 1, scrolling, mask))
        assertEquals(listOf(5 to 0), requests)
        assertNull(owner.state.requestedMask)
        assertNull(owner.state.requestedButtonSend)
        assertNull(owner.action(socket, 1, StemPressType.SWIPE_UP, StemPressBud.LEFT))
        fail = false
        assertTrue(owner.updateContext(socket, 1, reader, scrolling, mask))
        assertEquals(listOf(5 to 0, 5 to 0, 0x39 to 0, 5 to 1), requests)
        assertTrue(owner.state.scrollingActive)
    }
}
