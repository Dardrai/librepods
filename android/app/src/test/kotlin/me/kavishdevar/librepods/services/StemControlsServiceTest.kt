/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.services

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import android.provider.Settings
import android.telephony.TelephonyManager
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.StemPressBud
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.StemAppRule
import me.kavishdevar.librepods.presentation.activities.AssistantLaunchActivity
import me.kavishdevar.librepods.utils.AssistantLauncher
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.nullable
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowContextImpl
import org.robolectric.shadows.ShadowSettings
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StemControlsServiceTest {
    private lateinit var service: LibrePodsService
    private val device = mock(AppleDevice::class.java)
    private val bluetooth = mock(BluetoothDevice::class.java)
    private val aacp = mock(AACPManager::class.java)
    private val socket = mock(BluetoothSocket::class.java)
    private val currentSocket = AtomicReference<BluetoothSocket?>(socket)
    private val address = MacAddress("00:11:22:33:44:55")
    private val states = MutableStateFlow(AppleState(controlSession = 7))
    private val settings = MutableStateFlow(AppleSettings())
    private val connections = MutableStateFlow(ConnectionState.CONNECTED)
    private val events = MutableSharedFlow<AppleEvent>()
    private val audio = mock(AudioManager::class.java)
    private val mediaAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
    private val context = AtomicReference<Pair<Boolean, Boolean>?>()
    private val dispatched = CopyOnWriteArrayList<KeyEvent>()
    private val jobs = mutableListOf<Job>()
    private val assistantRequestIds = mutableListOf<String>()
    private val foreground = ReflectionHelpers.getStaticField<MutableStateFlow<String?>>(
        LibrePodsAccessibilityService::class.java, "_foregroundPackage")
    private var previousForeground: String? = null
    private var previousAccessibility: LibrePodsAccessibilityService? = null
    private lateinit var devices: MutableStateFlow<Map<MacAddress, Device<*, *, *>>>

    @Before fun setUp() {
        previousForeground = foreground.value
        previousAccessibility = LibrePodsAccessibilityService.instance.value
        foreground.value = null
        LibrePodsAccessibilityService.instance.value = null
        Dispatchers.setMain(UnconfinedTestDispatcher())
        service = Robolectric.buildService(LibrePodsService::class.java).get()
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        Shadow.extract<ShadowContextImpl>(service.baseContext).setSystemService(Context.AUDIO_SERVICE, audio)
        `when`(audio.mode).thenReturn(AudioManager.MODE_NORMAL)
        `when`(audio.isMusicActive).thenReturn(false)
        `when`(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)).thenReturn(emptyArray())
        `when`(audio.getAudioDevicesForAttributes(any(AudioAttributes::class.java) ?: mediaAttributes)).thenReturn(emptyList())
        doAnswer { dispatched += it.getArgument<KeyEvent>(0); null }.`when`(audio)
            .dispatchMediaKeyEvent(any(KeyEvent::class.java) ?: KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        bindDevice()
        @Suppress("UNCHECKED_CAST")
        val registered = field("_devices").get(service) as MutableStateFlow<Map<MacAddress, Device<*, *, *>>>
        devices = registered
        devices.value = mapOf(address to device)
    }

    private fun bindDevice() {
        `when`(device.macAddress).thenReturn(address)
        `when`(device.bluetoothDevice).thenReturn(bluetooth)
        `when`(bluetooth.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        `when`(device.state).thenReturn(states)
        `when`(device.settings).thenReturn(settings)
        `when`(device.metadata).thenReturn(MutableStateFlow(AppleMetadata()))
        `when`(device.connectionState).thenReturn(connections)
        `when`(device.events).thenReturn(events)
        `when`(device.aacp).thenReturn(aacp)
        `when`(aacp.captureAudioSocket()).thenAnswer { currentSocket.get() }
        `when`(aacp.ownsAudioSocket(any(BluetoothSocket::class.java) ?: socket)).thenAnswer {
            it.getArgument<BluetoothSocket>(0) === currentSocket.get()
        }
        `when`(device.updateStemGestureContext(anyBoolean(), anyBoolean(), nullable(String::class.java),
            nullable(BluetoothSocket::class.java), anyLong(), nullable(String::class.java), anyBoolean())).thenAnswer {
            context.set(it.getArgument<Boolean>(0) to it.getArgument<Boolean>(1))
            true
        }
        `when`(device.hostStemAction(any(AppleEvent.StemPress::class.java) ?: event(), nullable(String::class.java)))
            .thenReturn(StemAction.PLAY_PAUSE)
    }

    @After fun tearDown() = runBlocking {
        jobs.forEach { it.cancelAndJoin() }
        (field("serviceScope").get(service) as CoroutineScope).cancel()
        shadowOf(Looper.getMainLooper()).idle()
        val application = shadowOf(RuntimeEnvironment.getApplication())
        var started = application.nextStartedActivity
        while (started != null) {
            started.getStringExtra(AssistantLauncher.REQUEST_ID)?.let(assistantRequestIds::add)
            started = application.nextStartedActivity
        }
        assistantRequestIds.forEach { id ->
            AssistantLauncher.claimRequest(service, id)?.let(AssistantLauncher::finishRequest)
        }
        foreground.value = previousForeground
        LibrePodsAccessibilityService.instance.value = previousAccessibility
        ShadowSettings.setCanDrawOverlays(false)
        Dispatchers.resetMain()
    }

    @Test fun anAssistantStemPressWithPausedMediaQueuesExactlyOnePrivateAssistantEntry() = runBlocking {
        configureAssistant()
        observe()
        awaitContext(true)
        events.emit(event())
        val intent = awaitAssistantEntry()
        val request = requireNotNull(AssistantLauncher.claimRequest(service, intent.getStringExtra(AssistantLauncher.REQUEST_ID)))
        try {
            assertTrue(request.target.voiceService)
            assertEquals("example.assistant", request.target.component.packageName)
            assertTrue(AssistantLauncher.isCurrent(service, request))
            assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
            assertTrue(dispatched.isEmpty())
            assertNoMediaRouteQueries()
        } finally { AssistantLauncher.finishRequest(request) }
    }

    @Test fun changingTheForegroundAppBeforeTheAssistantBranchRejectsTheOldAppRule() = runBlocking {
        configureAssistant()
        val app = "example.reader"
        foreground.value = app
        settings.value = AppleSettings(stemAppRules = mapOf(app to StemAppRule(leftSinglePressAction = StemAction.DIGITAL_ASSISTANT)))
        val resolutions = AtomicInteger()
        `when`(device.hostStemAction(any(AppleEvent.StemPress::class.java) ?: event(), nullable(String::class.java)))
            .thenAnswer { invocation ->
                resolutions.incrementAndGet()
                if (invocation.getArgument<String?>(1) == app) {
                    foreground.value = "example.other"
                    StemAction.DIGITAL_ASSISTANT
                } else null
            }
        observe()
        awaitContext(true)
        events.emit(event())
        events.emit(event()) // An unbuffered emission waits for the first handler to finish.
        await { resolutions.get() >= 2 }
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        assertTrue(dispatched.isEmpty())
    }

    @Test fun theIntentionalAssistantEntryForegroundChangeKeepsTheValidatedAppAssignment() = runBlocking {
        configureAssistant()
        val app = "example.reader"
        foreground.value = app
        settings.value = AppleSettings(stemAppRules = mapOf(app to StemAppRule(leftSinglePressAction = StemAction.DIGITAL_ASSISTANT)))
        `when`(device.hostStemAction(any(AppleEvent.StemPress::class.java) ?: event(), nullable(String::class.java)))
            .thenAnswer { if (it.getArgument<String?>(1) == app) StemAction.DIGITAL_ASSISTANT else null }
        observe()
        awaitContext(true)
        events.emit(event())
        val intent = awaitAssistantEntry()
        foreground.value = service.packageName
        val request = requireNotNull(AssistantLauncher.claimRequest(service, intent.getStringExtra(AssistantLauncher.REQUEST_ID)))
        try {
            assertTrue(AssistantLauncher.isCurrent(service, request))
            assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        } finally { AssistantLauncher.finishRequest(request) }
    }

    @Test fun editingTheAssignmentCancelsAnAssistantRequestBeforeItsEntryClaimsIt() = runBlocking {
        configureAssistant()
        observe()
        awaitContext(true)
        events.emit(event())
        val intent = awaitAssistantEntry()
        settings.value = settings.value.copy(leftSinglePressAction = StemAction.DO_NOTHING)
        assertNull(AssistantLauncher.claimRequest(service, intent.getStringExtra(AssistantLauncher.REQUEST_ID)))
        assertTrue(dispatched.isEmpty())
    }

    @Test fun socketRetirementReplacementOrSessionChangeCancelsAnUnclaimedAssistantRequest() = runBlocking {
        configureAssistant()
        observe()
        awaitContext(true)
        val retirements = listOf<() -> Unit>(
            { currentSocket.set(null) },
            { currentSocket.set(mock(BluetoothSocket::class.java)) },
            { states.value = states.value.copy(controlSession = 8) },
        )
        for (retire in retirements) {
            events.emit(event())
            val intent = awaitAssistantEntry()
            retire()
            assertNull(AssistantLauncher.claimRequest(service, intent.getStringExtra(AssistantLauncher.REQUEST_ID)))
            currentSocket.set(socket)
            states.value = states.value.copy(controlSession = 7)
        }
        assertTrue(dispatched.isEmpty())
    }

    @Test fun pausedOrStoppedMediaWithNoAudioOutputCanResumeFromAStemPress() = runBlocking {
        observe()
        awaitContext(true)
        assertTrue(accepts())
        events.emit(event())
        await { dispatched.size == 2 }
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), dispatched.map { it.action })
        assertTrue(dispatched.all { it.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE })
        assertNoMediaRouteQueries()
    }

    @Test fun phoneSpeakerOrAnotherOutputDoesNotRetireTheLocalControlConnection() = runBlocking {
        val route = mock(AudioDeviceInfo::class.java)
        `when`(route.address).thenReturn("10:20:30:40:50:60")
        `when`(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)).thenReturn(arrayOf(route))
        `when`(audio.getAudioDevicesForAttributes(any(AudioAttributes::class.java) ?: mediaAttributes)).thenReturn(listOf(route))
        observe()
        awaitContext(true)
        for ((index, type) in listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).withIndex()) {
            `when`(route.type).thenReturn(type)
            `when`(audio.isMusicActive).thenReturn(index == 1)
            assertTrue(accepts())
            events.emit(event())
            await { dispatched.size == (index + 1) * 2 }
        }
        assertNoMediaRouteQueries()
    }

    @Test fun customActionsDoNotQueryPlaybackOrAudioRouting() = runBlocking {
        `when`(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)).thenThrow(AssertionError("No audio-profile prerequisite"))
        `when`(audio.getAudioDevicesForAttributes(any(AudioAttributes::class.java) ?: mediaAttributes))
            .thenThrow(AssertionError("No media-route prerequisite"))
        `when`(audio.isMusicActive).thenThrow(AssertionError("No playback prerequisite"))
        `when`(device.hostStemAction(any(AppleEvent.StemPress::class.java) ?: event(), nullable(String::class.java)))
            .thenReturn(StemAction.TOGGLE_CONVERSATION_AWARENESS)
        val toggles = AtomicInteger()
        doAnswer {
            it.getArgument<() -> Boolean>(1).invoke().also { current -> if (current) toggles.incrementAndGet() }
        }.`when`(device).toggleStemConversationAwareness(any(AppleEvent.StemPress::class.java) ?: event(),
            any<() -> Boolean>() ?: { false })
        observe()
        awaitContext(true)
        events.emit(event().copy(pressType = StemPressType.TRIPLE_PRESS))
        await { toggles.get() == 1 }
        assertTrue(dispatched.isEmpty())
        assertNoMediaRouteQueries()
    }

    @Test fun primarySwapRetiresDelayedActionsAndRearmsTheContextOnTheSameSocket() = runBlocking {
        observe()
        awaitContext(true)
        val old = event()
        val before = states.value
        states.value = before.copy(stemPrimarySwitching = true, stemPrimaryGeneration = 1)
        awaitContext(false)
        assertFalse(accepts(old))
        val fresh = old.copy(ownerGeneration = 1)
        assertFalse(accepts(fresh))
        states.value = before.copy(stemPrimaryGeneration = 1)
        awaitContext(true)
        assertFalse(accepts(old))
        assertFalse(accepts(fresh.copy(configuredAtReceipt = false)))
        assertTrue(accepts(fresh))
        events.emit(fresh)
        await { dispatched.size == 2 }
        assertNoMediaRouteQueries()
    }

    @Test fun aRemoteCallBlocksStemsAndActionsFromBeforeTheCallStayRetired() = runBlocking {
        observe()
        awaitContext(true)
        val before = event()
        val initial = states.value
        states.value = initial.copy(audioSource = AudioSource(address, AudioSourceType.CALL), stemOwnerGeneration = 1)
        awaitContext(false)
        assertFalse(accepts(before.copy(ownerGeneration = 1)))
        states.value = initial.copy(stemOwnerGeneration = 1)
        awaitContext(true)
        assertFalse(accepts(before))
        assertTrue(accepts(before.copy(ownerGeneration = 1)))
    }

    @Test fun aFreshOtherHostOwnershipReportRevokesContextAndEventsUntilOwnershipReturns() = runBlocking {
        observe()
        awaitContext(true)
        states.value = states.value.copy(owns = false, liveControlReports = setOf(ControlCommandIdentifier.OWNS_CONNECTION))
        awaitContext(false)
        assertFalse(accepts())
        states.value = states.value.copy(owns = true)
        awaitContext(true)
        events.emit(event())
        await { dispatched.size == 2 }
    }

    @Test fun aCachedOwnershipValueWithoutAFreshReportDoesNotDisableTheLiveConnection() = runBlocking {
        states.value = states.value.copy(owns = false, liveControlReports = emptySet())
        observe()
        awaitContext(true)
        assertTrue(accepts())
    }

    @Test fun connectionStateChangesRevokeContextEvenWhileTheSocketStillExists() = runBlocking {
        observe()
        awaitContext(true)
        for (state in ConnectionState.entries.filter { it != ConnectionState.CONNECTED }) {
            connections.value = state
            awaitContext(false)
            assertFalse(accepts())
            connections.value = ConnectionState.CONNECTED
            awaitContext(true)
            assertTrue(accepts())
        }
    }

    @Test fun retiredOrNotYetAcceptedSocketsAndOldSessionsCannotRunActions() {
        assertTrue(accepts())
        assertFalse(accepts(event().copy(sourceSession = 0)))
        assertFalse(accepts(event().copy(sourceSession = 6)))
        currentSocket.set(null)
        assertFalse(accepts())
        currentSocket.set(mock(BluetoothSocket::class.java))
        assertFalse(accepts())
        currentSocket.set(socket)
        states.value = states.value.copy(controlSession = 0)
        assertFalse(accepts())
        states.value = states.value.copy(controlSession = 8)
        assertFalse(accepts(event().copy(sourceSession = 7)))
        assertTrue(accepts(event().copy(sourceSession = 8)))
    }

    @Test fun unbondedReplacedRemovedOrStoppedDeviceOwnersCannotRunActions() {
        `when`(bluetooth.bondState).thenReturn(BluetoothDevice.BOND_NONE)
        assertFalse(accepts())
        `when`(bluetooth.bondState).thenReturn(BluetoothDevice.BOND_BONDED)
        devices.value = mapOf(address to mock(AppleDevice::class.java))
        assertFalse(accepts())
        devices.value = emptyMap()
        assertFalse(accepts())
        devices.value = mapOf(address to device)
        assertTrue(accepts())
        field("destroying").set(service, true)
        assertFalse(accepts())
    }

    @Test fun phoneAndCommunicationCallsStillSuspendContextAndActions() = runBlocking {
        observe()
        awaitContext(true)
        for (mode in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            setAudioMode(mode)
            awaitContext(true, callActive = true)
            assertFalse(accepts())
            setAudioMode(AudioManager.MODE_NORMAL)
            awaitContext(true)
            assertTrue(accepts())
        }
        for (call in listOf(TelephonyManager.CALL_STATE_RINGING, TelephonyManager.CALL_STATE_OFFHOOK)) {
            field("telephonyCallState").set(service, call)
            setAudioMode(AudioManager.MODE_NORMAL)
            awaitContext(true, callActive = true)
            assertFalse(accepts())
            field("telephonyCallState").set(service, TelephonyManager.CALL_STATE_IDLE)
            setAudioMode(AudioManager.MODE_NORMAL)
            awaitContext(true)
        }
    }

    private fun observe() {
        jobs += LibrePodsService::class.java.getDeclaredMethod("observeStemContext", AppleDevice::class.java)
            .apply { isAccessible = true }.invoke(service, device) as Job
        jobs += service.observeStemActions(device)
    }

    private fun configureAssistant() {
        val component = "example.assistant/.VoiceService"
        Settings.Secure.putString(service.contentResolver, "assistant", component)
        Settings.Secure.putString(service.contentResolver, "voice_interaction_service", component)
        ShadowSettings.setCanDrawOverlays(true)
        settings.value = settings.value.copy(leftSinglePressAction = StemAction.DIGITAL_ASSISTANT)
        `when`(device.hostStemAction(any(AppleEvent.StemPress::class.java) ?: event(), nullable(String::class.java)))
            .thenReturn(StemAction.DIGITAL_ASSISTANT)
    }

    private suspend fun awaitAssistantEntry(): Intent {
        var started: Intent? = null
        await {
            shadowOf(Looper.getMainLooper()).idle()
            if (started == null) started = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
            started != null
        }
        val intent = requireNotNull(started)
        assertEquals(AssistantLaunchActivity::class.java.name, intent.component?.className)
        assistantRequestIds += requireNotNull(intent.getStringExtra(AssistantLauncher.REQUEST_ID))
        return intent
    }

    private fun event() = AppleEvent.StemPress(StemPressType.SINGLE_PRESS, StemPressBud.LEFT, socket, states.value.controlSession)

    private fun accepts(event: AppleEvent.StemPress = event()): Boolean = LibrePodsService::class.java
        .getDeclaredMethod("currentStemEvent", AppleDevice::class.java, AppleEvent.StemPress::class.java)
        .apply { isAccessible = true }.invoke(service, device, event) as Boolean

    private fun setAudioMode(mode: Int) {
        `when`(audio.mode).thenReturn(mode)
        (field("audioModeListener").get(service) as AudioManager.OnModeChangedListener).onModeChanged(mode)
    }

    private suspend fun awaitContext(localConnection: Boolean, callActive: Boolean = false) =
        await { context.get() == (localConnection to callActive) }

    private suspend fun await(condition: () -> Boolean) = withTimeout(2_000) {
        while (!condition()) delay(10)
    }

    private fun assertNoMediaRouteQueries() {
        verify(audio, never()).getDevices(anyInt())
        verify(audio, never()).getAudioDevicesForAttributes(any(AudioAttributes::class.java) ?: mediaAttributes)
        verify(audio, never()).isMusicActive
    }

    private fun field(name: String) = LibrePodsService::class.java.getDeclaredField(name).apply { isAccessible = true }
}
