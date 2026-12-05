package me.kavishdevar.librepods.companion

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.services.CompanionHandoffHost
import me.kavishdevar.librepods.services.CompanionHolds
import me.kavishdevar.librepods.shizuku.BridgeState
import me.kavishdevar.librepods.shizuku.ShizukuAudioClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class, shadows = [PosixAtomicFileShadow::class])
class CompanionHoldStoreTest {
    @get:Rule val files = TemporaryFolder()
    private val first = "00:11:22:33:44:55"
    private val second = "00:11:22:33:44:66"

    @Test fun aReleasedPairRemainsHeldAfterRecreationAndOnlyItsExplicitClearIsRemoved() {
        val file = File(files.root, "holds")
        CompanionHoldStore(AtomicFile(file)).save(setOf(first, second))
        val restarted = CompanionHoldStore(AtomicFile(file))
        assertEquals(setOf(first, second), restarted.load())
        restarted.save(restarted.load() - first)
        assertEquals(setOf(second), CompanionHoldStore(AtomicFile(file)).load())
    }

    @Test fun anAtomicBackupIsRecoveredInsteadOfLosingTheHeldPair() {
        val file = File(files.root, "holds")
        CompanionHoldStore(AtomicFile(file)).save(setOf(first))
        assertTrue(file.renameTo(File(file.path + ".bak")))
        assertEquals(setOf(first), CompanionHoldStore(AtomicFile(file)).load())
    }

    @Test fun unknownOrOversizedStorageCannotBecomeAnEmptyHoldSet() {
        val file = File(files.root, "holds")
        for (text in listOf("{}", "[null]", "[\"invalid\"]", "[\"$first\",\"$first\"]", " ".repeat(4097))) {
            file.writeText(text)
            assertThrows(Exception::class.java) { CompanionHoldStore(AtomicFile(file)).load() }
        }
    }

    @Test fun aFailedWriteKeepsThePreviousPersistedChoice() {
        val file = File(files.root, "holds")
        CompanionHoldStore(AtomicFile(file)).save(setOf(first))
        val failing = spy(AtomicFile(file))
        doThrow(IOException("Write unavailable")).`when`(failing).startWrite()
        assertThrows(IOException::class.java) { CompanionHoldStore(failing).save(emptySet()) }
        assertEquals(setOf(first), CompanionHoldStore(AtomicFile(file)).load())
    }

    @Test fun onlyAVerifiedCurrentHandoffPersistsThePcHold() = runBlocking<Unit> {
        val store = CompanionHoldStore(AtomicFile(File(files.root, "holds")))
        val holds = CompanionHolds { store }.apply { restore() }
        val address = MacAddress(first)
        val device = mock(AppleDevice::class.java)
        val bluetooth = mock(BluetoothDevice::class.java)
        val context = mock(Context::class.java)
        val manager = mock(BluetoothManager::class.java)
        val adapter = mock(BluetoothAdapter::class.java)
        val audio = mock(AudioManager::class.java)
        val bridge = mock(ShizukuAudioClient::class.java)
        `when`(device.macAddress).thenReturn(address)
        `when`(device.state).thenReturn(MutableStateFlow(AppleState()))
        `when`(device.bluetoothDevice).thenReturn(bluetooth)
        `when`(device.aacp).thenReturn(mock(AACPManager::class.java))
        `when`(bluetooth.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        `when`(context.getSystemService(BluetoothManager::class.java)).thenReturn(manager)
        `when`(manager.adapter).thenReturn(adapter)
        `when`(adapter.isEnabled).thenReturn(true)
        `when`(context.getSystemService(AudioManager::class.java)).thenReturn(audio)
        `when`(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)).thenReturn(emptyArray<AudioDeviceInfo>())
        `when`(bridge.hasRootPrivileges).thenReturn(true)
        `when`(bridge.state).thenReturn(MutableStateFlow(BridgeState(connected = true)))
        val host = CompanionHandoffHost(context, { false }, MutableStateFlow(mapOf(address to device)), holds,
            bridge = { bridge }, calls = { error("No calls in this test") }, callActive = { false },
            microphoneActive = { false }, microphoneStarting = { false }, captureBlocked = { false },
            settingsRefreshActive = { false }, nearbyConnecting = { false }, gameController = { null },
            dongleInhibits = { false }, retireWearMedia = {}, isAudioConnected = { true },
            connectNearby = { _, _ -> false })
        var requested = true
        var cancelRelease = false
        var releaseSucceeds = false
        `when`(bridge.releaseNativePlayback(eq(first) ?: first, any<() -> Boolean>() ?: { false })).thenAnswer {
            assertFalse(holds.isHeld(address))
            assertTrue(host.operationActive(address))
            if (cancelRelease) requested = false
            releaseSucceeds
        }

        assertEquals("failed", host.companionOperation("release", first) { requested })
        assertTrue(store.load().isEmpty())
        releaseSucceeds = true
        cancelRelease = true
        assertEquals("failed", host.companionOperation("release", first) { requested })
        assertTrue(store.load().isEmpty())
        requested = true
        cancelRelease = false
        assertEquals("released", host.companionOperation("release", first) { requested })
        assertEquals(setOf(first), store.load())
    }
}

/** Android rename replaces the destination; the Windows JVM's File.renameTo does not. */
@Implements(AtomicFile::class)
class PosixAtomicFileShadow {
    companion object {
        @JvmStatic @Implementation
        fun rename(source: File, destination: File) {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
