/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.StemAppRule
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
// Match the Compose UI fixtures: this Espresso version uses InputManager.getInstance, removed in
// SDK 37. The separate launcher/activity/service contract tests still exercise Android 17.
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-w448dp-h998dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantShortcutSetupTest {
    @get:Rule val compose = createComposeRule()

    @Test fun foregroundTestRemainsAvailableWithoutBackgroundAccessAndSetupNeverLaunchesAutomatically() {
        var configured by mutableStateOf(false)
        var background by mutableStateOf(false)
        var settings = 0
        var launches = 0
        var accessibility = 0
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            AssistantShortcutSetupContent(configured, background, null,
                onSettings = { settings++ }, onTest = { launches++ }, onAccessibility = { accessibility++ })
        } }
        compose.onNodeWithTag("stem-assistant-test").assertIsNotEnabled()
        compose.onNodeWithTag("stem-assistant-settings").performClick()
        compose.onNodeWithTag("stem-assistant-accessibility").performClick()
        compose.runOnIdle {
            assertEquals(1, settings)
            assertEquals(1, accessibility)
            assertEquals(0, launches)
            configured = true
        }
        compose.onNodeWithTag("stem-assistant-test").assertIsEnabled().performClick()
        compose.runOnIdle { background = true }
        compose.onNodeWithTag("stem-assistant-accessibility").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, launches) }
    }

    @Test fun inheritedAssistantShowsSetupUntilAnAppRuleOverridesIt() {
        val app = "example.reader"
        var settings by mutableStateOf(AppleSettings(leftTriplePressAction = StemAction.DIGITAL_ASSISTANT))
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            StemPressActionContent(settings, "left", "TRIPLE_PRESS", connected = true, writing = false,
                error = null, navigateBack = {}, onAction = {}, packageName = app, appName = "Reader")
        } }
        compose.onNodeWithTag("stem-assistant-test").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            settings = settings.copy(stemAppRules = mapOf(app to StemAppRule(leftTriplePressAction = StemAction.DO_NOTHING)))
        }
        compose.onNodeWithTag("stem-assistant-setup").assertDoesNotExist()
        compose.runOnIdle { settings = settings.copy(stemAppRules = emptyMap()) }
        compose.onNodeWithTag("stem-assistant-test").performScrollTo().assertIsDisplayed()
    }

    @Test fun longPressAssistantOffersPhoneAssistantSetup() {
        compose.setContent { LibrePodsTheme(designSystem = DesignSystem.Apple) {
            LongPressSettings(AppleUiState(settings = AppleSettings(leftLongPressAction = StemAction.DIGITAL_ASSISTANT)),
                "left", connected = true, writing = false, navigateBack = {}, setAction = { _, _ -> },
                applyCycle = { _, _ -> })
        } }
        compose.onNodeWithTag("stem-assistant-test").performScrollTo().assertIsDisplayed()
    }

    @Test fun returningFromAndroidSettingsRefreshesAssistantAndExistingOverlayAccess() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        Settings.Secure.putString(resolver, "assistant", "")
        Settings.Secure.putString(resolver, "voice_interaction_service", "")
        ShadowSettings.setCanDrawOverlays(false)
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) {
            LibrePodsTheme(designSystem = DesignSystem.Apple) { AssistantShortcutSetup() }
        } }
        compose.onNodeWithTag("stem-assistant-test").assertIsNotEnabled()
        compose.onNodeWithTag("stem-assistant-accessibility").assertIsDisplayed()
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.STARTED
            Settings.Secure.putString(resolver, "assistant", "example.assistant/.AssistService")
            ShadowSettings.setCanDrawOverlays(true)
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        compose.onNodeWithTag("stem-assistant-test").assertIsEnabled()
        compose.onNodeWithTag("stem-assistant-accessibility").assertDoesNotExist()
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.DESTROYED }
    }
}
