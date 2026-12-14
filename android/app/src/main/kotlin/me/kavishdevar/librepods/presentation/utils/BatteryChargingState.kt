/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.utils

import android.content.Context
import androidx.annotation.StringRes
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus

/** Preserve the distinction between the device's DEOC (5) and OBC (6) reports. */
@StringRes
internal fun BatteryStatus.chargingStateLabel(): Int? = when (this) {
    BatteryStatus.CHARGING -> R.string.battery_health_charge_charging
    BatteryStatus.OPTIMIZED_CHARGING -> R.string.battery_charging_dynamic_active
    BatteryStatus.OPTIMIZED_BATTERY_CHARGING -> R.string.battery_charging_optimized_active
    BatteryStatus.UNKNOWN, BatteryStatus.NOT_CHARGING, BatteryStatus.DISCONNECTED -> null
}

/** Transport code owns expiry. A missing observation can carry a placeholder level of zero. */
internal fun Set<Battery>.displayReading(component: BatteryComponent): Battery? {
    val reading = singleOrNull { it.component == component } ?: return null
    if (reading.level !in 0..100 || reading.status == BatteryStatus.UNKNOWN ||
        (reading.observedAt ?: -1L) < 0L) return null
    return if (reading.present && reading.status != BatteryStatus.DISCONNECTED) reading
    else reading.copy(status = BatteryStatus.DISCONNECTED, present = false)
}

internal class BatteryReadings(values: Set<Battery>) {
    val headset = values.displayReading(BatteryComponent.HEADSET)
    val left = values.displayReading(BatteryComponent.LEFT)
    val right = values.displayReading(BatteryComponent.RIGHT)
    val case = values.displayReading(BatteryComponent.CASE)

    // Both summaries should show the same lower level, and never hide a single empty bud.
    val combined = when {
        left == null || right == null || left.status != right.status -> null
        (left.level == 0) != (right.level == 0) || kotlin.math.abs(left.level - right.level) > 3 -> null
        left.level <= right.level -> left
        else -> right
    }

    // The single notification line has no age indicator. Only include present components.
    fun notificationText(context: Context): String {
        if (headset?.present == true) return "${headset.level}%"
        fun label(@StringRes name: Int, reading: Battery?) = reading?.takeIf { it.present }?.let {
            "${context.getString(name)} ${it.level}%"
        }
        return listOfNotNull(label(R.string.left, left), label(R.string.right, right),
            label(R.string.battery_health_case_short, case)).joinToString(" · ")
            .ifEmpty { context.getString(R.string.battery_health_charge_unavailable) }
    }
}
