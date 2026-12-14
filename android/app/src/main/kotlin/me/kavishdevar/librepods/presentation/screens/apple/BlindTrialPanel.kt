/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.core.bluetooth.aacp.SplNoise
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.utils.MeterPlan

// Keep answers and sensor rows in this process only. Never save them in a Bundle or log.
internal class BlindDisplay(
    val trials: MeterPlan.BlindTrials, val note: String, val failedSession: Long? = null,
    val running: Boolean = false,
)

internal class BlindComparisons {
    private var current by mutableStateOf<BlindDisplay?>(null)
    val running get() = current?.running == true

    fun forPair(pair: String?) = current?.takeIf { it.trials.pair == pair }

    fun begin(previous: BlindDisplay?, trials: MeterPlan.BlindTrials): BlindDisplay? {
        val existing = forPair(trials.pair)
        if (running || previous !== existing || (existing != null && existing.trials !== trials)) return null
        return BlindDisplay(trials, "Finishing the previous check…", running = true).also { current = it }
    }

    fun finish(owner: BlindDisplay, completed: MeterPlan.BlindTrials?, started: Boolean, session: Long, note: String) {
        if (current !== owner || !owner.running) return
        // A partial playback could reveal the order. Discard both trials in that case.
        val failed = completed == null && started
        val next = if (failed) MeterPlan.BlindTrials(owner.trials.pair) else completed ?: owner.trials
        current = BlindDisplay(next, note, session.takeIf { failed })
    }

    fun answer(display: BlindDisplay, choice: MeterPlan.Answer) {
        if (current === display && !running && display.trials.awaitingAnswer) {
            current = BlindDisplay(display.trials.answer(choice), display.note)
        }
    }

    fun discard(display: BlindDisplay) {
        if (current === display && !running) current = null
    }
}

// Survives a primary change or navigation until the original check has finished cleanup.
internal val blindComparisons = BlindComparisons()

@Composable
internal fun BlindTrialPanel(display: BlindDisplay, session: Long, spl: SplNoise, start: () -> Unit) {
    val trials = display.trials
    val results = trials.revealed
    Text(display.note, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
    if (display.running) return
    Spacer(Modifier.height(16.dp))
    when {
        results != null -> {
            Text("Blind comparison", style = MaterialTheme.typography.titleLarge)
            trials.interpretation?.let { Text(it, textAlign = TextAlign.Center) }
            if (results.first().primaryRole != results.last().primaryRole) {
                Text("The primary AirPod changed. Compare sensor readings within each trial only.",
                    textAlign = TextAlign.Center)
            }
            results.forEachIndexed { index, trial ->
                val order = if (trial.modeHalf == 0) "Test mode → ordinary" else "Ordinary → test mode"
                Spacer(Modifier.height(12.dp))
                Text("Trial ${index + 1} · $order", style = MaterialTheme.typography.titleMedium)
                Text("Your choice · ${trial.answer?.label}")
                if (trial.answer == MeterPlan.Answer.FIRST || trial.answer == MeterPlan.Answer.SECOND) {
                    Text("${trial.louder()} sounded louder.")
                }
                Text(trial.eqSummary(), style = MaterialTheme.typography.bodyMedium)
                Text("Primary AirPod · ${primaryLabel(trial.primaryRole)}", style = MaterialTheme.typography.bodyMedium)
                if (!trial.quiet) Text("Couldn’t rule out Conversation Awareness during this trial.")
                var show by remember(trial) { mutableStateOf(false) }
                StyledButton(onClick = { show = !show }, materialButtonStyle = MaterialButtonStyle.Tonal) {
                    Text(if (show) "Hide readings" else "Show trial ${index + 1} readings")
                }
                if (show) Text(trial.csv, style = MaterialTheme.typography.bodySmall)
            }
        }
        trials.awaitingAnswer -> {
            Text("Trial ${trials.number} · Which tone sounded louder?", style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center)
            for (choice in MeterPlan.Answer.entries) {
                StyledButton(onClick = {
                    blindComparisons.answer(display, choice)
                }, modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
                    materialButtonStyle = MaterialButtonStyle.Tonal) { Text(choice.label) }
            }
        }
        else -> {
            val available = spl.service != null && spl.primaryRole != null
            val ready = trials.ready(session) && session != display.failedSession && !spl.playbackCheckSpent
            Text(when {
                session == display.failedSession -> "The incomplete comparison was discarded. Reconnect these AirPods before starting a new one."
                spl.playbackCheckSpent && trials.ready(session) -> "Reconnect these AirPods before retrying trial ${trials.number}."
                !ready -> "Answer saved in memory. Reconnect these AirPods and return here for trial 2. Keep LibrePods running."
                !available -> "Waiting for SPL0."
                else -> "Pause playback and start at 16/25. Both tones use 9/25. The app checks mode off before restoring the volume."
            }, textAlign = TextAlign.Center)
            StyledButton(enabled = ready && available, onClick = start,
                modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth()) {
                Text("Start blind trial ${trials.number}")
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    StyledButton(onClick = { blindComparisons.discard(display) },
        materialButtonStyle = MaterialButtonStyle.Tonal) { Text(if (results == null) "Discard comparison" else "Clear results") }
}
