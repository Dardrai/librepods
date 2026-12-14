package me.kavishdevar.librepods.presentation.utils

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AirPodsSpec
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.presentation.icons.RichText
import me.kavishdevar.librepods.presentation.icons.richText

@Composable
fun createAirPodsBatteryRichText(
    battery: Set<Battery>,
    airPodsSpec: AirPodsSpec
): RichText {
    val readings = BatteryReadings(battery)
    fun icon(component: DeviceComponent, fallback: String) =
        airPodsSpec.components.firstOrNull { it.type == component }?.iconName ?: fallback

    fun entry(name: String, reading: Battery): String {
        val state = when {
            reading.status == BatteryStatus.DISCONNECTED -> "CircleDotted"
            reading.status.isChargingOrManaged -> "BoltCircle"
            else -> "Circle"
        }
        return "\\icon{$name} \\icon{$state} ${reading.level}%"
    }

    val parts = buildList {
        if (readings.headset != null) {
            add(entry(icon(DeviceComponent.HEADSET, "AirPodsMax"), readings.headset))
        } else {
            if (readings.combined != null) {
                add(entry(airPodsSpec.genericIconName, readings.combined))
            } else {
                readings.left?.let { add(entry(icon(DeviceComponent.LEFT, "LeftCircleFill"), it)) }
                readings.right?.let { add(entry(icon(DeviceComponent.RIGHT, "RightCircleFill"), it)) }
            }
            readings.case?.let { add(entry(icon(DeviceComponent.CASE, "AirPodsPro3Case") + "Fill", it)) }
        }
    }
    return richText(if (parts.isEmpty()) stringResource(R.string.battery_health_charge_unavailable)
        else parts.joinToString("  "))
}
