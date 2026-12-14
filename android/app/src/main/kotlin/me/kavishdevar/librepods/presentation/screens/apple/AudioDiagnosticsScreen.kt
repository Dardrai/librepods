/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.ArchivedMticAsset
import me.kavishdevar.librepods.core.bluetooth.aacp.MticHistoryEntry
import me.kavishdevar.librepods.core.bluetooth.aacp.MticValues
import me.kavishdevar.librepods.core.bluetooth.aacp.MticDiagnosticsArchive
import me.kavishdevar.librepods.core.bluetooth.aacp.MticDiagnosticsExport
import me.kavishdevar.librepods.core.bluetooth.aacp.MticDiagnosticsState
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold

/** Observes the existing UARP session; opening this screen never sends a request. */
@Composable
fun AudioDiagnosticsScreen(archive: MticDiagnosticsArchive, navigateBack: (() -> Unit)? = null) {
    val state by archive.state.collectAsState()
    var filter by remember(archive, state.enabled) { mutableStateOf(ReportFilter.ALL) }
    val context = LocalContext.current
    var showMarks by remember(archive, state.enabled) { mutableStateOf(false) }
    val hasRecords = state.assets.isNotEmpty() || state.marks.isNotEmpty()
    val scope = rememberCoroutineScope()
    var pendingExport by remember { mutableStateOf<MticDiagnosticsState?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportResult by remember { mutableStateOf<Boolean?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val snapshot = pendingExport
        pendingExport = null
        if (uri == null || snapshot == null) {
            exporting = false
        } else scope.launch {
            try {
                exportResult = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = MticDiagnosticsExport.encode(snapshot).toByteArray(Charsets.UTF_8)
                        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                    }.isSuccess
                }
            } finally { exporting = false }
        }
    }
    StyledScaffold(title = stringResource(R.string.audio_diagnostics_title), navigateBack = navigateBack) { top, bottom ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                modifier = Modifier.widthIn(max = 544.dp).fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = top + 8.dp, bottom = bottom + 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item {
                    RecordingToggle(state.enabled, archive::setEnabled)
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.audio_diagnostics_summary, state.assets.size, state.rowCount,
                            state.retainedBytes / 1024), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(if (state.audioRecordCount == 0) R.string.audio_diagnostics_no_audio
                            else R.string.audio_diagnostics_audio_count, state.audioRecordCount),
                            style = MaterialTheme.typography.bodyMedium)
                        Text(stringResource(R.string.audio_diagnostics_interpretation), style = MaterialTheme.typography.bodySmall)
                        if (state.evictedAssets > 0) Text(stringResource(R.string.audio_diagnostics_evicted, state.evictedAssets),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        StyledButton(modifier = Modifier.weight(1f), enabled = hasRecords && !exporting,
                            onClick = {
                                pendingExport = state
                                exporting = true
                                exportResult = null
                                export.launch("librepods-mtic-${System.currentTimeMillis()}.json")
                            }) { Text(stringResource(R.string.audio_diagnostics_export)) }
                        StyledButton(modifier = Modifier.weight(1f), enabled = hasRecords && !exporting,
                            onClick = { archive.clear(); filter = ReportFilter.ALL; exportResult = null }) { Text(stringResource(R.string.audio_diagnostics_clear)) }
                    }
                }
                exportResult?.let { success -> item {
                    Text(stringResource(if (success) R.string.audio_diagnostics_exported else R.string.audio_diagnostics_export_failed),
                        style = MaterialTheme.typography.bodySmall)
                } }
                if (state.marks.isNotEmpty()) {
                    item {
                        FilterChip(selected = showMarks, onClick = { showMarks = !showMarks },
                            label = { Text(stringResource(R.string.watch_marks, state.marks.size)) })
                    }
                    if (showMarks) items(state.marks.asReversed()) { ListeningMarkRow(it) }
                }
                if (state.assets.isNotEmpty()) {
                    item {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(ReportFilter.entries) { tab ->
                                FilterChip(selected = filter == tab, onClick = { filter = tab },
                                    label = { Text(stringResource(tab.label)) })
                            }
                        }
                    }
                    if (filter == ReportFilter.RAW) {
                        items(state.assets.asReversed(), key = { "${it.asset.sessionId}:${it.asset.sequence}" }) {
                            DiagnosticAssetCard(it)
                        }
                    } else {
                        val reports = state.reports.asReversed().filter {
                            filter == ReportFilter.ALL || it.report.values.category() == filter
                        }
                        if (reports.isEmpty()) item {
                            Text(stringResource(R.string.reports_unavailable), style = MaterialTheme.typography.bodyMedium)
                        }
                        items(reports, key = { "${it.sessionId}:${it.sequence}:${it.row}" }) { ReportCard(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticAssetCard(archived: ArchivedMticAsset) {
    val asset = archived.asset
    val context = LocalContext.current
    val received = remember(asset.completedAtMillis) {
        val date = Date(asset.completedAtMillis)
        "${DateFormat.getDateFormat(context).format(date)} ${DateFormat.getTimeFormat(context).format(date)}"
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(received, style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.audio_diagnostics_asset, asset.assetId, asset.endpointId,
                asset.peerModel ?: stringResource(R.string.audio_diagnostics_unknown),
                asset.activeFirmware ?: stringResource(R.string.audio_diagnostics_unknown)),
                style = MaterialTheme.typography.bodySmall)
            if (archived.retired) Text(stringResource(R.string.audio_diagnostics_previous_session),
                style = MaterialTheme.typography.bodySmall)
            val preview = asset.rows.sortedByDescending { asset.audioQuality(it) != null }.take(4)
            preview.forEach { row ->
                HorizontalDivider()
                val type = row.identity?.event?.let { "0x${it.toUInt().toString(16).padStart(8, '0')}" }
                    ?: stringResource(R.string.audio_diagnostics_unknown)
                Text(stringResource(R.string.audio_diagnostics_row, row.index + 1, type, row.payloadLength),
                    style = MaterialTheme.typography.labelMedium)
                if (asset.report(row) == null) Text(stringResource(R.string.audio_diagnostics_raw_only), style = MaterialTheme.typography.bodySmall)
                if (row.omissions.isNotEmpty()) Text(stringResource(R.string.audio_diagnostics_row_capped),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (asset.rows.size > preview.size) Text(stringResource(R.string.audio_diagnostics_more_rows,
                asset.rows.size - preview.size), style = MaterialTheme.typography.bodySmall)
            if (asset.omittedRows > 0 || asset.globalMetadataOmitted) Text(
                stringResource(R.string.audio_diagnostics_asset_capped, asset.omittedRows), style = MaterialTheme.typography.bodySmall)
        }
    }
}

private enum class ReportFilter(val label: Int) {
    ALL(R.string.reports_all), AUDIO(R.string.reports_audio), CHARGE(R.string.reports_charge),
    CONNECTION(R.string.reports_connection), CONVERSATION(R.string.reports_conversation),
    SOUND(R.string.reports_sound), GESTURE(R.string.reports_gesture), RAW(R.string.reports_raw),
}

private fun MticValues.category() = when (this) {
    is MticValues.Audio -> ReportFilter.AUDIO
    is MticValues.Charge, is MticValues.DynamicCharge -> ReportFilter.CHARGE
    is MticValues.Connection -> ReportFilter.CONNECTION
    is MticValues.Conversation, is MticValues.ConversationDaily -> ReportFilter.CONVERSATION
    is MticValues.Volume, is MticValues.Dsp -> ReportFilter.SOUND
    is MticValues.Stem, is MticValues.Swipe -> ReportFilter.GESTURE
}

@Composable
private fun ReportCard(entry: MticHistoryEntry) {
    val r = entry.report
    val value = r.values
    val title = when (value) {
        is MticValues.Audio -> R.string.reports_audio_title
        is MticValues.Charge -> R.string.reports_charge
        is MticValues.DynamicCharge -> R.string.reports_dynamic_title
        is MticValues.Connection -> R.string.reports_connection
        is MticValues.Conversation -> R.string.reports_conversation
        is MticValues.ConversationDaily -> R.string.reports_daily_title
        is MticValues.Volume -> R.string.reports_volume_title
        is MticValues.Dsp -> R.string.reports_dsp_title
        is MticValues.Stem -> R.string.reports_stem_title
        is MticValues.Swipe -> R.string.reports_swipe_title
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.reports_received, DateFormat.format("MMM d · HH:mm:ss", entry.offeredAtMillis),
                entry.connectionGeneration), style = MaterialTheme.typography.labelMedium)
            val side = r.side
            val role = r.role
            if (side != null && role != null) Text(stringResource(R.string.reports_role, side, role),
                style = MaterialTheme.typography.bodySmall)
            if (entry.retired || entry.previousRoute) {
                val status = if (entry.retired) R.string.audio_diagnostics_previous_session else R.string.watch_previous_route
                Text(stringResource(status), style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider()
            when (value) {
                is MticValues.Audio -> AudioReport(value, entry)
                is MticValues.Charge -> {
                    Text(stringResource(R.string.reports_charge_time, value.minutes, value.source))
                    listOf(R.string.reports_case to value.case, R.string.reports_left to value.left,
                        R.string.reports_right to value.right).forEach { (label, levels) ->
                        if (levels != null) Text(stringResource(R.string.reports_charge_pair,
                            stringResource(label), levels.start, levels.end))
                    }
                }
                is MticValues.DynamicCharge -> Text(stringResource(R.string.reports_dynamic,
                    value.requests, value.sessions, value.sessionsWithoutUtc))
                is MticValues.Connection -> Text(stringResource(R.string.reports_connection_details, value.devices,
                    value.connectionsSinceBoot, value.timeouts, value.event, value.status, value.trigger,
                    value.state, value.audioState, value.sinceSwapRaw))
                is MticValues.Conversation -> Text(stringResource(R.string.reports_conversation_details, value.seconds,
                    value.falseTransitions, value.modeChangeMs, value.quiesceMs, value.endReason))
                is MticValues.ConversationDaily -> Text(stringResource(R.string.reports_daily, value.triggers,
                    value.sessionSeconds, value.pauses, value.pauseSeconds, value.callPauses, value.sourcePauses,
                    value.falseStarts, value.falseTransitions))
                is MticValues.Volume -> Text(stringResource(R.string.reports_volume, value.manual, value.automatic,
                    value.more, value.less, value.undo))
                is MticValues.Dsp -> Text(stringResource(R.string.reports_dsp, value.worn, value.adaptations,
                    value.freezes, value.hostCode, value.ancCode, value.noiseRaw, value.attenuationRaw, value.windRaw))
                is MticValues.Stem -> Text(stringResource(R.string.reports_stem,
                    value.event, value.action, value.error, value.durationRaw, value.peakRaw))
                is MticValues.Swipe -> Text(stringResource(R.string.reports_swipe,
                    value.event, value.action, value.error, value.consecutive, value.predictionRaw,
                    value.startRaw, value.endRaw, value.peakRaw))
            }
        }
    }
}

@Composable
private fun AudioReport(audio: MticValues.Audio, entry: MticHistoryEntry) {
    val nearby = entry.nearbyPlayback
    nearby?.listeningId?.let { Text(stringResource(R.string.watch_nearby, it), style = MaterialTheme.typography.labelLarge) }
    Text(if (nearby == null) stringResource(R.string.reports_unassigned)
        else stringResource(R.string.reports_nearby, entry.offeredAtMillis - nearby.stoppedAtMillis,
            nearby.stoppedAtMillis - nearby.startedAtMillis, nearby.primary),
        style = MaterialTheme.typography.bodyMedium)
    if (audio.timingLayout) {
        Text(stringResource(R.string.reports_timing), style = MaterialTheme.typography.titleSmall)
        val ranges = listOf("10–100", "110–200", "210–400", "410–800", "810+")
        audio.raw73.forEachIndexed { index, count ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.reports_ms, ranges[index]), style = MaterialTheme.typography.bodyMedium)
                Text(count.toString(), style = MaterialTheme.typography.labelLarge)
            }
        }
        Text(stringResource(R.string.reports_caution), style = MaterialTheme.typography.bodySmall)
    } else Text(stringResource(R.string.reports_raw_timing), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.reports_audio_details, audio.stream, audio.codec, audio.durationRaw,
        audio.silentPackets, audio.loudPackets, audio.swapRequests, audio.swapsCompleted),
        style = MaterialTheme.typography.bodySmall)
}
