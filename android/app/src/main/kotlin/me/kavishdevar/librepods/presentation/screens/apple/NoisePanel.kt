/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.NoiseCheck
import me.kavishdevar.librepods.core.bluetooth.aacp.NoisePhase
import me.kavishdevar.librepods.core.bluetooth.aacp.RoomLevel
import me.kavishdevar.librepods.core.bluetooth.aacp.SplNoise
import me.kavishdevar.librepods.core.bluetooth.att.SilentModeResult
import me.kavishdevar.librepods.core.devices.AppleDevice
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

@Composable
internal fun NoisePanel(device: AppleDevice, session: Long) {
    var live by remember { mutableStateOf(SplNoise()) }
    var check by remember { mutableStateOf(NoiseCheck()) }
    var running by remember { mutableStateOf(false) }
    val stop = remember { AtomicBoolean(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    LaunchedEffect(lifecycle, device, session) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                device.aacp.observeSplNoise(session).collect { live = it }
            } finally {
                stop.set(true)
                live = SplNoise()
            }
        }
    }
    NoiseCard(live, check, running) {
        if (running) {
            stop.set(true)
            check = check.copy(phase = NoisePhase.STOPPING)
        } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            val expected = live
            stop.set(false)
            running = true
            check = NoiseCheck(NoisePhase.CHECKING)
            scope.launch {
                try {
                    check = device.checkNoise(session, expected, stop::get) { check = it }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    check = NoiseCheck(NoisePhase.UNCONFIRMED, mode = SilentModeResult.UNCONFIRMED)
                } finally {
                    running = false
                }
            }
        }
    }
}

@Composable
internal fun NoiseCard(live: SplNoise, check: NoiseCheck, running: Boolean, click: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.noise_title), style = MaterialTheme.typography.titleLarge)
            val service = live.service
            if (service == null) {
                Text(stringResource(R.string.noise_missing))
            } else {
                Text(stringResource(R.string.noise_route, primaryLabel(live.primaryRole), service),
                    style = MaterialTheme.typography.bodySmall)
            }
            val message = when (check.phase) {
                NoisePhase.IDLE -> null
                NoisePhase.CHECKING -> R.string.noise_checking
                NoisePhase.STARTING -> R.string.noise_starting
                NoisePhase.MEASURING -> R.string.noise_active
                NoisePhase.STOPPING -> R.string.noise_stopping
                NoisePhase.DONE -> if (check.varied) R.string.noise_done else R.string.noise_fixed
                NoisePhase.NO_DATA -> R.string.noise_no_data
                NoisePhase.BUSY -> if (check.mode == null || check.mode == SilentModeResult.BUSY) R.string.noise_busy else null
                NoisePhase.UNCONFIRMED -> null
            }
            message?.let { Text(stringResource(it, 20 - check.seconds), color = MaterialTheme.colorScheme.primary) }
            val mode = when (check.mode) {
                SilentModeResult.RESTORED -> R.string.noise_mode_off
                SilentModeResult.ENABLE_FAILED -> R.string.noise_mode_failed
                SilentModeResult.UNCONFIRMED -> R.string.noise_mode_unknown
                SilentModeResult.UNAVAILABLE -> R.string.noise_mode_unavailable
                else -> null
            }
            mode?.let { Text(stringResource(it)) }
            check.profileMatches?.let { Text(stringResource(if (it) R.string.noise_profile_ok else R.string.noise_profile_diff)) }
            if (!running && check.mode == SilentModeResult.RESTORED && check.profileMatches == true) {
                check.finalRoom?.let {
                    Text(stringResource(R.string.noise_final, stringResource(roomLabel(it))),
                        style = MaterialTheme.typography.titleMedium)
                }
            }
            if (!running) Text(stringResource(R.string.noise_silent_info))
            SoundEffectOnInteraction(enabled = false) {
                Button(
                    onClick = click,
                    enabled = if (running) check.phase != NoisePhase.STOPPING else (live.service != null && live.primaryRole != null &&
                        check.mode != SilentModeResult.UNCONFIRMED && check.profileMatches != false),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(if (running) R.string.noise_stop else R.string.noise_start)) }
            }
            if (live.service != null) {
                val instant = live.instantaneousDbA
                val steady = live.stationaryDbA
                if (instant != null && steady != null && live.spectrumDb.size == 16 &&
                    live.primaryRole != null && (!running || check.phase == NoisePhase.MEASURING)) {
                    NoiseLevels(instant, steady, live)
                } else if (check.phase == NoisePhase.IDLE || check.phase == NoisePhase.MEASURING ||
                    check.phase == NoisePhase.NO_DATA) {
                    Text(stringResource(if (live.received == 0L && live.rejected == 0L)
                        R.string.noise_waiting else R.string.noise_stale))
                }
                Text(stringResource(R.string.noise_reports, live.received, live.rejected),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (!running) Text(stringResource(R.string.noise_info), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.noise_units), style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun roomLabel(room: RoomLevel?) = when (room) {
    RoomLevel.LOW -> R.string.noise_low
    RoomLevel.MODERATE -> R.string.noise_moderate
    RoomLevel.HIGH -> R.string.noise_high
    null -> R.string.noise_warming
}

@Composable
private fun NoiseLevels(instant: Double, steady: Double, live: SplNoise) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Text(stringResource(roomLabel(live.room)), style = typography.titleMedium,
        color = if (live.room == RoomLevel.HIGH) colors.error else colors.primary)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.noise_instant), style = typography.labelMedium)
            Text(stringResource(R.string.noise_dba, instant), style = typography.titleLarge)
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.noise_steady), style = typography.labelMedium)
            Text(stringResource(R.string.noise_dba, steady), style = typography.titleLarge)
        }
    }
    NoiseSpectrum(live.spectrumDb)
    if (live.room != null) {
        Text(stringResource(R.string.noise_masking), style = typography.titleSmall)
        if (live.elevatedHz.isNotEmpty())
            Text(stringResource(R.string.noise_elevated, live.elevatedHz.joinToString()), style = typography.bodyMedium)
        if (live.possibleHz.isNotEmpty())
            Text(stringResource(R.string.noise_possible, live.possibleHz.joinToString()), style = typography.bodyMedium)
        if (live.elevatedHz.isEmpty() && live.possibleHz.isEmpty())
            Text(stringResource(R.string.noise_no_flags), style = typography.bodyMedium)
        Text(stringResource(R.string.noise_reference), style = typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun NoiseSpectrum(values: List<Double>) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(R.string.noise_graph, values.joinToString { it.roundToInt().toString() })
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Canvas(Modifier.fillMaxWidth().height(92.dp).semantics { contentDescription = description }) {
            val step = size.width / values.size
            val width = step * 0.72f
            val radius = CornerRadius(width / 3)
            values.forEachIndexed { index, db ->
                // Fixed scale so a changing peak never moves all the other bars.
                val height = size.height * ((db + 20) / 80).toFloat().coerceIn(0f, 1f)
                val left = (index + 0.14f) * step
                drawRoundRect(colors.onSurface.copy(alpha = 0.08f), Offset(left, 0f), Size(width, size.height), radius)
                drawRoundRect(colors.primary, Offset(left, size.height - height), Size(width, height), radius)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(R.string.noise_bass), style = MaterialTheme.typography.labelSmall)
            Text(stringResource(R.string.noise_scale), style = MaterialTheme.typography.labelSmall)
            Text(stringResource(R.string.noise_treble), style = MaterialTheme.typography.labelSmall)
        }
    }
}
