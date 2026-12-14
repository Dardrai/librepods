/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.services

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareEndpointRecord
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateHistory
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdatePhase
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.FirmwareAsset
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import me.kavishdevar.librepods.core.devices.FirmwareCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class FirmwareUpdateNotificationsTest {
    private val asset = FirmwareAsset("A3064", "9B47", "", 0, "", null)
    private val address = MacAddress("00:11:22:33:44:55")

    @Test fun noticesFollowTheMatchedCaseEvenIfThePrimaryAlreadyRunsTheCatalogVersion() {
        val old = FirmwareEndpointRecord(active = "8B41", fresh = true)
        for (family in FirmwareFamily.entries) {
            val result = FirmwareCheck.NoNewer("9B47", asset.copy(catalogId = family.catalogId))
            val primary = family.budModels.first()
            assertTrue(result.shouldAnnounce(primary, mapOf(family.caseModel to old)))
            assertFalse(result.shouldAnnounce(primary, mapOf(family.caseModel to old.copy(fresh = false))))
            val other = FirmwareFamily.entries.first { it != family }
            assertFalse(result.shouldAnnounce(primary, mapOf(other.caseModel to old)))
        }
    }

    @Test fun caseUpdateRequiresAFreshOlderReadingAndSkipsAnAcceptedUpdate() {
        val result = FirmwareCheck.NoNewer("9B47", asset)
        val older = FirmwareEndpointRecord(active = "8B41", fresh = true)
        assertTrue(result.shouldAnnounce("A3063", mapOf("A3122" to older)))
        assertFalse(result.shouldAnnounce("A3063", mapOf("A3122" to older.copy(fresh = false))))
        assertFalse(result.shouldAnnounce("A3063", mapOf("A3122" to
            older.copy(target = "9B47", phase = FirmwareUpdatePhase.APPLYING))))
        assertFalse(result.shouldAnnounce("A3063", mapOf("A3122" to older.copy(active = "9B47"))))
        assertTrue(FirmwareCheck.Available("8B34", asset).shouldAnnounce("A3063", emptyMap()))
        assertFalse(FirmwareCheck.Available("8B34", asset).shouldAnnounce("A3063", mapOf("A3063" to
            older.copy(active = "9B47"))))
    }

    @Test fun checksAfterLiveInformationThenThrottlesRetriesAndAnnouncesEachBuildOnce() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(true)
        val device = mock(AppleDevice::class.java)
        val aacp = mock(AACPManager::class.java)
        val socket = mock(BluetoothSocket::class.java)
        val connection = MutableStateFlow(ConnectionState.CONNECTED)
        val state = MutableStateFlow(AppleState())
        val metadata = AppleMetadata(model = AirPodsModel.AIRPODS_PRO_3, modelName = "AirPods Pro 3",
            modelNumber = "A3063", version3 = "8B34")
        val history = FirmwareUpdateHistory(app, address.value)
        `when`(device.macAddress).thenReturn(address)
        `when`(device.connectionState).thenReturn(connection)
        `when`(device.state).thenReturn(state)
        `when`(device.aacp).thenReturn(aacp)
        `when`(aacp.firmwareHistory).thenReturn(history)
        `when`(aacp.captureAudioSocket()).thenReturn(socket)
        `when`(aacp.ownsAudioSocket(socket)).thenReturn(true)
        var checks = 0
        val notifications = FirmwareUpdateNotifications(app, check = {
            assertEquals("8B34", it.publicFirmware)
            when (++checks) {
                1 -> FirmwareCheck.Unavailable
                2, 3 -> FirmwareCheck.Available("8B34", asset)
                else -> FirmwareCheck.Available("8B34", asset.copy(build = "9B48"))
            }
        }, now = { testScheduler.currentTime })
        notifications.createChannel()
        backgroundScope.launch { notifications.observe(device) { true } }

        runCurrent()
        assertEquals(0, checks)
        shadowOf(manager).setNotificationsEnabled(false)
        state.value = AppleState(liveFirmwareMetadata = metadata)
        runCurrent()
        assertEquals(0, checks)
        shadowOf(manager).setNotificationsEnabled(true)
        advanceTimeBy(TimeUnit.MINUTES.toMillis(15))
        runCurrent()
        assertEquals(1, checks)
        assertTrue(manager.activeNotifications.isEmpty())
        advanceTimeBy(TimeUnit.MINUTES.toMillis(15))
        runCurrent()
        assertEquals(2, checks)
        val first = manager.activeNotifications.single()
        assertEquals(address, FirmwareUpdateNotifications.destination(shadowOf(first.notification.contentIntent).savedIntent))
        manager.cancel(first.tag, first.id)

        connection.value = ConnectionState.DISCONNECTED
        runCurrent()
        connection.value = ConnectionState.CONNECTED
        runCurrent()
        assertEquals(2, checks)
        advanceTimeBy(TimeUnit.DAYS.toMillis(1))
        runCurrent()
        assertEquals(3, checks)
        assertTrue(manager.activeNotifications.isEmpty())

        advanceTimeBy(TimeUnit.DAYS.toMillis(1))
        runCurrent()
        assertEquals(4, checks)
        assertTrue(manager.activeNotifications.single().notification.extras.getCharSequence("android.text")!!.contains("9B48"))
    }
}
