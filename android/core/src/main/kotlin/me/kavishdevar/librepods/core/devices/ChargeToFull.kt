/* Copyright (C) 2026 LibrePods contributors; GPL-3.0-or-later. */
package me.kavishdevar.librepods.core.devices

import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier

const val CHARGE_TO_FULL_WINDOW_HOURS = 4

/** This command generation is traced for this exact model/build, not all DEOC-capable devices. */
val AppleMetadata.supportsChargeToFull: Boolean
    get() = model == AirPodsModel.AIRPODS_PRO_3 && publicFirmware == "9B47"

enum class ChargeToFullOutcome {
    SENT, ALREADY_REQUESTED, BUSY, NOT_READY, UNSUPPORTED, CHARGE_LIMIT_NOT_ENABLED, INVALID_CLOCK, WRITE_FAILED
}

/** SENT records transport completion, not accessory acceptance or observed charging. */
data class ChargeToFullResult(
    val outcome: ChargeToFullOutcome,
    val expiresAtSeconds: Long? = null,
    /** Completed transport writes; WRITE_FAILED can have partial effects even when this is zero. */
    val packetsWritten: Int = 0,
    /** Wall clock after the last write. The accessory window starts before the first write. */
    val sentAtMillis: Long? = null,
    val startingLevels: Map<BatteryComponent, Int> = emptyMap(),
)

private val buds = listOf(BatteryComponent.LEFT, BatteryComponent.RIGHT)

/** Only current component observations are evidence. The case's own battery is independent. */
private fun Set<Battery>.currentBud(bud: BatteryComponent, nowMillis: Long): Battery? =
    singleOrNull { it.component == bud }?.takeIf {
        it.isLive(nowMillis) && it.level in 0..100 && it.status != BatteryStatus.DISCONNECTED &&
            it.status != BatteryStatus.UNKNOWN
    }

internal fun currentBudLevels(battery: Set<Battery>, nowMillis: Long): Map<BatteryComponent, Int> =
    buds.mapNotNull { bud -> battery.currentBud(bud, nowMillis)?.let { bud to it.level } }.toMap()

data class ChargeReading(val battery: Battery, val startingLevel: Int?)

/** New readings describe what the buds reported, without implying the request caused it. */
fun ChargeToFullResult.recentReadings(battery: Set<Battery>, nowMillis: Long): List<ChargeReading> {
    val sent = sentAtMillis ?: return emptyList()
    val end = expiresAtSeconds ?: return emptyList()
    if (outcome != ChargeToFullOutcome.SENT || nowMillis < sent || nowMillis / 1000 >= end) return emptyList()
    return buds.mapNotNull { bud ->
        battery.currentBud(bud, nowMillis)?.takeIf { (it.observedAt ?: 0L) > sent }
            ?.let { ChargeReading(it, startingLevels[bud]) }
    }
}

/** Direct charging management requires a confirmed value for this control session. */
val AppleState.liveChargeLimit: Boolean?
    get() {
        val control = ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE
        if (controlSession <= 0 || control !in liveControlReports || control in requestedControls) return null
        return when (controlStates[control]?.singleOrNull()?.toInt()) {
            1 -> true
            2 -> false
            else -> null
        }
    }

/** A null result allows a request; the manager also checks the accepted socket/session at each write. */
fun chargeToFullAvailability(state: AppleState): ChargeToFullOutcome? {
    val metadata = state.liveFirmwareMetadata
    if (state.controlSession <= 0 || metadata == null) return ChargeToFullOutcome.NOT_READY
    if (!metadata.supportsChargeToFull) return ChargeToFullOutcome.UNSUPPORTED
    return when (state.liveChargeLimit) {
        true -> null
        false -> ChargeToFullOutcome.CHARGE_LIMIT_NOT_ENABLED
        null -> ChargeToFullOutcome.NOT_READY
    }
}
