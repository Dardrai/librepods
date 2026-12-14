/*
    LibrePods - AirPods liberated from Apple’s ecosystem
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

package me.kavishdevar.librepods.presentation.components.apple


import android.content.res.Configuration
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.icons.richText
import me.kavishdevar.librepods.presentation.utils.chargingStateLabel

@Composable
fun BatteryIndicator(
    batteryPercentage: Int,
    status: BatteryStatus,
    imageVectorName: String? = null,
    previousCharging: Boolean = false,
    showLabel: Boolean = true
) {
    val isDarkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val batteryFillColor = if (status != BatteryStatus.DISCONNECTED) {
        if (batteryPercentage > 25) if (isDarkTheme) Color(0xFF2ED158) else Color(0xFF35C759)
            else if (isDarkTheme) Color(0xFFFC4244) else Color(0xFFfe373C)
        }
        else MaterialTheme.colorScheme.surfaceContainerHighest

    val initialScale = if (previousCharging) 1f else 0f
    val scaleAnim = remember { Animatable(initialScale) }
    val charging = status.isChargingOrManaged
    val chargingLabel = if (status == BatteryStatus.DISCONNECTED) stringResource(R.string.battery_health_charge_last_seen)
        else status.chargingStateLabel()?.let { stringResource(it) }
    val targetScale = if (charging) 1f else 0f

    LaunchedEffect(previousCharging, charging) {
        scaleAnim.animateTo(targetScale, animationSpec = tween(durationMillis = 250))
    }

    Column(
        modifier = Modifier
            .background(MaterialTheme.colorScheme.surfaceContainer) // just for haze to work
            .padding(4.dp)
            .semantics { chargingLabel?.let { stateDescription = it } },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.padding(bottom = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            val strokeWidthPx = with(LocalDensity.current) { 4.dp.toPx() }
            val trackColor = MaterialTheme.colorScheme.surfaceContainerLow
            // Managed-charging status does not report a percentage limit.
            val progress = batteryPercentage.coerceIn(0, 100) / 100f

            Canvas(modifier = Modifier.size(34.dp)) {
                val startAngle = -90f
                val stroke = Stroke(width = strokeWidthPx, cap = StrokeCap.Round)
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    style = stroke
                )

                drawArc(
                    color = batteryFillColor,
                    startAngle = startAngle,
                    sweepAngle = 360f * progress,
                    useCenter = false,
                    style = stroke
                )
            }

            Icon(
                imageVector = LocalIcons.current.Bolt,
                contentDescription = null,
                tint = batteryFillColor,
                modifier = Modifier
                    .size(14.dp)
                    .scale(scaleAnim.value)
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        if (showLabel) {
            Row {
                val color = MaterialTheme.colorScheme.onSurface.copy(if (status == BatteryStatus.DISCONNECTED) 0.3f else 1f)
                val colorHex = String.format(
                    "%08X",
                    color.toArgb()
                )

                val richText = if (imageVectorName != null) {
                    richText("\\icon{$imageVectorName,#${colorHex}} $batteryPercentage%")
                } else {
                    richText("$batteryPercentage%")
                }

                Text(
                    text = richText.text,
                    inlineContent = richText.inlineContent,
                    style = MaterialTheme.typography.labelMedium,
                    color = color,
                )
            }
        }
    }
}

@Preview(uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun BatteryIndicatorPreview() {
    LibrePodsTheme(designSystem = DesignSystem.Material) {
        BatteryIndicator(
            batteryPercentage = 20,
            status = BatteryStatus.DISCONNECTED,
            previousCharging = false,
            imageVectorName = "LeftCircleFill"
        )
    }
}
