/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.kavishdevar.librepods.R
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class HearingBackupPanelTest {
    @get:Rule val compose = createComposeRule()
    private val status = mutableStateOf(HearingBackupStatus.EMPTY)
    private val session = mutableStateOf(1)
    private val changes = mutableStateOf(emptyList<String>())
    private val coverage = mutableStateOf<String?>(null)
    private val requests = mutableListOf<HearingBackupAction>()

    private fun label(id: Int) = compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(id))

    private fun show(design: DesignSystem = DesignSystem.Apple, canTest: Boolean = false) {
        compose.setContent {
            LibrePodsTheme(designSystem = design) {
                key(session.value) {
                    HearingBackupPanel(status.value, changes.value, coverage.value, canTest) { requests.add(it) }
                }
            }
        }
    }

    @Test fun trialNeedsAMatchAndItsOwnConfirmationOnThisSession() {
        status.value = HearingBackupStatus.STORED
        show(canTest = true)
        label(R.string.hearing_trial_action).assertDoesNotExist()
        compose.runOnIdle { status.value = HearingBackupStatus.MATCH }
        label(R.string.hearing_trial_action).performClick()
        label(R.string.hearing_trial_warning).assertIsDisplayed()
        compose.runOnIdle { session.value++ }
        label(R.string.hearing_trial_confirm).assertDoesNotExist()
        label(R.string.hearing_trial_action).performClick()
        label(R.string.hearing_trial_confirm).performClick()
        compose.runOnIdle { assertEquals(listOf(HearingBackupAction.TRIAL), requests) }
    }

    @Test fun savingNeverOverwritesAnExistingBackupAndComparisonIsReadOnly() {
        show()
        label(R.string.hearing_backup_storage).assertIsDisplayed()
        label(R.string.hearing_backup_scope).assertIsDisplayed()
        label(R.string.hearing_backup_save).performClick()
        compose.runOnIdle { status.value = HearingBackupStatus.SAVED }
        label(R.string.hearing_backup_saved).assertIsDisplayed()
        label(R.string.hearing_backup_save).assertDoesNotExist()
        label(R.string.hearing_backup_compare).performClick()
        compose.runOnIdle { status.value = HearingBackupStatus.MATCH }
        label(R.string.hearing_backup_match).assertIsDisplayed()
        label(R.string.hearing_trial_action).assertDoesNotExist()
        label(R.string.hearing_backup_restore).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(HearingBackupAction.SAVE, HearingBackupAction.VERIFY), requests) }
    }

    @Test fun confirmationRequiresAnExplicitChoiceAndExpiresOnSessionOrStatusChange() {
        status.value = HearingBackupStatus.DIFFERENT
        show()
        fun ask() {
            label(R.string.hearing_backup_restore).performClick()
            label(R.string.hearing_backup_warning).assertIsDisplayed()
        }
        ask()
        label(R.string.cancel).performClick()
        ask()
        compose.runOnIdle { session.value++ }
        label(R.string.hearing_backup_confirm).assertDoesNotExist()
        ask()
        compose.runOnIdle { status.value = HearingBackupStatus.BUSY }
        label(R.string.hearing_backup_confirm).assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(requests.isEmpty())
            status.value = HearingBackupStatus.DIFFERENT
        }
        ask()
        label(R.string.hearing_backup_confirm).performClick()
        label(R.string.hearing_backup_confirm).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(HearingBackupAction.RESTORE), requests)
            status.value = HearingBackupStatus.RESTORED
        }
        label(R.string.hearing_backup_restored).assertIsDisplayed()
        label(R.string.hearing_backup_compare).assertIsDisplayed()
    }

    @Test fun changedControlsInvalidateTheOldReviewEvenWhenStatusIsStillDifferent() {
        status.value = HearingBackupStatus.DIFFERENT
        changes.value = listOf("Hearing profile", "Call settings")
        coverage.value = "Extra controls available"
        show()
        compose.onNodeWithText("• Hearing profile\n• Call settings\nExtra controls available").assertIsDisplayed()
        label(R.string.hearing_backup_restore).performClick()
        label(R.string.hearing_backup_confirm).assertIsDisplayed()
        compose.runOnIdle { changes.value = listOf("Custom Transparency") }
        label(R.string.hearing_backup_confirm).assertDoesNotExist()
        compose.onNodeWithText("• Custom Transparency\nExtra controls available").assertIsDisplayed()
        compose.runOnIdle { status.value = HearingBackupStatus.GUARDED }
        compose.onNodeWithText("• Custom Transparency\nExtra controls available").assertIsDisplayed()
        label(R.string.hearing_backup_restore).assertDoesNotExist()
        compose.runOnIdle { assertTrue(requests.isEmpty()) }
    }

    @Test fun unsupportedPartialOrUnconfirmedStatesNeverOfferWrites() {
        show(DesignSystem.Material)
        for (next in HearingBackupStatus.entries - HearingBackupStatus.EMPTY - HearingBackupStatus.DIFFERENT) {
            compose.runOnIdle { status.value = next }
            label(R.string.hearing_backup_save).assertDoesNotExist()
            label(R.string.hearing_backup_restore).assertDoesNotExist()
            if (next == HearingBackupStatus.PARTIAL) label(R.string.hearing_backup_compare).assertDoesNotExist()
            if (next == HearingBackupStatus.GUARDED) {
                label(R.string.hearing_backup_compare).performClick()
            }
        }
        compose.runOnIdle { assertEquals(listOf(HearingBackupAction.VERIFY), requests) }
    }
}
