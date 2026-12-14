/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscovery
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscoveryMode
import me.kavishdevar.librepods.core.bluetooth.aacp.StemService
import me.kavishdevar.librepods.core.bluetooth.aacp.StemTelemetry
import me.kavishdevar.librepods.core.bluetooth.aacp.StemTestState
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleDevice
import kotlin.math.abs

@Composable
internal fun StemSensorPanel(device: AppleDevice, session: Long, refresh: RefreshStemDiscovery?) {
    val eligible by remember(device) {
        device.state.map { state ->
            val info = state.liveFirmwareMetadata
            if (info?.model == AirPodsModel.AIRPODS_PRO_3 && info.publicFirmware == "9B47")
                state.controlSession to state.budRoleRaw.firstOrNull()
            else null
        }.distinctUntilChanged()
    }.collectAsState(null)
    val probe = if (session > 0 && eligible?.first == session) device.aacp.stemProbe else null
    val state = probe?.state?.collectAsState()?.value
    var samples by remember(probe) { mutableStateOf<StemTelemetry?>(null) }
    if (probe != null) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle, probe) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    device.aacp.observeStemTelemetry().collect { samples = it }
                } finally {
                    probe.stop()
                    samples = null
                }
            }
        }
    }
    val snapshot = samples
    val idle = state == StemTestState.READY || state == StemTestState.BUSY
    val settings by device.settings.collectAsState()
    val automatic = settings.automaticStemDiscovery
    val canArm = refresh != null && idle && snapshot?.catalogType != null
    val generation = snapshot?.primaryGeneration ?: 0L
    key(device, session, snapshot?.primaryGeneration, eligible?.second) {
        AutomaticStemDiscoverySetting(automatic, canArm) { enabled ->
            device.aacp.setAutomaticStemDiscovery(session, generation, enabled)
        }
    }
    if (!automatic && canArm) NextLinkCheck(device, session, generation)
    StemPanelContent(session, snapshot, state, {
        snapshot?.providerGeneration?.let { probe?.start(generation, it) }
    }, { probe?.stop() }, eligible?.second, device.aacp::readWearState,
        refresh?.let { request -> { expected, mode -> request(device, expected, mode) } })
}

@Composable
internal fun AutomaticStemDiscoverySetting(enabled: Boolean, canArm: Boolean, change: (Boolean) -> Boolean) {
    if (!enabled && !canArm) return
    var ask by remember(enabled) { mutableStateOf(false) }
    var unavailable by remember(enabled) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { ask = false }
    SoundEffectOnInteraction(enabled = false) {
        Row(
            Modifier.fillMaxWidth().toggleable(value = enabled, role = Role.Switch) { requested ->
                if (requested) ask = true else unavailable = !change(false)
            },
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.stem_auto_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.stem_auto_summary), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = enabled, onCheckedChange = null)
        }
        if (unavailable) Text(stringResource(R.string.stem_discovery_not_ready))
        if (ask) AlertDialog(
            onDismissRequest = { ask = false },
            title = { Text(stringResource(R.string.stem_auto_question)) },
            text = { Text(stringResource(R.string.stem_auto_warning)) },
            confirmButton = {
                SoundEffectOnInteraction(enabled = false) {
                    TextButton(onClick = {
                        if (ask) {
                            ask = false
                            unavailable = !change(true)
                        }
                    }) { Text(stringResource(R.string.stem_auto_enable)) }
                }
            },
            dismissButton = {
                SoundEffectOnInteraction(enabled = false) {
                    TextButton(onClick = { ask = false }) { Text(stringResource(R.string.cancel)) }
                }
            },
        )
    }
}

// Consent is per paired device, expires with elapsed time and is consumed even on a failed check.
@Composable
private fun NextLinkCheck(device: AppleDevice, session: Long, generation: Long) {
    val manager = device.aacp
    val deadline by manager.stemLinkDeadline.collectAsState()
    var ask by remember(device, session, generation) { mutableStateOf(false) }
    var unavailable by remember(device, session, generation) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { ask = false }
    LaunchedEffect(deadline) {
        if (deadline > 0) {
            delay((deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
            if (manager.stemLinkDeadline.value == deadline) manager.cancelStemLinkCheck()
        }
    }
    SoundEffectOnInteraction(enabled = false) {
        if (deadline > 0) {
            Text(stringResource(R.string.stem_next_waiting), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = manager::cancelStemLinkCheck) { Text(stringResource(R.string.cancel)) }
        } else {
            TextButton(onClick = { ask = true }) { Text(stringResource(R.string.stem_next_action)) }
            if (unavailable) Text(stringResource(R.string.stem_discovery_not_ready))
        }
        if (ask) AlertDialog(
            onDismissRequest = { ask = false },
            title = { Text(stringResource(R.string.stem_next_title)) },
            text = { Text(stringResource(R.string.stem_next_description)) },
            confirmButton = {
                SoundEffectOnInteraction(enabled = false) {
                    TextButton(onClick = {
                        if (ask) {
                            ask = false
                            unavailable = !manager.armStemLinkCheck(session, generation)
                        }
                    }) { Text(stringResource(R.string.stem_next_confirm)) }
                }
            },
            dismissButton = {
                TextButton(onClick = { ask = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private fun discoveryAction(state: StemTestState?, sample: StemTelemetry?): StemDiscoveryMode? {
    if (sample == null || sample.discovery == StemDiscovery.SUSPENDED) return null
    return when (state) {
        StemTestState.COMPLETE, StemTestState.FAILED, StemTestState.STOPPED -> StemDiscoveryMode.REOPEN
        StemTestState.READY, StemTestState.BUSY -> when (sample.discovery) {
            StemDiscovery.RETIRED -> StemDiscoveryMode.REOPEN
            StemDiscovery.READY -> null
            else -> StemDiscoveryMode.CONTROL
        }
        else -> null
    }
}

private data class StemOrigin(val session: Long, val generation: Long?, val role: Int?) {
    // The new session, sensor snapshot and role can arrive separately.
    fun changed(current: StemOrigin): Boolean {
        if (session != current.session) return true
        if (current.generation == null) return false
        return generation != null && generation != current.generation || role != null && role != current.role
    }
}

@Composable
internal fun StemPanelContent(
    session: Long,
    sample: StemTelemetry?,
    state: StemTestState?,
    start: () -> Unit,
    stop: () -> Unit,
    primaryRole: Int? = null,
    readWear: ((Long, Long, Long) -> Unit)? = null,
    refresh: (suspend (Long, StemDiscoveryMode) -> DeviceSettingsRefreshResult)?,
) = SoundEffectOnInteraction(enabled = false) {
    // A touch sound can start A2DP just as the check reopens the controls.
    val verified = sample?.discovery == StemDiscovery.READY && sample.location != null
    val action = discoveryAction(state, sample)
    val canQuery = refresh != null && session > 0 && action != null
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val origin = StemOrigin(session, sample?.primaryGeneration, primaryRole.takeIf { sample != null })
    var confirm by remember(origin, canQuery, action) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { confirm = false }

    // Keep the operation across session zero. Only the replacement probe can satisfy the check.
    var reopening by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<DeviceSettingsRefreshResult?>(null) }
    var priorSession by remember { mutableLongStateOf(0L) }
    var observed by remember { mutableStateOf<StemOrigin?>(null) }
    var fastConnect by remember { mutableStateOf(false) }
    var expired by remember { mutableStateOf(false) }
    val waiting = result == DeviceSettingsRefreshResult.RECONNECTED
    val replacing = session <= 0 || session == priorSession
    LaunchedEffect(result, origin, verified) {
        if (result == null && !expired) return@LaunchedEffect
        if (observed?.changed(origin) == true || verified && !replacing) {
            result = null
            expired = false
        } else if (!replacing && (observed == null || sample != null)) {
            observed = origin
        }
    }
    LaunchedEffect(waiting) {
        if (waiting) {
            delay(45_000)
            expired = observed?.generation != null
            if (observed == null) observed = origin
            result = if (expired) null else DeviceSettingsRefreshResult.FAILED
        }
    }

    fun request(mode: StemDiscoveryMode) {
        if (!canQuery || reopening || waiting) return
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        reopening = true
        priorSession = session
        observed = origin
        fastConnect = false
        expired = false
        result = null
        scope.launch {
            try {
                result = refresh(session, mode)
                // Refusals belong to the caller. Only an accepted reconnect can claim a new origin.
                if (result == DeviceSettingsRefreshResult.RECONNECTED) {
                    observed = null
                    fastConnect = mode == StemDiscoveryMode.FAST_CONNECT
                }
            } finally {
                reopening = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when {
            sample != null && state != null -> key(session, sample.primaryGeneration) {
                sample.wear?.let { wear ->
                    val available = session > 0 && readWear != null && !reopening && !waiting
                    WearPanel(wear, sample.primaryRole ?: primaryRole, state, available) {
                        readWear?.invoke(session, sample.primaryGeneration, wear.generation)
                    }
                }
                StemReadings(sample, state, start, stop)
            }
            state == StemTestState.UNCONFIRMED -> Text(stringResource(R.string.stem_test_unconfirmed))
            reopening || waiting -> Unit
            session <= 0 -> Text(stringResource(R.string.signals_connect))
            state == null -> Text(stringResource(R.string.stem_test_scope))
            else -> Text(stringResource(R.string.stem_test_missing))
        }
        if (state == StemTestState.UNCONFIRMED || verified && action == null) return@Column
        val message = when {
            reopening || waiting && replacing -> R.string.stem_discovery_reopening
            expired -> R.string.stem_discovery_timeout
            else -> when (result) {
                DeviceSettingsRefreshResult.RECONNECTED -> R.string.stem_discovery_waiting
                DeviceSettingsRefreshResult.ALREADY_RUNNING -> R.string.refresh_device_settings_running
                DeviceSettingsRefreshResult.NOT_CONNECTED -> if (session > 0) R.string.stem_discovery_not_ready else null
                DeviceSettingsRefreshResult.AUDIO_BUSY -> R.string.stem_discovery_busy
                DeviceSettingsRefreshResult.CALL_ACTIVE -> R.string.refresh_device_settings_call_active
                DeviceSettingsRefreshResult.UNAVAILABLE -> R.string.refresh_device_settings_unavailable
                DeviceSettingsRefreshResult.FAILED -> R.string.stem_discovery_failed
                null -> null
            }
        }
        if (message != null) Text(stringResource(message), style = MaterialTheme.typography.bodyMedium)
        if (canQuery && !reopening && !waiting) {
            if (action == StemDiscoveryMode.REOPEN) {
                Text(stringResource(R.string.stem_discovery_idle), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { request(StemDiscoveryMode.REOPEN) }) {
                    Text(stringResource(R.string.stem_discovery_reopen))
                }
                return@Column
            }
            // A new control session starts at generation zero. Never suggest switching back.
            val originalPrimary = origin == observed && origin.generation == 0L
            if (fastConnect && expired && originalPrimary) {
                PrimarySwitchHint(sample, primaryRole)
            }
            Text(stringResource(R.string.stem_discovery_conditions), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { request(StemDiscoveryMode.CONTROL) }) {
                Text(stringResource(R.string.stem_discovery_control))
            }
            TextButton(onClick = { confirm = true }) { Text(stringResource(R.string.stem_discovery_fast)) }
            if (confirm) AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text(stringResource(R.string.stem_discovery_confirm)) },
                text = { Text(stringResource(R.string.stem_discovery_warning)) },
                confirmButton = {
                    // The dialog has its own Compose view and sound provider.
                    SoundEffectOnInteraction(enabled = false) {
                        TextButton(onClick = {
                            if (confirm) {
                                confirm = false
                                request(StemDiscoveryMode.FAST_CONNECT)
                            }
                        }) { Text(stringResource(R.string.stem_discovery_once)) }
                    }
                },
                dismissButton = {
                    SoundEffectOnInteraction(enabled = false) {
                        TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) }
                    }
                },
            )
        }
    }
}

// Use the current role report, never the sensor location or a cached side from an earlier connection.
@Composable
private fun PrimarySwitchHint(sample: StemTelemetry?, primaryRole: Int?) {
    if (sample?.discovery != StemDiscovery.UNAVAILABLE || sample.serviceCount != 5) return
    val instructions = when (primaryRole) {
        1 -> R.string.stem_switch_left
        2 -> R.string.stem_switch_right
        else -> return
    }
    Text(stringResource(instructions), style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun StemReadings(sample: StemTelemetry, state: StemTestState, start: () -> Unit, stop: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val available = state == StemTestState.READY || state == StemTestState.BUSY
    val canStart = sample.discovery == StemDiscovery.READY && sample.location != null
    val active = state == StemTestState.CHECKING || state == StemTestState.ENABLED
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (sample.location != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(stringResource(R.string.stem_test_location, requireNotNull(sample.location)),
                            style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.stem_test_reports, sample.count), style = MaterialTheme.typography.labelLarge)
                    }
                }
                val message = if (available && !canStart) discoveryMessage(sample.discovery) else testMessage(state)
                Text(stringResource(message), style = MaterialTheme.typography.bodyMedium)
                when {
                    active -> Button(onClick = stop) { Text(stringResource(R.string.signals_stop)) }
                    available && canStart -> Button(onClick = start) { Text(stringResource(R.string.stem_test_start)) }
                    !available && state != StemTestState.RESTORING && state != StemTestState.UNCONFIRMED ->
                        Text(stringResource(R.string.stem_test_again), style = MaterialTheme.typography.bodySmall)
                }
                sample.catalogType?.let { ServiceCatalog(it, sample.serviceCount, sample.services) }
            }
        }
        if (sample.location != null) {
            val label = when {
                sample.live -> R.string.stem_test_live
                sample.count == 0L -> R.string.stem_test_empty
                else -> R.string.stem_test_last
            }
            Text(stringResource(label), style = MaterialTheme.typography.titleMedium)
            if (state == StemTestState.ENABLED || sample.gestures.recent.isNotEmpty()) {
                StemGestureInspector(sample.gestures)
            }
            SignalPlot(R.string.stem_test_force, sample.force, colors.primary)
            SignalPlot(R.string.stem_test_trace, sample.trajectory, colors.tertiary)
            SignalPlot(R.string.stem_test_touch, sample.touch, colors.secondary)
            Text(stringResource(R.string.stem_test_scale), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun ServiceCatalog(type: Int, count: Int, services: List<StemService>) {
    val title = stringResource(R.string.stem_catalog, type, count)
    if (services.isEmpty()) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        return
    }
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
        Text(title, modifier = Modifier.weight(1f))
        Icon(
            if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
            contentDescription = stringResource(if (expanded) R.string.stem_services_hide else R.string.stem_services_show),
        )
    }
    if (expanded) {
        Text(stringResource(R.string.stem_services_about), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        services.forEach { ServiceRow(it) }
    }
}

@Composable
private fun ServiceRow(service: StemService) {
    val label = when (service.name) {
        "devmotion6" -> R.string.stem_service_motion
        "HeartRate" -> R.string.heart_rate
        "drvcomm" -> R.string.stem_service_driver
        "neorelay" -> R.string.stem_service_relay
        "neo" -> R.string.stem_service_input
        "ied" -> R.string.stem_service_wear
        "analytics" -> R.string.stem_service_analytics
        else -> null
    }
    val name = service.name ?: stringResource(R.string.stem_service_unknown)
    val details = listOfNotNull(
        service.name.takeIf { label != null },
        stringResource(R.string.stem_service_id, service.id),
        service.location?.let { stringResource(R.string.stem_service_location, it) },
    )
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label?.let { stringResource(it) } ?: name, style = MaterialTheme.typography.bodyMedium)
            Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (service.bound) Text(stringResource(R.string.stem_service_bound),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
    }
}

private fun discoveryMessage(state: StemDiscovery): Int = when (state) {
    StemDiscovery.WAITING -> R.string.stem_test_missing
    StemDiscovery.UNAVAILABLE -> R.string.stem_test_unavailable
    StemDiscovery.PARTIAL -> R.string.stem_test_partial
    StemDiscovery.MISMATCH -> R.string.stem_test_mismatch
    StemDiscovery.INVALID -> R.string.stem_test_invalid
    StemDiscovery.REMOVED -> R.string.stem_test_removed
    StemDiscovery.UNSUPPORTED -> R.string.stem_test_unsupported
    StemDiscovery.RETIRED -> R.string.stem_test_retired
    StemDiscovery.SUSPENDED -> R.string.stem_test_suspended
    StemDiscovery.READY -> R.string.stem_test_ready
}

private fun testMessage(state: StemTestState): Int = when (state) {
    StemTestState.READY -> R.string.stem_test_ready
    StemTestState.BUSY -> R.string.stem_test_busy
    StemTestState.CHECKING -> R.string.stem_test_checking
    StemTestState.ENABLED -> R.string.stem_test_enabled
    StemTestState.RESTORING -> R.string.stem_test_restoring
    StemTestState.COMPLETE -> R.string.stem_test_complete
    StemTestState.STOPPED -> R.string.stem_test_stopped
    StemTestState.FAILED -> R.string.stem_test_failed
    StemTestState.UNCONFIRMED -> R.string.stem_test_unconfirmed
    StemTestState.CLOSED -> R.string.stem_test_closed
}

@Composable
private fun SignalPlot(title: Int, values: List<Int>, ink: Color) {
    val scale = values.maxOfOrNull { if (it == Int.MIN_VALUE) 0 else abs(it) }?.coerceAtLeast(1) ?: 1
    val axis = MaterialTheme.colorScheme.outlineVariant
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(title), style = MaterialTheme.typography.labelLarge)
                Text(values.lastOrNull()?.takeUnless { it == Int.MIN_VALUE }?.toString() ?: "—", color = ink)
            }
            Canvas(Modifier.fillMaxWidth().height(80.dp)) {
                drawLine(axis, Offset(0f, center.y), Offset(size.width, center.y), 1.dp.toPx())
                var previous: Offset? = null
                for ((i, v) in values.withIndex()) {
                    if (v == Int.MIN_VALUE) {
                        previous = null
                        continue
                    }
                    val x = size.width * (120 - values.size + i) / 119f
                    val point = Offset(x, center.y - center.y * 0.9f * v / scale)
                    previous?.let { drawLine(ink, it, point, 1.8.dp.toPx()) } ?: drawCircle(ink, 1.5.dp.toPx(), point)
                    previous = point
                }
            }
        }
    }
}
