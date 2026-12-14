/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import android.view.SoundEffectConstants
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscovery
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscoveryMode
import me.kavishdevar.librepods.core.bluetooth.aacp.StemService
import me.kavishdevar.librepods.core.bluetooth.aacp.StemTelemetry
import me.kavishdevar.librepods.core.bluetooth.aacp.NoiseCheck
import me.kavishdevar.librepods.core.bluetooth.aacp.NoisePhase
import me.kavishdevar.librepods.core.bluetooth.aacp.RoomLevel
import me.kavishdevar.librepods.core.bluetooth.aacp.SplNoise
import me.kavishdevar.librepods.core.bluetooth.att.SilentModeResult
import me.kavishdevar.librepods.core.bluetooth.aacp.StemTestState
import me.kavishdevar.librepods.core.bluetooth.aacp.WearQuery
import me.kavishdevar.librepods.core.bluetooth.aacp.WearSource
import me.kavishdevar.librepods.core.bluetooth.aacp.WearTelemetry
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowViewRootImpl

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveSignalsScreenTest {
    @get:Rule val compose = createComposeRule()

    private fun label(id: Int) = compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(id))

    // Count at the window boundary so every View subclass keeps its usual Robolectric shadow.
    @Implements(className = "android.view.ViewRootImpl", isInAndroidSdk = false)
    class ClickSounds : ShadowViewRootImpl() {
        companion object { var count = 0 }

        @Implementation
        override fun playSoundEffect(effect: Int) {
            if (effect == SoundEffectConstants.CLICK) count++
        }
    }

    @Test
    @Config(shadows = [ClickSounds::class])
    fun noiseRequiresALiveProviderAndNeverReportsSilenceForMissingData() {
        val sensor = mutableStateOf(SplNoise())
        val check = mutableStateOf(NoiseCheck())
        var clicks = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                NoiseCard(sensor.value, check.value, false) { clicks++ }
            }
        }
        label(R.string.noise_start).assertIsNotEnabled()
        sensor.value = SplNoise(service = 18, primaryRole = 1)
        label(R.string.noise_waiting).assertIsDisplayed()
        ClickSounds.count = 0
        label(R.string.noise_start).assertIsEnabled().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(1, clicks)
            assertEquals(0, ClickSounds.count)
        }
        sensor.value = sensor.value.copy(received = 1, ageMs = 1300)
        check.value = NoiseCheck(NoisePhase.NO_DATA, mode = SilentModeResult.UNCONFIRMED)
        label(R.string.noise_stale).assertIsDisplayed()
        label(R.string.noise_mode_unknown).assertIsDisplayed()
        label(R.string.noise_start).assertIsNotEnabled()
    }

    @Test fun roomFeedbackWarmsRecoversAndDropsStaleReadings() {
        val ctx = RuntimeEnvironment.getApplication()
        val sample = SplNoise(service = 18, primaryRole = 1, received = 55, ageMs = 0,
            instantaneousDbA = 25.4, stationaryDbA = 19.8, spectrumDb = List(16) { it.toDouble() })
        val sensor = mutableStateOf(sample)
        val phase = NoiseCheck(NoisePhase.MEASURING)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                Column(Modifier.verticalScroll(rememberScrollState())) { NoiseCard(sensor.value, phase, true) {} }
            }
        }
        label(R.string.noise_warming).assertIsDisplayed()
        val current = ctx.getString(R.string.noise_dba, 25.4)
        val steady = ctx.getString(R.string.noise_dba, 19.8)
        compose.onNodeWithText(current).assertIsDisplayed()
        compose.onNodeWithText(steady).assertIsDisplayed()
        val description = ctx.getString(R.string.noise_graph, (0..15).joinToString())
        compose.onNodeWithContentDescription(description).assertIsDisplayed()
        label(R.string.noise_no_flags).assertDoesNotExist()
        sensor.value = sample.copy(room = RoomLevel.HIGH, possibleHz = listOf(1000, 2000), elevatedHz = listOf(250))
        label(R.string.noise_high).assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.noise_possible, "1000, 2000")).assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.noise_elevated, "250")).assertIsDisplayed()
        sensor.value = sample.copy(room = RoomLevel.MODERATE)
        label(R.string.noise_moderate).assertIsDisplayed()
        label(R.string.noise_no_flags).assertIsDisplayed()
        sensor.value = sample.copy(room = RoomLevel.LOW)
        label(R.string.noise_low).assertIsDisplayed()
        sensor.value = SplNoise(service = 18, primaryRole = 1, received = 55, ageMs = 1500)
        label(R.string.noise_stale).assertIsDisplayed()
        label(R.string.noise_low).assertDoesNotExist()
        label(R.string.noise_no_flags).assertDoesNotExist()
        compose.onNodeWithText(current).assertDoesNotExist()
        compose.onNodeWithContentDescription(description).assertDoesNotExist()
    }

    @Test
    @Config(shadows = [ClickSounds::class])
    fun stemButtonsAndConfirmationDoNotWakeMediaOrMuteTheNextScreen() {
        val visible = mutableStateOf(true)
        val requests = mutableListOf<StemDiscoveryMode>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                if (visible.value) {
                    StemPanelContent(7L, StemTelemetry(), StemTestState.READY, {}, {}) { _, mode ->
                        requests.add(mode)
                        DeviceSettingsRefreshResult.FAILED
                    }
                } else {
                    Button(onClick = {}) { Text("Other screen") }
                }
            }
        }
        compose.runOnIdle { ClickSounds.count = 0 }
        label(R.string.stem_discovery_control).performTouchInput { click() }
        label(R.string.stem_discovery_fast).performTouchInput { click() }
        label(R.string.cancel).performTouchInput { click() }
        label(R.string.stem_discovery_fast).performTouchInput { click() }
        label(R.string.stem_discovery_once).performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf(StemDiscoveryMode.CONTROL, StemDiscoveryMode.FAST_CONNECT), requests)
            assertEquals(0, ClickSounds.count)
            visible.value = false
        }
        compose.onNodeWithText("Other screen").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, ClickSounds.count) }
    }

    @Test fun automaticDiscoveryNeedsConsentAndCanBeDisabledWhenTheSensorsAreUnavailable() {
        val enabled = mutableStateOf(false)
        val canArm = mutableStateOf(true)
        val changes = mutableListOf<Boolean>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                AutomaticStemDiscoverySetting(enabled.value, canArm.value) { requested ->
                    changes.add(requested)
                    enabled.value = requested
                    true
                }
            }
        }
        label(R.string.stem_auto_title).assertIsOff().performClick()
        label(R.string.stem_auto_warning).assertIsDisplayed()
        label(R.string.cancel).performClick()
        label(R.string.stem_auto_title).assertIsOff().performClick()
        compose.runOnIdle { canArm.value = false }
        label(R.string.stem_auto_enable).assertDoesNotExist()
        compose.runOnIdle { canArm.value = true }
        label(R.string.stem_auto_enable).assertDoesNotExist()
        assertEquals(0, changes.size)
        label(R.string.stem_auto_title).performClick()
        label(R.string.stem_auto_enable).performClick()
        compose.runOnIdle { canArm.value = false }
        label(R.string.stem_auto_title).assertIsOn().performClick()
        label(R.string.stem_auto_title).assertDoesNotExist()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun wearReadIsManualUsesTheCurrentPrimaryAndKeepsUncertainStatesDistinct() {
        val ctx = RuntimeEnvironment.getApplication()
        val role = mutableStateOf<Int?>(null)
        val test = mutableStateOf(StemTestState.READY)
        val input = WearTelemetry(7, 42L, state = 8, source = WearSource.INPUT, ageSeconds = 12L, reports = 3, changes = 1)
        val wear = mutableStateOf<WearTelemetry?>(input)
        val calls = mutableListOf<Triple<Long, Long, Long>>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                val sample = StemTelemetry(location = 1, primaryGeneration = 3L, wear = wear.value)
                StemPanelContent(9L, sample, test.value, { error("Started raw test") }, {}, role.value,
                    readWear = { session, primary, provider -> calls.add(Triple(session, primary, provider)) },
                    refresh = null)
            }
        }
        label(R.string.stem_wear_unassigned).assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.stem_wear_last, ctx.getString(R.string.stem_wear_maybe))).assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.stem_wear_age, 12), substring = true).assertIsDisplayed()
        compose.runOnIdle { role.value = 2; test.value = StemTestState.CHECKING }
        label(R.string.stem_wear_right).assertIsDisplayed()
        label(R.string.stem_wear_read).assertIsNotEnabled()
        compose.runOnIdle { test.value = StemTestState.READY }
        assertEquals(0, calls.size)
        label(R.string.stem_wear_read).performClick()
        compose.runOnIdle { wear.value = input.copy(query = WearQuery.READING) }
        label(R.string.stem_wear_read).assertIsNotEnabled()
        compose.runOnIdle { wear.value = input.copy(query = WearQuery.BUSY) }
        label(R.string.stem_wear_busy).assertIsDisplayed()
        label(R.string.stem_wear_read).assertIsEnabled()
        compose.runOnIdle { wear.value = input.copy(state = 77, source = WearSource.READ) }
        compose.onNodeWithText(ctx.getString(R.string.stem_wear_manual), substring = true).assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.stem_wear_unknown, 77), substring = true).assertIsDisplayed()
        compose.runOnIdle { wear.value = null }
        label(R.string.stem_wear_read).assertDoesNotExist()
        assertEquals(listOf(Triple(9L, 3L, 42L)), calls)
    }

    @Test fun changingBudsNeverHidesAnUnconfirmedRestoreOrStartsAnotherProbe() {
        val sample = mutableStateOf<StemTelemetry?>(StemTelemetry(location = 1))
        val state = mutableStateOf(StemTestState.ENABLED)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(42L, sample.value, state.value, { error("Unexpected sensor activation") }, {}) { _, _ ->
                    error("Unexpected discovery request")
                }
            }
        }
        label(R.string.signals_stop).assertIsDisplayed()
        compose.runOnIdle { state.value = StemTestState.UNCONFIRMED }
        for (next in listOf(StemTelemetry(discovery = StemDiscovery.RETIRED), null, StemTelemetry(location = 2))) {
            compose.runOnIdle { sample.value = next }
            label(R.string.stem_test_unconfirmed).assertIsDisplayed()
            label(R.string.stem_test_start).assertDoesNotExist()
            label(R.string.stem_discovery_reopen).assertDoesNotExist()
            label(R.string.stem_discovery_control).assertDoesNotExist()
            label(R.string.stem_discovery_fast).assertDoesNotExist()
        }
    }

    @Test fun onlyDiscoveryAllowsSteadyMusicEvenAfterABusyReply() {
        val data = mutableStateOf(StemTelemetry())
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(9L, data.value, StemTestState.READY, {}, {}) { _, _ ->
                    DeviceSettingsRefreshResult.AUDIO_BUSY
                }
            }
        }
        label(R.string.stem_discovery_control).performClick()
        label(R.string.stem_discovery_busy).assertIsDisplayed()
        label(R.string.stem_discovery_conditions).assertIsDisplayed()
        label(R.string.stem_test_busy).assertDoesNotExist()
        label(R.string.stem_discovery_idle).assertDoesNotExist()
        compose.runOnIdle { data.value = StemTelemetry(discovery = StemDiscovery.RETIRED) }
        label(R.string.stem_discovery_idle).assertIsDisplayed()
        label(R.string.stem_discovery_conditions).assertDoesNotExist()
        compose.runOnIdle { data.value = StemTelemetry(location = 1) }
        label(R.string.stem_test_ready).assertIsDisplayed()
        label(R.string.stem_discovery_conditions).assertDoesNotExist()
        label(R.string.stem_discovery_busy).assertDoesNotExist()
    }

    @Test fun onlySafeSpentOrRetiredTestsOfferTheExplicitReconnect() {
        val state = mutableStateOf(StemTestState.READY)
        val data = mutableStateOf(StemTelemetry(discovery = StemDiscovery.RETIRED))
        val session = mutableStateOf(70L)
        val requests = mutableListOf<Pair<Long, StemDiscoveryMode>>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(session.value, data.value, state.value, { error("Unexpected sensor activation") }, {}) { id, mode ->
                    requests.add(id to mode)
                    DeviceSettingsRefreshResult.RECONNECTED
                }
            }
        }
        label(R.string.stem_discovery_reopen).assertIsDisplayed()
        for (blocked in listOf(StemTestState.CHECKING, StemTestState.ENABLED, StemTestState.RESTORING,
                StemTestState.UNCONFIRMED, StemTestState.CLOSED)) {
            compose.runOnIdle { state.value = blocked }
            label(R.string.stem_discovery_reopen).assertDoesNotExist()
        }
        compose.runOnIdle {
            data.value = StemTelemetry(discovery = StemDiscovery.SUSPENDED)
            state.value = StemTestState.COMPLETE
        }
        label(R.string.stem_discovery_reopen).assertDoesNotExist()
        compose.runOnIdle { data.value = StemTelemetry(location = 1) }
        for (spent in listOf(StemTestState.FAILED, StemTestState.STOPPED, StemTestState.COMPLETE)) {
            compose.runOnIdle { state.value = spent }
            label(R.string.stem_discovery_reopen).assertIsDisplayed()
            label(R.string.stem_discovery_control).assertDoesNotExist()
            label(R.string.stem_discovery_fast).assertDoesNotExist()
        }
        label(R.string.stem_discovery_reopen).performClick()
        // The success callback can precede the UI's first observation of the replacement session.
        label(R.string.stem_discovery_reopening).assertIsDisplayed()
        label(R.string.stem_discovery_waiting).assertDoesNotExist()
        label(R.string.stem_discovery_reopen).assertDoesNotExist()
        compose.runOnIdle {
            session.value = 71
            data.value = StemTelemetry()
            state.value = StemTestState.READY
        }
        label(R.string.stem_discovery_waiting).assertIsDisplayed()
        compose.runOnIdle { data.value = StemTelemetry(location = 2) }
        label(R.string.stem_test_start).assertIsDisplayed()
        label(R.string.stem_discovery_waiting).assertDoesNotExist()
        assertEquals(listOf(70L to StemDiscoveryMode.REOPEN), requests)
    }

    @Test fun aNewPrimaryClearsThePreviousWaitAndTimeout() {
        val session = mutableStateOf(8L)
        val data = mutableStateOf(StemTelemetry(discovery = StemDiscovery.RETIRED, primaryGeneration = 3))
        val requests = mutableListOf<StemDiscoveryMode>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(session.value, data.value, StemTestState.READY, {}, {}) { _, mode ->
                    requests.add(mode)
                    session.value++
                    data.value = StemTelemetry()
                    DeviceSettingsRefreshResult.RECONNECTED
                }
            }
        }
        label(R.string.stem_discovery_reopen).performClick()
        label(R.string.stem_discovery_waiting).assertIsDisplayed()
        compose.runOnIdle { data.value = StemTelemetry(primaryGeneration = 1) }
        label(R.string.stem_discovery_waiting).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(46_000)
        label(R.string.stem_discovery_timeout).assertDoesNotExist()
        label(R.string.stem_discovery_control).performClick()
        label(R.string.stem_discovery_waiting).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(46_000)
        label(R.string.stem_discovery_timeout).assertIsDisplayed()
        compose.runOnIdle { data.value = StemTelemetry(primaryGeneration = 2) }
        label(R.string.stem_discovery_timeout).assertDoesNotExist()
        assertEquals(listOf(StemDiscoveryMode.REOPEN, StemDiscoveryMode.CONTROL), requests)
    }

    @Test fun ordinaryDiscoverySurvivesReopeningAndWaitsForTheReplacementPair() {
        val session = mutableStateOf(11L)
        val sample = mutableStateOf<StemTelemetry?>(StemTelemetry(discovery = StemDiscovery.UNAVAILABLE))
        val requested = mutableListOf<Pair<Long, StemDiscoveryMode>>()
        val response = CompletableDeferred<DeviceSettingsRefreshResult>()
        var starts = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(session.value, sample.value, sample.value?.let { StemTestState.READY }, { starts++ }, {}) { id, mode ->
                    requested.add(id to mode)
                    response.await()
                }
            }
        }
        label(R.string.stem_test_unavailable).assertIsDisplayed()
        assertEquals(0, requested.size)
        label(R.string.stem_discovery_control).performClick()
        compose.runOnIdle { session.value = 0; sample.value = null }
        label(R.string.stem_discovery_reopening).assertIsDisplayed()
        label(R.string.stem_discovery_fast).assertDoesNotExist()
        compose.runOnIdle {
            session.value = 12
            sample.value = StemTelemetry(discovery = StemDiscovery.PARTIAL)
            response.complete(DeviceSettingsRefreshResult.RECONNECTED)
        }
        label(R.string.stem_discovery_waiting).assertIsDisplayed()
        label(R.string.stem_test_start).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(39_000)
        label(R.string.stem_discovery_control).assertDoesNotExist()
        compose.runOnIdle { sample.value = StemTelemetry(location = 1) }
        label(R.string.stem_test_start).assertIsDisplayed()
        label(R.string.stem_discovery_waiting).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(7_000)
        label(R.string.stem_discovery_timeout).assertDoesNotExist()
        assertEquals(listOf(11L to StemDiscoveryMode.CONTROL), requested)
        assertEquals(0, starts)
    }

    @Test fun fastConnectNeedsFreshConsentForTheCurrentSessionAndNeverRetries() {
        val session = mutableStateOf(22L)
        val data = mutableStateOf(StemTelemetry())
        val requested = mutableListOf<Pair<Long, StemDiscoveryMode>>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(session.value, data.value, StemTestState.READY, {}, {}) { id, mode ->
                    requested.add(id to mode)
                    DeviceSettingsRefreshResult.FAILED
                }
            }
        }
        label(R.string.stem_discovery_fast).performClick()
        label(R.string.stem_discovery_warning).assertIsDisplayed()
        compose.runOnIdle { session.value = 23 }
        label(R.string.stem_discovery_once).assertDoesNotExist()
        label(R.string.stem_discovery_fast).performClick()
        compose.runOnIdle { data.value = StemTelemetry(primaryGeneration = 1) }
        label(R.string.stem_discovery_once).assertDoesNotExist()
        label(R.string.stem_discovery_fast).performClick()
        label(R.string.cancel).performClick()
        assertEquals(0, requested.size)
        label(R.string.stem_discovery_fast).performClick()
        label(R.string.stem_discovery_once).performClick()
        label(R.string.stem_discovery_failed).assertIsDisplayed()
        label(R.string.stem_discovery_fast).performClick()
        label(R.string.stem_discovery_warning).assertIsDisplayed()
        assertEquals(listOf(23L to StemDiscoveryMode.FAST_CONNECT), requested)
    }

    @Test fun timeoutAllowsRetryButLateDescriptorsStillWinWithoutStartingTheProbe() {
        val data = mutableStateOf(StemTelemetry(discovery = StemDiscovery.SUSPENDED))
        val session = mutableStateOf(3L)
        var attempts = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(session.value, data.value, StemTestState.READY, { error("Unexpected sensor activation") }, {}) { _, _ ->
                    attempts++
                    session.value++
                    DeviceSettingsRefreshResult.RECONNECTED
                }
            }
        }
        label(R.string.stem_discovery_control).assertDoesNotExist()
        label(R.string.stem_discovery_fast).assertDoesNotExist()
        compose.runOnIdle { data.value = StemTelemetry(discovery = StemDiscovery.RETIRED) }
        label(R.string.stem_discovery_control).assertDoesNotExist()
        label(R.string.stem_discovery_fast).assertDoesNotExist()
        compose.runOnIdle { data.value = StemTelemetry() }
        label(R.string.stem_discovery_control).performClick()
        label(R.string.stem_discovery_waiting).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(46_000)
        label(R.string.stem_discovery_timeout).assertIsDisplayed()
        label(R.string.stem_discovery_control).assertIsDisplayed()
        compose.runOnIdle { data.value = StemTelemetry(location = 2) }
        label(R.string.stem_discovery_timeout).assertDoesNotExist()
        label(R.string.stem_discovery_fast).assertDoesNotExist()
        label(R.string.stem_test_start).assertIsDisplayed()
        assertEquals(1, attempts)
    }

    @Test fun leavingCancelsAnInProgressCheckAndReturningNeverRestartsIt() {
        val visible = mutableStateOf(true)
        var attempts = 0
        var cancellations = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                if (visible.value) StemPanelContent(1L, StemTelemetry(), StemTestState.READY, {}, {}) { _, _ ->
                    attempts++
                    try { awaitCancellation() } finally { cancellations++ }
                }
            }
        }
        label(R.string.stem_discovery_control).performClick()
        label(R.string.stem_discovery_reopening).assertIsDisplayed()
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle { visible.value = true }
        label(R.string.stem_discovery_control).assertIsDisplayed()
        assertEquals(1, attempts)
        assertEquals(1, cancellations)
    }

    @Test fun refusalsDoNotFollowAnotherPrimaryOrSessionEvenWhenTheReplyIsLate() {
        val session = mutableStateOf(13L)
        val data = mutableStateOf(StemTelemetry())
        val late = CompletableDeferred<DeviceSettingsRefreshResult>()
        var requests = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(session.value, data.value, StemTestState.READY, {}, {}) { _, _ ->
                    when (++requests) {
                        1 -> DeviceSettingsRefreshResult.AUDIO_BUSY
                        2 -> DeviceSettingsRefreshResult.NOT_CONNECTED
                        else -> late.await()
                    }
                }
            }
        }
        label(R.string.stem_discovery_control).performClick()
        label(R.string.stem_discovery_busy).assertIsDisplayed()
        compose.runOnIdle { data.value = StemTelemetry(primaryGeneration = 1) }
        label(R.string.stem_discovery_busy).assertDoesNotExist()
        label(R.string.stem_discovery_control).performClick()
        label(R.string.stem_discovery_not_ready).assertIsDisplayed()
        compose.runOnIdle { session.value++ }
        label(R.string.stem_discovery_not_ready).assertDoesNotExist()
        label(R.string.stem_discovery_control).performClick()
        compose.runOnIdle { session.value++ }
        compose.runOnIdle { late.complete(DeviceSettingsRefreshResult.FAILED) }
        label(R.string.stem_discovery_failed).assertDoesNotExist()
        label(R.string.stem_discovery_control).assertIsDisplayed()
        assertEquals(3, requests)
    }

    @Test fun disconnectBeforeTheFirstCatalogCannotTransferFastConnectToAnotherSession() {
        val session = mutableStateOf(13L)
        val five = StemTelemetry(serviceCount = 5, catalogType = 1, discovery = StemDiscovery.UNAVAILABLE)
        val data = mutableStateOf<StemTelemetry?>(five)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(session.value, data.value, StemTestState.READY, {}, {}, 1) { _, _ ->
                    session.value++
                    data.value = null
                    DeviceSettingsRefreshResult.RECONNECTED
                }
            }
        }
        label(R.string.stem_discovery_fast).performClick()
        label(R.string.stem_discovery_once).performClick()
        label(R.string.stem_discovery_waiting).assertIsDisplayed()
        compose.runOnIdle { session.value = 0L }
        label(R.string.stem_discovery_waiting).assertDoesNotExist()
        label(R.string.stem_discovery_reopening).assertDoesNotExist()
        compose.runOnIdle { session.value = 15L; data.value = five }
        compose.mainClock.advanceTimeBy(46_000)
        label(R.string.stem_discovery_timeout).assertDoesNotExist()
        label(R.string.stem_switch_left).assertDoesNotExist()
    }

    @Test fun fiveServiceGuideRequiresFastConnectAndNeverSuggestsSwitchingBack() {
        val ctx = RuntimeEnvironment.getApplication()
        val session = mutableStateOf(4L)
        val role = mutableStateOf<Int?>(2)
        val data = mutableStateOf(StemTelemetry(serviceCount = 5, catalogType = 1, discovery = StemDiscovery.UNAVAILABLE))
        val test = mutableStateOf(StemTestState.READY)
        val requests = mutableListOf<StemDiscoveryMode>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemPanelContent(session.value, data.value, test.value, { error("Unexpected activation") }, {}, role.value) { _, mode ->
                    requests.add(mode)
                    session.value++
                    DeviceSettingsRefreshResult.RECONNECTED
                }
            }
        }
        label(R.string.stem_switch_left).assertDoesNotExist()
        label(R.string.stem_switch_right).assertDoesNotExist()
        label(R.string.stem_discovery_control).performClick()
        label(R.string.stem_discovery_waiting).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(46_000)
        label(R.string.stem_switch_right).assertDoesNotExist()
        label(R.string.stem_discovery_fast).performClick()
        compose.runOnIdle { role.value = null }
        label(R.string.stem_discovery_once).assertDoesNotExist()
        label(R.string.stem_discovery_fast).performClick()
        label(R.string.stem_discovery_once).performClick()
        label(R.string.stem_discovery_waiting).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(46_000)
        label(R.string.stem_switch_right).assertDoesNotExist()
        compose.runOnIdle { role.value = 2 }
        label(R.string.stem_switch_right).assertIsDisplayed()
        compose.runOnIdle { role.value = 1 }
        label(R.string.stem_switch_left).assertDoesNotExist()
        label(R.string.stem_switch_right).assertDoesNotExist()
        compose.runOnIdle { data.value = data.value.copy(primaryGeneration = 1) }
        label(R.string.stem_switch_left).assertDoesNotExist()
        label(R.string.stem_discovery_timeout).assertDoesNotExist()
        assertEquals(listOf(StemDiscoveryMode.CONTROL, StemDiscoveryMode.FAST_CONNECT), requests)
        compose.runOnIdle { data.value = StemTelemetry(location = 2, serviceCount = 20, catalogType = 3, primaryGeneration = 1) }
        label(R.string.stem_switch_left).assertDoesNotExist()
        label(R.string.stem_test_start).assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.stem_catalog, 3, 20)).assertIsDisplayed()
        compose.runOnIdle { test.value = StemTestState.COMPLETE }
        compose.onNodeWithText(ctx.getString(R.string.stem_catalog, 3, 20)).assertIsDisplayed()
    }

    @Test fun serviceListIsPassiveAndOnlyMarksTheVerifiedPairOnTheCurrentPrimary() {
        val ctx = RuntimeEnvironment.getApplication()
        val five = listOf("devmotion6", "activity", "SPL0", "HostLibHID", "HeartRate")
        val extra = listOf("drvcomm", "neorelay", "analytics", "ied", "neo", "ttr", "actin", "kadabra",
            "mando", "comm", "accel", "gyro", "pdr", "cma", "motion_alarms")
        val initial = StemTelemetry(serviceCount = 5, catalogType = 1, discovery = StemDiscovery.UNAVAILABLE,
            services = five.mapIndexed { i, name -> StemService(i + 1, name) })
        val sample = mutableStateOf(initial)
        val verified = ctx.getString(R.string.stem_service_bound)
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StemPanelContent(5L, sample.value, StemTestState.READY, { error("Started a test") }, {}) { _, _ ->
                        error("Started discovery")
                    }
                }
            }
        }
        label(R.string.stem_service_motion).assertDoesNotExist()
        compose.onNodeWithText(ctx.getString(R.string.stem_catalog, 1, 5)).performClick()
        label(R.string.stem_service_motion).assertIsDisplayed()
        compose.onNodeWithText("SPL0").assertIsDisplayed()
        compose.onAllNodesWithText(verified).assertCountEquals(0)
        label(R.string.stem_test_start).assertDoesNotExist()
        compose.runOnIdle {
            sample.value = StemTelemetry(location = 1, catalogType = 3, serviceCount = 20,
                services = initial.services + extra.mapIndexed { i, name -> StemService(i + 6, name, 1, bound = i < 2) })
        }
        label(R.string.stem_test_start).assertIsDisplayed()
        compose.onAllNodesWithText(verified).assertCountEquals(2)
        label(R.string.stem_service_wear).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("motion_alarms").performScrollTo().assertIsDisplayed()
        val title = compose.onNodeWithText(ctx.getString(R.string.stem_catalog, 3, 20))
        title.performScrollTo().performClick()
        label(R.string.stem_service_motion).assertDoesNotExist()
        title.performClick()
        compose.runOnIdle {
            sample.value = initial.copy(primaryGeneration = 1, services = initial.services.dropLast(1) + StemService(5, null))
        }
        label(R.string.stem_service_motion).assertDoesNotExist()
        compose.onNodeWithText(ctx.getString(R.string.stem_catalog, 1, 5)).performClick()
        label(R.string.stem_service_unknown).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(verified).assertCountEquals(0)
    }

    @Test fun anAcknowledgedSetupDoesNotImplyReadingsOrAutomaticActivation() {
        val ctx = RuntimeEnvironment.getApplication()
        val data = mutableStateOf(StemTelemetry())
        val test = mutableStateOf(StemTestState.READY)
        var starts = 0
        var stops = 0
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                StemReadings(data.value, test.value, { starts++ }, { stops++ })
            }
        }
        label(R.string.stem_test_missing).assertIsDisplayed()
        label(R.string.stem_test_start).assertDoesNotExist()
        compose.runOnIdle { data.value = StemTelemetry(serviceCount = 5, discovery = StemDiscovery.UNAVAILABLE, catalogType = 1) }
        label(R.string.stem_test_unavailable).assertIsDisplayed()
        compose.onNodeWithText(ctx.getString(R.string.stem_catalog, 1, 5)).assertIsDisplayed()
        label(R.string.stem_test_start).assertDoesNotExist()
        compose.runOnIdle { data.value = StemTelemetry(discovery = StemDiscovery.RETIRED) }
        label(R.string.stem_test_retired).assertIsDisplayed()
        label(R.string.stem_test_start).assertDoesNotExist()
        compose.runOnIdle { data.value = StemTelemetry(location = 2) }
        label(R.string.stem_test_empty).assertIsDisplayed()
        assertEquals(0, starts)
        label(R.string.stem_test_start).performClick()
        compose.runOnIdle { test.value = StemTestState.ENABLED }
        label(R.string.stem_test_empty).assertIsDisplayed()
        assertEquals(1, starts)
        compose.runOnIdle {
            data.value = StemTelemetry(2, listOf(-3, -120), listOf(56, Int.MIN_VALUE), listOf(Int.MIN_VALUE, -45), 4, true)
        }
        label(R.string.stem_test_live).assertIsDisplayed()
        compose.onNodeWithText("-120").assertIsDisplayed()
        compose.onNodeWithText(Int.MIN_VALUE.toString()).assertDoesNotExist()
        label(R.string.signals_stop).performClick()
        compose.runOnIdle { test.value = StemTestState.UNCONFIRMED }
        assertEquals(1, stops)
        label(R.string.stem_test_unconfirmed).assertIsDisplayed()
        label(R.string.stem_test_start).assertDoesNotExist()
    }
}
