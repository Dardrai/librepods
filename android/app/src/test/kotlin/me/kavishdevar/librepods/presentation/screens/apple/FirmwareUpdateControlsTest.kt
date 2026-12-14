/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareEndpointRecord
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareEndpointUpdate
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOperation
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdatePhase
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateProgress
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.FirmwareFailure
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import me.kavishdevar.librepods.core.devices.FirmwareFailureReason
import me.kavishdevar.librepods.core.devices.FirmwareStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareUpdateControlsTest {
    @Test fun statusUsesBothBudsAndThePairedCaseAndRequiresFreshReports() {
        for (family in FirmwareFamily.entries) {
            val full = FirmwareUpdateProgress("9B47", caseOnly = false, family = family)
            val buds = family.budModels.associateWith { current }
            val device = buds + (family.caseModel to current)
            val other = FirmwareFamily.entries.first { it != family }
            val oldCase = current.copy(active = "8B41")
            assertFalse(device.needsFirmware("9B47", true, family = family))
            assertTrue((buds + (family.caseModel to oldCase)).needsFirmware("9B47", true, family = family))
            assertFalse((buds + (other.budModels.first() to oldCase)).needsFirmware("9B47", false, family = family))
            assertTrue((device + (family.budModels.last() to oldCase)).needsFirmware("9B47", false, family = family))
            assertEquals(R.string.firmware_all_confirmed, firmwareUpdateGuide(FirmwareOperation.IDLE, full, device))
            assertNull(firmwareUpdateGuide(FirmwareOperation.IDLE, full, device, other))
            assertNull(firmwareUpdateGuide(FirmwareOperation.IDLE, full, buds + (other.caseModel to current)))
            val case = full.copy(caseOnly = true)
            assertNull(firmwareUpdateGuide(FirmwareOperation.IDLE, case, mapOf(family.caseModel to current.copy(fresh = false))))
            assertEquals(R.string.firmware_case_confirmed, firmwareUpdateGuide(FirmwareOperation.IDLE, case, device))
        }
    }

    private val current = FirmwareEndpointRecord(active = "9B47", fresh = true)
    private val currentBuds = mapOf("A3064" to current, "A3063" to current)
    private val caseOnly = FirmwareUpdateProgress("9B47", caseOnly = true)

    @Test fun currentBudsOfferOnlyTheCaseWhenItsVersionIsOldOrMissing() {
        assertFalse(currentBuds.needsFirmware("9B47", caseOnly = false))
        assertTrue(currentBuds.needsFirmware("9B47", caseOnly = true))
        assertTrue((currentBuds + ("A3122" to current.copy(active = "8B41"))).needsFirmware("9B47", caseOnly = true))
    }

    @Test fun eachBudCountsEvenWhenThePrimaryAlreadyRunsANewerBuild() {
        val newerPrimary = mapOf("A3064" to current.copy(active = "9B100"))
        assertFalse(newerPrimary.needsFirmware("9B47", caseOnly = false))
        assertTrue((newerPrimary + ("A3063" to current.copy(active = "8B34"))).needsFirmware("9B47", caseOnly = false))
        assertFalse((newerPrimary + ("A3063" to current)).needsFirmware("9B47", caseOnly = false))
        assertFalse(mapOf("A3122" to current.copy(active = "10A1")).needsFirmware("9B47", caseOnly = true))
        assertFalse(mapOf("A3122" to current.copy(fresh = false)).needsFirmware("9B47", caseOnly = true))
        assertTrue(mapOf("A3122" to current.copy(active = "8B41", fresh = false)).needsFirmware("9B47", caseOnly = true))
        assertFalse(currentBuds.mapValues { it.value.copy(fresh = false) }.needsFirmware("9B47", caseOnly = false))
    }

    @Test fun firstCatalogCheckWaitsForThePrimaryVersionItRequested() = runTest {
        val metadata = AppleMetadata(model = AirPodsModel.AIRPODS_PRO_3, modelNumber = "A3064")
        val readings = MutableStateFlow(mapOf("A3064" to current.copy(active = "8B34", fresh = false)))
        val installed = metadataForFirmwareCheck(metadata, readings) {
            launch {
                readings.value = readings.value + ("A3063" to current.copy(active = "9B46"))
                delay(500)
                readings.value = readings.value + ("A3064" to current)
            }
            true
        }
        assertEquals("9B47", installed.publicFirmware)
    }

    @Test fun pendingCaseCanOnlyBeRetriedExplicitlyAfterFreshReadback() {
        val accepted = FirmwareEndpointRecord(active = "8B41", target = "9B47", phase = FirmwareUpdatePhase.ACCEPTED)
        val records = currentBuds + ("A3122" to accepted)
        val reread = records + ("A3122" to accepted.copy(fresh = true))
        assertFalse(records.needsFirmware("9B47", caseOnly = true))
        assertFalse(records.needsFirmware("9B47", caseOnly = true, explicitCaseRetry = true))
        assertFalse(reread.needsFirmware("9B47", caseOnly = true))
        assertTrue(reread.needsFirmware("9B47", caseOnly = true, explicitCaseRetry = true))
        assertEquals(R.string.firmware_wait_for_install, firmwareUpdateGuide(FirmwareOperation.IDLE, null, records))
        assertEquals(R.string.firmware_version_still_old, firmwareUpdateGuide(FirmwareOperation.IDLE, null, reread))
        val confirmed = accepted.copy(active = "9B47", phase = FirmwareUpdatePhase.UP_TO_DATE, fresh = true)
        assertEquals(R.string.firmware_case_confirmed, firmwareUpdateGuide(FirmwareOperation.IDLE, null, mapOf("A3122" to confirmed)))
    }

    @Test fun closingTheLidIsStillOfferedUntilTheDiscoveredCaseStartsReading() {
        val discovered = FirmwareEndpointUpdate(2, "A3122", "8B41", null, FirmwareUpdatePhase.DISCOVERED)
        val waiting = caseOnly.copy(endpoints = mapOf("A3122" to discovered))
        assertEquals(R.string.firmware_wait_for_case, firmwareUpdateGuide(FirmwareOperation.SERVING, waiting, emptyMap()))
        assertEquals(R.string.firmware_wait_for_data, firmwareUpdateGuide(FirmwareOperation.SERVING,
            waiting.copy(resumeAttempts = 1), emptyMap()))
        for (operation in listOf(FirmwareOperation.DOWNLOADING, FirmwareOperation.CHECKING_SIGNING)) {
            assertEquals(R.string.firmware_reconnecting,
                firmwareUpdateGuide(operation, waiting.copy(resumeAttempts = 1), emptyMap()))
        }
        assertEquals(R.string.firmware_case_reading_package, firmwareUpdateGuide(FirmwareOperation.SERVING,
            waiting.copy(firmwareRangeSent = true), emptyMap()))
    }

    @Test fun newerCaseVersionClearsOldInstallInstructions() {
        val accepted = FirmwareEndpointUpdate(2, "A3122", "8B41", "9B47", FirmwareUpdatePhase.ACCEPTED)
        val progress = caseOnly.copy(endpoints = mapOf("A3122" to accepted))
        assertNull(firmwareUpdateGuide(FirmwareOperation.IDLE, progress, mapOf("A3122" to current.copy(active = "9B48"))))
    }

    @Test fun signingTicketRemainsVisibleEvenAfterSendingFirmware() {
        val ticket = FirmwareEndpointUpdate(2, "A3122", "8B41", null, FirmwareUpdatePhase.PERSONALIZING)
        val progress = caseOnly.copy(endpoints = mapOf("A3122" to ticket))
        assertEquals(R.string.firmware_getting_ticket, firmwareUpdateGuide(FirmwareOperation.SERVING, progress, emptyMap()))
        val receiving = progress.copy(firmwareDataSent = true, endpoints = mapOf(
            "A3122" to ticket.copy(firmwareDataSent = true, firmwareRangeSent = true),
        ))
        assertEquals(R.string.firmware_getting_ticket,
            firmwareUpdateGuide(FirmwareOperation.SERVING, receiving, emptyMap()))
        assertEquals(R.string.firmware_reconnecting,
            firmwareUpdateGuide(FirmwareOperation.INTERRUPTED, receiving.copy(reconnecting = true), emptyMap()))
    }

    @Test fun aCaseReadingHeadersHasNotStartedReceivingPayload() {
        val offered = caseOnly.copy(firmwareOfferAcknowledged = true)
        val headers = offered.copy(firmwareRangeSent = true)
        assertEquals(R.string.firmware_case_offer_accepted_can_close,
            firmwareUpdateGuide(FirmwareOperation.SERVING, offered, emptyMap()))
        assertEquals(R.string.firmware_case_reading_package,
            firmwareUpdateGuide(FirmwareOperation.SERVING, headers, emptyMap()))
        assertEquals(R.string.firmware_case_interrupted_at_headers,
            firmwareUpdateGuide(FirmwareOperation.INTERRUPTED, headers, emptyMap()))
        val restarting = headers.copy(endpoints = mapOf("A3122" to FirmwareEndpointUpdate(
            1, "A3122", "8B41", null, FirmwareUpdatePhase.INTERRUPTED, firmwareRangeSent = true)))
        assertEquals(R.string.firmware_case_rechecking,
            firmwareUpdateGuide(FirmwareOperation.SERVING, restarting, emptyMap()))
    }

    @Test fun signingErrorsHaveStageSpecificGuidance() {
        val offline = FirmwareFailure(FirmwareStage.SIGNING_CHECK, FirmwareFailureReason.IO)
        assertEquals(R.string.firmware_checking_signing,
            firmwareUpdateGuide(FirmwareOperation.CHECKING_SIGNING, caseOnly, emptyMap()))
        assertEquals(R.string.firmware_signing_check_failed,
            firmwareUpdateGuide(FirmwareOperation.UNAVAILABLE, caseOnly.copy(signingFailure = offline), emptyMap()))
        assertEquals(R.string.firmware_signing_ticket_failed, firmwareUpdateGuide(FirmwareOperation.IDLE,
            caseOnly.copy(signingFailure = offline.copy(stage = FirmwareStage.SIGNING)), emptyMap()))
    }

    @Test fun staleCaseHistoryCannotTurnAnEarlyInterruptionIntoAnAcceptedInstall() {
        val previous = current.copy(active = "8B41", target = "9B47", phase = FirmwareUpdatePhase.ACCEPTED, fresh = false)
        assertEquals(R.string.firmware_interrupted_before_data,
            firmwareUpdateGuide(FirmwareOperation.INTERRUPTED, caseOnly, mapOf("A3122" to previous)))
    }

    @Test fun caseApplyReplyCallsForReadbackAndOnlyAFreshActiveVersionConfirmsIt() {
        val deferred = FirmwareEndpointUpdate(2, "A3122", "8B41", "9B47", FirmwareUpdatePhase.DEFERRED, flags = 6)
        val progress = caseOnly.copy(endpoints = mapOf("A3122" to deferred))
        assertEquals(R.string.firmware_wait_for_install,
            firmwareUpdateGuide(FirmwareOperation.IDLE, progress, mapOf("A3122" to current.copy(fresh = false))))
        assertEquals(R.string.firmware_case_confirmed,
            firmwareUpdateGuide(FirmwareOperation.IDLE, progress, mapOf("A3122" to current)))
    }

    @Test fun oneApplyReplyDoesNotImplyAllThreeComponentsAnswered() {
        val accepted = FirmwareEndpointUpdate(0, "A3064", "8B34", "9B47", FirmwareUpdatePhase.ACCEPTED)
        val full = caseOnly.copy(caseOnly = false, firmwareDataSent = true, endpoints = mapOf("A3064" to accepted))
        assertEquals(R.string.firmware_partial_update, firmwareUpdateGuide(FirmwareOperation.IDLE, full, currentBuds))
        assertEquals(R.string.firmware_all_confirmed,
            firmwareUpdateGuide(FirmwareOperation.IDLE, full, currentBuds + ("A3122" to current)))
    }
}
