package me.kavishdevar.librepods.services

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.presentation.overlays.IslandWindow
import me.kavishdevar.librepods.repository.AppDataRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyList
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContextImpl
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NearbyScanLifecycleTest {
    private val service = Robolectric.buildService(LibrePodsService::class.java).get()
    private val scanner = mock(BluetoothLeScanner::class.java)
    private val settings = MutableStateFlow(AppSettingsEntity())
    private val callbacks = mutableListOf<ScanCallback>()
    private val modes = mutableListOf<Int>()
    private val looper = shadowOf(Looper.getMainLooper())
    private val power = shadowOf(service.getSystemService(PowerManager::class.java))

    init {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        val manager = mock(BluetoothManager::class.java)
        val adapter = mock(BluetoothAdapter::class.java)
        `when`(manager.adapter).thenReturn(adapter)
        `when`(adapter.isEnabled).thenReturn(true)
        `when`(adapter.bluetoothLeScanner).thenReturn(scanner)
        Shadow.extract<ShadowContextImpl>(service.baseContext).setSystemService(Context.BLUETOOTH_SERVICE, manager)
        val repository = mock(AppDataRepository::class.java)
        `when`(repository.settings).thenReturn(settings)
        field("appDataRepository\$delegate").set(service, lazyOf(repository))
        bleScan().ready = true
        power.setIsInteractive(true)
        doAnswer {
            callbacks += it.getArgument<ScanCallback>(2)
            modes += it.getArgument<ScanSettings>(1).scanMode
            null
        }.`when`(scanner)
            .startScan(anyList(), any(ScanSettings::class.java), any(ScanCallback::class.java))
    }

    @After fun close() {
        bleScan().stopActive()
        (field("serviceScope").get(service) as CoroutineScope).cancel()
    }

    @Test fun aSettledWakeBoostsOnceAndRapidLockUnlockNeverRearmsTheWindow() {
        start()
        repeat(10) {
            screen(false)
            looper.idleFor(Duration.ofMillis(20))
            screen(true)
        }
        assertEquals(listOf(ScanSettings.SCAN_MODE_LOW_LATENCY, ScanSettings.SCAN_MODE_BALANCED), modes)
        start()
        looper.idleFor(Duration.ofMinutes(1))
        assertEquals(2, modes.size)
        screen(false)
        looper.idleFor(Duration.ofSeconds(11))
        screen(true)
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, modes.last())
        looper.idleFor(Duration.ofSeconds(10))
        assertEquals(ScanSettings.SCAN_MODE_BALANCED, modes.last())
    }

    @Test fun connectedAirPodsUseLowPowerAcrossWakeAndReturnToDiscoveryOnDisconnect() {
        start()
        bleScan().onAudioConnectionChanged(true)
        screen(false)
        screen(true)
        looper.idleFor(Duration.ofMinutes(1))
        assertEquals(listOf(ScanSettings.SCAN_MODE_LOW_LATENCY, ScanSettings.SCAN_MODE_LOW_POWER), modes)
        bleScan().onAudioConnectionChanged(false)
        looper.idleFor(Duration.ofSeconds(10))
        assertEquals(listOf(ScanSettings.SCAN_MODE_LOW_LATENCY, ScanSettings.SCAN_MODE_BALANCED), modes.takeLast(2))
    }

    @Test fun aLegacyDelayChangeCannotRequestScanningButChangingTheModeStillCan() {
        val island = mock(IslandWindow::class.java)
        field("islandWindow\$delegate").set(service, lazyOf(island))
        // A persisted delay from an older app is deliberately inert.
        settings.value = settings.value.copy(bleReportDelay = 500)
        val observer = service.observeAppSettings()
        try {
            verify(island, timeout(2000)).updateSettings(settings.value)
            settings.value = settings.value.copy(bleReportDelay = 0)
            verify(island, timeout(2000)).updateSettings(settings.value)
            looper.idle()
            assertEquals(false, bleScan().requested)
            settings.value = settings.value.copy(bleScanMode = ScanSettings.SCAN_MODE_LOW_POWER)
            verify(island, timeout(2000)).updateSettings(settings.value)
            looper.idle()
            assertEquals(listOf(ScanSettings.SCAN_MODE_LOW_POWER), modes)
        } finally { observer.cancel() }
    }

    @Test fun explicitIdlePreferencesSurviveWakeAndConnectionChanges() {
        settings.value = settings.value.copy(bleScanMode = ScanSettings.SCAN_MODE_LOW_POWER)
        start()
        screen(true)
        bleScan().onAudioConnectionChanged(true)
        settings.value = settings.value.copy(bleScanMode = ScanSettings.SCAN_MODE_LOW_LATENCY)
        start()
        looper.idleFor(Duration.ofSeconds(31))
        assertEquals(listOf(ScanSettings.SCAN_MODE_LOW_POWER), modes)
        bleScan().onAudioConnectionChanged(false)
        looper.idleFor(Duration.ofSeconds(31))
        assertEquals(listOf(ScanSettings.SCAN_MODE_LOW_POWER, ScanSettings.SCAN_MODE_LOW_LATENCY), modes)
    }

    @Test fun repeatedConnectionsCannotSpendTheLastRegistrationOnTemporaryFastDiscovery() {
        start()
        repeat(2) {
            bleScan().onAudioConnectionChanged(true)
            bleScan().onAudioConnectionChanged(false)
        }
        assertEquals(listOf(ScanSettings.SCAN_MODE_LOW_LATENCY, ScanSettings.SCAN_MODE_LOW_POWER,
            ScanSettings.SCAN_MODE_LOW_LATENCY, ScanSettings.SCAN_MODE_LOW_POWER, ScanSettings.SCAN_MODE_BALANCED), modes)
        looper.idleFor(Duration.ofMinutes(1))
        assertEquals(5, modes.size)
    }

    @Test fun aFullRegistrationWindowKeepsTheHealthyScanUntilItsAllowanceReturns() {
        power.setIsInteractive(false)
        repeat(6) { index ->
            settings.value = settings.value.copy(bleScanMode = if (index % 2 == 0)
                ScanSettings.SCAN_MODE_BALANCED else ScanSettings.SCAN_MODE_LOW_LATENCY)
            start()
        }
        assertEquals(5, callbacks.size)
        verify(scanner, times(4)).stopScan(any(ScanCallback::class.java))
        looper.idleFor(Duration.ofSeconds(30).plusMillis(1))
        assertEquals(6, callbacks.size)
        verify(scanner, times(5)).stopScan(any(ScanCallback::class.java))
    }

    @Test fun successfulRecoveryCancelsTheFailedScansOldRetry() {
        power.setIsInteractive(false)
        start()
        callbacks.single().onScanFailed(ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)
        looper.idle()
        start()
        assertEquals(2, callbacks.size)
        looper.idleFor(Duration.ofSeconds(31))
        assertEquals(2, callbacks.size)
        verify(scanner).stopScan(any(ScanCallback::class.java))
    }

    @Test fun stoppingTheScannerCancelsItsPendingFailureRetry() {
        start()
        callbacks.single().onScanFailed(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
        looper.idle()
        // The app has no nearby visits in this unit test, so stop the active scanner and clear its request.
        bleScan().stop()
        looper.idleFor(Duration.ofSeconds(31))
        assertEquals(1, callbacks.size)
    }

    private fun screen(on: Boolean) {
        power.setIsInteractive(on)
        (field("bluetoothReceiver").get(service) as BroadcastReceiver).onReceive(service,
            Intent(if (on) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF))
    }

    private fun start() = bleScan().start()
    private fun bleScan() = field("bleScan").get(service) as BleScanController
    private fun field(name: String) = LibrePodsService::class.java.getDeclaredField(name).apply { isAccessible = true }
}
