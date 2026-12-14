/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onStart
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.WearLive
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
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w360dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveWearPanelTest {
    @get:Rule val compose = createComposeRule()
    private val sensor = WearTelemetry(7, 42L, state = 8, source = WearSource.FOLLOW, ageSeconds = 12L)
    private val sample = WearLive(role = 1, primaryGeneration = 3, serviceCount = 20, wear = sensor,
        primary = 0, secondary = 1, stages = 2, contexts = 1, flag = 0)
    private val feed = MutableStateFlow(sample)

    private fun text(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)
    private fun label(id: Int, vararg args: Any) = compose.onNodeWithText(text(id, *args))

    @Test fun ordinaryAndDetailedWearStaySeparateAndCheckingNeedsACurrentRoleAndIdleReader() {
        val checks = mutableListOf<Triple<Long, Long, Long>>()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                LiveWearPanel(9L, { _, _ -> feed }) { session, primary, provider ->
                    checks.add(Triple(session, primary, provider))
                }
            }
        }
        label(R.string.signals_wear, text(R.string.signals_in_ear), text(R.string.signals_out)).assertIsDisplayed()
        label(R.string.stem_wear_last, text(R.string.stem_wear_maybe)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.wear_follow_source), substring = true).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.stem_wear_age, 12), substring = true).assertIsDisplayed()
        label(R.string.wear_detail, 20).assertIsDisplayed()
        label(R.string.wear_contexts, 2, 1).assertIsDisplayed()
        label(R.string.signals_flag, 0).assertIsDisplayed()
        assertEquals(0, checks.size)
        label(R.string.wear_check).assertIsEnabled().performClick()
        assertEquals(listOf(Triple(9L, 3L, 42L)), checks)
        compose.runOnIdle { feed.value = sample.copy(gateQuery = WearQuery.READING) }
        label(R.string.wear_check).assertIsNotEnabled()
        compose.runOnIdle { feed.value = sample.copy(wear = sensor.copy(query = WearQuery.READING)) }
        label(R.string.wear_check).assertIsNotEnabled()
        compose.runOnIdle { feed.value = sample.copy(role = null) }
        label(R.string.wear_check).assertIsNotEnabled()
        compose.runOnIdle { feed.value = sample.copy(wear = null, serviceCount = 5) }
        label(R.string.wear_check).assertIsNotEnabled()
        label(R.string.wear_detail, 5).assertIsDisplayed()
        label(R.string.stem_wear_last, text(R.string.stem_wear_maybe)).assertDoesNotExist()
        compose.runOnIdle { feed.value = sample.copy(role = 2, primaryGeneration = 4, gate = 0) }
        label(R.string.off).assertIsDisplayed()
        label(R.string.wear_check).performClick()
        assertEquals(Triple(9L, 4L, 42L), checks.last())
    }

    @Test fun backgroundReconnectAndLeavingTabCancelObservationAndNeverRearmReads() {
        val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
        val session = mutableStateOf(9L)
        val visible = mutableStateOf(true)
        val starts = mutableListOf<Pair<Long, Boolean>>()
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                LibrePodsTheme(designSystem = DesignSystem.Apple) {
                    if (visible.value) LiveWearPanel(session.value, { id, follow ->
                        feed.onStart { starts.add(id to follow) }
                    }) { _, _, _ -> error("Automatic forwarding check") }
                }
            }
        }
        label(R.string.wear_follow).assertIsOff().performClick()
        label(R.string.wear_follow).assertIsOn()
        compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        label(R.string.wear_follow).assertIsOff()
        label(R.string.signals_flag, 0).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, feed.subscriptionCount.value)
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        label(R.string.wear_follow).assertIsOff().performClick()
        label(R.string.wear_follow).assertIsOn()
        compose.runOnIdle { session.value = 10L }
        label(R.string.wear_follow).assertIsOff().performClick()
        label(R.string.wear_follow).assertIsOn()
        compose.runOnIdle { visible.value = false }
        compose.runOnIdle {
            assertEquals(0, feed.subscriptionCount.value)
            visible.value = true
        }
        label(R.string.wear_follow).assertIsOff()
        compose.runOnIdle {
            assertEquals(listOf(9L to false, 9L to true, 9L to false, 9L to true,
                10L to false, 10L to true, 10L to false), starts)
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        }
    }
}
