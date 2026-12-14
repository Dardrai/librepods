/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.core.bluetooth.aacp.ContextSnapshot
import me.kavishdevar.librepods.core.bluetooth.aacp.SignalEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.SignalKind
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscoveryMode
import me.kavishdevar.librepods.core.devices.AppleDevice

typealias RefreshStemDiscovery = suspend (AppleDevice, Long, StemDiscoveryMode) -> DeviceSettingsRefreshResult

private enum class SignalTab(val label: Int) {
    CONTEXT(R.string.signals_context), STEM(R.string.signals_stem), WEAR(R.string.signals_ear),
    NOISE(R.string.noise_tab), PLAYBACK(R.string.watch_tab)
}

@Composable
fun LiveSignalsScreen(
    device: AppleDevice,
    navigateBack: (() -> Unit)?,
    refreshStemDiscovery: RefreshStemDiscovery? = null,
    openReports: () -> Unit,
) {
    var tab by remember(device) { mutableStateOf(SignalTab.CONTEXT) }
    val session by remember(device) {
        device.state.map { it.controlSession }.distinctUntilChanged()
    }.collectAsState(0L)
    val journal = device.aacp.contextTimeline
    val snapshot by journal.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(journal) { onDispose { journal.clear() } }
    LaunchedEffect(lifecycle, journal, tab) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try { awaitCancellation() } finally { journal.stop() }
        }
    }
    StyledScaffold(title = stringResource(R.string.signals_title), navigateBack = navigateBack) { top, bottom ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                modifier = Modifier.widthIn(max = 544.dp).fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = top + 8.dp, bottom = bottom + 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SignalTab.entries.forEach { option ->
                            FilterChip(tab == option, { tab = option }, { Text(stringResource(option.label)) })
                        }
                    }
                }
                when {
                    // A control-only reconnect briefly publishes session zero. Keep the request alive.
                    tab == SignalTab.STEM -> item { key(device) { StemSensorPanel(device, session, refreshStemDiscovery) } }
                    tab == SignalTab.PLAYBACK -> item { PlaybackPanel(device.audioDiagnostics, openReports) }
                    session <= 0 -> item { Text(stringResource(R.string.signals_connect)) }
                    tab == SignalTab.NOISE -> item {
                        key(device, session) { NoisePanel(device, session) }
                    }
                    tab == SignalTab.WEAR -> item {
                        key(device) { LiveWearPanel(session, device.aacp::observeWear, device.aacp::checkWearGate) }
                    }
                    else -> {
                        item { ContextControls(device, snapshot) }
                        items(snapshot.events.asReversed()) { SignalRow(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextControls(device: AppleDevice, snapshot: ContextSnapshot) {
    val journal = device.aacp.contextTimeline
    val flag = snapshot.events.lastOrNull { it.kind == SignalKind.CONTEXT }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (flag == null) {
                    Text(stringResource(if (snapshot.running) R.string.signals_waiting else R.string.signals_about))
                } else {
                    Text(stringResource(R.string.signals_current), style = MaterialTheme.typography.labelLarge)
                    Text(flag.value.toString(), style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.primary)
                    if (flag.priorStage != null && flag.sinceStageMs != null) {
                        Text(stringResource(R.string.signals_delta, requireNotNull(flag.sinceStageMs) / 1000.0, requireNotNull(flag.priorStage)))
                    }
                }
                Text(stringResource(R.string.signals_guide), style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (snapshot.running) {
                        Button(onClick = device.aacp::markContextTimeline) { Text(stringResource(R.string.signals_mark)) }
                        OutlinedButton(onClick = journal::stop) { Text(stringResource(R.string.signals_stop)) }
                    } else if (snapshot.events.isEmpty()) {
                        Button(onClick = device.aacp::startContextTimeline) { Text(stringResource(R.string.signals_observe)) }
                    } else {
                        SaveTimeline(snapshot)
                        TextButton(onClick = journal::clear) { Text(stringResource(R.string.signals_clear)) }
                    }
                }
            }
        }
        Text(stringResource(R.string.signals_privacy), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SaveTimeline(snapshot: ContextSnapshot) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saved by remember(snapshot) { mutableStateOf<Boolean?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri: Uri? ->
        if (uri != null) scope.launch {
            saved = withContext(Dispatchers.IO) {
                runCatching {
                    requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                        it.write(snapshot.csv())
                    }
                }.isSuccess
            }
        }
    }
    Button(onClick = { export.launch("librepods-context.csv") }) { Text(stringResource(R.string.signals_save)) }
    saved?.let { Text(stringResource(if (it) R.string.signals_saved else R.string.signals_failed)) }
}

@Composable
private fun SignalRow(row: SignalEvent) {
    val description = when (row.kind) {
        SignalKind.CONTEXT -> stringResource(R.string.signals_flag, row.value)
        SignalKind.ACTIVITY -> stringResource(R.string.signals_activity, row.value)
        SignalKind.MARK -> stringResource(R.string.signals_marker, row.value)
        SignalKind.PRIMARY -> stringResource(R.string.signals_primary, stringResource(if (row.value == 1) R.string.left else R.string.right))
        SignalKind.WEAR -> stringResource(R.string.signals_wear, wearText(row.value), wearText(requireNotNull(row.secondary)))
        SignalKind.MODE -> stringResource(R.string.signals_mode, stringResource(when (row.value) {
            1 -> R.string.off
            2 -> R.string.noise_cancellation
            3 -> R.string.transparency
            else -> R.string.adaptive
        }))
        SignalKind.AWARENESS -> stringResource(if (row.value == 1) R.string.signals_enabled else R.string.signals_disabled)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.signals_time, row.offsetMs / 1000.0), style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(description, style = MaterialTheme.typography.bodyMedium,
            color = if (row.kind == SignalKind.CONTEXT) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
internal fun wearText(value: Int?): String = stringResource(when (value) {
    0 -> R.string.signals_in_ear
    1 -> R.string.signals_out
    2 -> R.string.signals_in_case
    3 -> R.string.signals_away
    else -> R.string.wear_waiting
})
