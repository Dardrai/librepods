/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.WearLive
import me.kavishdevar.librepods.core.bluetooth.aacp.WearQuery

@Composable
internal fun LiveWearPanel(
    session: Long,
    observe: (Long, Boolean) -> Flow<WearLive>,
    checkGate: (Long, Long, Long) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var following by remember(session, lifecycle) { mutableStateOf(false) }
    var live by remember(session, lifecycle) { mutableStateOf(WearLive()) }
    LaunchedEffect(session, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                snapshotFlow { following }.collectLatest { enabled ->
                    observe(session, enabled).collect { live = it }
                }
            } finally {
                following = false
                live = WearLive()
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        WearReadings(live)
        SoundEffectOnInteraction(enabled = false) {
            WearControls(live, following, { following = it }) { primary, provider ->
                checkGate(session, primary, provider)
            }
        }
        WearCounters(live)
    }
}

@Composable
private fun WearReadings(live: WearLive) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(primaryLabel(live.role), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.signals_wear, wearText(live.primary), wearText(live.secondary)))
            val wear = live.wear
            Text(stringResource(R.string.wear_detail, live.serviceCount), style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(top = 6.dp))
            val last = wear?.state?.let { stringResource(R.string.stem_wear_last, wearLabel(it)) }
            Text(last ?: stringResource(if (wear == null) R.string.wear_no_sensor else R.string.stem_test_empty))
            if (wear != null) {
                WearDetails(wear, showCounts = false)
                WearFeedback(wear.query)
            }
        }
    }
}

@Composable
private fun WearControls(live: WearLive, following: Boolean, change: (Boolean) -> Unit, check: (Long, Long) -> Unit) {
    val wear = live.wear
    val available = wear != null && (live.role == 1 || live.role == 2)
    val ready = available && live.gateQuery != WearQuery.READING && wear.query != WearQuery.READING
    Row(Modifier.fillMaxWidth().toggleable(following, enabled = following || available,
        role = Role.Switch, onValueChange = change), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.wear_follow), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Switch(checked = following, enabled = following || available, onCheckedChange = null)
    }
    Text(stringResource(R.string.wear_follow_about), style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(enabled = ready, onClick = { wear?.let { check(live.primaryGeneration, it.generation) } }) {
            Text(stringResource(R.string.wear_check))
        }
        if (live.gateQuery != WearQuery.READY) {
            WearFeedback(live.gateQuery)
        } else {
            Text(stringResource(when (live.gate) {
                0 -> R.string.off
                1 -> R.string.on
                else -> R.string.wear_unchecked
            }), style = MaterialTheme.typography.bodySmall, modifier = Modifier.align(Alignment.CenterVertically))
        }
    }
}

@Composable
private fun WearCounters(live: WearLive) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.wear_notices, live.notices, live.repeats))
        Text(stringResource(R.string.wear_contexts, live.stages, live.contexts))
        live.flag?.let { Text(stringResource(R.string.signals_flag, it)) }
        Text(stringResource(R.string.wear_inputs, live.inputs, live.candidates, live.reports))
        Text(stringResource(R.string.wear_reads, live.reads, live.replies))
    }
}
