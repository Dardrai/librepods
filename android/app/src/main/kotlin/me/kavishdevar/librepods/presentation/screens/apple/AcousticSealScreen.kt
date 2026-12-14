/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.R as CoreR
import me.kavishdevar.librepods.core.bluetooth.aacp.EarTipFit
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.checkEarTipFit
import me.kavishdevar.librepods.core.devices.hearingBackupPair
import me.kavishdevar.librepods.core.devices.wearingBothForFit
import me.kavishdevar.librepods.core.devices.readyForHearingBench
import me.kavishdevar.librepods.presentation.components.apple.HearingCheckPage
import me.kavishdevar.librepods.presentation.components.apple.hearingCheckPage
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.utils.EarTipFitPlayer
import me.kavishdevar.librepods.utils.EarTipFitPlayer.Outcome

internal sealed interface SealView {
    object Ready : SealView
    object Preparing : SealView
    object Playing : SealView
    data class Notice(val message: Int) : SealView
    data class Measured(val verdict: EarTipFit.Standalone) : SealView
}

internal fun sealView(outcome: Outcome?, result: EarTipFit.Result?): SealView = when (outcome) {
    Outcome.COMPLETE -> when {
        result == null -> SealView.Notice(R.string.seal_no_result)
        else -> EarTipFit.standalone(result)?.let(SealView::Measured)
            ?: SealView.Notice(R.string.seal_inconclusive)
    }
    Outcome.UNAVAILABLE -> SealView.Notice(R.string.seal_missing)
    Outcome.MUTED -> SealView.Notice(R.string.seal_muted)
    Outcome.CHANGED -> SealView.Notice(R.string.seal_changed)
    Outcome.RESTORE_FAILED -> SealView.Notice(R.string.seal_restore_failed)
    Outcome.VOLUME -> SealView.Notice(R.string.seal_volume)
    Outcome.INTERRUPTED -> SealView.Notice(R.string.seal_interrupted)
    Outcome.BLOCKED, null -> SealView.Notice(R.string.seal_busy)
}

@Composable
internal fun AcousticSealScreen(viewModel: AppleViewModel, navigateBack: (() -> Unit)?) {
    val device = viewModel.hearingBackupDevice
    val state by device.state.collectAsState()
    val connection by device.connectionState.collectAsState()
    val address = device.macAddress.value
    val session = state.controlSession
    val pair = remember(address, session, state.liveFirmwareMetadata) { state.hearingBackupPair(address) }
    val page = hearingCheckPage()
    val blind = if (BuildConfig.HEARING_BENCH) blindComparisons.forPair(pair) else null
    val unavailable = when {
        page == null -> R.string.seal_missing
        connection != ConnectionState.CONNECTED || pair == null -> R.string.seal_connect
        !state.wearingBothForFit() -> R.string.seal_wear
        !state.localControlPermitted -> R.string.seal_busy
        else -> null
    }
    key(device, pair, session, state.stemOwnerGeneration, state.budRoleRaw.firstOrNull(), unavailable) {
        val scope = rememberCoroutineScope()
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val window = LocalWindowInfo.current
        val checks = remember(scope, window, lifecycle, viewModel) {
            SealChecks(scope) {
                window.isWindowFocused && lifecycle.currentState == Lifecycle.State.RESUMED &&
                    (!BuildConfig.HEARING_BENCH || !blindComparisons.running)
            }
        }
        var view by remember { mutableStateOf<SealView>(SealView.Ready) }
        fun stop() {
            if (checks.running == SealCheck.FIT) view = SealView.Notice(R.string.seal_interrupted)
            checks.stop()
        }
        LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { stop() }
        LaunchedEffect(window.isWindowFocused) {
            if (!window.isWindowFocused) stop()
        }
        fun startTest() {
            if (page != HearingCheckPage.FIT || checks.busy || pair == null || unavailable != null) return
            if (!viewModel.hearingEditorsIdle()) {
                view = SealView.Notice(R.string.seal_busy)
                return
            }
            checks.start(SealCheck.FIT) {
                view = SealView.Preparing
                try {
                    var outcome: Outcome? = null
                    val result = device.checkEarTipFit(session, pair) { exchange ->
                        outcome = EarTipFitPlayer.play(device.context, address) { start ->
                            exchange {
                                start()
                                view = SealView.Playing
                            }
                        }
                    }
                    ensureActive()
                    view = sealView(outcome, result)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    view = SealView.Notice(R.string.seal_interrupted)
                }
            }
        }
        SoundEffectOnInteraction(enabled = false) {
            StyledScaffold(title = stringResource(page?.title ?: R.string.acoustic_seal_test),
                navigateBack = navigateBack?.let { back -> { stop(); back() } }) { top, bottom ->
                val content = Modifier.fillMaxSize().padding(top = top, bottom = bottom)
                if (BuildConfig.HEARING_BENCH && unavailable == R.string.seal_wear && pair != null) {
                    TableBenchPanel(viewModel, session, pair, state.readyForHearingBench(), checks, content)
                } else {
                    val meterRunning = checks.running == SealCheck.TIMER || checks.running == SealCheck.COMPARISON
                    val sensorsOnly = page == HearingCheckPage.SENSORS
                    AcousticSealPanel(view, unavailable, ::startTest, ::stop, content,
                        diagnosticActive = sensorsOnly || meterRunning || (blind != null && unavailable == null)) {
                        if (sensorsOnly && unavailable != null) {
                            Text(stringResource(unavailable), textAlign = TextAlign.Center)
                        }
                        if (unavailable != null && blind?.failedSession != null) {
                            Text(blind.note, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (BuildConfig.HEARING_BENCH && unavailable == null && pair != null) {
                            SensorPanel(viewModel, session, pair, checks, blind)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun AcousticSealPanel(view: SealView, unavailable: Int?, start: () -> Unit, stop: () -> Unit,
                               modifier: Modifier = Modifier, diagnosticActive: Boolean = false,
                               extra: @Composable () -> Unit = {}) {
    val active = view == SealView.Preparing || view == SealView.Playing
    val verdict = (view as? SealView.Measured)?.verdict
    val title = when (view) {
        SealView.Preparing -> R.string.seal_preparing
        SealView.Playing -> R.string.seal_testing
        is SealView.Measured -> R.string.seal_results
        else -> R.string.seal_check_title
    }
    val detail = unavailable ?: when (view) {
        SealView.Ready -> R.string.seal_intro
        SealView.Playing, SealView.Preparing -> R.string.seal_hold
        is SealView.Notice -> view.message
        is SealView.Measured -> if (view.verdict.leftGoodSeal && view.verdict.rightGoodSeal)
            R.string.seal_both_good else R.string.seal_adjust_tips
    }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        // Keep a single composition site for the controls while the fit UI is hidden.
        if (!diagnosticActive) {
            Row(Modifier.widthIn(max = 420.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                EarIndicator(true, verdict?.leftGoodSeal, view == SealView.Playing, Modifier.weight(1f))
                EarIndicator(false, verdict?.rightGoodSeal, view == SealView.Playing, Modifier.weight(1f))
            }
            Spacer(Modifier.height(36.dp))
            Column(Modifier.widthIn(max = 420.dp).semantics { liveRegion = LiveRegionMode.Polite },
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                Text(stringResource(detail), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(28.dp))
            StyledButton(modifier = Modifier.widthIn(max = 360.dp).fillMaxWidth().heightIn(min = 54.dp),
                onClick = if (active) stop else start,
                enabled = active || unavailable == null && view != SealView.Notice(R.string.seal_missing),
                materialButtonStyle = if (active) MaterialButtonStyle.Tonal else MaterialButtonStyle.Filled) {
                Text(stringResource(when {
                    active -> R.string.seal_stop
                    view == SealView.Ready -> R.string.seal_start
                    else -> R.string.seal_retry
                }), fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.seal_note), modifier = Modifier.widthIn(max = 340.dp),
                style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        extra()
    }
}

@Composable
private fun EarIndicator(left: Boolean, good: Boolean?, playing: Boolean, modifier: Modifier) {
    val accent = when (good) {
        true -> Color(0xFF28B76C)
        false -> Color(0xFFF39B32)
        null -> MaterialTheme.colorScheme.primary
    }
    val wave = if (playing) rememberInfiniteTransition(label = "Seal").animateFloat(0f, 1f,
        infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "Listening") else null
    Column(modifier.semantics(mergeDescendants = true) {}, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).drawBehind {
            val r = size.minDimension / 2
            val strength = if (playing || good != null) 0.30f else 0.12f
            drawCircle(Brush.radialGradient(listOf(accent.copy(alpha = strength), Color.Transparent), radius = r))
            if (good != null) drawCircle(accent.copy(alpha = 0.8f), r * .88f, style = Stroke(2.dp.toPx()))
            wave?.value?.let { progress ->
                drawCircle(accent.copy(alpha = (1 - progress) * .75f), r * (.63f + progress * .36f),
                    style = Stroke(2.dp.toPx()))
            }
        }, contentAlignment = Alignment.Center) {
            Image(painterResource(if (left) CoreR.drawable.img_airpods_pro_3_left
                else CoreR.drawable.img_airpods_pro_3_right), null, Modifier.fillMaxSize(.68f))
        }
        Spacer(Modifier.height(8.dp))
        Text(stringResource(if (left) R.string.left else R.string.right), fontWeight = FontWeight.SemiBold)
        if (good != null) Text(stringResource(if (good) R.string.seal_good else R.string.seal_adjust),
            style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
    }
}
