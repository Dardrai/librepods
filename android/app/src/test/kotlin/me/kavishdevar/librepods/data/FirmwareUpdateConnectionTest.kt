/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.data

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.time.Duration
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareEndpointUpdate
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOperation
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOffer
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateController
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateHistory
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdatePhase
import me.kavishdevar.librepods.core.devices.FirmwareAsset
import me.kavishdevar.librepods.core.devices.FirmwareFailure
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import me.kavishdevar.librepods.core.devices.FirmwareFailureReason
import me.kavishdevar.librepods.core.devices.FirmwareStage
import me.kavishdevar.librepods.core.devices.VerifiedFirmwareImage
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class FirmwareUpdateConnectionTest {
    private val pending = ArrayDeque<Runnable>()
    private val scope = CoroutineScope(Job() + object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
    })
    private val pair = mock(BluetoothDevice::class.java)
    private val history = FirmwareUpdateHistory(RuntimeEnvironment.getApplication(), "00:11:22:33:44:55")
    private val writes = mutableListOf<ByteArray>()
    private val controller = FirmwareUpdateController(history, { _, packet, validate ->
        validate()
        writes.add(packet)
    }, resumeDevice = pair, preflightSigning = { null })
    private val asset = FirmwareAsset("A3064", "9B47", "", 0, "", null)

    private fun offerFor(family: FirmwareFamily) = mock(FirmwareOffer::class.java).also {
        Mockito.`when`(it.family).thenReturn(family)
        Mockito.`when`(it.hasCaseImages).thenReturn(true)
    }

    @Test fun caseDownloadRequiresTheLiveFamilyAndCannotResumeOnAnotherVariant() {
        var family = FirmwareFamily.AIRPODS_5_WCC
        val tested = FirmwareUpdateController(history, { _, _, guard -> guard(); true }, resumeDevice = pair,
            connectedFamily = { family }, preflightSigning = { error("No Pro 3 preflight for this case") })
        val original = socket()
        try {
            assertFalse(tested.begin(original, asset, scope))
            val matching = asset.copy(catalogId = family.catalogId)
            assertFalse(tested.begin(original, matching, scope, completedModels = setOf("A3059")))
            assertTrue(tested.begin(original, matching, scope, caseOnly = true))
            assertEquals(FirmwareOperation.DOWNLOADING, tested.operation.value)
            assertEquals(family, tested.progress.value?.family)
            tested.disconnected(temporary = true)
            family = FirmwareFamily.AIRPODS_4_ANC
            assertFalse(tested.resume(socket(), scope))
            family = FirmwareFamily.AIRPODS_5_WCC
            assertTrue(tested.resume(socket(), scope))
        } finally { tested.disconnected() }
    }

    @Test fun liveIdentityReplacesCachedDiscoveryAndRetiresOnlyIncompatibleResume() {
        var family: FirmwareFamily? = FirmwareFamily.PRO_3
        val tested = FirmwareUpdateController(history, { _, _, guard -> guard(); true }, resumeDevice = pair,
            connectedFamily = { family })
        val first = socket()
        try {
            assertTrue(tested.begin(first, null, scope))
            family = FirmwareFamily.AIRPODS_4
            tested.identityReported()
            assertTrue(tested.begin(first, null, scope))
            assertTrue(tested.begin(first, asset.copy(catalogId = "A3053"), scope, caseOnly = true))
            tested.disconnected(temporary = true)
            tested.identityReported()
            assertTrue(tested.progress.value!!.reconnecting)
            family = FirmwareFamily.AIRPODS_5
            tested.identityReported()
            assertNull(tested.progress.value)
            val second = socket()
            assertFalse(tested.resume(second, scope))
            assertTrue(tested.begin(second, null, scope))
            family = null
            tested.identityReported()
            assertFalse(tested.begin(second, null, scope))
        } finally { tested.disconnected() }
    }

    @Test fun matchingBuildFromAnotherCatalogCannotBePromotedToInstall() {
        val image = mock(VerifiedFirmwareImage::class.java)
        val other = offerFor(FirmwareFamily.AIRPODS_4)
        Mockito.`when`(image.offer).thenReturn(other)
        val tested = FirmwareUpdateController(history, { _, _, guard -> guard(); true },
            download = { _, _ -> image }, connectedFamily = { FirmwareFamily.AIRPODS_5 },
            preflightSigning = { error("No signing on this model") })
        try {
            assertTrue(tested.begin(socket(), asset.copy(catalogId = "A3532"), scope, caseOnly = true))
            drain()
            assertEquals(FirmwareOperation.UNAVAILABLE, tested.operation.value)
            assertFalse(requireNotNull(tested.progress.value).firmwareDataSent)
        } finally { tested.disconnected() }
    }

    private fun socket(device: BluetoothDevice = pair) = mock(BluetoothSocket::class.java).also {
        Mockito.`when`(it.remoteDevice).thenReturn(device)
    }

    private fun drain() { while (pending.isNotEmpty()) pending.removeFirst().run() }

    @After fun close() {
        controller.disconnected()
        scope.cancel()
        drain()
    }

    @Test fun caseOnlyResumesOnNewSocketToOriginalPairAtMostThreeTimes() {
        var current = socket()
        assertTrue(controller.begin(current, asset, scope, caseOnly = true))
        repeat(3) { count ->
            controller.disconnected(temporary = true)
            assertTrue(controller.progress.value!!.reconnecting)
            assertFalse(controller.releaseReadOnly())
            assertFalse(controller.refreshVersions(current, scope))
            assertFalse(controller.begin(current, null, scope))
            assertFalse(controller.begin(socket(mock(BluetoothDevice::class.java)), null, scope))
            current = socket()
            assertTrue(controller.begin(current, null, scope))
            val progress = controller.progress.value!!
            assertEquals(count + 1, progress.resumeAttempts)
            assertTrue(progress.caseOnly)
            assertEquals("9B47", progress.build)
            assertFalse(progress.reconnecting)
            assertEquals(FirmwareOperation.CHECKING_SIGNING, controller.operation.value)
        }
        controller.disconnected(temporary = true)
        assertFalse(controller.progress.value!!.reconnecting)
        assertTrue(controller.begin(socket(), null, scope))
        assertTrue(controller.releaseReadOnly())
        assertEquals(FirmwareOperation.INTERRUPTED, controller.operation.value)
    }

    @Test fun temporaryDisconnectReusesVerifiedImageOnlyForOriginalRequestAndPair() {
        val image = mock(VerifiedFirmwareImage::class.java)
        val offer = offerFor(FirmwareFamily.PRO_3)
        Mockito.`when`(image.offer).thenReturn(offer)
        var downloads = 0
        var signingChecks = 0
        val tested = FirmwareUpdateController(history, { _, _, guard -> guard(); true }, resumeDevice = pair,
            download = { _, _ -> downloads++; image.takeIf { downloads == 1 } },
            preflightSigning = { signingChecks++; null })
        try {
            assertTrue(tested.begin(socket(), asset, scope, caseOnly = true))
            drain()
            assertEquals(FirmwareOperation.SERVING, tested.operation.value)
            tested.disconnected(temporary = true)
            // The tester can lose a replacement socket before its settings handshake reaches resume().
            tested.disconnected(temporary = true)
            assertFalse(tested.resume(socket(mock(BluetoothDevice::class.java)), scope))
            assertTrue(tested.resume(socket(), scope))
            drain()
            assertEquals(1, downloads)
            assertEquals(1, signingChecks)
            assertEquals(FirmwareOperation.SERVING, tested.operation.value)
            tested.disconnected()
            assertFalse(tested.resume(socket(), scope))
            assertTrue(tested.begin(socket(), asset, scope, caseOnly = true))
            drain()
            assertEquals(2, downloads)
            assertEquals(2, signingChecks)
            assertEquals(FirmwareOperation.UNAVAILABLE, tested.operation.value)
        } finally {
            tested.disconnected()
        }
    }

    @Test fun caseSigningCheckStopsBeforeDownloadOrOfferWhenAppleIsUnreachable() {
        val failure = FirmwareFailure(FirmwareStage.SIGNING_CHECK, FirmwareFailureReason.IO)
        val failures = mutableListOf<FirmwareFailure>()
        val sent = mutableListOf<ByteArray>()
        val tested = FirmwareUpdateController(history, { _, packet, guard -> guard(); sent.add(packet) },
            onFailure = failures::add, resumeDevice = pair, preflightSigning = { failure },
            download = { _, _ -> error("download should wait for signing preflight") })
        try {
            assertTrue(tested.begin(socket(), asset, scope, caseOnly = true))
            assertEquals(FirmwareOperation.CHECKING_SIGNING, tested.operation.value)
            drain()
            assertEquals(listOf(failure), failures)
            assertEquals(failure, tested.progress.value!!.signingFailure)
            assertEquals(FirmwareOperation.UNAVAILABLE, tested.operation.value)
            assertTrue(sent.all { it[4].toInt() == 0x22 || it[9].toInt() == 0 })
        } finally {
            tested.disconnected()
        }
    }

    @Test fun pendingCaseRequiresAnExplicitRetryAfterFreshReadback() {
        val case = FirmwareEndpointUpdate(1, "A3122", "8B41", "9B47", FirmwareUpdatePhase.DISCOVERED)
        history.observe(case)
        history.observe(case.copy(phase = FirmwareUpdatePhase.ACCEPTED, flags = 1), asset.build)
        val current = socket()
        assertFalse(controller.begin(current, asset, scope, caseOnly = true))
        assertFalse(controller.begin(current, asset, scope, caseOnly = true, explicitCaseRetry = true))
        history.observe(case)
        assertFalse(controller.begin(current, asset, scope, caseOnly = true))
        assertTrue(controller.begin(current, asset, scope, caseOnly = true, explicitCaseRetry = true))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun activeTransferAndRetainedImageShareOneDeadlineAcrossReconnect() = runTest {
        val image = mock(VerifiedFirmwareImage::class.java)
        val offer = offerFor(FirmwareFamily.PRO_3)
        Mockito.`when`(image.offer).thenReturn(offer)
        var downloads = 0
        val tested = FirmwareUpdateController(history, { _, _, guard -> guard(); true }, resumeDevice = pair,
            download = { _, _ -> downloads++; image }, preflightSigning = { null })
        val reachable = byteArrayOf(4, 0, 4, 0, 0x4f, 0, 8, 0, 0, 0x17, 0, 2, 0, 1, 0, 1)
        val unreachable = reachable.copyOf().apply { this[9] = 0x19 }
        var current = socket()
        try {
            assertTrue(tested.begin(current, asset, backgroundScope, caseOnly = true))
            runCurrent()
            repeat(15) { tick ->
                assertEquals(FirmwareOperation.SERVING, tested.operation.value)
                if (tick == 14) {
                    tested.disconnected(temporary = true)
                    current = socket()
                    assertTrue(tested.resume(current, backgroundScope))
                    runCurrent()
                }
                ShadowSystemClock.advanceBy(Duration.ofMinutes(4))
                tested.feed(current, reachable)
                tested.feed(current, unreachable)
                advanceTimeBy(1_000)
                runCurrent()
            }
            assertEquals(1, downloads)
            assertEquals(FirmwareOperation.INTERRUPTED, tested.operation.value)
            tested.disconnected(temporary = true)
            assertFalse(tested.resume(socket(), backgroundScope))
        } finally {
            tested.disconnected()
        }
    }

    @Test fun deliberateDisconnectSwitchAndExpiryInvalidatePendingAuthorization() {
        for (cause in listOf("disconnect", "switch", "expiry")) {
            assertTrue(controller.begin(socket(), asset, scope))
            controller.disconnected(temporary = true)
            when (cause) {
                "disconnect" -> controller.disconnected()
                "switch" -> controller.disallowResume()
                "expiry" -> ShadowSystemClock.advanceBy(Duration.ofMinutes(6))
            }
            assertTrue(controller.begin(socket(), null, scope))
            assertFalse(controller.progress.value!!.reconnecting)
            assertTrue(controller.releaseReadOnly())
        }
    }

    @Test fun versionReadsRefreshAnExistingDiscoveryAndCannotReplaceAnInstall() {
        val current = socket()
        assertTrue(controller.begin(current, null, scope))
        drain()
        val firstWrites = writes.map { it[4] }
        assertTrue(firstWrites.isNotEmpty())
        assertFalse(controller.refreshVersions(socket(), scope))
        writes.clear()
        assertTrue(controller.refreshVersions(current, scope))
        drain()
        assertEquals(firstWrites, writes.map { it[4] })

        assertTrue(controller.begin(current, asset, scope, caseOnly = true))
        assertFalse(controller.refreshVersions(current, scope))
        assertFalse(controller.releaseReadOnly())
        // A downstream route was announced. The next primary indication must reprobe on this socket.
        val reachable = byteArrayOf(4, 0, 4, 0, 0x4f, 0, 8, 0, 0, 0x17, 0, 2, 0, 1, 0, 1)
        controller.feed(current, reachable)
        writes.clear()
        assertNull(controller.capturePrimaryChange(socket()))
        assertTrue(writes.isEmpty())
        checkNotNull(controller.capturePrimaryChange(current)).invoke()
        assertTrue(writes.isNotEmpty())
        assertEquals(FirmwareOperation.CHECKING_SIGNING, controller.operation.value)
        assertTrue(controller.progress.value!!.caseOnly)
    }

    @Test fun queuedRoleChangeCannotResetReplacementDiscoveryEvenOnTheSameSocket() {
        val socket = socket()
        val reachable = byteArrayOf(4, 0, 4, 0, 0x4f, 0, 8, 0, 0, 0x17, 0, 2, 0, 1, 0, 1)
        assertTrue(controller.begin(socket, null, scope))
        drain()
        controller.feed(socket, reachable)
        val old = checkNotNull(controller.capturePrimaryChange(socket))
        assertTrue(controller.releaseReadOnly())
        assertTrue(controller.begin(socket, null, scope))
        drain()
        controller.feed(socket, reachable)
        writes.clear()
        old()
        assertTrue(writes.isEmpty())
        checkNotNull(controller.capturePrimaryChange(socket)).invoke()
        assertTrue(writes.isNotEmpty())
    }
}
