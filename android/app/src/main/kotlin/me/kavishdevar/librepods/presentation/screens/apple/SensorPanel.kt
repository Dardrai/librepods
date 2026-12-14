/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterSource
import me.kavishdevar.librepods.core.bluetooth.aacp.SplNoise
import me.kavishdevar.librepods.core.devices.checkHostMeter
import me.kavishdevar.librepods.core.devices.checkPlaybackMeter
import me.kavishdevar.librepods.core.devices.checkSilentMeter
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.utils.MeterPlayer
import me.kavishdevar.librepods.utils.MeterPlan

@Composable
internal fun SensorPanel(
    viewModel: AppleViewModel, session: Long, pair: String, checks: SealChecks, blind: BlindDisplay?,
) {
    if (android.os.Build.VERSION.SDK_INT < 36) return
    val device = viewModel.hearingBackupDevice
    val address = device.macAddress.value
    val comparing = checks.running == SealCheck.COMPARISON
    var source by remember { mutableStateOf(MeterSource.BANDS) }
    var room by remember { mutableStateOf(false) }
    var comparison by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val host = LocalView.current
    if (comparing) DisposableEffect(host) {
        val before = host.keepScreenOn
        host.keepScreenOn = true
        onDispose { host.keepScreenOn = before }
    }
    var meter by remember { mutableStateOf("Wear both buds and pause all audio. Requests five updates a second for four seconds, then sends Stop. The previous interval cannot be read.") }

    if (checks.running != SealCheck.TIMER) {
        val spl by remember(device, session) { device.aacp.observeSplNoise(session) }
            .collectAsState(SplNoise())
        Spacer(Modifier.height(20.dp))
        Text("Compare sensor response", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(12.dp))
        if (!comparing && blind == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in MeterSource.entries) {
                    StyledButton(enabled = !checks.busy, onClick = {
                        source = option
                        expanded = false
                    }, materialButtonStyle = if (option == source) MaterialButtonStyle.Filled
                        else MaterialButtonStyle.Tonal) {
                        Text(if (option == MeterSource.BANDS) "Bands · 5 Hz" else "Fast · 20 Hz")
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Each check starts and stops one timer. Its previous interval is unknown. These codes don’t measure hearing.",
                style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }
        if (comparison.isNotEmpty() && (comparing || blind == null)) Text(comparison, textAlign = TextAlign.Center,
            style = if (comparing) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.bodyMedium)

        fun startComparison(quiet: Boolean, pattern: MeterPlan.Pattern = MeterPlan.Pattern.STANDARD,
                            trials: MeterPlan.BlindTrials? = null) {
            if (!viewModel.hearingEditorsIdle()) return
            if (trials != null && (trials.pair != pair || !trials.ready(session) ||
                    source != MeterSource.BANDS || quiet || pattern != MeterPlan.Pattern.MODE)) return
            if (pattern == MeterPlan.Pattern.MODE && spl.playbackCheckSpent) return
            val expected = spl
            checks.start(SealCheck.COMPARISON) {
                val owner = trials?.let { blindComparisons.begin(blind, it) ?: return@start }
                room = quiet
                expanded = false
                rows = null
                comparison = "Waiting for a live sensor reading…"
                val label = if (source == MeterSource.BANDS) "Bands" else "Fast"
                var result = if (quiet) "No room readings." else "No tones played."
                var summary = if (trials == null) "Timer stop unverified."
                    else "Mode and timer shutdown unverified. Keep playback paused."
                var completed: MeterPlan.BlindTrials? = null
                val initial = device.state.value
                val eqBefore = trials?.let { MeterPlan.reportedEq(initial, session) }
                val speechMarker = trials?.let { MeterPlan.quietMarker(initial, session) }
                var started = false
                var verified = false
                try {
                    if (quiet) {
                        val values = MeterPlan.Readings(source)
                        summary = device.checkHostMeter(session, pair, source = source, room = true, compare = { feed ->
                            val done = MeterPlan.room(feed, values) { comparison = it }
                            result = if (done) "Room check finished with ${values.count()} readings."
                                else "Room check interrupted."
                            if (done) rows = values.csv()
                            comparison = "Stopping the sensor timer…"
                        })
                    } else {
                        val player = MeterPlayer(device.context, address, source, pattern,
                            trials?.modeHalf(session)) { comparison = it }
                        try {
                            summary = if (pattern == MeterPlan.Pattern.MODE) {
                                val report = device.checkPlaybackMeter(session, pair, expected) { feed, mode ->
                                    started = true
                                    player.run(feed, mode)
                                }
                                verified = report.verified
                                // Setup failures happen before the player sees either order.
                                // Keep the reason visible, then mask readings once playback begins.
                                if (trials == null || !started) report.summary else report.cleanup
                            } else device.checkHostMeter(session, pair, { player.run(it) }, source,
                                eightKhz = pattern == MeterPlan.Pattern.EIGHT)
                            ensureActive()
                            if (trials != null && player.restored && verified) {
                                val finalState = device.state.value
                                completed = player.csv?.let {
                                    trials.finish(session, it, eqBefore, MeterPlan.reportedEq(finalState, session),
                                        expected.primaryRole,
                                        speechMarker != null && speechMarker == MeterPlan.quietMarker(finalState, session))
                                }
                            }
                        } finally {
                            val outcome = when {
                                trials == null -> player.result
                                completed != null -> "Both tones finished."
                                started -> "Trial incomplete. No answer saved."
                                else -> "No tones played."
                            }
                            result = "$outcome\n${player.restoration}"
                            if (trials == null) rows = player.csv
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (trials == null) summary = "Sensor check interrupted. Timer state unverified."
                } finally {
                    if (owner == null) comparison = "$label · $result\n$summary"
                    else {
                        blindComparisons.finish(owner, completed, started, session, "$result\n$summary")
                        comparison = ""
                    }
                }
            }
        }

        fun startSilent() {
            if (!viewModel.hearingEditorsIdle()) return
            val expected = spl
            checks.start(SealCheck.COMPARISON) {
                room = true
                expanded = false
                rows = null
                comparison = "Checking the connection and sensors…"
                var summary = "Check interrupted. Mode and timer shutdown unverified."
                try {
                    val result = device.checkSilentMeter(session, pair, expected) { comparison = it }
                    summary = result.summary
                    rows = result.csv
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Do not assume either cleanup succeeded.
                } finally {
                    comparison = summary
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        if (comparing) {
            if (!room) Text("Keep still and quiet. The gaps between tones are intentional.",
                textAlign = TextAlign.Center)
            StyledButton(onClick = checks::stop, modifier = Modifier.fillMaxWidth()) { Text("Stop comparison") }
        } else if (blind != null) {
            BlindTrialPanel(blind, session, spl) {
                startComparison(false, MeterPlan.Pattern.MODE, blind.trials)
            }
            return
        } else {
            if (source == MeterSource.BANDS) {
                val available = spl.service != null && spl.primaryRole != null
                val modeReady = !checks.busy && available && !spl.playbackCheckSpent
                Text("Blind comparison · two separate trials", style = MaterialTheme.typography.titleMedium)
                if (spl.playbackCheckSpent) {
                    Text("Reconnect these AirPods before another test-mode playback comparison.",
                        textAlign = TextAlign.Center)
                }
                Text("Each trial plays two matching 8 kHz tones at 9/25, one in hearing-test mode. " +
                    "Start at 16/25. The app checks mode off before restoring the volume. " +
                    "Reconnect between trials. The order stays hidden until both answers are in.",
                    textAlign = TextAlign.Center)
                CheckButton("Start blind trial 1", modeReady) {
                    startComparison(false, MeterPlan.Pattern.MODE, MeterPlan.BlindTrials(pair))
                }
                Spacer(Modifier.height(12.dp))
                Text("Four 8 kHz tones in 40 seconds. Starts at 16/25, uses 9 and 12, then restores 16.",
                    textAlign = TextAlign.Center)
                CheckButton("Test 8 kHz", !checks.busy) { startComparison(false, MeterPlan.Pattern.EIGHT) }
                Spacer(Modifier.height(12.dp))
                Text("Two quieter 8 kHz tones at 9/25. The second runs in hearing-test mode. Checks mode off before restoring 16. No profile edits.",
                    textAlign = TextAlign.Center)
                CheckButton("Compare playback in test mode", modeReady) { startComparison(false, MeterPlan.Pattern.MODE) }
                Spacer(Modifier.height(12.dp))
                Text("Silent mode check · about 25 seconds", style = MaterialTheme.typography.titleMedium)
                Text("Pause all audio. Compares reports before, during and after hearing-test mode. No tones, volume changes or profile edits.",
                    style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                CheckButton(if (available) "Compare silent mode" else "Waiting for SPL0",
                    !checks.busy && available, ::startSilent)
                Spacer(Modifier.height(12.dp))
            }
            Text("Pause playback. Follow the prompts for quiet, gently rustling paper, then quiet again. No sound plays.",
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            CheckButton("Check room · 18 seconds", !checks.busy) { startComparison(true) }
            Spacer(Modifier.height(10.dp))
            Text("Four quiet tones over 40 seconds. Starts at 16/25, uses 9 and 12, then restores 16.",
                style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            CheckButton("Compare levels", !checks.busy) { startComparison(false) }
            rows?.let { data ->
                StyledButton(onClick = { expanded = !expanded },
                    materialButtonStyle = MaterialButtonStyle.Tonal) {
                    Text(if (expanded) "Hide readings" else "Show readings")
                }
                if (expanded) Text(data, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (!comparing) {
        Spacer(Modifier.height(24.dp))
        Text("Silent sensor check", style = MaterialTheme.typography.titleMedium)
        Text(meter, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        CheckButton("Check sensor timer", !checks.busy) {
            if (viewModel.hearingEditorsIdle()) checks.start(SealCheck.TIMER) {
                meter = "Listening for existing reports, then checking the timer…"
                try {
                    meter = device.checkHostMeter(session, pair)
                } catch (cancelled: CancellationException) {
                    meter = "Check interrupted. Timer state unverified."
                    throw cancelled
                } catch (_: Exception) {
                    meter = "Check stopped. Timer state unverified."
                }
            }
        }
    }
}

@Composable
private fun CheckButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    StyledButton(enabled = enabled, onClick = onClick,
        modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth(),
        materialButtonStyle = MaterialButtonStyle.Tonal) { Text(label) }
}
