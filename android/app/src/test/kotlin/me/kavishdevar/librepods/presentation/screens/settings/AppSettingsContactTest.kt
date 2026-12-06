/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.settings

import android.app.Application
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.flow.MutableStateFlow
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.data.app.FontFamilyOption
import me.kavishdevar.librepods.data.app.FontSettings
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.design.NightTheme
import me.kavishdevar.librepods.presentation.viewmodel.AppSettingsViewModel
import me.kavishdevar.librepods.presentation.viewmodel.AppUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w448dp-h998dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class AppSettingsContactTest {
    @get:Rule val compose = createComposeRule()

    @Test fun appearanceAndIslandSettingsAreAvailableBeforeTheFirstConnection() {
        val context = RuntimeEnvironment.getApplication()
        val viewModel = mock(AppSettingsViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(AppUiState()))
        var appearanceOpened = false
        var islandOpened = false
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                AppSettingsScreen(viewModel, navigateBack = null, navigateToOpenSourceLicenses = {},
                    navigateToReleaseNotesScreen = {}, navigateToBleSettingsScreen = {},
                    navigateToAppAppearanceScreen = { appearanceOpened = true },
                    navigateToAppAccessibilityScreen = {}, navigateToIslandSettingsScreen = { islandOpened = true })
            }
        }
        compose.onNodeWithText(context.getString(R.string.appearance)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.use_highest_refresh_rate)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.island_settings)).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.firmware_notification_settings))
            .performScrollTo().assertIsDisplayed().performClick()
        val settings = shadowOf(context).nextStartedActivity
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, settings.action)
        assertEquals(context.packageName, settings.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        compose.runOnIdle {
            assertEquals(true, appearanceOpened)
            assertEquals(true, islandOpened)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h440dp-mdpi")
    fun colorModeAndFontChoicesAreReachableAtLargeText() {
        val context = RuntimeEnvironment.getApplication()
        var font: FontFamilyOption? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                LibrePodsTheme(designSystem = DesignSystem.Apple) {
                    AppAppearanceSettingsScreen(
                        designSystem = DesignSystem.Apple,
                        onDesignSystemChanged = {},
                        nightMode = NightTheme.System,
                        onNightModeChanged = {},
                        fontSettings = FontSettings(),
                        onFontSettingsChanged = { font = it.fontFamilyOption }
                    )
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.color_mode)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.inter))
            .performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(FontFamilyOption.Inter, font) }
    }

    @Test fun contactOnlyOffersGitHubAndOpensTheExistingRepository() {
        val context = RuntimeEnvironment.getApplication()
        val viewModel = mock(AppSettingsViewModel::class.java)
        `when`(viewModel.uiState).thenReturn(MutableStateFlow(AppUiState()))
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple, darkTheme = false) {
                AppSettingsScreen(viewModel, navigateBack = null, navigateToOpenSourceLicenses = {},
                    navigateToReleaseNotesScreen = {}, navigateToBleSettingsScreen = {}, navigateToAppAppearanceScreen = {},
                    navigateToAppAccessibilityScreen = {}, navigateToIslandSettingsScreen = {})
            }
        }
        compose.onNodeWithText("E-Mail").assertDoesNotExist()
        compose.onNodeWithText("Discord").assertDoesNotExist()
        compose.onNodeWithText("GitHub").performScrollTo().performClick()
        val intent = shadowOf(context).nextStartedActivity
        assertNotNull("GitHub must open a browser instead of an email composer", intent)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://github.com/Ripthulhu/librepods", intent.data.toString())
    }
}
