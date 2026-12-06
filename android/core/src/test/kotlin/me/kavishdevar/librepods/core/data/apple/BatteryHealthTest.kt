/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.data.apple

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatteryHealthTest {
    @Test
    fun keepsReportsWithTheirPhysicalSidesAndMergesPartialCapacity() {
        val temperature = BatteryHealthTemperature(9, 24, 34)
        val left = BatteryHealthReading("A3064", 2, 14, null, 50L, 10L, temperature)
        val right = BatteryHealthReading("A3064", 1, 21, 572, 40L, 8L)
        val case = BatteryHealthReading("A3122", null, 8, null, 100L, 60L)
        val first = BatteryHealth().withReading(left, 1).withReading(right, 2).withReading(case, 3)
        val capacity = left.copy(cycleCount = null, capacityDeciMah = 580,
            totalChargingSeconds = null, wirelessChargingSeconds = null, temperature = null)
        val updated = first.withReading(capacity, 4)

        assertEquals(BatteryHealthReport(14, 580, 50L, 10L, 4L, temperature), updated.left)
        assertEquals(21, updated.right?.cycleCount)
        assertEquals(60L, updated.case?.wirelessChargingSeconds)
        assertNull(updated.case?.capacityDeciMah)
        assertEquals(updated, updated.withReading(left.copy(budSide = 0), 5))
        assertEquals(580, updated.withReading(left, 6).left?.capacityDeciMah)
    }
}
