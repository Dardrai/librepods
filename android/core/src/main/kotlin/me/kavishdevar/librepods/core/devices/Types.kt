package me.kavishdevar.librepods.core.devices

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import me.kavishdevar.librepods.core.utils.redactMac

// TODO: differentiate between bluetooth connected and oem-specific stuff connected. available is reserved for BLE based things, hence not used bluetooth connected
enum class ConnectionState {
    DISCONNECTED,
    DISCONNECTING,
    AVAILABLE,
    CONNECTING,
    CONNECTED,
}

enum class BatteryComponent {
    LEFT,
    RIGHT,
    CASE,
    HEADSET;

    companion object {
        fun fromAirPodsByte(value: Byte): BatteryComponent {
            return when (value.toInt()) {
                1 -> HEADSET
                4 -> LEFT
                2 -> RIGHT
                8 -> CASE
                else -> throw IllegalArgumentException("Unknown battery component value: $value")
            }
        }
    }
}

enum class BatteryStatus {
    UNKNOWN, // got this from pro 3 when one of the airpods had crashed and the other was still connected
    CHARGING,
    NOT_CHARGING,
    DISCONNECTED,
    // Historical enum name retained for compatibility: AACP status 5 is DEOC, not OBC.
    OPTIMIZED_CHARGING,
    // AACP status 6: Optimized Battery Charging engaged.
    OPTIMIZED_BATTERY_CHARGING;

    /** A reported charging/management state; this does not assert that current is flowing. */
    val isChargingOrManaged: Boolean
        get() = this == CHARGING || this == OPTIMIZED_CHARGING || this == OPTIMIZED_BATTERY_CHARGING

    companion object {
        fun fromAirPodsByte(value: Byte): BatteryStatus {
            return when (value.toInt()) {
                0 -> UNKNOWN
                1 -> CHARGING
                2 -> NOT_CHARGING
                4 -> DISCONNECTED
                5 -> OPTIMIZED_CHARGING
                6 -> OPTIMIZED_BATTERY_CHARGING
                else -> throw IllegalArgumentException("Unknown battery status value: $value")
            }
        }
    }
}

@Parcelize
data class Battery(
    val component: BatteryComponent,
    val level: Int,
    val status: BatteryStatus,
    val observedAt: Long? = if (status == BatteryStatus.DISCONNECTED) null else System.currentTimeMillis(),
    val present: Boolean = status != BatteryStatus.DISCONNECTED,
    /** Original AACP status for this observation; null for sources that only report a charging bit. */
    val rawAacpStatus: Int? = null,
): Parcelable {
    fun isLive(now: Long = System.currentTimeMillis()): Boolean = present && observedAt != null &&
        now >= observedAt && now - observedAt < LIVE_WINDOW_MS

    companion object {
        const val LIVE_WINDOW_MS = 90_000L
    }
}

/** Presentation only: device state must still retain every accepted observation's timestamp. */
fun Set<Battery>.hasSameDisplayValues(other: Set<Battery>): Boolean = size == other.size && all { battery ->
    val next = other.singleOrNull { it.component == battery.component }
    next != null && battery.level == next.level && battery.status == next.status &&
        battery.present == next.present && (battery.observedAt == null) == (next.observedAt == null)
}

// AACP sends changes, so a connected bud can be quiet for longer than the BLE expiry.
// Charge progress still uses isLive() and requires a report after the request.
internal fun Battery.currentForDisplay(connected: Boolean, now: Long): Boolean =
    present && status != BatteryStatus.DISCONNECTED && (isLive(now) ||
        (connected && rawAacpStatus != null && status != BatteryStatus.UNKNOWN &&
            level in 0..100 && observedAt != null && observedAt in 0..now))

/** Omitted components keep their age; unavailable or unknown reports retain only their last known percentage. */
fun mergeBatteryReports(previous: Set<Battery>, reported: Set<Battery>, retainUnavailable: Boolean = true,
                        connected: Boolean = false): Set<Battery> {
    val now = System.currentTimeMillis()
    val merged = previous.filter { retainUnavailable || it.currentForDisplay(connected, now) }
        .associateBy { it.component }.toMutableMap()
    for (battery in reported) {
        val old = merged[battery.component]
        merged[battery.component] = if ((!battery.present || battery.status == BatteryStatus.UNKNOWN) &&
            retainUnavailable && old != null && old.status != BatteryStatus.UNKNOWN &&
            old.level in 0..100 && old.observedAt != null)
            old.copy(status = BatteryStatus.DISCONNECTED, present = false) else battery
    }
    return merged.values.toSet()
}

// TODO: use this for battery too. BatteryComponent is very redundant
enum class DeviceComponent {
    LEFT,
    RIGHT,
    CASE,
    HEADSET
}

enum class ComponentStatus {
    IN_EAR,
    OUT_OF_EAR,
    IN_CASE,
    DISCONNECTED;

    companion object {
        fun fromAirPodsByte(value: Byte): ComponentStatus {
            return when (value.toInt()) {
                0 -> IN_EAR
                1 -> OUT_OF_EAR
                2 -> IN_CASE
                3 -> DISCONNECTED
                else -> throw IllegalArgumentException("Unknown device status value: $value")
            }
        }
    }

    fun toAirPodsByte(): Byte {
        return when (this) {
            IN_EAR -> 0
            OUT_OF_EAR -> 1
            IN_CASE -> 2
            DISCONNECTED -> 3
        }.toByte()
    }
}

data class DeviceComponentState(
    val component: DeviceComponent,
    val status: ComponentStatus
)

internal fun Set<DeviceComponentState>.bothBudsInCase(): Boolean =
    DeviceComponentState(DeviceComponent.LEFT, ComponentStatus.IN_CASE) in this &&
        DeviceComponentState(DeviceComponent.RIGHT, ComponentStatus.IN_CASE) in this

enum class PacketDestination {
    DEVICE,
    HOST;
}

enum class NoiseControlMode {
    OFF,  NOISE_CANCELLATION, TRANSPARENCY, ADAPTIVE
}
