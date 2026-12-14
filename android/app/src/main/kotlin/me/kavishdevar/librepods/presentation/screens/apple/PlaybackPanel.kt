/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningComparison
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningKind
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningMark
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningRun
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningSession
import me.kavishdevar.librepods.core.bluetooth.aacp.MticDiagnosticsArchive
import me.kavishdevar.librepods.core.bluetooth.aacp.listeningComparison
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle

@Composable
internal fun RecordingToggle(enabled: Boolean, change: (Boolean) -> Unit) {
    StyledList(description = stringResource(R.string.audio_diagnostics_opt_in_description)) {
        styledToggle(label = stringResource(R.string.audio_diagnostics_capture), checked = enabled, onCheckedChange = change)
    }
}

@Composable
internal fun PlaybackPanel(archive: MticDiagnosticsArchive, openReports: () -> Unit) {
    val state by archive.state.collectAsState()
    val session by archive.listening.collectAsState()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        RecordingToggle(state.enabled, archive::setEnabled)
        if (state.enabled) {
            val comparison = remember(state) { state.listeningComparison() }
            PlaybackMarker(session, state.marks.lastOrNull()) { id, kind -> archive.markListening(id, kind) }
            if (comparison != null) ReceiverComparison(comparison)
            else if (state.marks.isNotEmpty() && (session == null || session?.stoppedAtMillis != null)) {
                Text(stringResource(R.string.watch_no_match), style = MaterialTheme.typography.bodyMedium)
            }
            ListeningInsights(state.reports)
        } else Text(stringResource(R.string.watch_intro), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = openReports) { Text(stringResource(R.string.watch_details)) }
    }
}

@Composable
internal fun PlaybackMarker(session: ListeningSession?, last: ListeningMark?, mark: (Long, ListeningKind) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                session == null -> Text(stringResource(R.string.watch_waiting))
                session.stoppedAtMillis != null -> Text(stringResource(R.string.watch_stopped))
                else -> key(session.id) {
                    Text(stringResource(R.string.watch_active, session.id), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.watch_hint), style = MaterialTheme.typography.bodyMedium)
                    SoundEffectOnInteraction(enabled = false) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ListeningKind.entries.forEach { kind ->
                                OutlinedButton(onClick = { mark(session.id, kind) },
                                    enabled = kind != ListeningKind.CLEAN || last?.listeningId != session.id) {
                                    Text(stringResource(kind.label()))
                                }
                            }
                        }
                    }
                }
            }
            if (last != null) {
                HorizontalDivider()
                ListeningMarkRow(last, latest = true)
            }
        }
    }
}

private fun ListeningKind.label() = when (this) {
    ListeningKind.CLEAN -> R.string.watch_clean
    ListeningKind.HITCH -> R.string.watch_hitch
    ListeningKind.DISTORTION -> R.string.watch_distortion
    ListeningKind.SILENCE -> R.string.watch_silence
}

@Composable
internal fun ListeningMarkRow(mark: ListeningMark, latest: Boolean = false) {
    val label = stringResource(mark.kind.label())
    val title = if (latest) stringResource(R.string.watch_last, label, mark.offsetMs / 1000.0, mark.listeningId)
        else stringResource(R.string.watch_mark_row, mark.listeningId, mark.offsetMs / 1000.0, label)
    val sender = mark.sender
    val style = MaterialTheme.typography.bodySmall
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        val gap = sender?.gapUs
        val age = sender?.gapAgeMs
        val expired = sender?.expiredUnitsDelta
        val window = sender?.expiredWindowMs
        if (gap != null && age != null) Text(stringResource(R.string.watch_gap, gap / 1000.0, age / 1000.0), style = style)
        if (expired != null && window != null) Text(stringResource(R.string.watch_expired, expired, window), style = style)
        if (gap == null && expired == null) Text(stringResource(R.string.watch_no_sample), style = style)
    }
}

@Composable
private fun ReceiverComparison(comparison: ListeningComparison) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.watch_report), style = MaterialTheme.typography.titleMedium)
            ReportSummary(comparison.latest)
            HorizontalDivider()
            val reference = comparison.reference
            if (reference != null) ReportSummary(reference)
            else Text(stringResource(if (comparison.latest.clean) R.string.watch_next_fault else R.string.watch_next_clean),
                style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.watch_caveat), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ReportSummary(run: ListeningRun) {
    val label = stringResource(if (run.clean) R.string.watch_clean else R.string.watch_fault)
    Text(stringResource(R.string.watch_run, label, run.id), style = MaterialTheme.typography.titleSmall)
    val audio = run.audio
    val style = MaterialTheme.typography.bodyMedium
    Text(stringResource(R.string.watch_duration, audio.durationRaw, audio.raw73.sum()), style = style)
    Text(stringResource(R.string.watch_packets, audio.silentPackets, audio.loudPackets), style = style)
    Text(stringResource(R.string.watch_swaps, audio.swapsCompleted, audio.swapRequests), style = style)
}
