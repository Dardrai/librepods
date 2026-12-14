/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.MticHistoryEntry
import me.kavishdevar.librepods.core.bluetooth.aacp.MticReport
import me.kavishdevar.librepods.core.bluetooth.aacp.MticValues
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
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
class ListeningInsightsTest {
    @get:Rule val compose = createComposeRule()
    private val reports = mutableStateOf(emptyList<MticHistoryEntry>())
    private val noise = MticValues.Dsp(2, 5, 6, -12, -9, 8, 1, -3)
    private val volume = MticValues.Volume(19, 12, 4, 2, 3)
    private val talk = MticValues.Conversation(26, 1, 0, 40, 350)

    private fun entry(sequence: Long, values: MticValues, side: Int = 1, role: Int = 1): MticHistoryEntry {
        val event = when (values) {
            is MticValues.Dsp -> 0x10000
            is MticValues.Volume -> 0x100000
            is MticValues.Conversation -> 0x180000
            is MticValues.ConversationDaily -> 0x190000
            else -> error("Unexpected report")
        }
        return MticHistoryEntry(3, 5, "test", sequence, 0, sequence * 1_000,
            MticReport("A3064", event, side, role, values), null)
    }

    private fun show(vararg entries: MticHistoryEntry) {
        reports.value = entries.toList()
        compose.setContent {
            LibrePodsTheme(designSystem = DesignSystem.Apple) {
                Column(Modifier.verticalScroll(rememberScrollState())) { ListeningInsights(reports.value) }
            }
        }
    }

    private fun text(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)
    private fun find(id: Int, vararg args: Any) = compose.onNodeWithText(text(id, *args))

    @Test fun missingHistoricalAndSupersededRouteReportsAreDistinctAndClearImmediately() {
        show()
        find(R.string.insights_empty).assertIsDisplayed()
        compose.runOnIdle {
            reports.value = listOf(entry(1, volume).copy(retired = true), entry(2, noise).copy(routeGeneration = 4),
                entry(3, talk))
        }
        compose.onNodeWithText(text(R.string.insights_retired, ""), substring = true).assertExists()
        compose.onNodeWithText(text(R.string.insights_stale, ""), substring = true).assertExists()
        compose.onNodeWithText(text(R.string.insights_received, ""), substring = true).assertExists()
        compose.runOnIdle { reports.value = listOf(entry(3, talk)) }
        compose.onAllNodesWithText(text(R.string.insights_missing)).assertCountEquals(2)
        compose.runOnIdle { reports.value = emptyList() }
        find(R.string.insights_empty).assertIsDisplayed()
        find(R.string.insights_seconds, talk.seconds).assertDoesNotExist()
    }

    @Test fun aResetIsVisibleEvenBeforeTheReplacementRouteHasReported() {
        show(entry(1, volume).copy(previousRoute = true))
        compose.onNodeWithText(text(R.string.insights_stale, ""), substring = true).assertExists()
        compose.onNodeWithText(text(R.string.insights_received, ""), substring = true).assertDoesNotExist()
        compose.runOnIdle {
            reports.value = reports.value + entry(2, volume.copy(manual = 28))
        }
        find(R.string.insights_prior_volume, volume.manual, volume.automatic, volume.undo).assertDoesNotExist()
    }

    @Test fun noiseUsesSignedRawValuesAndOnlyComparesTheSameModeAndBudOnTheCurrentRoute() {
        val older = noise.copy(adaptations = 2, freezes = 0)
        show(entry(1, older), entry(2, older.copy(hostCode = 4, freezes = 4)), entry(3, older.copy(ancCode = 8, freezes = 3)),
            entry(4, older.copy(worn = 1, freezes = 2)), entry(5, older.copy(freezes = 7), side = 2),
            entry(6, older.copy(freezes = 6), role = 2), entry(7, noise))
        find(R.string.insights_raw, -12, -9, -3).assertIsDisplayed()
        find(R.string.insights_prior_noise, 2, 0).assertIsDisplayed()
        compose.runOnIdle {
            reports.value = listOf(entry(1, older).copy(routeGeneration = 3), entry(2, older).copy(retired = true),
                entry(3, older).copy(sessionId = "other"), entry(4, older).copy(connectionGeneration = 2),
                entry(5, noise))
        }
        find(R.string.insights_prior_noise, 2, 0).assertDoesNotExist()
    }

    @Test fun separateOffersCanBeComparedButDailyAndIndividualConversationsAreNeverAdded() {
        val daily = MticValues.ConversationDaily(3, 0, 2, 4, 1, 1, 12, 142)
        val prior = volume.copy(manual = 7, automatic = 5, undo = 1)
        show(entry(1, prior), entry(2, volume.copy(manual = 14)), entry(2, volume).copy(row = 1),
            entry(3, talk.copy(seconds = 10, modeChangeMs = 220)), entry(4, talk), entry(5, daily))
        find(R.string.insights_prior_volume, 7, 5, 1).assertExists()
        find(R.string.insights_prior_conversation, 10, 220).assertExists()
        find(R.string.insights_seconds, 26).assertExists()
        find(R.string.insights_daily_details, 3, 142, 4, 12).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { reports.value = listOf(entry(1, prior), entry(2, volume).copy(offeredAtMillis = 1_000)) }
        find(R.string.insights_prior_volume, 7, 5, 1).assertDoesNotExist()
    }
}
