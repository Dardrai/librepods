/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.data.apple

import kotlinx.serialization.Serializable

@Serializable
data class BatteryHealth(
    val left: BatteryHealthReport? = null,
    val right: BatteryHealthReport? = null,
    val case: BatteryHealthReport? = null,
) {
    internal fun withReading(reading: BatteryHealthReading, receivedAtEpochMillis: Long): BatteryHealth {
        fun BatteryHealthReport?.merge() = BatteryHealthReport(
            cycleCount = reading.cycleCount ?: this?.cycleCount,
            capacityDeciMah = reading.capacityDeciMah ?: this?.capacityDeciMah,
            totalChargingSeconds = reading.totalChargingSeconds ?: this?.totalChargingSeconds,
            wirelessChargingSeconds = reading.wirelessChargingSeconds ?: this?.wirelessChargingSeconds,
            receivedAtEpochMillis = receivedAtEpochMillis,
            temperature = reading.temperature ?: this?.temperature,
            wirelessChargingFraction = if (reading.model != "A3122") null
                else if (reading.totalChargingSeconds != null || reading.wirelessChargingSeconds != null)
                    reading.wirelessChargingFraction else this?.wirelessChargingFraction,
        )

        return when (reading.model) {
            "A3122" -> copy(case = case.merge())
            "A3064" -> when (reading.budSide) {
                // MTIC's physical side values are distinct from AACP's primary-role values.
                2 -> copy(left = left.merge())
                1 -> copy(right = right.merge())
                else -> this
            }
            else -> this
        }
    }
}

@Serializable
data class BatteryHealthReport(
    val cycleCount: Int?,
    val capacityDeciMah: Int?,
    val totalChargingSeconds: Long?,
    val wirelessChargingSeconds: Long?,
    val receivedAtEpochMillis: Long,
    val temperature: BatteryHealthTemperature? = null,
    val wirelessChargingFraction: Double? = null,
)

@Serializable
data class BatteryHealthTemperature(
    val minimumCelsius: Int,
    val averageCelsius: Int,
    val maximumCelsius: Int,
)
