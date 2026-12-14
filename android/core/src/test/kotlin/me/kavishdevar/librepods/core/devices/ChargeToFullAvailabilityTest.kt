package me.kavishdevar.librepods.core.devices

import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import org.junit.Assert.*
import org.junit.Test

class ChargeToFullAvailabilityTest {
    private val id = ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE
    private val metadata = AppleMetadata(model = AirPodsModel.AIRPODS_PRO_3, version1 = "9B47")
    private val ready = AppleState(controlSession = 1, liveFirmwareMetadata = metadata,
        liveControlReports = setOf(id), controlStates = mapOf(id to byteArrayOf(1)))

    @Test fun noAssumedOffValueWhileDisconnectedMalformedOrChanging() {
        assertEquals(true, ready.liveChargeLimit)
        assertEquals(false, ready.copy(controlStates = mapOf(id to byteArrayOf(2))).liveChargeLimit)
        for (invalid in listOf(byteArrayOf(), byteArrayOf(0), byteArrayOf(3), byteArrayOf(1, 0))) {
            assertNull(ready.copy(controlStates = mapOf(id to invalid)).liveChargeLimit)
        }
        assertNull(ready.copy(liveControlReports = emptySet()).liveChargeLimit)
        assertNull(ready.copy(controlSession = 0).liveChargeLimit)
        assertNull(ready.copy(requestedControls = mapOf(id to byteArrayOf(2))).liveChargeLimit)
    }

    @Test fun chargeProgressNeedsActualNewBudReadingsWithinTheWindow() {
        val now = 200_000L
        val left = Battery(BatteryComponent.LEFT, 74, BatteryStatus.NOT_CHARGING, now - 1)
        val right = Battery(BatteryComponent.RIGHT, 82, BatteryStatus.OPTIMIZED_CHARGING, now - 100_000)
        val case = Battery(BatteryComponent.CASE, 100, BatteryStatus.CHARGING, now + 1)
        val start = currentBudLevels(setOf(case, left, right), now)
        assertEquals(mapOf(BatteryComponent.LEFT to 74), start)
        val receipt = ChargeToFullResult(ChargeToFullOutcome.SENT, 14400L, 3, now, start)
        val current = left.copy(level = 82, status = BatteryStatus.CHARGING, observedAt = now + 1)
        val optimized = right.copy(status = BatteryStatus.OPTIMIZED_BATTERY_CHARGING, observedAt = now + 1)
        val readings = setOf(case, optimized, current)
        assertEquals(listOf(ChargeReading(current, 74), ChargeReading(optimized, null)),
            receipt.recentReadings(readings, now + 1))
        assertTrue(receipt.recentReadings(setOf(case, left, right), now + 1).isEmpty())
        assertTrue(receipt.recentReadings(readings, now).isEmpty())
        assertTrue(receipt.recentReadings(readings, now + 90_001).isEmpty())
        assertTrue(receipt.copy(outcome = ChargeToFullOutcome.WRITE_FAILED).recentReadings(readings, now + 1).isEmpty())
        assertTrue(receipt.copy(expiresAtSeconds = 200).recentReadings(readings, now + 1).isEmpty())
        for (invalid in listOf(current.copy(observedAt = now), current.copy(status = BatteryStatus.UNKNOWN),
            current.copy(status = BatteryStatus.DISCONNECTED), current.copy(present = false), current.copy(level = 255))) {
            assertTrue(receipt.recentReadings(setOf(invalid), now + 1).isEmpty())
        }
        assertTrue(receipt.recentReadings(setOf(current, current.copy(level = 83)), now + 1).isEmpty())
        val repeated = left.copy(observedAt = now + 1)
        assertEquals(listOf(ChargeReading(repeated, 74)), receipt.recentReadings(setOf(repeated), now + 1))
    }

    @Test fun onlyTheReviewedModelAndBuildSelectThisCommandGeneration() {
        assertTrue(metadata.supportsChargeToFull)
        assertTrue(metadata.copy(version1 = "", version3 = "9503472").supportsChargeToFull)
        for (other in listOf(metadata.copy(version1 = "9B46"), metadata.copy(version1 = "9C1"),
            metadata.copy(version1 = ""), metadata.copy(model = AirPodsModel.AIRPODS_PRO_2_USBC),
            metadata.copy(model = AirPodsModel.UNKNOWN)))
            assertFalse(other.supportsChargeToFull)
    }

    @Test fun cachedValuesUnknownFirmwareAndPendingPreferenceWritesNeverPermitTheRequest() {
        assertNull(chargeToFullAvailability(ready))
        for (waiting in listOf(ready.copy(controlSession = 0), ready.copy(liveFirmwareMetadata = null),
            ready.copy(liveControlReports = emptySet()), ready.copy(controlStates = emptyMap()),
            ready.copy(requestedControls = mapOf(id to byteArrayOf(1))),
            ready.copy(requestedControls = mapOf(id to byteArrayOf(2))),
            ready.copy(controlStates = mapOf(id to byteArrayOf(1, 3)))))
            assertEquals(ChargeToFullOutcome.NOT_READY, chargeToFullAvailability(waiting))
        assertEquals(ChargeToFullOutcome.UNSUPPORTED,
            chargeToFullAvailability(ready.copy(liveFirmwareMetadata = metadata.copy(version1 = "9C1"))))
        assertEquals(ChargeToFullOutcome.CHARGE_LIMIT_NOT_ENABLED,
            chargeToFullAvailability(ready.copy(controlStates = mapOf(id to byteArrayOf(2)))))
    }
}
