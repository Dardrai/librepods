package me.kavishdevar.librepods.services

import android.app.Application
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.audio.ExperimentalAudioController
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscoveryMode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class SettingsRefresherTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val address = MacAddress("00:11:22:33:44:55")
    private val device = mock(AppleDevice::class.java)
    private val aacp = mock(AACPManager::class.java)
    private val controller = mock(ExperimentalAudioController::class.java)
    private val request = mock(AACPManager.ControlSessionRefresh::class.java)
    private val session = 7L
    private val state = MutableStateFlow(AppleState(controlSession = session))
    @Volatile private var current = true
    @Volatile private var inCall = false
    @Volatile private var captureBusy = false
    @Volatile private var playback = false
    private val refresher = SettingsRefresher(scope, { false }, { controller.takeIf { _ -> it == address } },
        { current }, { inCall }, { captureBusy }, { _, expected ->
            assertFalse(Thread.holdsLock(aacp))
            playback != expected
        })

    init {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        `when`(device.macAddress).thenReturn(address)
        `when`(device.aacp).thenReturn(aacp)
        `when`(device.state).thenReturn(state)
        `when`(aacp.captureAudioSocket()).thenReturn(mock(BluetoothSocket::class.java))
        `when`(aacp.prepareControlSessionRefresh()).thenReturn(request)
        `when`(aacp.prepareStemDiscoveryRefresh(session, StemDiscoveryMode.FAST_CONNECT)).thenReturn(request)
        `when`(controller.canRefreshSettings()).thenReturn(true)
        `when`(controller.tryBeginSettingsRefresh()).thenReturn(true)
    }

    @After fun close() {
        scope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun secondRefreshOfTheSamePairIsRejectedAndTheReservationEndsOnce() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        `when`(aacp.refreshControlSession(any(AACPManager.ControlSessionRefresh::class.java) ?: request, any<() -> Boolean>() ?: { true })).thenAnswer {
            entered.complete(Unit)
            release.await(5, TimeUnit.SECONDS)
            true
        }
        val first = async(Dispatchers.IO) { refresher.refresh(device) }
        withTimeout(5_000) { entered.await() }

        assertTrue(refresher.anyActive())
        assertTrue(refresher.isRefreshing(address))
        assertEquals(DeviceSettingsRefreshResult.ALREADY_RUNNING, refresher.readiness(device))
        assertEquals(DeviceSettingsRefreshResult.ALREADY_RUNNING, refresher.refresh(device))
        assertEquals(DeviceSettingsRefreshResult.ALREADY_RUNNING, discover())
        verify(aacp, never()).prepareStemDiscoveryRefresh(session, StemDiscoveryMode.FAST_CONNECT)

        release.countDown()
        assertEquals(DeviceSettingsRefreshResult.RECONNECTED, withTimeout(5_000) { first.await() })
        assertFalse(refresher.anyActive())
        verify(controller, times(1)).endSettingsRefresh()
        verify(aacp, never()).cancelControlSessionRefresh(any(AACPManager.ControlSessionRefresh::class.java) ?: request)
    }

    @Test fun watchdogClosesTheReopenWhenThePairStopsBeingCurrent() = runBlocking<Unit> {
        val cancelled = CountDownLatch(1)
        doAnswer { cancelled.countDown() }.`when`(aacp).cancelControlSessionRefresh(any(AACPManager.ControlSessionRefresh::class.java) ?: request)
        `when`(aacp.refreshControlSession(any(AACPManager.ControlSessionRefresh::class.java) ?: request, any<() -> Boolean>() ?: { true })).thenAnswer {
            current = false
            // Stands in for a blocked socket.connect() that only the watchdog's cancel can end.
            cancelled.await(5, TimeUnit.SECONDS)
            false
        }

        assertEquals(DeviceSettingsRefreshResult.NOT_CONNECTED, withTimeout(5_000) { refresher.refresh(device) })
        assertEquals(0, cancelled.count)
        assertFalse(refresher.anyActive())
        verify(controller, times(1)).endSettingsRefresh()
    }

    @Test fun controllerRefusalLeavesNoReservation() = runBlocking<Unit> {
        `when`(controller.tryBeginSettingsRefresh()).thenReturn(false)

        assertEquals(DeviceSettingsRefreshResult.AUDIO_BUSY, refresher.refresh(device))
        assertFalse(refresher.anyActive())
        verify(controller, never()).endSettingsRefresh()
        verify(aacp, never()).prepareControlSessionRefresh()
    }

    private suspend fun discover(mode: StemDiscoveryMode = StemDiscoveryMode.FAST_CONNECT) =
        refresher.refreshStemDiscovery(device, session, mode)

    private fun reopen(result: (() -> Boolean) -> Boolean) {
        doAnswer { result(it.getArgument<() -> Boolean>(1)) }.`when`(aacp).refreshControlSession(
            any(AACPManager.ControlSessionRefresh::class.java) ?: request, any<() -> Boolean>() ?: { true })
    }

    @Test fun discoveryReservesBeforePreparingOffMainAndAnOrdinaryRefreshNeverRepeatsIt() = runBlocking<Unit> {
        val caller = Thread.currentThread()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        `when`(aacp.prepareStemDiscoveryRefresh(session, StemDiscoveryMode.CONTROL)).thenAnswer {
            assertTrue(caller !== Thread.currentThread())
            entered.complete(Unit)
            assertTrue(release.await(5, TimeUnit.SECONDS))
            request
        }
        reopen { permitted ->
            state.value = state.value.copy(controlSession = session + 1)
            permitted()
        }
        val trial = async { discover(StemDiscoveryMode.CONTROL) }
        try {
            withTimeout(5_000) { entered.await() }
            assertTrue(refresher.isRefreshing(address))
            assertEquals(DeviceSettingsRefreshResult.ALREADY_RUNNING, refresher.refresh(device))
            assertEquals(DeviceSettingsRefreshResult.ALREADY_RUNNING, discover())
        } finally { release.countDown() }
        assertEquals(DeviceSettingsRefreshResult.RECONNECTED, trial.await())
        assertFalse(refresher.anyActive())
        assertEquals(DeviceSettingsRefreshResult.RECONNECTED, refresher.refresh(device))
        verify(aacp).prepareStemDiscoveryRefresh(session, StemDiscoveryMode.CONTROL)
        verify(aacp, never()).prepareStemDiscoveryRefresh(session, StemDiscoveryMode.FAST_CONNECT)
        verify(aacp).prepareControlSessionRefresh()
        verify(controller, times(2)).endSettingsRefresh()
    }

    @Test fun staleOrRefusedTrialsDoNotFallBackToReopeningTheControlSocket() = runBlocking<Unit> {
        state.value = state.value.copy(controlSession = session + 1)
        assertEquals(DeviceSettingsRefreshResult.NOT_CONNECTED, discover())
        verify(controller, never()).tryBeginSettingsRefresh()
        state.value = state.value.copy(controlSession = session)
        assertEquals(DeviceSettingsRefreshResult.NOT_CONNECTED, discover(StemDiscoveryMode.CONTROL))
        verify(aacp).prepareStemDiscoveryRefresh(session, StemDiscoveryMode.CONTROL)
        verify(aacp, never()).prepareControlSessionRefresh()
        verify(aacp, never()).refreshControlSession(any(AACPManager.ControlSessionRefresh::class.java) ?: request,
            any<() -> Boolean>() ?: { true })
        verify(controller).endSettingsRefresh()
        assertFalse(refresher.anyActive())
    }

    @Test fun steadyMediaDiscoverySurvivesOnlyTheSameSourceOnTheReplacement() = runBlocking<Unit> {
        val phone = AudioSource(MacAddress("02:01:02:03:04:05"), AudioSourceType.MEDIA)
        playback = true
        state.value = AppleState(controlSession = session, audioSource = phone)
        assertEquals(DeviceSettingsRefreshResult.AUDIO_BUSY, discover(StemDiscoveryMode.REOPEN))
        reopen { permitted ->
            state.value = AppleState()
            assertTrue(permitted())
            state.value = AppleState(controlSession = session + 1, audioSource = phone)
            permitted()
        }
        assertEquals(DeviceSettingsRefreshResult.RECONNECTED, discover())
        state.value = AppleState(controlSession = session, audioSource = phone)
        reopen { permitted ->
            state.value = AppleState(controlSession = session + 1, audioSource = phone.copy(mac = address))
            permitted()
        }
        assertEquals(DeviceSettingsRefreshResult.AUDIO_BUSY, discover())
        verify(aacp).cancelControlSessionRefresh(request)
    }

    @Test fun discoveryRequiresMatchedPlaybackAndIdleCallsMicHeartRateAndHeadMotion() = runBlocking<Unit> {
        playback = true
        assertEquals(DeviceSettingsRefreshResult.AUDIO_BUSY, discover())
        playback = false
        inCall = true
        assertEquals(DeviceSettingsRefreshResult.CALL_ACTIVE, discover())
        inCall = false
        captureBusy = true
        assertEquals(DeviceSettingsRefreshResult.AUDIO_BUSY, discover())
        captureBusy = false
        for (sensor in listOf(BuddyState.WAITING, BuddyState.ACTIVE)) {
            state.value = AppleState(controlSession = session, hrmState = sensor)
            assertEquals(DeviceSettingsRefreshResult.AUDIO_BUSY, discover())
            state.value = AppleState(controlSession = session, headTrackingState = sensor)
            assertEquals(DeviceSettingsRefreshResult.AUDIO_BUSY, discover())
        }
        verify(aacp, never()).prepareStemDiscoveryRefresh(session, StemDiscoveryMode.FAST_CONNECT)
        assertFalse(refresher.anyActive())
        // Ordinary refresh already restores sensors and remains available.
        reopen { it() }
        assertEquals(DeviceSettingsRefreshResult.RECONNECTED, refresher.refresh(device))
    }

    @Test fun preparationAndConnectionShareOneDeadlineOnlyForDiscovery() = runBlocking<Unit> {
        `when`(aacp.prepareStemDiscoveryRefresh(session, StemDiscoveryMode.FAST_CONNECT)).thenAnswer {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
            request
        }
        reopen { permitted ->
            assertTrue(permitted())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(14))
            assertFalse(permitted())
            false
        }
        assertEquals(DeviceSettingsRefreshResult.FAILED, discover())
        verify(aacp).cancelControlSessionRefresh(request)
        assertFalse(refresher.anyActive())
        reopen { permitted ->
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            permitted()
        }
        assertEquals(DeviceSettingsRefreshResult.FAILED, refresher.refresh(device))
    }

    @Test fun startingPlaybackDuringDiscoveryRevokesTheConnectAndClosesTheBlockedSocket() = runBlocking<Unit> {
        val cancelled = CountDownLatch(1)
        doAnswer { cancelled.countDown() }.`when`(aacp).cancelControlSessionRefresh(request)
        reopen { permitted ->
            synchronized(aacp) { assertTrue(permitted()) }
            playback = true
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            synchronized(aacp) { assertFalse(permitted()) }
            false
        }
        assertEquals(DeviceSettingsRefreshResult.AUDIO_BUSY, discover())
        verify(aacp).cancelControlSessionRefresh(request)
        verify(controller).endSettingsRefresh()
        assertFalse(refresher.anyActive())
    }

    @Test fun cancellingServiceAndCallerStillClosesTheBlockedSocketAndReleasesOnce() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CountDownLatch(1)
        doAnswer { cancelled.countDown() }.`when`(aacp).cancelControlSessionRefresh(request)
        reopen { permitted ->
            entered.complete(Unit)
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertFalse(permitted())
            false
        }
        val trial = scope.async(Dispatchers.IO) { discover() }
        withTimeout(5_000) { entered.await() }
        scope.cancel()
        withTimeout(3_000) { trial.cancelAndJoin() }
        verify(aacp).cancelControlSessionRefresh(request)
        verify(controller).endSettingsRefresh()
        assertFalse(refresher.anyActive())
        assertEquals(DeviceSettingsRefreshResult.UNAVAILABLE, discover())
    }
}
