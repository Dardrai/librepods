/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.text.format.DateFormat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.data.apple.BatteryHealth
import me.kavishdevar.librepods.core.data.apple.BatteryHealthReport
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.utils.chargingStateLabel
import me.kavishdevar.librepods.presentation.utils.displayReading
import java.text.NumberFormat
import java.util.Date

@Composable
internal fun BatteryHealthScreen(
    health: BatteryHealth,
    battery: Set<Battery>,
    onBack: (() -> Unit)?,
    charging: (@Composable () -> Unit)? = null,
) {
    StyledScaffold(
        title = stringResource(R.string.battery_health_title),
        navigateBack = onBack,
    ) { top, bottom ->
        Box(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 544.dp).fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = top + 8.dp, bottom = bottom + 24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                ChargeOverview(battery)
                charging?.invoke()
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    SectionTitle(stringResource(R.string.battery_health_reports))
                    BatteryHealthSection(stringResource(R.string.battery_health_left), health.left)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    BatteryHealthSection(stringResource(R.string.battery_health_right), health.right)
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    BatteryHealthSection(stringResource(R.string.battery_health_case), health.case, showWireless = true)
                }
            }
        }
    }
}

@Composable
internal fun ChargingSettings(
    optimizedCharge: Boolean?,
    optimizedChargeEnabled: Boolean,
    onOptimizedChargeChanged: (Boolean) -> Unit,
    cacheDisconnectedBattery: Boolean? = null,
    onCacheDisconnectedBatteryChanged: (Boolean) -> Unit = {},
    chargeToFull: ChargeToFullUiState? = null,
    onChargeToFull: () -> Unit = {},
    updatingChargeLimit: Boolean = false,
) {
    StyledList(title = stringResource(R.string.battery_charging_settings)) {
        if (optimizedCharge == null) {
            item { _, _ ->
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.optimized_charging), style = MaterialTheme.typography.bodyLarge)
                    ReportNote(stringResource(if (updatingChargeLimit) R.string.charge_limit_updating
                        else R.string.charge_limit_unavailable))
                }
            }
        } else {
            styledToggle(
                label = stringResource(R.string.optimized_charging),
                description = stringResource(R.string.optimized_charging_description),
                checked = optimizedCharge,
                enabled = optimizedChargeEnabled,
                onCheckedChange = onOptimizedChargeChanged,
            )
        }
        if (chargeToFull != null) {
            item { _, _ -> ChargeToFullControl(chargeToFull, onChargeToFull) }
        }
        if (cacheDisconnectedBattery != null) {
            styledToggle(
                label = stringResource(R.string.keep_disconnected_battery),
                description = stringResource(R.string.keep_disconnected_battery_description),
                checked = cacheDisconnectedBattery,
                onCheckedChange = onCacheDisconnectedBatteryChanged,
            )
        }
    }
}

@Composable
private fun ChargeOverview(battery: Set<Battery>) {
    val icons = LocalIcons.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle(stringResource(R.string.battery_health_charge_level))
        Column(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(24.dp))
                .padding(horizontal = 16.dp, vertical = 6.dp),
        ) {
            ChargeRow(stringResource(R.string.left), icons.AirPodsPro3Left, battery.displayReading(BatteryComponent.LEFT))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ChargeRow(stringResource(R.string.right), icons.AirPodsPro3Right, battery.displayReading(BatteryComponent.RIGHT))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            ChargeRow(stringResource(R.string.battery_health_case_short), icons.AirPodsPro3Case, battery.displayReading(BatteryComponent.CASE))
        }
    }
}

@Composable
private fun ChargeRow(name: String, icon: ImageVector, known: Battery?) {
    val locale = LocalConfiguration.current.locales[0]
    val percentFormat = remember(locale) { NumberFormat.getPercentInstance(locale) }
    val hint = when {
        known == null -> null
        !known.present || known.status == BatteryStatus.DISCONNECTED -> R.string.battery_health_charge_last_seen
        else -> known.status.chargingStateLabel()
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(26.dp))
        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Column(Modifier.widthIn(max = 144.dp), horizontalAlignment = Alignment.End) {
            if (known == null) {
                ReportNote(stringResource(R.string.battery_health_charge_unavailable))
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    ChargeGlyph(known.level, known.present && known.status != BatteryStatus.DISCONNECTED)
                    Text(percentFormat.format(known.level / 100.0), style = MaterialTheme.typography.titleMedium)
                }
                if (hint != null) ReportNote(stringResource(hint))
            }
        }
    }
}

@Composable
private fun ChargeGlyph(level: Int, present: Boolean) {
    val colors = MaterialTheme.colorScheme
    val frame = colors.outline
    val fill = when {
        !present -> frame
        level <= 25 -> colors.error
        else -> colors.primary
    }
    Canvas(Modifier.size(width = 27.dp, height = 13.dp)) {
        val stroke = 1.dp.toPx()
        val bodyWidth = size.width - 4.dp.toPx()
        val inset = 2.5.dp.toPx()
        drawRoundRect(frame, Offset(stroke / 2, stroke / 2), Size(bodyWidth - stroke, size.height - stroke),
            CornerRadius(3.dp.toPx()), style = Stroke(stroke))
        drawRoundRect(frame, Offset(bodyWidth + stroke, center.y - 2.dp.toPx()), Size(2.dp.toPx(), 4.dp.toPx()),
            CornerRadius(stroke))
        if (level > 0) {
            val width = (bodyWidth - inset * 2) * level / 100f
            drawRoundRect(fill, Offset(inset, inset), Size(width, size.height - inset * 2),
                CornerRadius(minOf(width / 2, 1.5.dp.toPx())))
        }
    }
}

@Composable
private fun BatteryHealthSection(title: String, report: BatteryHealthReport?, showWireless: Boolean = false) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        if (report != null) {
            BatteryHealthReportContent(report, showWireless)
        } else {
            ReportNote(stringResource(R.string.battery_health_waiting))
        }
    }
}

@Composable
private fun BatteryHealthReportContent(report: BatteryHealthReport, showWireless: Boolean) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val measures = remember(locale) { MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT) }
    val capacityNumbers = remember(locale) {
        NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }
    }
    val notReported = stringResource(R.string.battery_health_not_reported)
    val cycles = report.cycleCount?.let { NumberFormat.getIntegerInstance(locale).format(it) } ?: notReported
    val capacity = report.capacityDeciMah?.let {
        stringResource(R.string.battery_health_capacity, capacityNumbers.format(it / 10.0))
    } ?: notReported
    val temperature = report.temperature?.let {
        stringResource(
            R.string.battery_health_temperature_summary,
            measures.formatMeasures(Measure(it.minimumCelsius, MeasureUnit.CELSIUS)),
            measures.formatMeasures(Measure(it.maximumCelsius, MeasureUnit.CELSIUS)),
            measures.formatMeasures(Measure(it.averageCelsius, MeasureUnit.CELSIUS)),
        )
    } ?: notReported
    val total = report.totalChargingSeconds
    val charging = total?.let(measures::chargingDuration) ?: notReported
    val metrics = mutableListOf(
        stringResource(R.string.battery_health_cycle_count) to cycles,
        stringResource(R.string.battery_health_capacity_label) to capacity,
        stringResource(R.string.battery_health_temperature_title) to temperature,
        stringResource(R.string.battery_health_charging_title) to charging,
    )
    if (showWireless) {
        val wireless = report.wirelessChargingSeconds
        val duration = wireless?.let(measures::chargingDuration) ?: notReported
        val value = report.wirelessChargingFraction?.let { share ->
            val percent = NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }
            stringResource(R.string.battery_health_charging_share, duration, percent.format(share))
        } ?: duration
        metrics += stringResource(R.string.battery_health_charging_wireless) to value
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth.value / LocalDensity.current.fontScale < 280f
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, value) in metrics) {
                HealthMetric(label, value, stacked)
            }
        }
    }
    val received = Date(report.receivedAtEpochMillis)
    ReportNote(stringResource(
        R.string.battery_health_received_at,
        DateFormat.getDateFormat(context).format(received),
        DateFormat.getTimeFormat(context).format(received),
    ), modifier = Modifier.padding(top = 4.dp))
}

@Composable
private fun HealthMetric(label: String, value: String, stacked: Boolean) {
    val semantics = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}
    if (stacked) {
        Column(semantics, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ReportNote(label)
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
    } else {
        Row(semantics, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ReportNote(label, Modifier.weight(0.44f))
            Text(value, Modifier.weight(0.56f), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
}

@Composable
private fun ReportNote(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun MeasureFormat.chargingDuration(seconds: Long): String {
    if (seconds < 60) return formatMeasures(Measure(seconds, MeasureUnit.SECOND))
    val measures = buildList {
        val days = seconds / 86_400
        val hours = seconds / 3_600 % 24
        val minutes = seconds / 60 % 60
        if (days > 0) add(Measure(days, MeasureUnit.DAY))
        if (hours > 0) add(Measure(hours, MeasureUnit.HOUR))
        if (minutes > 0) add(Measure(minutes, MeasureUnit.MINUTE))
    }
    return formatMeasures(*measures.toTypedArray())
}
