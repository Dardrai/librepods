/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class EarTipFitCheckTest {
    @Test fun bothPhysicalBudsMustBeWornAndFresh() {
        val left = DeviceComponentState(DeviceComponent.LEFT, ComponentStatus.IN_EAR)
        val right = DeviceComponentState(DeviceComponent.RIGHT, ComponentStatus.IN_EAR)
        val ready = AppleState(liveWearReport = true, componentState = setOf(left, right))
        assertTrue(ready.wearingBothForFit())
        assertFalse(ready.copy(liveWearReport = false).wearingBothForFit())
        assertFalse(ready.copy(componentState = setOf(left)).wearingBothForFit())
        for (invalid in ComponentStatus.entries.filterNot { it == ComponentStatus.IN_EAR }) {
            assertFalse(ready.copy(componentState = setOf(left.copy(status = invalid), right)).wearingBothForFit())
            assertFalse(ready.copy(componentState = setOf(left, right, right.copy(status = invalid))).wearingBothForFit())
        }
    }

    @Test fun unownedOrLostSessionCannotPublish() = runBlocking {
        var owned = false
        assertNull(guardedSealCheck<Int>({ owned }) { error("must not start") })
        owned = true
        assertEquals(1, guardedSealCheck({ owned }) { 1 })
        assertNull(guardedSealCheck({ owned }) { owned = false; 2 })
    }

    @Test fun interruptionCancelsPlaybackAndWaitsForCleanup() = runBlocking {
        var cleanup = 0
        withTimeout(3_000) {
            var owned = true
            val result = guardedSealCheck<Int>({ owned }) {
                try { owned = false; awaitCancellation() } finally { cleanup++ }
            }
            assertNull(result)
            assertEquals(1, cleanup)
            val started = CompletableDeferred<Unit>()
            val leaving = async {
                guardedSealCheck<Int>({ true }) {
                    try { started.complete(Unit); awaitCancellation() } finally { cleanup++ }
                }
            }
            started.await()
            leaving.cancelAndJoin()
            assertTrue(leaving.isCancelled)
            assertEquals(2, cleanup)
        }
    }
}
