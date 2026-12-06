/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.data.apple

/** Fields from one accessory battery-health report, before assigning it to a paired component. */
data class BatteryHealthReading(
    val model: String,
    val budSide: Int?,
    val cycleCount: Int?,
    val capacityDeciMah: Int?,
    val totalChargingSeconds: Long?,
    val wirelessChargingSeconds: Long?,
    val temperature: BatteryHealthTemperature? = null,
)
