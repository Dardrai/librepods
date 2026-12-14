/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class AudiogramImportTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sixFrequencyImportKeepsBothEarsIndependentAndMarksOnlyGaps() {
        val draft = readAudiogram(("\uFEFF" + EXAMPLE_AUDIOGRAM).byteInputStream())
        assertEquals(-5f, draft.left[250])
        assertEquals(22.5f, draft.left[3000])
        assertTrue(draft.left.estimated(3000))
        assertEquals(25f, draft.right[3000])
        assertFalse(draft.right.estimated(3000))
        assertEquals(27.5f, draft.left[6000])
        assertEquals(40f, draft.right[6000])
        assertTrue(draft.right.estimated(6000))
    }

    @Test fun unsafeOrAmbiguousDocumentsAreRejectedAsAWhole() {
        for (bad in listOf(
            EXAMPLE_AUDIOGRAM.replace("dB HL", "dB SPL"),
            EXAMPLE_AUDIOGRAM.replace("\"left\"", "\"right\""),
            EXAMPLE_AUDIOGRAM.replace("\"250\": -5", "\"250\": 2, \"250\": -5"),
            EXAMPLE_AUDIOGRAM.replace("\"250\": -5, ", ""),
            EXAMPLE_AUDIOGRAM.replace("\"250\"", "\"255\""),
            EXAMPLE_AUDIOGRAM.replace("-5", "90.00000001"),
            EXAMPLE_AUDIOGRAM.replace("-5", "-11"),
            EXAMPLE_AUDIOGRAM.replace("-5", "null"),
            EXAMPLE_AUDIOGRAM.replace("-5", "\"15\""),
            EXAMPLE_AUDIOGRAM.replace("-5", "1e300"),
            EXAMPLE_AUDIOGRAM.replace("-5", "1e-300"),
            EXAMPLE_AUDIOGRAM.replace("-5", "NaN"),
            EXAMPLE_AUDIOGRAM.replace("-5", "[]"),
            EXAMPLE_AUDIOGRAM.replaceFirst("{", """{"extra":true,"""),
            EXAMPLE_AUDIOGRAM + "{}",
            EXAMPLE_AUDIOGRAM.padEnd(65537)
        )) {
            assertNotEquals(EXAMPLE_AUDIOGRAM, bad)
            assertThrows(Exception::class.java) { readAudiogram(bad.byteInputStream()) }
        }
        assertThrows(Exception::class.java) {
            readAudiogram((byteArrayOf(-1) + EXAMPLE_AUDIOGRAM.toByteArray()).inputStream())
        }
    }

    @Test fun manualDraftPreservesNegativesZeroAndDecimalCommas() {
        val fields = audiogramHz.associateWith { "5" }.toMutableMap()
        fields[250] = "-10"
        fields[2000] = "-2,5"
        fields[3000] = ""
        fields[6000] = "0"
        fields[8000] = "90"
        val ear = requireNotNull(manualEar(fields))
        assertEquals(-10f, ear[250])
        assertEquals(1.25f, ear[3000])
        assertEquals(0f, ear[6000])
        assertFalse(ear.estimated(6000))
        assertEquals(90f, ear[8000])
        for (bad in listOf("-", "1e4", "12.", "+20", "Infinity", "90.1", "≤10", "20+")) {
            fields[3000] = bad
            assertNull(manualEar(fields))
        }
        fields.remove(3000)
        fields.remove(4000)
        assertNull(manualEar(fields))
    }

    @Test fun reviewingAndClosingTheExamplePreservesTheExistingProfile() {
        val fitted = ByteArray(104)
        byteArrayOf(2, 2, 0x60, 0).copyInto(fitted)
        val before = fitted.copyOf()
        var closed = false
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                AudiogramImportScreen(fitted) { closed = true }
            }
        }
        compose.onNodeWithText("Try an example").performScrollTo().performClick()
        compose.onNodeWithText("Example audiogram").assertExists()
        compose.onNodeWithText("22.5*").assertExists()
        compose.onNodeWithText("Compare with AirPods").performScrollTo().performClick()
        compose.onNodeWithText("22.5* (0)").assertExists()
        compose.onNodeWithText("Apply").assertDoesNotExist()
        compose.onNodeWithText("Close preview").performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(closed)
            assertArrayEquals(before, fitted)
        }
    }
}
