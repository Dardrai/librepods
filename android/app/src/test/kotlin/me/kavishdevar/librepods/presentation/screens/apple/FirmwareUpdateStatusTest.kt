/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateProgress
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class FirmwareUpdateStatusTest {
    @get:Rule val compose = createComposeRule()

    @Test fun appleStatusShowsDownloadProgressAndLetsTheUserReadVersionsAfterAcceptance() =
        checkStatus(DesignSystem.Apple, darkTheme = false)

    @Test fun materialStatusShowsDownloadProgressAndLetsTheUserReadVersionsAfterAcceptance() =
        checkStatus(DesignSystem.Material, darkTheme = true)

    private fun checkStatus(theme: DesignSystem, darkTheme: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val stage = mutableIntStateOf(R.string.firmware_downloading)
        val progress = FirmwareUpdateProgress("9B47", caseOnly = true, downloadPercent = 45, firmwareBytesSent = 830_000)
        var reads = 0
        val readVersions = {
            reads++
            true
        }
        val downloadBar = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(0.45f, 0f..1f))
        val transferBar = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, if (darkTheme) 1.3f else density.fontScale)) {
                LibrePodsTheme(designSystem = theme, darkTheme = darkTheme) {
                    Surface {
                        Box(Modifier.testTag("firmware-status").padding(16.dp)) {
                            val waiting = stage.intValue == R.string.firmware_wait_for_install
                            FirmwareUpdateStatus(stage.intValue, progress, updating = !waiting,
                                readVersions = readVersions.takeIf { waiting })
                        }
                    }
                }
            }
        }
        compose.onNodeWithText(context.getString(R.string.firmware_downloaded_percent, 45)).assertIsDisplayed()
        compose.onNode(downloadBar).assertIsDisplayed()
        capture(theme, "download")
        compose.runOnIdle { stage.intValue = R.string.firmware_case_receiving }
        compose.onNode(downloadBar).assertDoesNotExist()
        compose.onNode(transferBar).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.firmware_status_sending)).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(600)
        capture(theme, "transfer")
        compose.runOnIdle { stage.intValue = R.string.firmware_wait_for_install }
        compose.onNode(transferBar).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.firmware_wait_for_install)).assertIsDisplayed()
        capture(theme, "readback")
        compose.onNodeWithText(context.getString(R.string.firmware_read_versions)).assertIsDisplayed().performClick()
        assertEquals(1, reads)
    }

    private fun capture(theme: DesignSystem, stage: String) {
        val output = File("build/outputs/firmware-previews/${theme.name.lowercase()}-$stage.png")
        requireNotNull(output.parentFile).mkdirs()
        val bitmap = compose.onNodeWithTag("firmware-status").captureToImage().asAndroidBitmap()
        output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
