package me.kavishdevar.librepods.presentation.components.primitives

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "w320dp-h900dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class StyledListItemRenderingTest {
    @get:Rule val compose = createComposeRule()

    @Test fun appleValueKeepsShortRowsInlineAndWrapsLongRowsUnderTheLabel() {
        val version = "2.0.0-alpha.1-pixel204-debug"
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.6f)) {
                LibrePodsTheme(designSystem = DesignSystem.Apple) {
                    StyledList {
                        styledListItem(contentText = "Model", supportingText = "A3064")
                        styledListItem(
                            modifier = Modifier.testTag("version-row"),
                            contentText = "Firmware version",
                            supportingText = version,
                        )
                    }
                }
            }
        }

        fun textBounds(text: String) = compose.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        val model = textBounds("Model")
        val modelNumber = textBounds("A3064")
        assertEquals(model.top, modelNumber.top, 0.5f)
        assertTrue(model.right < modelNumber.left)

        val label = textBounds("Firmware version")
        val value = textBounds(version)
        val row = compose.onNodeWithTag("version-row").fetchSemanticsNode().boundsInRoot
        assertEquals(label.left, value.left, 0.5f)
        assertTrue(label.bottom < value.top)
        assertTrue(row.top < label.top && value.bottom < row.bottom)
    }
}
