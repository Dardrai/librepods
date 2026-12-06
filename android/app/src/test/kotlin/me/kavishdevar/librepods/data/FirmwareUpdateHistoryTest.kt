/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.data

import android.app.Application
import android.content.Context
import me.kavishdevar.librepods.core.bluetooth.aacp.CaseInfoReport
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareEndpointUpdate
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateHistory
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdatePhase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class FirmwareUpdateHistoryTest {
    private val context = RuntimeEnvironment.getApplication().also {
        it.getSharedPreferences("firmware-update-history", Context.MODE_PRIVATE).edit().clear().commit()
    }
    private val address = "A0:B0:C0:D0:E0:F0"
    private val case = FirmwareEndpointUpdate(1, "A3122", "9A348", null, FirmwareUpdatePhase.DISCOVERED)
    private val latestCaseInfo = CaseInfoReport(76, 0x000c3202u, 1, 0, 0x02005a1fuL, 0u, "0")

    @Test fun caseApplyAndBudVersionCannotConfirmCaseUntilFreshCaseRead() {
        val history = FirmwareUpdateHistory(context, address)
        history.observe(case)
        history.observe(case.copy(phase = FirmwareUpdatePhase.ACCEPTED), "9B47")
        history.observe(case.copy(endpointId = 0, model = "A3063", active = "9B47", phase = FirmwareUpdatePhase.UP_TO_DATE), "9B47")
        assertTrue(history.hasPendingVerification)
        val restored = FirmwareUpdateHistory(context, address.lowercase())
        val savedCase = restored.endpoints.value.getValue("A3122")
        assertEquals("9A348", savedCase.active)
        assertEquals(FirmwareUpdatePhase.ACCEPTED, savedCase.phase)
        assertFalse(savedCase.fresh)
        assertFalse(savedCase.confirmed)
        assertTrue(restored.endpoints.value.getValue("A3063").confirmed)
        assertTrue(FirmwareUpdateHistory(context, "A0:B0:C0:D0:E0:F2").endpoints.value.isEmpty())
        restored.observeCase(latestCaseInfo.copy(version = 0x15005a0cuL))
        assertTrue(restored.hasPendingVerification)
        restored.observeCase(latestCaseInfo)
        assertTrue(restored.endpoints.value.getValue("A3122").confirmed)
        assertFalse(restored.hasPendingVerification)
    }

    @Test fun uarpIsAuthoritativeAndOnlyRecognizedCaseInfoCounts() {
        val history = FirmwareUpdateHistory(context, address)
        history.observeCase(latestCaseInfo.copy(product = 1u))
        history.observeCase(latestCaseInfo.copy(version = 0x1234uL))
        assertTrue(history.endpoints.value.isEmpty())
        history.observe(case.copy(active = "10A12"))
        history.observeCase(latestCaseInfo)
        assertEquals("10A12", history.endpoints.value.getValue("A3122").active)
        history.disconnected()
        assertFalse(history.endpoints.value.getValue("A3122").fresh)
        history.observeCase(latestCaseInfo)
        assertEquals("9B47", history.endpoints.value.getValue("A3122").active)
        history.observeCase(latestCaseInfo.copy(version = 0x1234uL))
        assertFalse(history.endpoints.value.getValue("A3122").fresh)
        assertEquals("9B47", history.endpoints.value.getValue("A3122").active)
    }

    @Test fun caseRebootAllowsNewVersionFromPrimaryWhileBudsRemainFresh() {
        val history = FirmwareUpdateHistory(context, address)
        history.observe(case.copy(model = "A3063", active = "9B47"))
        history.observe(case.copy(active = "8B41"))
        history.observeCase(latestCaseInfo)
        assertEquals("8B41", history.endpoints.value.getValue("A3122").active)
        history.caseRouteEnded()
        assertTrue(history.endpoints.value.getValue("A3063").fresh)
        assertFalse(history.endpoints.value.getValue("A3122").fresh)
        history.observeCase(latestCaseInfo)
        assertEquals("9B47", history.endpoints.value.getValue("A3122").active)
        assertTrue(history.endpoints.value.getValue("A3122").fresh)
    }

    @Test fun unknownDirectCaseVersionLeavesThePreviousBuildStaleUntilANewReading() {
        val history = FirmwareUpdateHistory(context, address)
        history.observeCase(latestCaseInfo)
        val unknown = case.copy(active = null)
        history.observe(unknown)
        history.observeCase(latestCaseInfo)
        history.versionSessionEnded()
        history.observeCase(latestCaseInfo)

        val lastKnown = history.endpoints.value.getValue("A3122")
        assertEquals("9B47", lastKnown.active)
        assertFalse(lastKnown.fresh)

        history.observe(case.copy(active = "10A123"))
        val latest = history.endpoints.value.getValue("A3122")
        assertEquals("10A123", latest.active)
        assertTrue(latest.fresh)
    }

    @Test fun forwardedVersionCanProvideTheFirstKnownBuildAfterTheDirectReaderEnds() {
        val history = FirmwareUpdateHistory(context, address)
        history.observe(case.copy(active = null))
        history.versionSessionEnded()
        history.observeCase(latestCaseInfo)
        assertEquals("9B47", history.endpoints.value.getValue("A3122").active)
        assertTrue(history.endpoints.value.getValue("A3122").fresh)
    }

    @Test fun forwardedVersionAfterReaderFinishesCanAdvanceButCannotRollBackDirectReading() {
        val history = FirmwareUpdateHistory(context, address)
        history.observe(case.copy(active = "8B41"))
        history.versionSessionEnded()
        history.observeCase(latestCaseInfo)
        assertEquals("9B47", history.endpoints.value.getValue("A3122").active)
        history.observeCase(latestCaseInfo.copy(version = 0x15005a0cuL))
        history.observeCase(latestCaseInfo.copy(version = 0x1234uL))
        val record = history.endpoints.value.getValue("A3122")
        assertEquals("9B47", record.active)
        assertTrue(record.fresh)
    }

    @Test fun olderForwardedCaseVersionCannotEraseConfirmationAfterReconnectOrRestart() {
        val history = FirmwareUpdateHistory(context, address)
        history.observe(case.copy(active = "9B47", phase = FirmwareUpdatePhase.UP_TO_DATE), "9B47")
        history.disconnected()
        val restored = FirmwareUpdateHistory(context, address)
        val older = latestCaseInfo.copy(version = 0x15005a0cuL)

        for (reader in listOf(history, restored)) {
            reader.observeCase(older)
            val saved = reader.endpoints.value.getValue("A3122")
            assertEquals("9B47", saved.active)
            assertTrue(saved.confirmed)
            assertFalse(saved.fresh)
        }

        restored.observeCase(latestCaseInfo)
        assertTrue(restored.endpoints.value.getValue("A3122").fresh)
        restored.observe(case)
        val replacement = restored.endpoints.value.getValue("A3122")
        assertEquals("9A348", replacement.active)
        assertTrue(replacement.fresh)
        assertFalse(replacement.confirmed)
        assertNull(replacement.target)
    }

    @Test fun applyingAndWaitingForCaseInstallRequireAnotherVersionRead() {
        val history = FirmwareUpdateHistory(context, address)
        for ((phase, flags) in listOf(FirmwareUpdatePhase.APPLYING to null,
            FirmwareUpdatePhase.ACCEPTED to 1, FirmwareUpdatePhase.DEFERRED to 6)) {
            history.observe(case)
            assertTrue(history.endpoints.value.getValue("A3122").fresh)
            history.observe(case.copy(phase = phase, flags = flags), "9B47")
            val pending = history.endpoints.value.getValue("A3122")
            assertFalse(pending.fresh)
            assertEquals("9B47", pending.target)
        }
    }

    @Test fun newerInstalledBuildSupersedesPendingAttemptAcrossRestart() {
        val history = FirmwareUpdateHistory(context, address)
        history.observe(case.copy(phase = FirmwareUpdatePhase.ACCEPTED), "9B47")
        history.observe(case.copy(active = "9A348"))
        assertTrue(history.hasPendingVerification)
        history.observe(case.copy(active = "10A1"))
        val restored = FirmwareUpdateHistory(context, address)
        assertFalse(restored.hasPendingVerification)
        val record = restored.endpoints.value.getValue("A3122")
        assertEquals("10A1", record.active)
        assertNull(record.target)
        assertEquals(FirmwareUpdatePhase.DISCOVERED, record.phase)
    }

    @Test fun interruptedAndStagedRemainDistinctFromRunning() {
        val history = FirmwareUpdateHistory(context, address)
        history.observe(case.copy(staged = "9B47"))
        history.observe(case.copy(phase = FirmwareUpdatePhase.TRANSFERRING), "9B47")
        val restored = FirmwareUpdateHistory(context, address)
        assertTrue(restored.endpoints.value.getValue("A3122").interrupted)
        restored.observe(case.copy(endpointId = 2, staged = "9B47"))
        assertFalse(restored.endpoints.value.getValue("A3122").confirmed)
        restored.observe(case.copy(endpointId = 2, active = "9B47"))
        val current = restored.endpoints.value.getValue("A3122")
        assertEquals("9B47", current.active)
        assertNull(current.staged)
        assertFalse(current.interrupted)
        assertTrue(current.confirmed)
    }

    @Test fun noHistoryForPlaceholderPeerOrUnknownModel() {
        for (invalid in listOf("", "not an address", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "02:00:00:00:00:00")) {
            val history = FirmwareUpdateHistory(context, invalid)
            history.observe(case)
            history.observeCase(latestCaseInfo)
            assertTrue(history.endpoints.value.isEmpty())
        }
        val history = FirmwareUpdateHistory(context, address)
        history.observe(case.copy(model = "A9999"))
        assertTrue(history.endpoints.value.isEmpty())
    }
}
