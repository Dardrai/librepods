/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import me.kavishdevar.librepods.core.devices.withHearingBench
import me.kavishdevar.librepods.utils.HearingBench
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.utils.ExactVolumeCheck

@Composable
internal fun TableBenchPanel(
    viewModel: AppleViewModel, session: Long, pair: String, ready: Boolean,
    checks: SealChecks, modifier: Modifier,
) {
    if (android.os.Build.VERSION.SDK_INT < 36) return
    val device = viewModel.hearingBackupDevice
    val address = device.macAddress.value
    val blind = blindComparisons.forPair(pair)
    val volumeRunning = checks.running == SealCheck.VOLUME
    val encoderRunning = checks.running == SealCheck.ENCODER
    var message by remember { mutableStateOf("Place both AirPods on the table and pause other audio.") }
    var volumeResult by remember { mutableStateOf<ExactVolumeCheck.Result?>(null) }
    var targetText by remember { mutableStateOf("") }
    val target = targetText.toIntOrNull()
    val valid = targetText.isEmpty() || (target != null && target in 1..126)
    Column(modifier.verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (blind?.failedSession != null) {
            Text(blind.note, style = MaterialTheme.typography.bodyMedium)
        }
        Text("Encoder comparison", style = MaterialTheme.typography.titleLarge)
        Text("This private check plays six quiet signals. Keep both AirPods out of your ears.")
        Text(message)
        StyledButton(enabled = encoderRunning || (!checks.busy && ready),
            materialButtonStyle = MaterialButtonStyle.Filled,
            modifier = Modifier.fillMaxWidth(), onClick = {
                if (encoderRunning) checks.stop()
                else if (viewModel.hearingEditorsIdle()) checks.start(SealCheck.ENCODER) {
                    message = "Checking the Bluetooth audio path…"
                    var done = false
                    try {
                        done = device.withHearingBench(session, pair) { owns ->
                            HearingBench.run(device.context, address, owns)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        android.util.Log.i("LibrePodsMeter", "Stopped " + e.javaClass.simpleName)
                    } finally {
                        message = if (done) "Signals sent. Check the measurement report."
                            else "Stopped. Check the connection and keep both AirPods on the table."
                    }
                }
            }) { Text(if (encoderRunning) "Stop comparison" else "Run encoder comparison") }
        Text("Bluetooth volume", style = MaterialTheme.typography.titleLarge)
        Text("Choose a level below the current volume, or leave it blank for one step down. The check is silent and restores the original level automatically.")
        OutlinedTextField(
            value = targetText, onValueChange = { input ->
                if (input.length <= 3 && input.all { it in '0'..'9' }) {
                    targetText = input
                    volumeResult = null
                }
            },
            modifier = Modifier.fillMaxWidth(), enabled = !checks.busy,
            label = { Text("Target volume") }, suffix = { Text("/ 127") },
            isError = !valid, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        if (!valid) Text("Enter a value between 1 and 126.", color = MaterialTheme.colorScheme.error)
        val detail = if (volumeRunning) "Waiting for both volume confirmations…"
            else volumeResult?.let(::volumeCheckMessage)
        if (detail != null) Text(detail, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        StyledButton(enabled = volumeRunning || (valid && !checks.busy && ready),
            materialButtonStyle = MaterialButtonStyle.Tonal,
            modifier = Modifier.fillMaxWidth(), onClick = {
                if (volumeRunning) checks.stop()
                else if (viewModel.hearingEditorsIdle()) checks.start(SealCheck.VOLUME) {
                    volumeResult = null
                    var result: ExactVolumeCheck.Result = ExactVolumeCheck.Result.Blocked
                    try {
                        device.withHearingBench(session, pair) { owns ->
                            result = ExactVolumeCheck.run(device.context, address, owns, target)
                            true
                        }
                        ensureActive()
                    } catch (cancelled: CancellationException) {
                        result = ExactVolumeCheck.Result.Unconfirmed
                        throw cancelled
                    } catch (_: Exception) {
                        result = ExactVolumeCheck.Result.Unconfirmed
                    } finally {
                        volumeResult = result
                    }
                }
            }) { Text(if (volumeRunning) "Stop volume check" else "Check Bluetooth volume") }
    }
}

private fun volumeCheckMessage(result: ExactVolumeCheck.Result): String = when (result) {
    ExactVolumeCheck.Result.Blocked ->
        "Check unavailable. Choose a lower level, pause audio and check the AirPods connection."
    ExactVolumeCheck.Result.Changed ->
        "Check stopped because the connection or volume changed. Check the level before listening."
    ExactVolumeCheck.Result.Unconfirmed ->
        "Couldn’t confirm the original volume. Check the level before listening."
    is ExactVolumeCheck.Result.Restored -> if (result.exact)
        "AirPods confirmed ${result.lower}/127 and restored ${result.original}/127."
    else "AirPods confirmed the original ${result.original}/127. The lower level wasn’t verified."
}
