package me.kavishdevar.librepods.services

import android.app.Application
import android.bluetooth.BluetoothSocket
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.view.KeyEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.database.apple.AppleDao
import me.kavishdevar.librepods.database.apple.AppleEntity
import me.kavishdevar.librepods.presentation.overlays.IslandWindow
import me.kavishdevar.librepods.repository.AppleRepository
import me.kavishdevar.librepods.utils.ConversationVolume
import me.kavishdevar.librepods.utils.MediaController
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ConversationAwarenessServiceTest {
    private lateinit var service: LibrePodsService
    private val device = mock(AppleDevice::class.java)
    private val aacp = mock(AACPManager::class.java)
    private val socket = mock(BluetoothSocket::class.java)
    private val currentSocket = AtomicReference<BluetoothSocket?>(socket)
    private val address = MacAddress("00:11:22:33:44:55")
    private val id = ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG
    private val states = MutableStateFlow(AppleState(controlStates = mapOf(id to byteArrayOf(2)),
        requestedControls = mapOf(id to byteArrayOf(1))))
    private val connections = MutableStateFlow(ConnectionState.CONNECTED)
    private val events = MutableSharedFlow<AppleEvent>()
    private val audio = mock(AudioManager::class.java)
    private val settings = MutableStateFlow(AppleSettings(conversationAwarenessPauseMusicEnabled = false))
    private val currentVolume = AtomicInteger(10)
    private val jobs = mutableListOf<Job>()
    private lateinit var devices: MutableStateFlow<Map<MacAddress, Device<*, *, *>>>
    private val mediaAudio = MediaController::class.java.getDeclaredField("audioManager").apply { isAccessible = true }
    private val volume = MediaController::class.java.getDeclaredField("conversationVolume").apply { isAccessible = true }
        .get(null) as ConversationVolume
    private var previousAudio: Any? = null

    @Before fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        service = Robolectric.buildService(LibrePodsService::class.java).get()
        val app = LibrePodsApplication()
        ReflectionHelpers.setField(service, "mApplication", app)
        ReflectionHelpers.setField(app, "islandWindow", mock(IslandWindow::class.java))
        `when`(device.macAddress).thenReturn(address)
        `when`(device.state).thenReturn(states)
        `when`(device.metadata).thenReturn(MutableStateFlow(AppleMetadata()))
        `when`(device.settings).thenReturn(settings)
        `when`(device.connectionState).thenReturn(connections)
        `when`(device.events).thenReturn(events)
        `when`(device.aacp).thenReturn(aacp)
        `when`(aacp.captureAudioSocket()).thenAnswer { currentSocket.get() }
        `when`(aacp.ownsAudioSocket(any(BluetoothSocket::class.java) ?: socket)).thenAnswer {
            it.getArgument<BluetoothSocket>(0) === currentSocket.get()
        }
        val output = mock(AudioDeviceInfo::class.java)
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        `when`(output.address).thenReturn(address.value)
        `when`(audio.getAudioDevicesForAttributes(any(AudioAttributes::class.java) ?: attributes)).thenReturn(listOf(output))
        `when`(audio.getStreamVolume(AudioManager.STREAM_MUSIC)).thenAnswer { currentVolume.get() }
        `when`(audio.isMusicActive).thenReturn(true)
        `when`(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).thenReturn(20)
        doAnswer { currentVolume.set(it.getArgument(1)); null }.`when`(audio)
            .setStreamVolume(eq(AudioManager.STREAM_MUSIC), anyInt(), anyInt())
        @Suppress("UNCHECKED_CAST")
        val registered = field("_devices").get(service) as MutableStateFlow<Map<MacAddress, Device<*, *, *>>>
        devices = registered
        devices.value = mapOf(address to device)
        previousAudio = mediaAudio.get(null)
        mediaAudio.set(null, audio)
    }

    @After fun close() = runBlocking {
        jobs.forEach { it.cancelAndJoin() }
        (field("serviceScope").get(service) as CoroutineScope).cancel()
        synchronized(MediaController) { volume.owner?.let { MediaController.cancelConversation(it) } }
        mediaAudio.set(null, previousAudio)
        Dispatchers.resetMain()
    }

    @Test fun silentOnIntentAllowsSpeechAndOffIntentCancelsItBeforeAnEcho() = runBlocking {
        observe()
        stage(1)
        awaitSpeaking()
        assertTrue(volume.owns(socket))
        states.value = states.value.copy(requestedControls = mapOf(id to byteArrayOf(2)))
        await { !volume.owns(socket) }
        states.value = states.value.copy(requestedControls = mapOf(id to byteArrayOf(1)))
        stage(2)
        stage(3)
        assertFalse(synchronized(MediaController) { volume.speaking })
        stage(1)
        awaitSpeaking()
        assertTrue(volume.owns(socket))
    }

    @Test fun orderedStagesDuckAndRestoreWhileTheStateRepositoryIsBlocked() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val repository = AppleRepository(object : AppleDao {
            override suspend fun get(macAddress: MacAddress): AppleEntity? = null
            override suspend fun getAll(): List<AppleEntity> = emptyList()
            override suspend fun upsert(device: AppleEntity) { entered.complete(Unit); release.await() }
        })
        field("appleRepository\$delegate").set(service, lazyOf(repository))
        observe()
        val stateObserver = service.observeAppleState(device).also(jobs::add)
        withTimeout(2_000) { states.subscriptionCount.first { it >= 2 } }
        states.value = states.value.copy(controlStates = states.value.controlStates +
            (ControlCommandIdentifier.LISTENING_MODE to byteArrayOf(2)))
        withTimeout(2_000) { entered.await() }
        try {
            stage(1)
            stage(2)
            awaitSpeaking()
            awaitVolume(2)
            stage(4)
            await { !volume.speaking }
            awaitVolume(10)
            assertFalse(release.isCompleted)
            assertTrue(stateObserver.isActive)
        } finally {
            stateObserver.cancelAndJoin()
            release.complete(Unit)
        }
    }

    @Test fun cachedSpeechIsNotReplayedAndARepeatedLiveStartAfterAnEndStillWorks() = runBlocking {
        states.value = states.value.copy(conversationAwarenessState = 1)
        connections.value = ConnectionState.CONNECTING
        observe()
        assertFalse(synchronized(MediaController) { volume.speaking })
        stage(1)
        stage(1)
        stage(2)
        awaitSpeaking()
        awaitVolume(2)
        connections.value = ConnectionState.CONNECTED
        stage(4)
        await { !volume.speaking }
        awaitVolume(10)
        stage(2)
        stage(3)
        stage(1)
        awaitSpeaking()
        awaitVolume(4)
        stage(4)
        await { !volume.speaking }
        awaitVolume(10)
    }

    @Test fun anOldTransportCannotStartOrStopItsReplacementAndRetirementCancelsPromptly() = runBlocking {
        states.value = states.value.copy(conversationAwarenessState = 1)
        observe()
        stage(1)
        awaitSpeaking()
        awaitVolume(4)
        val replacement = mock(BluetoothSocket::class.java)
        currentSocket.set(replacement)
        stage(1, socket)
        await { !volume.owns(socket) }
        stage(2, replacement)
        stage(1, replacement)
        await { volume.owns(replacement) && volume.speaking }
        stage(4, socket)
        stage(2, replacement)
        awaitVolume(2)
        assertTrue(volume.speaking)
        currentSocket.set(null)
        states.value = states.value.copy(conversationAwarenessState = 0)
        await { !volume.owns(replacement) }
        assertEquals(10, currentVolume.get())
    }

    @Test fun disconnectAndDeviceReplacementCancelWithoutARepositoryOrActivity() = runBlocking {
        observe()
        stage(1)
        awaitSpeaking()
        connections.value = ConnectionState.DISCONNECTED
        await { !volume.owns(socket) }
        connections.value = ConnectionState.CONNECTED
        stage(1)
        awaitSpeaking()
        devices.value = mapOf(address to mock(AppleDevice::class.java))
        await { !volume.owns(socket) }
        stage(1)
        stage(2)
        assertFalse(synchronized(MediaController) { volume.speaking })
    }

    @Test fun aVolumeApiFailureDoesNotKillTheObserverOrDiscardTheNextLiveStart() = runBlocking {
        val observer = observe()
        `when`(audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            .thenThrow(IllegalStateException("Audio service temporarily unavailable"))
            .thenAnswer { currentVolume.get() }
        stage(1)
        stage(1)
        awaitSpeaking()
        assertTrue(observer.isActive)
        assertTrue(volume.owns(socket))
    }

    @Test fun changingControlSessionReleasesTheVolumeEvenWhenTheSocketIsRetained() = runBlocking {
        states.value = states.value.copy(controlSession = 22)
        observe()
        stage(1)
        awaitVolume(4)
        states.value = states.value.copy(controlSession = 23)
        await { !volume.owns(socket) }
        assertEquals(10, currentVolume.get())
    }

    @Test fun callDuringTheReleaseHoldCancelsPlay() = runBlocking {
        startPausedConversation()
        stage(4)
        await { !volume.speaking }
        MediaController.retireConversationForCall()
        idle(500)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), mediaKeys())
        assertFalse(volume.owns(socket))
    }

    @Test fun idleAndHearingChecksDoNotMoveTheMediaSlider() = runBlocking {
        `when`(audio.isMusicActive).thenReturn(false)
        MediaController.startSpeaking(1, socket, address.value, settings.value)
        assertFalse(volume.speaking)
        `when`(audio.isMusicActive).thenReturn(true)
        MediaController.withFitVolume {
            MediaController.startSpeaking(1, socket, address.value, settings.value)
            assertFalse(volume.speaking)
        }
        idle(500)
        assertTrue(mediaKeys().isEmpty())
        verify(audio, never()).setStreamVolume(anyInt(), anyInt(), anyInt())
    }

    @Test fun unrelatedPairCannotCancelTheActiveFadeAndQuickPhrasesKeepOneBaseline() = runBlocking {
        observe()
        stage(1)
        awaitVolume(4)
        MediaController.startSpeaking(1, Any(), "00:11:22:33:44:99", settings.value)
        assertTrue(volume.owns(socket))
        stage(4)
        await { !volume.speaking }
        idle(200)
        assertEquals(4, currentVolume.get())
        stage(1)
        awaitSpeaking()
        idle(500)
        assertEquals(4, currentVolume.get())
        stage(4)
        awaitVolume(10)
    }

    @Test fun aPauseIsSharedAcrossAdjacentPhrasesAndNeverChangesTheMusicSlider() = runBlocking {
        startPausedConversation()
        stage(4)
        await { !volume.speaking }
        idle(200)
        stage(1)
        awaitSpeaking()
        stage(2)
        idle(400)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), mediaKeys())
        stage(7)
        await { !volume.speaking }
        idle(200)
        stage(8)
        stage(9)
        idle(120)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY), mediaKeys())
        assertEquals(10, currentVolume.get())
        verify(audio, never()).setStreamVolume(anyInt(), anyInt(), anyInt())
    }

    @Test fun aHandoffEvenOnTheSameSocketRetiresPendingPlay() = runBlocking {
        startPausedConversation()
        stage(4)
        await { !volume.speaking }
        states.value = states.value.copy(stemOwnerGeneration = 1L)
        await { !volume.owns(socket) }
        idle(500)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), mediaKeys())
    }

    @Test fun doNotPlayAfterTheListenerResumedAndPausedThePlayerManually() = runBlocking {
        startPausedConversation()
        `when`(audio.isMusicActive).thenReturn(true)
        idle(300)
        `when`(audio.isMusicActive).thenReturn(false)
        stage(4)
        await { !volume.speaking }
        idle(500)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), mediaKeys())
    }

    @Test fun aManualStopLongAfterAnIgnoredPauseNeverSendsPlay() {
        MediaController.startSpeaking(1, socket, address.value,
            settings.value.copy(conversationAwarenessPauseMusicEnabled = true))
        idle(5_000)
        `when`(audio.isMusicActive).thenReturn(false)
        MediaController.cb.onPlaybackConfigChanged(null)
        MediaController.stopSpeaking(socket) { true }
        idle(500)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), mediaKeys())
    }

    @Test fun shortSpeechStillWaitsForThePlayersPauseWithinTheOriginalDeadline() {
        for (replyMs in listOf(450L, 700L, 820L)) {
            clearInvocations(audio)
            `when`(audio.isMusicActive).thenReturn(true)
            MediaController.startSpeaking(1, socket, address.value,
                settings.value.copy(conversationAwarenessPauseMusicEnabled = true))
            idle(65)
            MediaController.stopSpeaking(socket) { true }
            idle(replyMs - 65)
            assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), mediaKeys())
            `when`(audio.isMusicActive).thenReturn(false)
            MediaController.cb.onPlaybackConfigChanged(null)
            idle(1_000)
            val expected = if (replyMs < 750) listOf(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY)
                else listOf(KeyEvent.KEYCODE_MEDIA_PAUSE)
            assertEquals("Pause reply at $replyMs ms", expected, mediaKeys())
            verify(audio, never()).setStreamVolume(anyInt(), anyInt(), anyInt())
            MediaController.cancelConversation(socket)
        }
    }

    @Test fun changingOutputDuringTheVolumeReadCannotWriteADuckOrRestoreToTheSpeaker() {
        val selected = mock(AudioDeviceInfo::class.java)
        `when`(selected.address).thenReturn(address.value)
        val output = AtomicReference(listOf(selected))
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        `when`(audio.getAudioDevicesForAttributes(any(AudioAttributes::class.java) ?: attributes))
            .thenAnswer { output.get() }
        var switch = false
        `when`(audio.getStreamVolume(AudioManager.STREAM_MUSIC)).thenAnswer {
            if (switch) output.set(emptyList())
            currentVolume.get()
        }
        for (restore in listOf(true, false)) {
            switch = false
            currentVolume.set(10)
            output.set(listOf(selected))
            MediaController.startSpeaking(1, socket, address.value, settings.value)
            if (restore) {
                idle(500)
                assertEquals(4, currentVolume.get())
                MediaController.stopSpeaking(socket) { true }
            }
            clearInvocations(audio)
            switch = true
            idle(1_000)
            verify(audio, never()).setStreamVolume(anyInt(), anyInt(), anyInt())
            assertFalse(volume.owns(socket))
        }
    }

    @Test fun aRouteChangeDuringCancellationCannotRestoreTheSpeaker() {
        MediaController.startSpeaking(1, socket, address.value, settings.value)
        idle(500)
        assertEquals(4, currentVolume.get())
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        `when`(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).thenAnswer {
            `when`(audio.getAudioDevicesForAttributes(any(AudioAttributes::class.java) ?: attributes))
                .thenReturn(emptyList())
            20
        }
        clearInvocations(audio)
        MediaController.retireConversationForCall()
        verify(audio, never()).setStreamVolume(anyInt(), anyInt(), anyInt())
        assertFalse(volume.owns(socket))
    }

    @Test fun aHandoffDuringVolumeReadPreventsDispatchingPauseToTheNewOwner() {
        var current = true
        `when`(audio.getStreamVolume(AudioManager.STREAM_MUSIC)).thenAnswer {
            current = false
            currentVolume.get()
        }
        MediaController.startSpeaking(1, socket, address.value,
            settings.value.copy(conversationAwarenessPauseMusicEnabled = true)) { current }
        idle(1_000)
        assertTrue(mediaKeys().isEmpty())
        assertFalse(volume.owns(socket))
    }

    @Test fun aRetiredSocketCannotReceiveADelayedPlayEvenBeforeStateUpdates() = runBlocking {
        startPausedConversation()
        stage(6)
        await { !volume.speaking }
        currentSocket.set(null)
        idle(500)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), mediaKeys())
    }

    @Test fun offRouteSpeechDoesNotDuckAndAConfirmedTakeoverReleasesAnExistingFade() = runBlocking {
        observe()
        stage(1)
        awaitVolume(4)
        states.value = states.value.copy(owns = false,
            liveControlReports = setOf(ControlCommandIdentifier.OWNS_CONNECTION))
        await { !volume.owns(socket) }
        stage(1)
        stage(2)
        idle(500)
        assertFalse(volume.speaking)
        assertEquals(10, currentVolume.get())
    }

    @Test fun aDelayedReadbackDoesNotStrandAnOtherwiseOwnedFade() {
        var firstWrite = 0
        doAnswer {
            val level = it.getArgument<Int>(1)
            if (firstWrite == 0) firstWrite = level else currentVolume.set(level)
            null
        }.`when`(audio).setStreamVolume(eq(AudioManager.STREAM_MUSIC), anyInt(), anyInt())
        MediaController.startSpeaking(1, socket, address.value, settings.value)
        idle(51)
        assertEquals(9, firstWrite)
        currentVolume.set(firstWrite)
        idle(500)
        assertEquals(4, currentVolume.get())
        MediaController.stopSpeaking(socket) { true }
        idle(1_000)
        assertEquals(10, currentVolume.get())
    }

    @Test fun aCallDuringAFailedDuckRestoresTheLastConfirmedVolume() {
        doAnswer {
            val level = it.getArgument<Int>(1)
            if (level != 8) currentVolume.set(level)
            null
        }.`when`(audio).setStreamVolume(eq(AudioManager.STREAM_MUSIC), anyInt(), anyInt())
        MediaController.startSpeaking(1, socket, address.value, settings.value)
        idle(55)
        assertEquals(9, currentVolume.get())
        MediaController.retireConversationForCall()
        idle(500)
        assertEquals(10, currentVolume.get())
        assertFalse(volume.owns(socket))
        verify(audio, times(1)).setStreamVolume(AudioManager.STREAM_MUSIC, 8, 0)
    }

    @Test fun aLateDuckAfterMicrophoneCaptureStartsIsRestoredOnTheSameRoute() {
        doAnswer {
            val level = it.getArgument<Int>(1)
            if (level != 9) currentVolume.set(level)
            null
        }.`when`(audio).setStreamVolume(eq(AudioManager.STREAM_MUSIC), anyInt(), anyInt())
        MediaController.startSpeaking(1, socket, address.value, settings.value)
        idle(1)
        try {
            MediaController.setMicrophoneCaptureActive(true)
            idle(50)
            currentVolume.set(9)
            idle(500)
            assertEquals(10, currentVolume.get())
            assertFalse(volume.owns(socket))
        } finally {
            MediaController.setMicrophoneCaptureActive(false)
        }
    }

    @Test fun aMutedOrReplacedOutputDuringCancellationIsNeverRaised() {
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        for (mute in listOf(true, false)) {
            currentVolume.set(10)
            doNothing().`when`(audio).setStreamVolume(eq(AudioManager.STREAM_MUSIC), anyInt(), anyInt())
            MediaController.startSpeaking(1, socket, address.value, settings.value)
            idle(1)
            MediaController.retireConversationForCall()
            clearInvocations(audio)
            if (mute) currentVolume.set(0) else {
                currentVolume.set(9)
                `when`(audio.getAudioDevicesForAttributes(any(AudioAttributes::class.java) ?: attributes))
                    .thenReturn(emptyList())
            }
            idle(500)
            verify(audio, never()).setStreamVolume(anyInt(), anyInt(), anyInt())
            assertFalse(volume.owns(socket))
        }
    }

    private fun startRestoreWithOneFailedWrite() {
        MediaController.startSpeaking(1, socket, address.value, settings.value)
        idle(500)
        assertEquals(4, currentVolume.get())
        var failed = false
        doAnswer {
            val level = it.getArgument<Int>(1)
            if (level == 6 && !failed) {
                failed = true
                error("Audio service temporarily unavailable")
            }
            currentVolume.set(level)
            null
        }.`when`(audio).setStreamVolume(eq(AudioManager.STREAM_MUSIC), anyInt(), anyInt())
        MediaController.stopSpeaking(socket) { true }
        idle(351)
        assertTrue(failed)
        assertEquals(5, currentVolume.get())
    }

    @Test fun aFailedRestoreStepRetriesAfterReadbackOnTheSameRoute() {
        startRestoreWithOneFailedWrite()
        idle(1_000)
        assertEquals(10, currentVolume.get())
    }

    @Test fun manualMuteCancelsTheRetryOfAFailedRestoreStep() {
        startRestoreWithOneFailedWrite()
        currentVolume.set(0)
        clearInvocations(audio)
        idle(1_000)
        verify(audio, never()).setStreamVolume(anyInt(), anyInt(), anyInt())
    }

    @Test fun aChangedOutputCancelsTheRetryOfAFailedRestoreStep() {
        startRestoreWithOneFailedWrite()
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        `when`(audio.getAudioDevicesForAttributes(any(AudioAttributes::class.java) ?: attributes)).thenReturn(emptyList())
        clearInvocations(audio)
        idle(1_000)
        verify(audio, never()).setStreamVolume(anyInt(), anyInt(), anyInt())
    }

    @Test fun aPlaybackCallbackImmediatelyRetiresAPlaybackPauseWhenTheListenerResumes() = runBlocking {
        startPausedConversation()
        `when`(audio.isMusicActive).thenReturn(true)
        MediaController.cb.onPlaybackConfigChanged(mutableListOf())
        `when`(audio.isMusicActive).thenReturn(false)
        MediaController.cb.onPlaybackConfigChanged(null)
        stage(4)
        await { !volume.speaking }
        idle(500)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), mediaKeys())
    }

    @Test fun repairExcludesOtherWritersButNeverBlocksPlaybackCallbacks() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val repair = kotlin.concurrent.thread {
            MediaController.withIdleMediaVolume {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            kotlin.concurrent.thread {
                MediaController.cb.onPlaybackConfigChanged(mutableListOf())
                finished.countDown()
            }
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            assertFalse(MediaController.withIdleMediaVolume { fail("second repair started") })
            assertNull(runBlocking { MediaController.withFitVolume { 1 } })
            MediaController.startSpeaking(1, socket, address.value,
                settings.value.copy(conversationAwarenessPauseMusicEnabled = true))
            assertFalse(volume.speaking)
        } finally {
            release.countDown()
            repair.join()
        }
        // A follow-up after the repair cannot revive a phrase that started during it.
        MediaController.startSpeaking(2, socket, address.value, settings.value)
        MediaController.stopSpeaking(socket) { true }
        idle(1_000)
        assertTrue(mediaKeys().isEmpty())
        verify(audio, never()).setStreamVolume(anyInt(), anyInt(), anyInt())
        assertTrue(MediaController.withIdleMediaVolume {})
    }

    private suspend fun startPausedConversation() {
        settings.value = settings.value.copy(conversationAwarenessPauseMusicEnabled = true)
        `when`(audio.isMusicActive).thenReturn(true)
        observe()
        stage(1)
        awaitSpeaking()
        `when`(audio.isMusicActive).thenReturn(false)
        idle(350)
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), mediaKeys())
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun mediaKeys() = mockingDetails(audio).invocations
        .filter { it.method.name == "dispatchMediaKeyEvent" }
        .map { it.arguments.single() as KeyEvent }
        .filter { it.action == KeyEvent.ACTION_DOWN }
        .map { it.keyCode }

    private fun observe(): Job = service.observeConversationAwareness(device).also {
        jobs += it
        assertEquals("Subscribe before the first native packet can arrive", 1, events.subscriptionCount.value)
    }

    @Test fun queuedSpeechBeforeAQuickHandoffCannotAffectNewPlaybackOnTheSameSocket() = runBlocking {
        states.value = states.value.copy(controlSession = 22, stemOwnerGeneration = 3)
        val accepted = CompletableDeferred<Unit>()
        `when`(aacp.ownsAudioSocket(socket)).thenAnswer { accepted.complete(Unit); true }
        observe()
        events.emit(AppleEvent.ConversationAwareness(1, socket, 22, 2))
        events.emit(AppleEvent.ConversationAwareness(1, socket, 21, 3))
        stage(2)
        // The orphan stage is the first event admitted by the session and ownership checks.
        withTimeout(2_000) { accepted.await() }
        assertFalse(synchronized(MediaController) { volume.speaking })
        stage(1)
        awaitVolume(4)
        events.emit(AppleEvent.ConversationAwareness(4, socket, 22, 2))
        stage(2)
        awaitVolume(2)
        stage(4)
        awaitVolume(10)
    }

    private suspend fun stage(stage: Int, source: BluetoothSocket = socket) {
        // Activity state is deliberately unchanged: events must carry repeated and conflated stages.
        events.emit(AppleEvent.ConversationAwareness(stage, source,
            states.value.controlSession, states.value.stemOwnerGeneration))
    }

    private suspend fun awaitSpeaking() = await { volume.speaking }
    private suspend fun await(condition: () -> Boolean) = withTimeout(2_000) {
        while (!synchronized(MediaController) { condition() }) delay(10)
    }
    private suspend fun awaitVolume(expected: Int) = withTimeout(2_000) {
        while (currentVolume.get() != expected) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            delay(10)
        }
    }
    private fun field(name: String) = LibrePodsService::class.java.getDeclaredField(name).apply { isAccessible = true }
}
