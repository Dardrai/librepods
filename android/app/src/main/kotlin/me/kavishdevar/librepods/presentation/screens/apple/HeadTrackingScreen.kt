/*
    LibrePods - AirPods liberated from Appleâ€™s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.graphics.Paint
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledIconButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.StyledSlider
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.icons.MaterialIcons
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LocalDesignSystem
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.core.utils.HeadTracking
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Composable
fun HeadTrackingScreen(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?,
) {
    val uiState by viewModel.uiState.collectAsState()

    val state = uiState.state
    val settings = uiState.settings

    val motionOwner = remember(viewModel) { Any() }
    val gestureOwner = remember(viewModel) { Any() }
    var motionRequested by remember(viewModel) { mutableStateOf(true) }
    val motionPlaying = motionRequested && state.headTrackingState == BuddyState.ACTIVE
    val previewRunning = motionRequested && state.headTrackingState != BuddyState.INACTIVE
    val motionStatus = when {
        !motionRequested -> R.string.head_gesture_preview_paused
        state.headTrackingState == BuddyState.WAITING -> R.string.head_gesture_preview_waiting
        !motionPlaying -> R.string.head_gesture_preview_unavailable
        else -> null
    }
    val previewAction = stringResource(if (previewRunning) R.string.head_gesture_preview_pause else R.string.head_gesture_preview_start)
    val toggleMotion: () -> Unit = {
        if (previewRunning) {
            viewModel.stopHeadTracking(motionOwner)
            motionRequested = false
        } else {
            motionRequested = true
            viewModel.startHeadTracking(motionOwner)
        }
    }

    DisposableEffect(viewModel, motionOwner, gestureOwner) {
        viewModel.startHeadTracking(motionOwner)
        onDispose {
            viewModel.stopHeadTracking(motionOwner)
            viewModel.stopHeadTracking(gestureOwner)
        }
    }

    val backdrop = rememberLayerBackdrop()

    var gestureText by remember { mutableStateOf("") }
    val coroutineScope = rememberCoroutineScope()


    val scrollState = rememberScrollState()

    StyledScaffold(
        title = stringResource(R.string.head_gestures),
        navigateBack = navigateBack,
        actionButtons = listOf(
            { scaffoldBackdrop ->
                if (LocalDesignSystem.current == DesignSystem.Material) {
                    FilledTonalIconToggleButton(
                        checked = previewRunning,
                        onCheckedChange = { toggleMotion() },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(IconButtonDefaults.mediumContainerSize(IconButtonDefaults.IconButtonWidthOption.Uniform)),
                        shape = IconButtonDefaults.mediumRoundShape,
                    ) {
                        Icon(
                            imageVector = if (previewRunning) MaterialIcons.Pause else Icons.Default.PlayArrow,
                            contentDescription = previewAction,
                            modifier = Modifier.size(IconButtonDefaults.mediumIconSize),
                        )
                    }
                } else {
                    StyledIconButton(
                        onClick = toggleMotion,
                        backdrop = scaffoldBackdrop,
                    ) {
                        Icon(
                            imageVector = if (previewRunning) LocalIcons.current.Pause else LocalIcons.current.Play,
                            contentDescription = previewAction,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onBackground
                        )
                    }
                }
            }
        )
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
                .verticalScroll(scrollState),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(topPadding))

            Column (
                modifier = Modifier
                    .fillMaxWidth()
                    .layerBackdrop(backdrop)
                    .padding(top = 8.dp)
            ) {


                StyledToggle(
                    label = stringResource(R.string.head_gestures),
                    checked = settings.headGesturesEnabled,
                    onCheckedChange = { viewModel.setHeadGesturesEnabled(it) },
                    description = stringResource(R.string.head_gestures_details),
                    header = true
                )

                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    stringResource(R.string.head_gesture_velocity),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(vertical = 8.dp)
                )

                motionStatus?.let {
                    Text(stringResource(it), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
                }
                Plot(motionPlaying)
                if (motionRequested) motionReadings(viewModel, state)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp))
                }

                Spacer(modifier = Modifier.height(16.dp))

                LaunchedEffect(gestureText) {
                    if (gestureText.isNotEmpty()) {
                        delay(3.seconds)
                        gestureText = ""
                    }
                }
            }
            val gestureTextValue = stringResource(R.string.shake_your_head_or_nod)
            val nod = stringResource(R.string.head_gesture_yes)
            val shake = stringResource(R.string.head_gesture_no)
            StyledButton(
                onClick = {
                    gestureText = gestureTextValue
                    coroutineScope.launch {
                        viewModel.detectHeadGestures(gestureOwner) { gestureText = if (it) nod else shake }
                    }
                },
                backdrop = backdrop,
                modifier = Modifier
                    .fillMaxWidth(),
                maxScale = 0.05f,
                materialButtonStyle = MaterialButtonStyle.Outlined
            ) {
                Text(
                    stringResource(R.string.head_gesture_test),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(top = 12.dp, bottom = 24.dp)
            ) {
                AnimatedContent(
                    targetState = gestureText,
                    transitionSpec = {
                        (fadeIn(
                            animationSpec = tween(300)
                        ) + slideInVertically(
                            initialOffsetY = { 40 },
                            animationSpec = tween(300)
                        )).togetherWith(fadeOut(animationSpec = tween(150)))
                    }
                ) { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
            }

            if (LocalDebugMode.current) {
                Spacer(modifier = Modifier.height(16.dp))
                StyledToggle(
                    label = "[debug] alternate horizontal byte offset",
                    checked = settings.headGesturesHorizontalOffset == 26,
                    onCheckedChange = { viewModel.setHeadGesturesHorizontalOffset(if (it) 26 else 28) }
                )
                Spacer(modifier = Modifier.height(16.dp))

                val sliderValue = remember {
                    mutableFloatStateOf(settings.headTrackingInterval.inWholeMilliseconds.toFloat())
                }

                LaunchedEffect(sliderValue) {
                    snapshotFlow { sliderValue.floatValue }
                        .drop(1)
                        .debounce(100.milliseconds)
                        .collect { value ->
                            viewModel.setHeadTrackingInterval(value.toInt().milliseconds)
                        }
                }

                StyledSlider(
                    label = "[debug] head tracking interval",
                    value = sliderValue.floatValue,
                    onValueChange = { sliderValue.floatValue = it },
                    valueRange = 20f..200f,
                    snapPoints = listOf(40f),
                    independent = true,
                    description = "Requested interval; legacy reports are limited to 40 ms or slower.",
                )
            }

            Spacer(modifier = Modifier.height(bottomPadding))
        }
    }
}

@Composable
private fun Plot(playing: Boolean) {
    val acceleration by HeadTracking.angularVelocity.collectAsState()
    val maxPoints = 100
    val points = remember { mutableStateListOf<Pair<Float, Float>>() }

    var maxAbs by remember { mutableFloatStateOf(1000f) }

    LaunchedEffect(acceleration, playing) {
        if (!playing) return@LaunchedEffect
        points.add(Pair(acceleration.horizontal, acceleration.vertical))
        if (points.size > maxPoints) {
            points.removeAt(0)
        }

        val currentMax = points.maxOf { maxOf(abs(it.first), abs(it.second)) }
        maxAbs = maxOf(currentMax * 1.2f, 1000f)
    }

    val horizontalColor = MaterialTheme.colorScheme.primary
    val verticalColor = MaterialTheme.colorScheme.tertiary
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for ((label, color) in listOf(R.string.head_gesture_horizontal to horizontalColor, R.string.head_gesture_vertical to verticalColor)) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(color, CircleShape))
                Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .height(300.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        shape = RoundedCornerShape(28.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {
            val onBackground = MaterialTheme.colorScheme.onBackground
            Canvas(
                modifier = Modifier.fillMaxSize()
            ) {
                val width = size.width
                val height = size.height
                val xScale = width / maxPoints
                val yScale = (height - 40.dp.toPx()) / (maxAbs * 2)
                val zeroY = height / 2

                val gridColor = onBackground.copy(alpha = 0.1f)

                for (i in 0..maxPoints step 10) {
                    val x = i * xScale
                    drawLine(
                        color = gridColor,
                        start = Offset(x, 0f),
                        end = Offset(x, height),
                        strokeWidth = 1.dp.toPx()
                    )
                }

                val gridStep = maxAbs / 4
                for (value in (-maxAbs.toInt()..maxAbs.toInt()) step gridStep.toInt()) {
                    val y = zeroY - value * yScale
                    drawLine(
                        color = gridColor,
                        start = Offset(0f, y),
                        end = Offset(width, y),
                        strokeWidth = 1.dp.toPx()
                    )
                }

                drawLine(
                    color = onBackground.copy(alpha = 0.3f),
                    start = Offset(0f, zeroY),
                    end = Offset(width, zeroY),
                    strokeWidth = 1.5f.dp.toPx()
                )

                if (points.size > 1) {
                    for (i in 0 until points.size - 1) {
                        val x1 = i * xScale
                        val x2 = (i + 1) * xScale

                        drawLine(
                            color = horizontalColor,
                            start = Offset(x1, zeroY - points[i].first * yScale),
                            end = Offset(x2, zeroY - points[i + 1].first * yScale),
                            strokeWidth = 2.dp.toPx()
                        )

                        drawLine(
                            color = verticalColor,
                            start = Offset(x1, zeroY - points[i].second * yScale),
                            end = Offset(x2, zeroY - points[i + 1].second * yScale),
                            strokeWidth = 2.dp.toPx()
                        )
                    }
                }

                drawContext.canvas.nativeCanvas.apply {
                    val paint = Paint().apply {
                        color = onBackground.toArgb()
                        textSize = 12.sp.toPx()
                        textAlign = Paint.Align.RIGHT
                    }

                    drawText("${maxAbs.toInt()}", 30.dp.toPx(), 20.dp.toPx(), paint)
                    drawText("0", 30.dp.toPx(), height/2, paint)
                    drawText("-${maxAbs.toInt()}", 30.dp.toPx(), height - 10.dp.toPx(), paint)
                }

            }
        }
    }
}
