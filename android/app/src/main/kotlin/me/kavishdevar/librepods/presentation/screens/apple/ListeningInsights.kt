/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.util.Date
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.MticHistoryEntry
import me.kavishdevar.librepods.core.bluetooth.aacp.MticValues

// An offer can contain rows from overlapping periods, including cached results. Never add them.
private fun MticHistoryEntry.comparable(other: MticHistoryEntry): Boolean {
    val now = report.values
    val old = other.report.values
    if (!comparableSource(other)) return false
    return now !is MticValues.Dsp || old is MticValues.Dsp &&
        old.hostCode == now.hostCode && old.ancCode == now.ancCode && old.worn == now.worn
}

private data class Insight(val title: Int, val report: MticHistoryEntry?, val status: Int, val earlier: MticValues?)

private inline fun <reified T : MticValues> List<MticHistoryEntry>.insight(title: Int): Insight {
    val entry = lastOrNull { it.report.values is T } ?: return Insight(title, null, R.string.insights_missing, null)
    val status = when {
        entry.retired || entry.connectionGeneration != last().connectionGeneration -> R.string.insights_retired
        entry.previousRoute || !entry.sameRoute(last()) -> R.string.insights_stale
        else -> R.string.insights_received
    }
    val earlier = if (status == R.string.insights_received && entry.report.values !is MticValues.ConversationDaily) {
        lastOrNull { it.report.values is T && it.sequence < entry.sequence &&
            it.offeredAtMillis < entry.offeredAtMillis && entry.comparable(it) }?.report?.values
    } else null
    return Insight(title, entry, status, earlier?.takeUnless { it == entry.report.values })
}

@Composable
internal fun ListeningInsights(reports: List<MticHistoryEntry>) {
    val insights = remember(reports) {
        listOf(
            reports.insight<MticValues.Dsp>(R.string.insights_noise),
            reports.insight<MticValues.Volume>(R.string.personalized_volume),
            reports.insight<MticValues.Conversation>(R.string.conversation_awareness),
            reports.insight<MticValues.ConversationDaily>(R.string.reports_daily_title),
        )
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.insights_title), style = MaterialTheme.typography.titleLarge)
            if (insights.all { it.report == null }) {
                Caption(stringResource(R.string.insights_empty))
            } else {
                Caption(stringResource(R.string.insights_about))
                insights.forEach { item ->
                    if (item.report != null || item.title != R.string.reports_daily_title) {
                        HorizontalDivider()
                        InsightRow(item)
                    }
                }
            }
        }
    }
}

@Composable
private fun InsightRow(item: Insight) {
    val entry = item.report
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(item.title), modifier = Modifier.padding(end = 8.dp), style = MaterialTheme.typography.titleSmall)
            if (entry == null) {
                Caption(stringResource(R.string.insights_missing))
            } else {
                val context = LocalContext.current
                val received = remember(context, LocalConfiguration.current, entry.offeredAtMillis) {
                    val date = Date(entry.offeredAtMillis)
                    DateFormat.getDateFormat(context).format(date) + " " + DateFormat.getTimeFormat(context).format(date)
                }
                Caption(stringResource(item.status, received))
            }
        }
        when (val value = entry?.report?.values) {
            is MticValues.Dsp -> NoiseSummary(value, item.earlier as? MticValues.Dsp)
            is MticValues.Volume -> VolumeSummary(value, item.earlier as? MticValues.Volume)
            is MticValues.Conversation -> ConversationSummary(value, item.earlier as? MticValues.Conversation)
            is MticValues.ConversationDaily -> Text(stringResource(R.string.insights_daily_details,
                value.triggers, value.sessionSeconds, value.pauses, value.pauseSeconds),
                style = MaterialTheme.typography.bodyMedium)
            else -> Unit
        }
    }
}

@Composable
private fun NoiseSummary(now: MticValues.Dsp, earlier: MticValues.Dsp?) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Metric(R.string.insights_adaptations, now.adaptations.toString())
        Metric(R.string.insights_freezes, now.freezes.toString())
    }
    Caption(stringResource(R.string.insights_raw, now.noiseRaw, now.attenuationRaw, now.windRaw))
    earlier?.let { Caption(stringResource(R.string.insights_prior_noise, it.adaptations, it.freezes)) }
}

@Composable
private fun VolumeSummary(now: MticValues.Volume, earlier: MticValues.Volume?) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Metric(R.string.insights_manual, now.manual.toString())
        Metric(R.string.insights_automatic, now.automatic.toString())
        Metric(R.string.insights_undos, now.undo.toString())
    }
    earlier?.let { Caption(stringResource(R.string.insights_prior_volume, it.manual, it.automatic, it.undo)) }
}

@Composable
private fun ConversationSummary(now: MticValues.Conversation, earlier: MticValues.Conversation?) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Metric(R.string.insights_duration, stringResource(R.string.insights_seconds, now.seconds))
        Metric(R.string.insights_mode_change, stringResource(R.string.insights_millis, now.modeChangeMs))
        Metric(R.string.insights_false_changes, now.falseTransitions.toString())
    }
    earlier?.let { Caption(stringResource(R.string.insights_prior_conversation, it.seconds, it.modeChangeMs)) }
}

@Composable
private fun Metric(label: Int, value: String) {
    Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(value, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun Caption(value: String) {
    Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
