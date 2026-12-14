/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import org.junit.Assert.*
import org.junit.Test

class SavedDiagnosticsTargetTest {
    private val address = "02:00:00:00:00:31"
    private val pro2 = AppleMetadata(model = AirPodsModel.AIRPODS_PRO_2_USBC, modelNumber = "A3048",
        serialNumber = "test-pair", leftSerialNumber = "test-left", rightSerialNumber = "test-right", version1 = "9B47")
    private val live = AppleState(controlSession = 1, liveFirmwareMetadata = pro2, budRoleRaw = listOf(1))

    @Test fun directReadsUseTheLiveModelWithoutGrantingFittingAccess() {
        val known = mapOf(
            AirPodsModel.AIRPODS_PRO_2_LIGHTNING to 0x2014,
            AirPodsModel.AIRPODS_PRO_2_USBC to 0x2024,
            AirPodsModel.AIRPODS_4_ANC to 0x201b,
        )
        for (model in AirPodsModel.entries) {
            for (number in AirPodsSpecs.getSpec(model).modelNumbers) {
                val state = live.copy(liveFirmwareMetadata = pro2.copy(model = model, modelNumber = number))
                val target = state.savedDiagnosticsTarget(address)
                if (model == AirPodsModel.AIRPODS_PRO_3) {
                    assertTrue(requireNotNull(target).supportsVentEstimate)
                    assertEquals(state.hearingBackupPair(address), target.pair)
                    val unsupported = pro2.copy(model = model, modelNumber = number, version1 = "8A300")
                    assertNull(state.copy(liveFirmwareMetadata = unsupported).savedDiagnosticsTarget(address))
                } else {
                    assertEquals(number, known[model], target?.product)
                    assertFalse(target?.supportsVentEstimate == true)
                    assertNull(state.hearingBackupPair(address))
                }
            }
        }
    }

    @Test fun savedResultCannotCrossASessionRoleOrPairChange() {
        val original = requireNotNull(live.savedDiagnosticsTarget(address))
        for (state in listOf(
            live.copy(controlSession = 0), live.copy(liveFirmwareMetadata = null),
            live.copy(budRoleRaw = emptyList()), live.copy(budRoleRaw = listOf(3)), live.copy(stemPrimarySwitching = true),
            live.copy(liveFirmwareMetadata = pro2.copy(modelNumber = "A3056")),
            live.copy(liveFirmwareMetadata = pro2.copy(rightSerialNumber = "")),
        )) assertNull(state.savedDiagnosticsTarget(address))
        for (state in listOf(
            live.copy(controlSession = 2), live.copy(budRoleRaw = listOf(2)),
            live.copy(stemOwnerGeneration = 1), live.copy(stemPrimaryGeneration = 2),
            live.copy(liveFirmwareMetadata = pro2.copy(rightSerialNumber = "replacement")),
        )) assertNotEquals(original, state.savedDiagnosticsTarget(address))
        assertNotEquals(original, live.savedDiagnosticsTarget("02:00:00:00:00:32"))
    }
}
