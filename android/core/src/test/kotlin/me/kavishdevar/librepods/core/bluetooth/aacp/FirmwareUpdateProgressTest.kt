/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import org.junit.Assert.*
import org.junit.Test

class FirmwareUpdateProgressTest {
    @Test fun transferEvidenceAndApplyOutcomeSurviveRoleRetirementAndRediscovery() {
        val applying = FirmwareEndpointUpdate(2, "A3122", "8B41", null, FirmwareUpdatePhase.APPLYING,
            firmwareDataSent = true, finishedForThisAttempt = true)
        val retired = applying.copy(phase = FirmwareUpdatePhase.INTERRUPTED, firmwareDataSent = false,
            finishedForThisAttempt = false)
        val lookup = retired.copy(endpointId = 1, phase = FirmwareUpdatePhase.DISCOVERED)
        val progress = FirmwareUpdateProgress("9B47", caseOnly = true).observed(applying).observed(retired).observed(lookup)
        assertTrue(progress.firmwareDataSent)
        assertEquals(applying, progress.endpoints["A3122"])

        val deferred = lookup.copy(phase = FirmwareUpdatePhase.DEFERRED, flags = 0x10, finishedForThisAttempt = true)
        val answered = progress.observed(deferred).observed(lookup)
        assertEquals(deferred, answered.endpoints["A3122"])
        val confirmed = lookup.copy(active = "9B47", phase = FirmwareUpdatePhase.UP_TO_DATE, finishedForThisAttempt = true)
        assertEquals(confirmed, answered.observed(confirmed).endpoints["A3122"])
    }
}
