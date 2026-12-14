package me.kavishdevar.librepods.core.devices

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.StemCameraAction
import me.kavishdevar.librepods.core.data.StemPressBud
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.core.data.StemSwipeAction
import org.junit.Assert.*
import org.junit.Test

class StemGesturesTest {
    private val local = StemGestureContext(localControlConnection = true)
    private val camera = local.copy(foregroundCameraPackage = "example.camera")

    @Test fun oldSettingsKeepNativeClicksAndNewChoicesSurviveSerialization() {
        val old = Json.decodeFromString<AppleSettings>("""{"leftLongPressAction":"DIGITAL_ASSISTANT"}""")
        assertEquals(StemAction.NATIVE, old.leftSinglePressAction)
        assertEquals(0x08, old.stemGesturePlan(local).mask)
        val changed = old.copy(leftSinglePressAction = StemAction.DO_NOTHING,
            rightDoublePressAction = StemAction.PREVIOUS_TRACK,
            cameraAction = StemCameraAction.HOLD, cameraPackage = "example.camera")
        assertEquals(changed, Json.decodeFromString<AppleSettings>(Json.encodeToString(changed)))
        assertEquals(0, AppleSettings().stemGesturePlan(local).mask)
    }

    @Test fun oneCustomSingleOwnsAllClicksAndSuppliesFallbacksForBothBuds() {
        val plan = AppleSettings(leftSinglePressAction = StemAction.DO_NOTHING).stemGesturePlan(local)
        assertEquals(0x07, plan.mask)
        assertEquals(StemAction.DO_NOTHING, plan.action(StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertEquals(StemAction.PLAY_PAUSE, plan.action(StemPressType.SINGLE_PRESS, StemPressBud.RIGHT))
        for (bud in StemPressBud.entries) {
            assertEquals(StemAction.NEXT_TRACK, plan.action(StemPressType.DOUBLE_PRESS, bud))
            assertEquals(StemAction.PREVIOUS_TRACK, plan.action(StemPressType.TRIPLE_PRESS, bud))
            assertNull(plan.action(StemPressType.LONG_PRESS, bud))
        }
    }

    @Test fun doubleOnlyCustomizationLeavesSingleAndTripleNative() {
        val plan = AppleSettings(rightDoublePressAction = StemAction.DIGITAL_ASSISTANT).stemGesturePlan(local)
        assertEquals(0x02, plan.mask)
        assertEquals(StemAction.DIGITAL_ASSISTANT, plan.action(StemPressType.DOUBLE_PRESS, StemPressBud.RIGHT))
        assertEquals(StemAction.NEXT_TRACK, plan.action(StemPressType.DOUBLE_PRESS, StemPressBud.LEFT))
        for (bud in StemPressBud.entries) {
            assertNull(plan.action(StemPressType.SINGLE_PRESS, bud))
            assertNull(plan.action(StemPressType.TRIPLE_PRESS, bud))
        }
    }

    @Test fun conversationAwarenessTriplePressSurvivesPersistenceAndLeavesOtherPressesNative() {
        val settings = AppleSettings(leftTriplePressAction = StemAction.TOGGLE_CONVERSATION_AWARENESS)
        assertEquals(settings, Json.decodeFromString<AppleSettings>(Json.encodeToString(settings)))
        val plan = settings.stemGesturePlan(local)
        assertEquals(0x04, plan.mask)
        assertEquals(StemAction.TOGGLE_CONVERSATION_AWARENESS,
            plan.action(StemPressType.TRIPLE_PRESS, StemPressBud.LEFT))
        assertEquals(StemAction.PREVIOUS_TRACK, plan.action(StemPressType.TRIPLE_PRESS, StemPressBud.RIGHT))
        for (bud in StemPressBud.entries) {
            assertNull(plan.action(StemPressType.SINGLE_PRESS, bud))
            assertNull(plan.action(StemPressType.DOUBLE_PRESS, bud))
            assertNull(plan.action(StemPressType.LONG_PRESS, bud))
        }
        assertFalse(validStemAction(StemPressType.LONG_PRESS, StemAction.TOGGLE_CONVERSATION_AWARENESS))
        assertEquals(0, settings.stemGesturePlan(local.copy(callActive = true)).mask)
    }

    @Test fun cameraComposesWithHoldsAndClicksWithoutErasingTheirSavedActions() {
        val settings = AppleSettings(leftLongPressAction = StemAction.DIGITAL_ASSISTANT,
            rightTriplePressAction = StemAction.DO_NOTHING,
            cameraAction = StemCameraAction.SINGLE, cameraPackage = "example.camera")
        val override = settings.stemGesturePlan(camera)
        assertEquals(0x0f, override.mask)
        assertTrue(override.cameraActive)
        for (bud in StemPressBud.entries)
            assertEquals(StemAction.CAMERA_SHUTTER, override.action(StemPressType.SINGLE_PRESS, bud))
        assertEquals(StemAction.DIGITAL_ASSISTANT, override.action(StemPressType.LONG_PRESS, StemPressBud.LEFT))
        assertEquals(StemAction.CYCLE_NOISE_CONTROL_MODES, override.action(StemPressType.LONG_PRESS, StemPressBud.RIGHT))
        assertEquals(StemAction.DO_NOTHING, override.action(StemPressType.TRIPLE_PRESS, StemPressBud.RIGHT))
        val restored = settings.stemGesturePlan(local)
        assertEquals(0x0c, restored.mask)
        assertFalse(restored.cameraActive)
        assertNull(restored.action(StemPressType.SINGLE_PRESS, StemPressBud.LEFT))
        assertEquals(restored, settings.stemGesturePlan(camera.copy(foregroundCameraPackage = "other.camera")))
        assertEquals(restored, settings.stemGesturePlan(camera.copy(foregroundAppPackage = "other.app")))
    }

    @Test fun callsForeignRoutesAndUnknownRoutesSuppressEveryHostOwner() {
        val settings = AppleSettings(leftLongPressAction = StemAction.DIGITAL_ASSISTANT,
            leftSinglePressAction = StemAction.DO_NOTHING,
            cameraAction = StemCameraAction.SINGLE, cameraPackage = "example.camera")
        for (context in listOf(StemGestureContext(), camera.copy(callActive = true), camera.copy(localControlConnection = false),
            camera.copy(primarySwitching = true))) {
            val plan = settings.stemGesturePlan(context)
            assertEquals(0, plan.mask)
            assertFalse(plan.cameraActive)
            assertTrue(plan.actions.isEmpty())
        }
    }

    @Test fun decodingSwipesNeverRequestsOrResolvesTheirTakeover() {
        assertEquals(StemPressType.SWIPE_UP, StemPressType.fromByte(3))
        assertEquals(StemPressType.SWIPE_DOWN, StemPressType.fromByte(4))
        val plan = AppleSettings(leftSinglePressAction = StemAction.DO_NOTHING,
            leftLongPressAction = StemAction.DIGITAL_ASSISTANT).stemGesturePlan(local)
        assertEquals(0, plan.mask and 0x30)
        for (type in listOf(StemPressType.SWIPE_UP, StemPressType.SWIPE_DOWN)) {
            assertFalse(validStemAction(type, StemAction.DO_NOTHING))
            for (bud in StemPressBud.entries) assertNull(plan.action(type, bud))
        }
        assertFalse(validStemAction(StemPressType.SINGLE_PRESS, StemAction.CAMERA_SHUTTER))
    }

    @Test fun scrollingUsesButtonSendAndSuppliesEveryPressFallbackForBothBuds() {
        val settings = AppleSettings(stemSwipeAction = StemSwipeAction.SCROLL_SCREEN,
            rightLongPressAction = StemAction.DIGITAL_ASSISTANT,
            stemAppRules = mapOf("reader.app" to StemAppRule(leftTriplePressAction = StemAction.DO_NOTHING)))
        val plan = settings.stemGesturePlan(local.copy(foregroundAppPackage = "reader.app", scrollingAvailable = true))
        assertTrue(plan.buttonSend)
        assertEquals(0, plan.mask)
        for (bud in StemPressBud.entries) {
            assertEquals(StemAction.PLAY_PAUSE, plan.action(StemPressType.SINGLE_PRESS, bud))
            assertEquals(StemAction.NEXT_TRACK, plan.action(StemPressType.DOUBLE_PRESS, bud))
            assertEquals(StemAction.SCROLL_UP, plan.action(StemPressType.SWIPE_UP, bud))
            assertEquals(StemAction.SCROLL_DOWN, plan.action(StemPressType.SWIPE_DOWN, bud))
        }
        assertEquals(StemAction.DO_NOTHING, plan.action(StemPressType.TRIPLE_PRESS, StemPressBud.LEFT))
        assertEquals(StemAction.PREVIOUS_TRACK, plan.action(StemPressType.TRIPLE_PRESS, StemPressBud.RIGHT))
        assertEquals(StemAction.CYCLE_NOISE_CONTROL_MODES, plan.action(StemPressType.LONG_PRESS, StemPressBud.LEFT))
        assertEquals(StemAction.DIGITAL_ASSISTANT, plan.action(StemPressType.LONG_PRESS, StemPressBud.RIGHT))
        assertFalse(validStemAction(StemPressType.SINGLE_PRESS, StemAction.SCROLL_UP))
    }

    @Test fun scrollingRequiresUsableForegroundAndCameraStillTakesItsSelectedPress() {
        val settings = AppleSettings(stemSwipeAction = StemSwipeAction.SCROLL_SCREEN,
            cameraAction = StemCameraAction.SINGLE, cameraPackage = "example.camera",
            stemAppRules = mapOf("example.camera" to StemAppRule(leftSinglePressAction = StemAction.DO_NOTHING)))
        val active = camera.copy(foregroundAppPackage = "example.camera", scrollingAvailable = true)
        val plan = settings.stemGesturePlan(active)
        assertTrue(plan.buttonSend)
        assertTrue(plan.cameraActive)
        for (bud in StemPressBud.entries)
            assertEquals(StemAction.CAMERA_SHUTTER, plan.action(StemPressType.SINGLE_PRESS, bud))
        for (context in listOf(active.copy(scrollingAvailable = false), active.copy(foregroundAppPackage = null),
            active.copy(callActive = true), active.copy(localControlConnection = false))) {
            val inactive = settings.stemGesturePlan(context)
            assertFalse(inactive.buttonSend)
            assertNull(inactive.action(StemPressType.SWIPE_UP, StemPressBud.LEFT))
        }
    }

    @Test fun swipeForwardingCapabilityDoesNotInferSupportFromUnknownOrOtherModels() {
        for (model in AirPodsModel.entries)
            assertEquals(model == AirPodsModel.AIRPODS_PRO_3, supportsStemSwipeScrolling(AppleMetadata(model = model)))
    }
}
