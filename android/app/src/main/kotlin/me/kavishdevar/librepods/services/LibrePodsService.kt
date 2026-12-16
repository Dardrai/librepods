package me.kavishdevar.librepods.services


import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.AppOpsManager
import android.appwidget.AppWidgetManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.media.AudioDeviceCallback
import android.media.AudioAttributes
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.ParcelUuid
import android.os.ext.SdkExtensions
import android.provider.Settings
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.audio.ExperimentalAudioController
import me.kavishdevar.librepods.audio.LivePcmConsumer
import me.kavishdevar.librepods.audio.MicrophonePhase
import me.kavishdevar.librepods.audio.nativeSpatialVersion
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscoveryMode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.verifyRPA
import me.kavishdevar.librepods.core.bluetooth.ble.NearbyAirPods
import me.kavishdevar.librepods.core.bluetooth.ble.CaseBatteryReport
import me.kavishdevar.librepods.bluetooth.NearbyPairingController
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.bluetooth.hasNearbyDevicesPermissions
import me.kavishdevar.librepods.bluetooth.canLoadAppleDevice
import me.kavishdevar.librepods.shizuku.BackgroundAudioAccess
import me.kavishdevar.librepods.shizuku.BluetoothVolumeSync
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.utils.AssistantLauncher
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.offListeningModeAvailable
import me.kavishdevar.librepods.core.devices.listeningMode
import me.kavishdevar.librepods.core.devices.effectiveEarDetection
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.hasSameDisplayValues
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.presentation.activities.MainActivity
import me.kavishdevar.librepods.presentation.overlays.IslandType
import me.kavishdevar.librepods.presentation.overlays.IslandListeningMode
import me.kavishdevar.librepods.presentation.overlays.IslandWindow
import me.kavishdevar.librepods.presentation.utils.BatteryReadings
import me.kavishdevar.librepods.presentation.widgets.BatteryWidget
import me.kavishdevar.librepods.utils.MediaController
import java.util.concurrent.ConcurrentHashMap
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant
import rikka.shizuku.Shizuku
import me.kavishdevar.librepods.shizuku.ShizukuAudioClient
import me.kavishdevar.librepods.utils.BluetoothIdentitySettings
import java.io.FileDescriptor
import java.io.PrintWriter

private const val TAG = "LibrePodsService"
private const val NEARBY_SCAN_TAG = "NearbyScan"
private const val STEM_ACTIONS_TAG = "StemActions"
private const val STOP_MICROPHONE = "me.kavishdevar.librepods.STOP_MICROPHONE"
private const val STOP_COMMUNICATION = "me.kavishdevar.librepods.STOP_COMMUNICATION"
private const val A2DP_ACTIVE_DEVICE_CHANGED = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED"

/** Notification listening-mode buttons paired with the ANC_MODE value the service expects (1 off, 2 ANC, 3 transparency, 4 adaptive). */
private val NOTIFICATION_LISTENING_MODE_BUTTONS = listOf(
    R.id.notification_off_button to 1,
    R.id.notification_transparency_button to 3,
    R.id.notification_adaptive_button to 4,
    R.id.notification_anc_button to 2,
)

@SuppressLint("MissingPermission")
class LibrePodsService: Service() {
    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>?) {
        if (args?.contains("--head-tracking") == true) {
            headTrackingControllers.values.forEachIndexed { index, controller ->
                writer.println("head_tracking device_index=$index ${headTrackingTimingJson(controller.timingSnapshot())}")
            }
            return
        }
        if (args?.contains("--settings") == true) {
            val activeDevices = devices.value.values.filterIsInstance<AppleDevice>()
            writer.println("settings devices=${activeDevices.size}")
            activeDevices.forEachIndexed { index, device ->
                dumpNativeSettings(writer, index, device, gameControllers[device.macAddress]?.state?.value)
                writer.println("settings_route device_index=$index bridge_connected=${audioBridge.state.value.connected} " +
                    "route_matches=${MediaController.isMediaRoute(device.macAddress.value)}")
            }
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): LibrePodsService = this@LibrePodsService
    }

    private val binder = LocalBinder()

    private val _devices = MutableStateFlow<Map<MacAddress, Device<*, *, *>>>(emptyMap())
    val devices = _devices.asStateFlow()

    private val deviceJobs = ConcurrentHashMap<MacAddress, List<Job>>()
    private val deviceCreationLocks = ConcurrentHashMap<MacAddress, Mutex>()
    @Volatile private var destroying = false
    private var startedWithPermissions = false
    private val microphoneOwners = ConcurrentHashMap.newKeySet<MacAddress>()
    private val communicationArmed = ConcurrentHashMap<MacAddress, me.kavishdevar.librepods.audio.CommunicationAudioController>()
    private val audioDevices = ConcurrentHashMap<MacAddress, AppleDevice>()
    private val audioJobs = ConcurrentHashMap<MacAddress, Job>()
    private val sensorSuspensions = ConcurrentHashMap<MacAddress, Channel<Boolean>>()
    private val audioBridge by lazy { ShizukuAudioClient(this) }
    private var microphonePermissionMonitor: Job? = null
    private val audioControllers get() = (application as LibrePodsApplication).experimentalAudioControllers
    private val communicationControllers get() = (application as LibrePodsApplication).communicationAudioControllers
    private val gameControllers get() = (application as LibrePodsApplication).nativeGameModeControllers
    private val headTrackingControllers get() = (application as LibrePodsApplication).nativeHeadTrackingControllers
    private val microphoneStarts = ConcurrentHashMap<MacAddress, Job>()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val firmwareNotifications by lazy { FirmwareUpdateNotifications(this) }
    private val settingsRefresher: SettingsRefresher = SettingsRefresher(serviceScope, { destroying }, { audioControllers[it] },
        ::refreshDeviceIsCurrent, ::callBlocksSettingsRefresh, { microphoneOwners.isNotEmpty() || bleCaptureBlocked },
        ::stemDiscoveryBusy)
    private val wearMedia: WearMediaController = WearMediaController(serviceScope, { destroying }, devices, { audioBridge },
        ::callBlocksSettingsRefresh,
        ::isNearbyDeviceAudioConnected, { appDataRepository.settings.value.islandSettings.keepCompactVisible },
        { showIsland(device = it, type = IslandType.CONNECTED) }, { islandWindow.close() })
    private val nearbyDeferral: NearbyConnectDeferral = NearbyConnectDeferral({ device ->
        !destroying && devices.value[device.macAddress] === device &&
            device.bluetoothDevice.bondState == BluetoothDevice.BOND_BONDED
    }, ::isNearbyDeviceAudioConnected)
    private val nearbyConnector: NearbyConnector = NearbyConnector(
        scope = serviceScope,
        destroying = { destroying },
        devices = devices,
        deferral = nearbyDeferral,
        audioManager = { getSystemService(AudioManager::class.java) },
        attachAudio = ::attachExperimentalAudio,
        audioOwner = { audioDevices[it] },
        audioController = { audioControllers[it] },
        callActive = ::callBlocksSettingsRefresh,
        captureBusy = { microphoneOwners.isNotEmpty() || bleCaptureBlocked },
        settingsRefreshActive = { settingsRefresher.anyActive() },
        isAudioConnected = ::isNearbyDeviceAudioConnected,
        attachControl = { onDeviceConnected(it) },
    )
    private val batteryTracker: PairedBatteryTracker = PairedBatteryTracker({ destroying }, { bleCaptureBlocked }, devices, { islandWindow })
    private val backgroundAudioAccess by lazy { BackgroundAudioAccess(this) }
    private val bluetoothVolumeSync by lazy { BluetoothVolumeSync(this) }
    private var bluetoothVolumeSyncJob: Job? = null

    private data class VolumeOwner(val device: AppleDevice, val session: Long, val generation: Long) {
        fun current(): Boolean {
            val live = device.state.value
            return live.controlSession == session && live.stemOwnerGeneration == generation &&
                live.localControlPermitted && !live.recordingState.isRecording && !live.microphoneState.isActive
        }
    }
    private val backgroundAudioBinderReceived = Shizuku.OnBinderReceivedListener { ensureBackgroundAudioAccess() }
    private val backgroundAudioPermissionResult = Shizuku.OnRequestPermissionResultListener { _, result ->
        if (result == PackageManager.PERMISSION_GRANTED) ensureBackgroundAudioAccess()
    }
    private val bleHandler = Handler(Looper.getMainLooper())
    private val bleScan: BleScanController = BleScanController(this, bleHandler, { destroying }, { bleCaptureBlocked },
        { appDataRepository.settings.value.bleScanMode }, ::stopSelf, ::handleScanResult)
    private val nearbyVisits = NearbyAirPods.Visits()
    private var pairingModel: Int? = null
    private var nearbyPairing: NearbyPairingController? = null
    @Volatile private var bleCaptureBlocked = false
    private val connectionHaptics by lazy { ConnectionHaptics(this) }
    private val stemContextRevision = MutableStateFlow(0L)
    private val audioModeListener = AudioManager.OnModeChangedListener { mode ->
        if (mode != AudioManager.MODE_NORMAL) {
            // VoIP can keep the same output and never notify TelephonyManager.
            wearMedia.retireAll()
            MediaController.retireConversationForCall()
        }
        refreshStemContexts()
    }
    private val nativeAudioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            retireWearMediaForOtherRoute()
            checkBluetoothVolumeSync()
            updateConnectedAudioOutputs()
            devices.value.values.filterIsInstance<AppleDevice>().forEach { device ->
                if (hasNativeAudioOutput(device.bluetoothDevice))
                    serviceScope.launch(Dispatchers.IO) { onDeviceConnected(device.bluetoothDevice) }
            }
        }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            retireWearMediaForOtherRoute()
            checkBluetoothVolumeSync()
            updateConnectedAudioOutputs()
        }
    }

    private fun retireWearMediaForOtherRoute() {
        wearMedia.retireForOtherRoute()
        refreshStemContexts()
    }

    private fun refreshStemContexts() { stemContextRevision.update { it + 1 } }

    private val appleRepository by lazy {
        (application as LibrePodsApplication).appleRepository
    }

    private val appDataRepository by lazy {
        (application as LibrePodsApplication).appDataRepository
    }

    private val widgetConfigRepository by lazy {
        (application as LibrePodsApplication).widgetConfigRepository
    }

    @Suppress("unused")
    private val recordingRepository by lazy {
        (application as LibrePodsApplication).recordingRepository
    }

    private val healthConnectClient by lazy {
        (application as LibrePodsApplication).healthConnectClient
    }

    private val islandWindow: IslandWindow by lazy {
        (application as LibrePodsApplication).islandWindow
    }

    @Volatile private var isCallRinging = false
    private var headGestureOwner: AppleDevice? = null
    private class CallGestureSession(val controlSession: Long)
    private var headGestureSession: CallGestureSession? = null
    private var heartRateAlertOwner: AppleDevice? = null

    private fun canControlCall(device: AppleDevice): Boolean {
        val state = device.state.value
        return !destroying && isCallRinging && devices.value[device.macAddress] === device &&
            device.settings.value.headGesturesEnabled &&
            device.connectionState.value == ConnectionState.CONNECTED &&
            state.controlSession > 0 && state.liveWearReport &&
            (headGestureOwner !== device || headGestureSession?.controlSession == state.controlSession) &&
            state.componentState.any { it.status == ComponentStatus.IN_EAR }
    }

    @Synchronized private fun retireHeadGestures(device: AppleDevice? = null) {
        val owner = headGestureOwner ?: return
        if (device != null && owner !== device) return
        val session = headGestureSession
        headGestureOwner = null
        headGestureSession = null
        if (session != null) owner.stopHeadTracking(session)
    }

    @Synchronized private fun retireIneligibleHeadGestures(device: AppleDevice) {
        if (headGestureOwner === device && !canControlCall(device)) retireHeadGestures(device)
    }
    @Volatile private var telephonyCallState = TelephonyManager.CALL_STATE_IDLE
    private var registeredTelephony: TelephonyManager? = null

    private val telephonyCallback = object: TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            if (destroying) return
            telephonyCallState = state
            if (state != TelephonyManager.CALL_STATE_IDLE) MediaController.retireConversationForCall()
            refreshStemContexts()
            if (state != TelephonyManager.CALL_STATE_IDLE) wearMedia.retireAll()
            if (state != TelephonyManager.CALL_STATE_IDLE) nearbyConnector.retireIntent()
            if (state == TelephonyManager.CALL_STATE_RINGING) {
                isCallRinging = true
                synchronized(this@LibrePodsService) {
                    if (headGestureOwner?.let(::canControlCall) == true) return
                    retireHeadGestures()
                    devices.value.values.filterIsInstance<AppleDevice>().firstOrNull(::canControlCall)?.let { device ->
                        headGestureOwner = device
                        val session = CallGestureSession(device.state.value.controlSession).also { headGestureSession = it }
                        if (!canControlCall(device)) {
                            retireHeadGestures(device)
                            return
                        }
                        device.detectHeadGestures(session) { accept ->
                            synchronized(this@LibrePodsService) {
                                if (headGestureOwner !== device || headGestureSession !== session) return@detectHeadGestures
                                if (!canControlCall(device)) {
                                    retireHeadGestures(device)
                                    return@detectHeadGestures
                                }
                                // Retire the callback before calling Telecom; a second queued gesture cannot act.
                                isCallRinging = false
                                retireHeadGestures(device)
                                try {
                                    val telecomManager = getSystemService(TelecomManager::class.java)
                                    @Suppress("DEPRECATION")
                                    if (accept) telecomManager?.acceptRingingCall(VideoProfile.STATE_AUDIO_ONLY)
                                    else telecomManager?.endCall()
                                    Toast.makeText(this@LibrePodsService,
                                        getString(if (accept) R.string.call_accepted else R.string.call_rejected),
                                        Toast.LENGTH_SHORT).show()
                                } catch (e: Exception) {
                                    Log.e(TAG, "Error handling call gesture", e)
                                }
                            }
                        }
                    }
                }
            } else {
                isCallRinging = false
                retireHeadGestures()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        nearbyPairing?.refreshTheme()
    }

    override fun onCreate() {
        super.onCreate()
        BluetoothIdentitySettings.initialize(this)
        if (!hasNearbyDevicesPermissions(this)) {
            stopSelf()
            return
        }
        startedWithPermissions = true
        firmwareNotifications.createChannel()
        startPrivilegedAccess()
        startBackgroundAudioAccess()
        observeAppSettings()

        registerBluetoothReceivers()
        updateConnectedAudioOutputs(initial = true)
        getSystemService(AudioManager::class.java).registerAudioDeviceCallback(nativeAudioCallback, bleHandler)
        getSystemService(AudioManager::class.java).addOnModeChangedListener(mainExecutor, audioModeListener)

        nearbyPairing = NearbyPairingController(this, onInteractionChanged = {
            pairingModel = it
            if (it != null) nearbyConnector.retireIntent()
        },
            onInvitationRejected = nearbyVisits::retry) { paired ->
            islandWindow.suppressPairingOpening(paired.address, SystemClock.elapsedRealtimeNanos())
            serviceScope.launch(Dispatchers.IO) {
                try {
                    val device = createDevice(paired) as? AppleDevice
                    if (device != null) withContext(Dispatchers.Main.immediate) {
                        if (!destroying && devices.value[device.macAddress] === device &&
                            paired.bondState == BluetoothDevice.BOND_BONDED) {
                            nearbyPairing?.updatePairingBattery(paired, device.state.value.battery)
                        }
                    }
                    if (paired.uuids.isNullOrEmpty()) paired.fetchUuidsWithSdp()
                    else onDeviceConnected(paired)
                } catch (_: SecurityException) { stopSelf() }
            }
        }
        serviceScope.launch {
            loadDevices()
            bleScan.ready = true
            bleScan.start()
            devices.value.values.forEach { device ->
                launch(Dispatchers.IO) { onDeviceConnected(device.bluetoothDevice) }
            }
            while (isActive) {
                delay(5.seconds)
                checkBluetoothVolumeSync()
                refreshStemContexts()
                batteryTracker.expireProximity(SystemClock.elapsedRealtimeNanos())
                nearbyVisits.expire(SystemClock.elapsedRealtime(), pairingModel).forEach { nearbyPairing?.onNearbyDevice(it) }
                devices.value.values.filterIsInstance<AppleDevice>().forEach { it.expireNearbyBattery(System.currentTimeMillis()) }
            }
        }

        MediaController.initialize(getSystemService(AudioManager::class.java))

        refreshCallPermissions()
        startForegroundNotification()
    }

    /** Boot can start the service before onboarding grants phone permissions. Called on the main thread. */
    internal fun refreshCallPermissions() {
        if (destroying) return
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            if (registeredTelephony != null) {
                unregisterCallListener()
                telephonyCallback.onCallStateChanged(TelephonyManager.CALL_STATE_IDLE)
            }
            return
        }
        if (registeredTelephony != null) return
        val manager = getSystemService(TelephonyManager::class.java) ?: return
        try {
            manager.registerTelephonyCallback(mainExecutor, telephonyCallback)
            registeredTelephony = manager
        } catch (error: SecurityException) {
            Log.w(TAG, "Phone permission changed before registration", error)
        } catch (error: UnsupportedOperationException) {
            Log.w(TAG, "Phone call monitoring is unavailable", error)
        }
    }

    private fun unregisterCallListener() {
        val manager = registeredTelephony ?: return
        registeredTelephony = null
        runCatching { manager.unregisterTelephonyCallback(telephonyCallback) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!hasNearbyDevicesPermissions(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        refreshCallPermissions()
        when (intent?.action) {
            STOP_MICROPHONE -> audioControllers.values.forEach { it.stop() }
            STOP_COMMUNICATION -> communicationControllers.values.forEach { it.setEnabled(false) }
            // TODO: make this a sealed class or something, instead of stringly typed. also, make this different for widget so other apps can use it too
            "ACTION_SET_ANC_MODE" -> {
                val ancMode = intent.getIntExtra("ANC_MODE", -1)
                if (ancMode in 1..4) serviceScope.launch {
                    val device = try {
                        when {
                            intent.hasExtra(AppWidgetManager.EXTRA_APPWIDGET_ID) -> {
                                val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,
                                    AppWidgetManager.INVALID_APPWIDGET_ID)
                                if (widgetId <= AppWidgetManager.INVALID_APPWIDGET_ID) null
                                else widgetConfigRepository.getWidgetConfig(widgetId)?.let { devices.value[it.macAddress] }
                            }
                            intent.hasExtra("MAC_ADDRESS") -> intent.getStringExtra("MAC_ADDRESS")
                                ?.let { runCatching { MacAddress(it) }.getOrNull() }
                                ?.let { devices.value[it] }
                            else -> devices.value.values.filterIsInstance<AppleDevice>()
                                .firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(TAG, "Could not resolve the requested ANC device", failure)
                        return@launch
                    }
                    if (!destroying && hasNearbyDevicesPermissions(this@LibrePodsService) &&
                        device is AppleDevice && devices.value[device.macAddress] === device &&
                        device.connectionState.value == ConnectionState.CONNECTED) {
                        Log.i(TAG, "Setting ANC mode to $ancMode for device ${device.macAddress.toRedactedString()}")
                        device.aacp.queueUiControl(ControlCommandIdentifier.LISTENING_MODE, byteArrayOf(ancMode.toByte()))
                    } else {
                        Log.w(TAG, "Requested ANC device is unavailable")
                    }
                }
            }
        }

        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        destroying = true
        unregisterCallListener()
        BatteryWidget.publish(this, emptySet())
        audioBridge.close()
        if (Build.VERSION.SDK_INT >= 37) {
            runCatching { Shizuku.removeBinderReceivedListener(backgroundAudioBinderReceived) }
            runCatching { Shizuku.removeRequestPermissionResultListener(backgroundAudioPermissionResult) }
        }
        if (!startedWithPermissions) {
            serviceScope.cancel()
            bleHandler.removeCallbacksAndMessages(null)
            super.onDestroy()
            return
        }
        isCallRinging = false
        retireHeadGestures()
        clearHeartRateAlert()
        setExperimentalAudioBlocked(true)
        microphonePermissionMonitor?.cancel()
        audioDevices.keys.toList().forEach(::detachExperimentalAudio)
        deviceJobs.values.flatten().forEach { it.cancel() }
        devices.value.values.filterIsInstance<AppleDevice>().forEach(AppleDevice::releaseControl)
        nearbyPairing?.close()
        islandWindow.close()
        islandWindow.clearPairingOpening()
        serviceScope.cancel()
        getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(nativeAudioCallback)
        getSystemService(AudioManager::class.java).removeOnModeChangedListener(audioModeListener)
        bleHandler.removeCallbacksAndMessages(null)
        unregisterBluetoothReceivers()
        stopBleScanner()
        batteryTracker.clear()
        nearbyDeferral.clearDeferrals()
        connectionHaptics.clear()

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun startPrivilegedAccess() {
        serviceScope.launch {
            audioBridge.state.collect { state ->
                if (state.connected) {
                    ensureBackgroundAudioAccess()
                    checkBluetoothVolumeSync()
                }
            }
        }
        audioBridge.connect()
    }

    private fun startBackgroundAudioAccess() {
        if (Build.VERSION.SDK_INT < 37) return
        runCatching {
            Shizuku.addBinderReceivedListener(backgroundAudioBinderReceived)
            Shizuku.addRequestPermissionResultListener(backgroundAudioPermissionResult)
        }.onFailure { Log.w(TAG, "Could not observe Shizuku background audio access", it) }
        ensureBackgroundAudioAccess()
    }

    private fun ensureBackgroundAudioAccess() {
        if (Build.VERSION.SDK_INT < 37 || destroying || !startedWithPermissions) return
        serviceScope.launch(Dispatchers.IO) {
            if (!destroying) {
                if (audioBridge.isRoot) audioBridge.ensureOwnBackgroundAudio()
                else backgroundAudioAccess.ensureAllowed()
            }
        }
    }

    /** Active A2DP changes need checking even when Android retains both output endpoints. */
    private fun checkBluetoothVolumeSync() {
        if (destroying || !startedWithPermissions) return
        audioBridge.connect()
        // Retire the previous route's transient state even while its repair is still running.
        selectBluetoothVolumeSyncRoute()
        if (bluetoothVolumeSyncJob?.isActive == true) return
        val operation = serviceScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            repeat(2) { attempt ->
                if (attempt != 0) delay(750)
                try {
                    val owner = selectBluetoothVolumeSyncRoute() ?: return@launch
                    val device = owner.device
                    val controller = audioControllers[device.macAddress] ?: return@launch
                    val caller = currentCoroutineContext()[Job]
                    fun current() = caller?.isActive == true && refreshDeviceIsCurrent(device) &&
                        audioControllers[device.macAddress] === controller && !callBlocksSettingsRefresh() &&
                        !settingsRefresher.isRefreshing(device.macAddress) && microphoneOwners.isEmpty() &&
                        !bleCaptureBlocked && owner.current()
                    if (!current() || !controller.tryBeginSettingsRefresh()) return@launch
                    try {
                        // Reserve volume through the entire repair, including any delayed ramp steps.
                        MediaController.withIdleMediaVolume {
                            if (audioBridge.isRoot)
                                audioBridge.checkVolumeSync(device.macAddress.value, device, ::current)
                            else bluetoothVolumeSync.check(device.macAddress.value, device, ::current)
                        }
                    } finally {
                        controller.endSettingsRefresh()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("BluetoothVolumeSync", "Could not check selected AirPods volume sync", error)
                }
            }
        }
        bluetoothVolumeSyncJob = operation
        operation.start()
    }

    @Synchronized private fun selectBluetoothVolumeSyncRoute(): VolumeOwner? {
        val route = runCatching {
            getSystemService(AudioManager::class.java).getAudioDevicesForAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            ).singleOrNull()?.takeIf { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        }.getOrElse {
            Log.w("BluetoothVolumeSync", "Could not resolve selected media route", it)
            null
        }
        val device = route?.let { output -> devices.value.values.filterIsInstance<AppleDevice>()
            .singleOrNull { it.macAddress.value.equals(output.address, ignoreCase = true) } }
        val state = device?.state?.value
        val owner = if (device != null && state != null && state.localControlPermitted)
            VolumeOwner(device, state.controlSession, state.stemOwnerGeneration) else null
        // The output can stay selected across a handoff, or change without a handoff.
        val address = if (device != null && owner == null) null else route?.address
        val control = owner?.let { BluetoothVolumeSync.Control(it.session, it.generation) }
        bluetoothVolumeSync.selectRoute(address, control = control)
        audioBridge.selectVolumeSyncRoute(address, control)
        return owner
    }

    fun isNearbyDeviceAudioConnected(device: AppleDevice): Boolean = runCatching {
        !destroying && devices.value[device.macAddress] === device &&
            device.bluetoothDevice.bondState == BluetoothDevice.BOND_BONDED &&
            getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && it.address.equals(device.macAddress.value, true)
            }
    }.getOrDefault(false)

    private fun updateConnectedAudioOutputs(initial: Boolean = false) {
        if (destroying || !startedWithPermissions) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            bleHandler.post { updateConnectedAudioOutputs(initial) }
            return
        }
        if (!initial && !runCatching {
                getSystemService(BluetoothManager::class.java)?.adapter?.state == BluetoothAdapter.STATE_ON
            }.getOrDefault(false)) return
        val outputs = runCatching {
            getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                .mapNotNull { it.address.takeIf(String::isNotBlank) }.toSet()
        }.getOrNull() ?: return
        val paired = runCatching {
            devices.value.values.filterIsInstance<AppleDevice>().filter {
                it.bluetoothDevice.bondState == BluetoothDevice.BOND_BONDED
            }.map { it.macAddress.value }.toSet()
        }.getOrNull() ?: return
        connectionHaptics.update(outputs, paired)
        bleScan.onAudioConnectionChanged(outputs.any { output -> paired.any { it.equals(output, ignoreCase = true) } })
    }

    private fun hasNativeAudioOutput(device: BluetoothDevice): Boolean = runCatching {
        device.bondState == BluetoothDevice.BOND_BONDED &&
            getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO) &&
                    it.address.equals(device.address, true)
            }
    }.getOrDefault(false)

    /** A presentation hint only: the Nearby label still requires the real audio-output predicate. */
    fun shouldDeferNearbyConnect(device: AppleDevice): Boolean = nearbyDeferral.shouldDefer(device)

    /** An explicit tap connects the selected media profile. A control socket alone is insufficient. */
    suspend fun connectNearbyDevice(device: AppleDevice, stillRequested: () -> Boolean = { true }): Boolean =
        nearbyConnector.connect(device, stillRequested)

    /** Null means that this exact device can currently refresh its control session. */
    fun deviceSettingsRefreshReadiness(device: AppleDevice): DeviceSettingsRefreshResult? = settingsRefresher.readiness(device)

    suspend fun refreshDeviceSettings(device: AppleDevice): DeviceSettingsRefreshResult = settingsRefresher.refresh(device)

    suspend fun refreshStemDiscovery(device: AppleDevice, session: Long, mode: StemDiscoveryMode): DeviceSettingsRefreshResult =
        settingsRefresher.refreshStemDiscovery(device, session, mode)

    private fun stemDiscoveryBusy(device: AppleDevice, playing: Boolean): Boolean = runCatching {
        val tracking = headTrackingControllers[device.macAddress]
        microphoneStarts.containsKey(device.macAddress) || tracking?.state?.value?.active == true ||
            tracking?.isCalibrationActive() == true || !device.matchesStemPlayback(playing)
    }.getOrDefault(true)

    private fun refreshDeviceIsCurrent(device: AppleDevice): Boolean = runCatching {
        !destroying && devices.value[device.macAddress] === device && audioDevices[device.macAddress] === device &&
            device.bluetoothDevice.bondState == BluetoothDevice.BOND_BONDED &&
            device.connectionState.value == ConnectionState.CONNECTED
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun callBlocksSettingsRefresh(): Boolean {
        if (telephonyCallState != TelephonyManager.CALL_STATE_IDLE) return true
        if (runCatching { getSystemService(AudioManager::class.java)?.mode }.getOrNull() != AudioManager.MODE_NORMAL) return true
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            return runCatching { getSystemService(TelephonyManager::class.java)?.callState != TelephonyManager.CALL_STATE_IDLE }
                .getOrDefault(true)
        }
        return false
    }

    private fun attachExperimentalAudio(device: AppleDevice) {
        val address = device.macAddress
        if (audioDevices[address] === device) return
        detachExperimentalAudio(address)
        val controller = ExperimentalAudioController(this, device) { active ->
            setMicrophoneActive(address, active)
        }
        audioDevices[address] = device
        audioControllers[address] = controller
        val game = if (Build.VERSION.SDK_INT == 37)
            me.kavishdevar.librepods.utils.NativeGameModeController(device, serviceScope,
                restartPlayback = { current, awaitSuspend ->
                    if (!current()) false else {
                        audioBridge.connect()
                        val connected = withTimeoutOrNull(1500) { audioBridge.state.first { it.connected } }
                        connected != null && audioBridge.restartOwnedMedia(address.value, current, awaitSuspend)
                    }
                }) {
                destroying || audioDevices[address] !== device || callBlocksSettingsRefresh() ||
                    microphoneOwners.isNotEmpty() || settingsRefresher.anyActive() || bleCaptureBlocked ||
                    device.settingsOperationPending ||
                    device.state.value.hearingModes.pending != null || device.state.value.accommodationsRequest.pending
            }.also { controller ->
                gameControllers[address] = controller
                device.aacp.shortMotionPublished = { controller.state.value.shortMotionPublished }
            }
        else null
        if (nativeSpatialVersion) {
            headTrackingControllers[address] = me.kavishdevar.librepods.audio.NativeHeadTrackingController(
                device, serviceScope,
                hostBlocked = {
                    destroying || callBlocksSettingsRefresh() || microphoneOwners.isNotEmpty() ||
                        settingsRefresher.anyActive() || bleCaptureBlocked ||
                        getSystemService(AudioManager::class.java).activeRecordingConfigurations.isNotEmpty() ||
                        communicationControllers.values.any { it.ownsSession || it.hasPreparedRoute }
                },
                deviceCurrent = {
                    !destroying && audioDevices[address] === device &&
                        audioDevices.values.count { it.connectionState.value == ConnectionState.CONNECTED } == 1
                },
                gameMode = game?.state)
        }
        lateinit var communication: me.kavishdevar.librepods.audio.CommunicationAudioController
        communication = me.kavishdevar.librepods.audio.CommunicationAudioController(this, device, controller,
            deviceCurrent = { !destroying && audioDevices[address] === device && audioControllers[address] === controller },
            armForeground = { armed -> armCommunication(address, communication, armed) },
            suspendGame = { game?.suspendForMicrophone() != false },
            startInput = { consumer, current -> startCallMicrophone(device, communication, consumer, current) },
            released = {
                if (audioControllers[address] === controller && controller.microphone.state.value.phase in
                    listOf(MicrophonePhase.IDLE, MicrophonePhase.ERROR)) game?.resumeAfterMicrophone()
            })
        communicationControllers[address] = communication
        val suspensions = Channel<Boolean>(Channel.CONFLATED)
        sensorSuspensions[address] = suspensions
        device.recordingHandler = { recording ->
            if (recording == null) {
                microphoneStarts.remove(address)?.cancel()
                controller.stop()
                if (controller.microphone.state.value.phase in listOf(MicrophonePhase.IDLE, MicrophonePhase.ERROR))
                    game?.resumeAfterMicrophone()
                true
            } else requestMicrophoneStart(device, controller, { controller.startRecording(recording.file) })
        }
        audioJobs[address] = serviceScope.launch {
            if (game != null) launch {
                device.settings.map {
                    Triple(it.nativeGameModeEnabled, it.nativeGameReceiverTargetMs, it.nativeGameAdaptiveBuffer)
                }.distinctUntilChanged().collect { (enabled, targetMs, adaptive) ->
                    game.setDesiredOn(enabled, targetMs, adaptive)
                }
            }
            launch(Dispatchers.IO) {
                for (suspended in suspensions) device.setSensorsSuspended(suspended)
            }
            controller.microphone.state.collect { state ->
                device.updateMicrophoneState {
                    it.copy(isActive = state.phase == MicrophonePhase.CAPTURING,
                        durationMs = state.pcmDurationMs, packetsReceived = state.receivedPackets,
                        level = state.level)
                }
                if (state.phase in listOf(MicrophonePhase.IDLE, MicrophonePhase.RECOVERING, MicrophonePhase.ERROR)) {
                    device.updateRecordingState { it.copy(isRecording = false) }
                }
                if (state.phase in listOf(MicrophonePhase.IDLE, MicrophonePhase.ERROR) &&
                    !microphoneStarts.containsKey(address) && communicationControllers[address]?.ownsSession != true)
                    game?.resumeAfterMicrophone()
            }
        }
    }

    /** No call-route admission yet. Accepted requests own the consumer even if start is cancelled. */
    internal fun startLiveMicrophone(device: AppleDevice, consumer: LivePcmConsumer): AutoCloseable? {
        return startMicrophoneConsumer(device, consumer)
    }

    private fun startCallMicrophone(device: AppleDevice,
        call: me.kavishdevar.librepods.audio.CommunicationAudioController,
        consumer: me.kavishdevar.librepods.audio.CallPcmConsumer,
        current: () -> Boolean): AutoCloseable? {
        fun permit() = current() && communicationControllers[device.macAddress] === call &&
            call.hasPreparedRoute && call.ownsInput(consumer)
        if (!permit()) return null
        return startMicrophoneConsumer(device, consumer, ::permit)
    }

    private fun startMicrophoneConsumer(device: AppleDevice, consumer: LivePcmConsumer,
        callPermit: (() -> Boolean)? = null): AutoCloseable? {
        val controller = audioControllers[device.macAddress] ?: return null
        val lock = Any()
        var closed = false
        var pending: Job? = null
        val accepted = requestMicrophoneStart(device, controller,
            { synchronized(lock) { !closed && if (callPermit == null) controller.startLive(consumer)
                else controller.startLiveForCall(consumer, callPermit) } },
            { consumer.close() }, { pending = it }, callPermit)
        if (!accepted) return null
        return AutoCloseable {
            synchronized(lock) {
                if (!closed) {
                    closed = true
                    pending?.let {
                        microphoneStarts.remove(device.macAddress, it)
                        it.cancel()
                    }
                    controller.stopLive(consumer)
                }
            }
        }
    }

    private fun requestMicrophoneStart(
        device: AppleDevice,
        controller: ExperimentalAudioController,
        start: () -> Boolean,
        onNotStarted: () -> Unit = {},
        onQueued: (Job) -> Unit = {},
        callPermit: (() -> Boolean)? = null,
    ): Boolean {
        val address = device.macAddress
        val socket = device.aacp.captureAudioSocket() ?: return false
        val game = gameControllers[address]
        fun current() = !destroying && audioDevices[address] === device && audioControllers[address] === controller &&
            gameControllers[address] === game && device.aacp.ownsAudioSocket(socket) &&
            (callPermit == null || callPermit()) &&
            (!callBlocksSettingsRefresh() || callPermit?.invoke() == true) &&
            !bleCaptureBlocked && !settingsRefresher.anyActive()
        if (!current() || microphoneStarts.containsKey(address)) return false
        // An Off receiver can still owe local clock cleanup. Only the controller
        // knows whether it can admit the microphone immediately.
        if (game == null) return start()
        val started = java.util.concurrent.atomic.AtomicBoolean()
        val request = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (game.suspendForMicrophone() && current() &&
                    microphoneStarts[address] === coroutineContext[Job]) started.set(start())
            } finally {
                coroutineContext[Job]?.let { microphoneStarts.remove(address, it) }
                if (!started.get() && !microphoneStarts.containsKey(address) &&
                    audioControllers[address] === controller && gameControllers[address] === game) {
                    device.updateRecordingState { it.copy(isRecording = false) }
                    if (controller.microphone.state.value.phase in listOf(MicrophonePhase.IDLE, MicrophonePhase.ERROR))
                        game.resumeAfterMicrophone()
                }
            }
        }
        if (microphoneStarts.putIfAbsent(address, request) != null) {
            request.cancel()
            return false
        }
        // Completion also runs when a queued lazy start is cancelled before its body executes.
        request.invokeOnCompletion {
            microphoneStarts.remove(address, request)
            if (!started.get()) runCatching(onNotStarted)
        }
        onQueued(request)
        request.start()
        return true
    }

    private fun detachExperimentalAudio(address: MacAddress) {
        headTrackingControllers.remove(address)?.close()
        communicationControllers.remove(address)?.let { call ->
            communicationArmed.remove(address, call)
            call.close()
        }
        microphoneStarts.remove(address)?.cancel()
        gameControllers.remove(address)?.close()
        audioDevices.remove(address)?.apply {
            aacp.shortMotionPublished = null
            recordingHandler = null
        }
        sensorSuspensions.remove(address)?.close()
        audioJobs.remove(address)?.cancel()
        audioControllers.remove(address)?.let { it.onDisconnected(); it.close() }
        setMicrophoneActive(address, false)
    }

    private fun microphonePermissionAllowed(address: MacAddress? = null): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        val owners = if (address == null) microphoneOwners.toSet() else microphoneOwners + address
        val callOwnsMute = owners.isNotEmpty() && owners.all { communicationControllers[it]?.let { call ->
            call.hasPreparedRoute || call.ownsMicrophoneCapture
        } == true }
        if (getSystemService(AudioManager::class.java).isMicrophoneMute && !callOwnsMute) return false
        if (owners.any { audioControllers[it]?.bridge?.isMicrophonePrivacyBlocked() != false }) return false
        return runCatching {
            val mode = getSystemService(AppOpsManager::class.java)
                .checkOpNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, applicationInfo.uid, packageName)
            mode != AppOpsManager.MODE_IGNORED && mode != AppOpsManager.MODE_ERRORED
        }.getOrDefault(false)
    }

    private fun armCommunication(address: MacAddress,
        owner: me.kavishdevar.librepods.audio.CommunicationAudioController, active: Boolean): Boolean {
        if (!active) {
            if (!communicationArmed.remove(address, owner)) return true
            if (!destroying) startForegroundNotification()
            return true
        }
        val controller = audioControllers[address] ?: return false
        if (destroying || communicationControllers[address] !== owner || !controller.bridge.hasRootPrivileges ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            controller.bridge.isMicrophonePrivacyBlocked() ||
            !ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return false
        communicationArmed[address] = owner
        return try { startForegroundNotification(); true } catch (_: Exception) {
            communicationArmed.remove(address, owner)
            false
        }
    }

    private fun setMicrophoneActive(address: MacAddress, active: Boolean) {
        if (active) nearbyConnector.retireIntent()
        if (active && address in microphoneOwners) return
        if (active) {
            check(!settingsRefresher.anyActive()) { "Wait for the settings refresh to finish." }
            check(!destroying && microphonePermissionAllowed(address)) { "Allow microphone access first." }
            if (address !in microphoneOwners) {
                check(ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                    (communicationArmed.containsKey(address) && communicationControllers[address]?.hasPreparedRoute == true)) {
                    "Open LibrePods before starting the microphone."
                }
                microphoneOwners += address
                try { startForegroundNotification() } catch (error: Exception) {
                    microphoneOwners -= address
                    throw error
                }
            }
        } else if (!microphoneOwners.remove(address)) return
        sensorSuspensions[address]?.trySend(active)
        val anyActive = microphoneOwners.isNotEmpty()
        MediaController.setMicrophoneCaptureActive(anyActive)
        setExperimentalAudioBlocked(anyActive || destroying)
        if (!destroying) startForegroundNotification()
        if (!anyActive) {
            microphonePermissionMonitor?.cancel()
            microphonePermissionMonitor = null
        } else if (microphonePermissionMonitor?.isActive != true) {
            microphonePermissionMonitor = serviceScope.launch {
                while (isActive && !destroying) {
                    if (!microphonePermissionAllowed()) {
                        audioControllers.values.forEach { it.onPermissionRevoked() }
                        break
                    }
                    delay(250)
                }
            }
        }
    }

    private suspend fun onDeviceConnected(bluetoothDevice: BluetoothDevice) {
        if (!hasNearbyDevicesPermissions(this)) { stopSelf(); return }
        try {
            // Android can report bonding and service discovery before publishing the audio route.
            // Register the identified pair now so the audio callback can find it later.
            if (destroying) return
            val device = createDevice(bluetoothDevice) ?: return
            if (destroying || !hasNativeAudioOutput(bluetoothDevice)) return
            if (device.bluetoothDevice.bondState != BluetoothDevice.BOND_BONDED ||
                device.connectionState.value in setOf(ConnectionState.CONNECTED, ConnectionState.CONNECTING)) return
            if (device is AppleDevice) withContext(Dispatchers.Main.immediate) {
                if (!destroying && devices.value[device.macAddress] === device) attachExperimentalAudio(device)
            }
            fun current() = !destroying &&
                devices.value[device.macAddress] === device && hasNativeAudioOutput(bluetoothDevice)
            if (!current()) return
            if (device is AppleDevice) device.connect(::current) else device.connect()
        } catch (_: SecurityException) { stopSelf() }
    }

    private fun onDeviceDisconnected(mac: MacAddress, temporaryFirmwareLoss: Boolean = false) {
        (devices.value[mac] as? AppleDevice)?.let {
            retireHeadGestures(it)
            clearHeartRateAlert(it)
        }
        (devices.value[mac] as? AppleDevice)?.let { nearbyDeferral.observeMedia(it, BluetoothProfile.STATE_DISCONNECTED) }
        detachExperimentalAudio(mac)
        Log.i(TAG, "Device disconnected: ${mac.toRedactedString()}")
        devices.value[mac]?.let { if (it is AppleDevice) it.disconnectControl(temporaryFirmwareLoss) else it.disconnect() }
        updateDeviceNotification(device = devices.value[mac] ?: return)
    }

    private suspend fun loadDevices() {
        if (!hasNearbyDevicesPermissions(this)) { stopSelf(); return }
        try {
            val adapter = getSystemService(BluetoothManager::class.java).adapter ?: return
            for (bluetoothDevice in adapter.bondedDevices) createDevice(bluetoothDevice)
        } catch (_: SecurityException) {
            stopSelf()
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent) {
            if (!hasNearbyDevicesPermissions(this@LibrePodsService)) { stopSelf(); return }
            try {
                when (intent.action) {
                    A2DP_ACTIVE_DEVICE_CHANGED -> {
                        val active = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        devices.value.values.filterIsInstance<AppleDevice>().forEach {
                            if (it.bluetoothDevice != active) it.observeMticPlayback(null)
                        }
                        retireWearMediaForOtherRoute()
                        checkBluetoothVolumeSync()
                        return
                    }
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF -> {
                        bleScan.onScreenChanged(intent.action == Intent.ACTION_SCREEN_ON)
                        refreshStemContexts()
                        return
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        refreshStemContexts()
                        return
                    }
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON) {
                            if (bleScan.requested) serviceScope.launch {
                                loadDevices()
                                updateConnectedAudioOutputs()
                                bleScan.start()
                            }
                        } else {
                            devices.value.values.filterIsInstance<AppleDevice>().forEach {
                                it.aacp.disallowFirmwareResume()
                                bluetoothVolumeSync.forget(it)
                                audioBridge.forgetVolumeSync(it)
                            }
                            bleScan.stopActive()
                            nearbyPairing?.cancelPending()
                            nearbyVisits.clear()
                            batteryTracker.clearProximity()
                            nearbyDeferral.clear()
                            connectionHaptics.clear()
                            islandWindow.clearPairingOpening()
                            islandWindow.close()
                        }
                        return
                    }
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        val changed = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        if (changed != null && changed.bondState == BluetoothDevice.BOND_BONDED) {
                            serviceScope.launch(Dispatchers.IO) { onDeviceConnected(changed) }
                        } else if (changed != null && changed.bondState == BluetoothDevice.BOND_NONE) {
                            nearbyPairing?.updatePairingBattery(changed, emptySet())
                            val address = MacAddress(changed.address)
                            bluetoothVolumeSync.forget(address.value)
                            audioBridge.forgetVolumeSync(address.value)
                            onDeviceDisconnected(address)
                            deviceJobs.remove(address)?.forEach { it.cancel() }
                            _devices.update { it - address }
                            wearMedia.retireIfIneligible(address)
                            updateWidgets()
                            firmwareNotifications.forget(address)
                            updateConnectedAudioOutputs()
                            batteryTracker.forget(address)
                            nearbyDeferral.forget(address)
                            islandWindow.clearPairingOpening(address.value)
                            islandWindow.closePaired(address.value)
                        }
                    }
                }
                val bluetoothDevice = intent.getParcelableExtra(
                    "android.bluetooth.device.extra.DEVICE",
                    BluetoothDevice::class.java
                )
                val action = intent.action

                if (bluetoothDevice != null) {
                    when (action) {
                        BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED -> {
                            val device = devices.value[MacAddress(bluetoothDevice.address)] as? AppleDevice ?: return
                            if (device.audioDiagnostics.isEnabled) device.observeMticPlayback(a2dpPlayingEdge(intent))
                        }
                        BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                            if (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) in setOf(
                                    BluetoothProfile.STATE_DISCONNECTING, BluetoothProfile.STATE_DISCONNECTED)) {
                                bluetoothVolumeSync.forget(bluetoothDevice.address)
                                audioBridge.forgetVolumeSync(bluetoothDevice.address)
                            }
                            checkBluetoothVolumeSync()
                            (devices.value[MacAddress(bluetoothDevice.address)] as? AppleDevice)?.let {
                                it.observeMticPlayback(null)
                                nearbyDeferral.observeMedia(it, intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1))
                                islandWindow.updatePairedBattery(it)
                            }
                        }
                        BluetoothDevice.ACTION_ACL_CONNECTED -> {
                            if (bluetoothDevice.uuids == null) {
                                bluetoothDevice.fetchUuidsWithSdp()
                            } else {
                                serviceScope.launch(Dispatchers.IO) { onDeviceConnected(bluetoothDevice) }
                            }
                        }

                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                            val address = MacAddress(bluetoothDevice.address)
                            val transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
                            val apple = devices.value[address] as? AppleDevice
                            if (apple != null) observeStemDisconnect(apple, transport)
                            if (transport != BluetoothDevice.TRANSPORT_LE || apple?.aacp?.hasClassicControl() != true)
                                onDeviceDisconnected(address, temporaryFirmwareLoss = true)
                        }

                        BluetoothDevice.ACTION_UUID -> serviceScope.launch(Dispatchers.IO) { onDeviceConnected(bluetoothDevice) }
                    }
                }
            } catch (_: SecurityException) { stopSelf() }
        }
    }

    private fun observeStemDisconnect(apple: AppleDevice, transport: Int) {
        if (apple.aacp.stemLinkDeadline.value == 0L && !apple.settings.value.automaticStemDiscovery) return
        val classic = when (transport) {
            BluetoothDevice.TRANSPORT_BREDR -> true
            BluetoothDevice.TRANSPORT_AUTO -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
                apple.bluetoothAdapter.isEnabled && !apple.bluetoothDevice.isConnected(BluetoothDevice.TRANSPORT_BREDR)
            else -> false
        }
        Log.i(TAG, "Stem discovery ACL transport=$transport classicEnded=$classic")
        apple.aacp.observeStemLinkLoss(classic)
    }

    private fun a2dpPlayingEdge(intent: Intent): Boolean? {
        val previous = intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
        val current = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
        return when {
            previous == BluetoothA2dp.STATE_NOT_PLAYING && current == BluetoothA2dp.STATE_PLAYING -> true
            previous == BluetoothA2dp.STATE_PLAYING && current == BluetoothA2dp.STATE_NOT_PLAYING -> false
            else -> null
        }
    }

    fun registerBluetoothReceivers() {
        val intentFilter = IntentFilter().apply {
            addAction("android.bluetooth.device.action.ACL_CONNECTED")
            addAction("android.bluetooth.device.action.ACL_DISCONNECTED")
            addAction("android.bluetooth.device.action.UUID")
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED)
            addAction(A2DP_ACTIVE_DEVICE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }

        registerReceiver(bluetoothReceiver, intentFilter, RECEIVER_EXPORTED)
    }

    fun unregisterBluetoothReceivers() {
        unregisterReceiver(bluetoothReceiver)
    }

    private fun handleScanResult(result: ScanResult) {
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val observed = result.timestampNanos
        if (observed < 0 || observed > nowNanos || nowNanos - observed >= 15_000_000_000L) return
        val manufacturer = result.scanRecord?.getManufacturerSpecificData(0x004c) ?: return
        if (CaseBatteryReport.encryptedBlock(manufacturer) != null) {
            batteryTracker.handleCaseBattery(manufacturer, observed, System.currentTimeMillis() - (nowNanos - observed) / 1_000_000)
            return
        }
        val proximity = NearbyAirPods.proximityRecord(manufacturer) ?: return
        val address = result.device.address
        val observedAt = System.currentTimeMillis() - (nowNanos - observed) / 1_000_000
        batteryTracker.observeProximity(address, manufacturer, observed, observedAt, nowNanos)
        val owned = devices.value.values.filterIsInstance<AppleDevice>().firstOrNull { device ->
            device.bluetoothDevice.bondState == BluetoothDevice.BOND_BONDED &&
                device.state.value.magicKeys[MagicKeyType.IRK]?.let { verifyRPA(address, it) } == true
        }
        val lidEvent = NearbyAirPods.lidEvent(manufacturer)
        if (Log.isLoggable(NEARBY_SCAN_TAG, Log.DEBUG)) {
            Log.d(NEARBY_SCAN_TAG, "Proximity: ageMs=${(nowNanos - observed) / 1_000_000}, " +
                "rssi=${result.rssi}, " +
                "subtype=${proximity[2].toInt() and 255}, flags=${proximity[5].toInt() and 255}, " +
                "lid=${lidEvent?.lidOpen}, owned=${owned != null}, " +
                "rpaShaped=${address.substringBefore(':').toIntOrNull(16)?.and(0xc0) == 0x40}, " +
                "nativeBonded=${result.device.bondState == BluetoothDevice.BOND_BONDED}, " +
                "storedAddress=${devices.value.keys.any { it.value.equals(address, ignoreCase = true) }}, " +
                "knownDevices=${devices.value.size}, " +
                "keyedDevices=${devices.value.values.filterIsInstance<AppleDevice>().count { it.state.value.magicKeys.containsKey(MagicKeyType.IRK) }}, " +
                "encryptedBatteryKey=${owned?.state?.value?.magicKeys?.containsKey(MagicKeyType.ENC_KEY) == true}")
        }
        lidEvent?.let { event ->
            nearbyVisits.observeScan(address, event, result.rssi, observed / 1_000_000, owned != null, pairingModel)?.let {
                nearbyPairing?.onNearbyDevice(it, observed)
            }
        }
        val device = owned ?: return
        val report = batteryTracker.acceptOwnedReport(device, address, manufacturer, observed, observedAt) {
            nearbyDeferral.forgetLid(device.macAddress)
        } ?: return
        val opening = report.lidOpen?.let { open ->
            islandWindow.observePairedCaseLid(device.macAddress.value, open, observed)
            nearbyDeferral.observeCase(device, open)
        } == true
        device.receiveNearbyBattery(report.batteries, observedAt)
        islandWindow.updatePairedBattery(device, report.model)
        if (opening && device.settings.value.showIslandPopup) {
            islandWindow.showPairedLid(device, report.model, observed,
                onConnect = { connectNearbyDevice(device) },
                isAudioConnected = { isNearbyDeviceAudioConnected(device) },
                deferConnectAction = { shouldDeferNearbyConnect(device) })
            if (Log.isLoggable(NEARBY_SCAN_TAG, Log.DEBUG))
                Log.d(NEARBY_SCAN_TAG, "Lid advertisement to paired overlay: ${(SystemClock.elapsedRealtimeNanos() - observed) / 1_000_000}ms")
        }
    }

    fun setExperimentalAudioBlocked(active: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            bleHandler.post { setExperimentalAudioBlocked(active) }
            return
        }
        if (destroying || bleCaptureBlocked == active) return
        bleCaptureBlocked = active
        nearbyPairing?.setBlocked(active)
        if (active) bleScan.stopActive() else if (bleScan.requested) bleScan.start()
    }

    private fun stopBleScanner() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            bleHandler.post { stopBleScanner() }
            return
        }
        bleScan.stop()
        nearbyVisits.clear().forEach { nearbyPairing?.onNearbyDevice(it) }
    }
    private suspend fun createDevice(bluetoothDevice: BluetoothDevice): Device<*, *, *>? {
        if (!hasNearbyDevicesPermissions(this)) { stopSelf(); return null }
        return try {
            val address = MacAddress(bluetoothDevice.address)
            deviceCreationLocks.computeIfAbsent(address) { Mutex() }.withLock {
                devices.value[address]?.let { return@withLock it }
                if (destroying || bluetoothDevice.bondState != BluetoothDevice.BOND_BONDED) return@withLock null
                // Saved identity and keys remain useful before Classic reconnect/SDP fills Android's UUID cache.
                val entity = appleRepository.load(address)
                if (destroying || !canLoadAppleDevice(
                        bonded = bluetoothDevice.bondState == BluetoothDevice.BOND_BONDED,
                        savedAppleDevice = entity != null,
                        advertisesAacp = bluetoothDevice.uuids?.contains(
                            ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")) == true)) return@withLock null
                val device = AppleDevice(this, getSystemService(BluetoothManager::class.java).adapter,
                    bluetoothDevice, ConnectionState.DISCONNECTED)
                device.onExplicitConnect = {
                    nearbyConnector.retireIntent()
                    for (other in devices.value.values) {
                        if (other is AppleDevice && other !== device) other.aacp.disallowFirmwareResume()
                    }
                    { !destroying && devices.value[address] === device }
                }
                device.onExplicitDisconnect = nearbyConnector::retireIntent
                entity?.let {
                    device.loadInitialState(AppleState(capabilities = it.cache.capabilities, magicKeys = it.cache.magicKeys,
                        controlStates = it.cache.controlStates, batteryHealth = it.cache.batteryHealth), it.settings, it.metadata)
                }
                if (destroying || bluetoothDevice.bondState != BluetoothDevice.BOND_BONDED) return@withLock null
                nearbyDeferral.resetDevice(address)
                _devices.update { it + (address to device) }
                val notificationManager = getSystemService(NotificationManager::class.java)
                notificationManager.createNotificationChannel(NotificationChannel("device_$address",
                    "Device ${device.metadata.value.name}", NotificationManager.IMPORTANCE_LOW))
                val installed = withContext(Dispatchers.Main.immediate) {
                    if (destroying || devices.value[address] !== device || bluetoothDevice.bondState != BluetoothDevice.BOND_BONDED) false
                    else {
                        attachExperimentalAudio(device)
                        deviceJobs[address] = listOf(observeConversationAwareness(device), observeStemActions(device), observeStemContext(device), observeRoutingEvents(device), observeAppleState(device), observeAppleSettings(device), observeAppleMetadata(device),
                            serviceScope.launch {
                                firmwareNotifications.observe(device) { !destroying && devices.value[address] === device }
                            },
                            serviceScope.launch {
                                device.connectionState.collect {
                                    wearMedia.retireIfIneligible(address)
                                    retireIneligibleHeadGestures(device)
                                    updateHeartRateAlert(device)
                                    if (!destroying && devices.value[address] === device) {
                                        islandWindow.updatePairedBattery(device)
                                        islandWindow.updateAdaptiveStrength(device)
                                        updateWidgets()
                                    }
                                }
                            })
                        val keys = device.state.value.magicKeys
                        val irk = keys[MagicKeyType.IRK]?.copyOf()
                        val encryption = keys[MagicKeyType.ENC_KEY]?.copyOf()
                        if (irk != null && encryption != null)
                            batteryTracker.replayRecentBattery(device, device.aacp.captureAudioSocket(), irk, encryption)
                        updateConnectedAudioOutputs()
                        true
                    }
                }
                if (!installed) return@withLock null
                device
            }
        } catch (_: SecurityException) { stopSelf(); null }
    }

    fun observeAppSettings(): Job {
        var oldAppSettings: AppSettingsEntity = appDataRepository.settings.value

        return serviceScope.launch(Dispatchers.IO) {
            appDataRepository.settings.collect { settings ->
                if (oldAppSettings.bleScanMode != settings.bleScanMode) bleScan.start()
                islandWindow.updateSettings(settings)
                if (oldAppSettings.nightMode != settings.nightMode) nearbyPairing?.refreshTheme()
                oldAppSettings = settings
            }
        }
    }

    private fun ownsStemControlConnection(device: AppleDevice): Boolean = runCatching {
        if (destroying || devices.value[device.macAddress] !== device) return@runCatching false
        if (device.connectionState.value != ConnectionState.CONNECTED ||
            device.bluetoothDevice.bondState != BluetoothDevice.BOND_BONDED) return@runCatching false
        val state = device.state.value
        // Stem actions use the live control connection even when media is paused or routed elsewhere.
        state.controlSession > 0 && device.aacp.captureAudioSocket() != null && state.stemControlPermitted
    }.getOrDefault(false)

    private fun observeStemContext(device: AppleDevice): Job = serviceScope.launch(Dispatchers.IO) {
        val settingsContext = combine(device.settings, device.metadata.map { it.model }.distinctUntilChanged()) {
            settings, model -> settings to model
        }
        val foregroundContext = combine(LibrePodsAccessibilityService.readyCameraPackage,
            LibrePodsAccessibilityService.foregroundPackage) { camera, app -> camera?.takeIf { it == app } to app }
        val stemOwner = device.state.map {
            Triple(it.controlSession, it.stemControlPermitted, it.stemActionGeneration)
        }.distinctUntilChanged()
        combine(settingsContext, stemOwner,
            device.connectionState, foregroundContext, stemContextRevision
        ) { _, _, _, _, _ -> Unit }.collect {
            if (destroying || devices.value[device.macAddress] !== device) return@collect
            val socket = device.aacp.captureAudioSocket() ?: return@collect
            val session = device.state.value.controlSession
            applyStemContext(device, socket, session)
        }
    }

    private suspend fun applyStemContext(device: AppleDevice, socket: BluetoothSocket, session: Long) {
        repeat(3) { attempt ->
            val currentDevice = !destroying && devices.value[device.macAddress] === device
            if (!currentDevice || device.state.value.controlSession != session || !device.aacp.ownsAudioSocket(socket)) return
            // Recompute after a failed write; a retry must not restore the app or call state from an old emission.
            val app = LibrePodsAccessibilityService.foregroundPackage.value
            val camera = LibrePodsAccessibilityService.readyCameraPackage.value?.takeIf { it == app }
            if (device.updateStemGestureContext(ownsStemControlConnection(device), callBlocksSettingsRefresh(), camera,
                    socket, session, foregroundAppPackage = app,
                    scrollingAvailable = LibrePodsAccessibilityService.instance.value?.canControlScreen() == true)) return
            if (attempt < 2) delay(150L * (attempt + 1))
        }
    }

    private fun currentStemEvent(device: AppleDevice, event: AppleEvent.StemPress): Boolean =
        !destroying && devices.value[device.macAddress] === device && event.sourceSession > 0 &&
            device.state.value.controlSession == event.sourceSession && device.aacp.ownsAudioSocket(event.sourceSocket) &&
            event.configuredAtReceipt && device.state.value.stemActionGeneration == event.ownerGeneration &&
            ownsStemControlConnection(device) && !callBlocksSettingsRefresh()

    fun observeStemActions(device: AppleDevice): Job = serviceScope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        device.events.collect { event ->
            if (event !is AppleEvent.StemPress) return@collect
            if (Log.isLoggable(STEM_ACTIONS_TAG, Log.DEBUG))
                Log.d(STEM_ACTIONS_TAG, "stem=${event.pressType}/${event.bud} current=${currentStemEvent(device, event)}")
            if (currentStemEvent(device, event)) performStemAction(device, event)
        }
    }

    private fun currentStemAction(device: AppleDevice, event: AppleEvent.StemPress, action: StemAction,
                                  foregroundPackage: String?): Boolean =
        currentStemEvent(device, event) && LibrePodsAccessibilityService.foregroundPackage.value == foregroundPackage &&
            device.hostStemAction(event, foregroundPackage) == action

    private suspend fun performStemAction(device: AppleDevice, event: AppleEvent.StemPress) {
        val foregroundPackage = LibrePodsAccessibilityService.foregroundPackage.value
        when (val action = device.hostStemAction(event, foregroundPackage)) {
            StemAction.DIGITAL_ASSISTANT -> withContext(Dispatchers.Main.immediate) {
                val settings = device.settings.value
                if (currentStemAction(device, event, action, foregroundPackage)) {
                    AssistantLauncher.launch(this@LibrePodsService) {
                        // The assistant entry intentionally changes the foreground app. Retain the
                        // validated assignment, but retire a disconnected/replaced session or edit.
                        currentStemEvent(device, event) && device.settings.value == settings
                    }
                }
            }
            StemAction.CYCLE_NOISE_CONTROL_MODES -> device.cycleStemListeningMode(event) {
                currentStemAction(device, event, action, foregroundPackage)
            }
            StemAction.TOGGLE_CONVERSATION_AWARENESS -> device.toggleStemConversationAwareness(event) {
                currentStemAction(device, event, action, foregroundPackage)
            }
            StemAction.PLAY_PAUSE, StemAction.NEXT_TRACK, StemAction.PREVIOUS_TRACK -> {
                if (currentStemAction(device, event, action, foregroundPackage)) dispatchStemMediaKey(action)
            }
            StemAction.CAMERA_SHUTTER -> requestCameraShutter(device, event, foregroundPackage)
            StemAction.SCROLL_UP, StemAction.SCROLL_DOWN -> requestScreenScroll(device, event, action, foregroundPackage)
            else -> Unit
        }
    }

    private suspend fun requestCameraShutter(device: AppleDevice, event: AppleEvent.StemPress,
                                             foregroundPackage: String?) = withContext(Dispatchers.Main.immediate) {
        val camera = device.settings.value.cameraPackage ?: return@withContext
        LibrePodsAccessibilityService.instance.value?.performCameraShutter(camera) {
            device.settings.value.cameraPackage == camera &&
                currentStemAction(device, event, StemAction.CAMERA_SHUTTER, foregroundPackage)
        }
    }

    private suspend fun requestScreenScroll(device: AppleDevice, event: AppleEvent.StemPress, action: StemAction,
                                             foregroundPackage: String?) = withContext(Dispatchers.Main.immediate) {
        val app = foregroundPackage ?: return@withContext
        val direction = if (action == StemAction.SCROLL_UP) ScreenScrollDirection.UP else ScreenScrollDirection.DOWN
        LibrePodsAccessibilityService.instance.value?.performScreenScroll(app, direction) {
            currentStemAction(device, event, action, app)
        }
    }

    private fun dispatchStemMediaKey(action: StemAction) {
        val code = when (action) {
            StemAction.PLAY_PAUSE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            StemAction.NEXT_TRACK -> KeyEvent.KEYCODE_MEDIA_NEXT
            StemAction.PREVIOUS_TRACK -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return
        }
        val audio = getSystemService(AudioManager::class.java)
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /** Another host took the audio route through the buds: show the "Moved to …" island (upstream parity). */
    fun observeRoutingEvents(device: AppleDevice): Job = serviceScope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        device.events.collect { event ->
            val (reversed, name) = when (event) {
                is AppleEvent.ShowNearbyUi -> false to event.deviceName
                is AppleEvent.OwnershipToFalseRequest -> event.reverseTapped to null
                else -> return@collect
            }
            if (destroying || devices.value[device.macAddress] !== device) return@collect
            Log.d(TAG, "routing moved to another host, event=${event::class.simpleName} reversed=$reversed")
            withContext(Dispatchers.Main.immediate) {
                showIsland(
                    device,
                    IslandType.MOVED_TO_OTHER_DEVICE,
                    reversed = reversed,
                    otherDeviceName = name ?: getString(R.string.island_other_device_fallback)
                )
            }
        }
    }

    private fun conversationAllowed(device: AppleDevice, state: AppleState): Boolean {
        val id = ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG
        val choice = state.requestedControls[id] ?: state.controlStates[id]
        return !destroying && devices.value[device.macAddress] === device &&
            telephonyCallState == TelephonyManager.CALL_STATE_IDLE && state.localControlPermitted &&
            (!state.liveWearReport || state.componentState.any { it.status == ComponentStatus.IN_EAR }) &&
            choice?.firstOrNull() != 2.toByte() &&
            device.connectionState.value in setOf(ConnectionState.CONNECTED, ConnectionState.CONNECTING)
    }

    fun observeConversationAwareness(device: AppleDevice): Job = serviceScope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        var owner: BluetoothSocket? = null
        var ownerSession = 0L
        var ownerGeneration = 0L
        var lastWear: EarPresence? = null
        val updates = Channel<AppleEvent.ConversationAwareness?>(Channel.BUFFERED)
        try {
            // Subscribe before connecting; speech stages cannot pass through the conflated state flow.
            launch(start = CoroutineStart.UNDISPATCHED) {
                device.events.collect { event ->
                    if (event is AppleEvent.ConversationAwareness) updates.send(event)
                }
            }
            launch(start = CoroutineStart.UNDISPATCHED) { device.state.collect { updates.send(null) } }
            launch(start = CoroutineStart.UNDISPATCHED) { device.connectionState.collect { updates.send(null) } }
            launch(start = CoroutineStart.UNDISPATCHED) { devices.collect { updates.send(null) } }
            for (event in updates) {
                val socket = device.aacp.captureAudioSocket()
                val state = device.state.value
                val eligible = socket != null && conversationAllowed(device, state)
                val wear = if (state.liveWearReport) earPresenceOf(state.componentState) else null
                val settings = device.settings.value
                val wearPause = lastWear == EarPresence.FULL && wear == EarPresence.PARTIAL &&
                    settings.hostAutoPause && state.effectiveEarDetection(settings)
                lastWear = wear
                // A short handoff can end before this observer runs. Its generation survives.
                if (!eligible || owner !== socket || ownerSession != state.controlSession ||
                    ownerGeneration != state.stemOwnerGeneration || wearPause) {
                    owner?.let { MediaController.cancelConversation(it) }
                    owner = null
                }
                if (event == null || !eligible || event.sourceSocket !== socket ||
                    event.sourceSession != state.controlSession || event.ownerGeneration != state.stemOwnerGeneration ||
                    !device.aacp.ownsAudioSocket(event.sourceSocket)) continue
                owner = event.sourceSocket
                ownerSession = event.sourceSession
                ownerGeneration = state.stemOwnerGeneration
                fun currentConversation(): Boolean {
                    val current = device.state.value
                    return conversationAllowed(device, current) &&
                        current.controlSession == event.sourceSession &&
                        current.stemOwnerGeneration == event.ownerGeneration &&
                        device.aacp.ownsAudioSocket(event.sourceSocket)
                }
                try {
                    when (event.stage) {
                        1, 2, 3 -> MediaController.startSpeaking(event.stage, event.sourceSocket,
                            device.macAddress.value, settings, ::currentConversation)
                        4, 6, 7, 8, 9 -> MediaController.stopSpeaking(event.sourceSocket, ::currentConversation) {
                            device.settings.value.conversationAwarenessPauseMusicEnabled
                        }
                    }
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Could not apply conversation awareness stage", error)
                    MediaController.cancelConversation(event.sourceSocket)
                }
            }
        } finally {
            owner?.let { MediaController.cancelConversation(it) }
        }
    }

    fun observeAppleState(device: AppleDevice): Job = serviceScope.launch(Dispatchers.IO) {
        var previousState = device.state.value
        var pairingBattery: Set<Battery>? = null
        var lastSavedKeys: Map<MagicKeyType, ByteArray>? = null
        val listeningMode = IslandListeningMode()

        try {
        device.state.collect { state ->
            batteryTracker.retireCaseBatteryObservation(device)
            // Capture before any repository suspension; an old emission cannot belong to a later socket.
            val modeTransport = device.aacp.captureAudioSocket()
            val deviceSettings = device.settings.value
            wearMedia.retireIfIneligible(device.macAddress)
            retireIneligibleHeadGestures(device)
            if (state.hrmState != previousState.hrmState || state.currentHeartRate != previousState.currentHeartRate)
                updateHeartRateAlert(device)

            if (state.battery != pairingBattery) {
                pairingBattery = state.battery
                withContext(Dispatchers.Main.immediate) {
                    if (!destroying && devices.value[device.macAddress] === device &&
                        device.state.value.battery == state.battery) {
                        nearbyPairing?.updatePairingBattery(device.bluetoothDevice, state.battery)
                        islandWindow.updatePairedBattery(device)
                    }
                }
            }
            if (state.controlStates != previousState.controlStates || state.requestedControls != previousState.requestedControls) {
                withContext(Dispatchers.Main.immediate) {
                    if (!destroying && devices.value[device.macAddress] === device) {
                        islandWindow.updateAdaptiveStrength(device)
                    }
                }
            }

            if (state.magicKeys.isNotEmpty() && state.magicKeys != lastSavedKeys) {
                val irk = state.magicKeys[MagicKeyType.IRK]?.copyOf()
                val encryption = state.magicKeys[MagicKeyType.ENC_KEY]?.copyOf()
                if (irk != null && encryption != null) withContext(Dispatchers.Main.immediate) {
                    batteryTracker.replayRecentBattery(device, modeTransport, irk, encryption)
                }
                appleRepository.saveCacheFromState(device.macAddress, state)
                lastSavedKeys = state.magicKeys
            }

            // Independent of battery/component updates: StateFlow can coalesce them with a mode report.
            saveChangedControlCache(previousState, state) {
                appleRepository.saveCacheFromState(device.macAddress, it)
            }
            if (state.batteryHealth != previousState.batteryHealth) {
                appleRepository.saveCacheFromState(device.macAddress, state)
            }
            val modeId = ControlCommandIdentifier.LISTENING_MODE
            val conversationId = ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG
            val previousModeReport = previousState.controlStates[modeId]
            val modeReport = state.controlStates[modeId]
            val requestedMode = modeReport != null && sequenceOf(previousState, state).any {
                it.requestedControls[modeId]?.contentEquals(modeReport) == true
            }
            val conversationEnabled = (state.requestedControls[conversationId]
                ?: state.controlStates[conversationId])?.singleOrNull() == 1.toByte()
            // Temporary Transparency can precede its speech event; only presentation waits for correlation.
            if (conversationEnabled && !requestedMode && modeReport?.singleOrNull() == 3.toByte() &&
                previousModeReport?.singleOrNull() != 3.toByte()) delay(150)
            val quietReport = device.state.value.quietListeningModeReport
            val quietRequest = quietReport?.value === modeReport && quietReport != null &&
                withTimeoutOrNull(150) { quietReport.written.await() } != false
            val currentModeState = device.state.value
            val conversationAllowed = (currentModeState.requestedControls[conversationId]
                ?: currentModeState.controlStates[conversationId])?.singleOrNull() != 2.toByte()
            listeningMode.observeReport(modeTransport?.takeIf(device.aacp::ownsAudioSocket),
                previousModeReport, modeReport,
                currentReport = currentModeState.controlStates[modeId],
                conversationStage = if (conversationAllowed) currentModeState.conversationAwarenessState else 0,
                conversationSequence = if (conversationAllowed) currentModeState.conversationAwarenessSequence else 0,
                requestedMode = currentModeState.lastListeningModeRequest, quietRequest = quietRequest)?.let { mode ->
                val owner = modeTransport ?: return@let
                withContext(Dispatchers.Main.immediate) {
                    if (!destroying && devices.value[device.macAddress] === device &&
                        device.aacp.ownsAudioSocket(owner) &&
                        device.state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE]
                            ?.singleOrNull()?.toInt()?.and(255) == mode) {
                        showIsland(device, statusText = getString(when (mode) {
                            1 -> R.string.off
                            2 -> R.string.noise_cancellation
                            3 -> R.string.transparency
                            else -> R.string.adaptive
                        }))
                    }
                }
            }

            if (state.aacpPackets != previousState.aacpPackets) {
                if (!appDataRepository.state.value.hasConnectedToAACP) {
                    appDataRepository.updateState { it.copy(hasConnectedToAACP = true) }
                }
                if (appDataRepository.state.value.firstSuccessfulConnectionTime == null) {
                    appDataRepository.updateState { it.copy(firstSuccessfulConnectionTime = System.currentTimeMillis()) }
                }
            }

            if (state.capabilities != previousState.capabilities) {
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "capabilities: ${state.capabilities}")

                if (state.capabilities.isNotEmpty()) {
                    appleRepository.saveCacheFromState(device.macAddress, state)
                }
            }

            if (!state.battery.hasSameDisplayValues(previousState.battery)) {
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "battery state: ${state.battery}")
                updateWidgets()

                updateDeviceNotification(device = device)
            }

            if (state.componentState != previousState.componentState) {
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "component state: ${state.componentState}")

                if (state.effectiveEarDetection(deviceSettings)) {
                    wearMedia.onComponentStateChange(
                        device = device,
                        previous = previousState,
                        current = state,
                        transport = modeTransport
                    )
                }

                updateDeviceNotification(device = device)
            }

            if (state.controlStates != previousState.controlStates) {
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "control states: ${state.controlStates}")

                updateDeviceNotification(device = device)
            }

            if (state.currentHeartRate?.timestamp != previousState.currentHeartRate?.timestamp) {
                state.currentHeartRate?.let { heartRateSample ->
                    processHeartRateSample(
                        device = device,
                        heartRateSample = heartRateSample,
                        interval = state.heartRateInterval
                    )
                }
            }

            previousState = state
        }
        } finally {
            retireHeadGestures(device)
            clearHeartRateAlert(device)
        }
    }

    fun observeAppleSettings(device: AppleDevice): Job = serviceScope.launch(Dispatchers.IO) {
        // StateFlow emits the current value first, including writes made before this collector starts.
        device.settings.collect { settings ->
            wearMedia.retireIfIneligible(device.macAddress)
            retireIneligibleHeadGestures(device)
            updateHeartRateAlert(device)
            withContext(Dispatchers.Main.immediate) {
                if (!destroying && devices.value[device.macAddress] === device && device.settings.value == settings) {
                    islandWindow.updateAdaptiveStrength(device)
                    updateDeviceNotification(device = device)
                }
            }
            if (device.settings.value == settings) appleRepository.saveSettings(device.macAddress, settings)
        }
    }

    fun observeAppleMetadata(device: AppleDevice): Job = serviceScope.launch(Dispatchers.IO) {
        var previousMetadata = device.metadata.value

        device.metadata.collect { metadata ->
            batteryTracker.retireCaseBatteryObservation(device)
            withContext(Dispatchers.Main.immediate) {
                if (!destroying && devices.value[device.macAddress] === device && device.metadata.value == metadata) {
                    islandWindow.updatePairedBattery(device)
                    islandWindow.updateAdaptiveStrength(device)
                }
            }
            if (metadata != previousMetadata) {
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "metadata: $metadata")

                appleRepository.saveMetadata(device.macAddress, metadata)

                setAppleBluetoothMetadata(device)

                val notificationManager = getSystemService(NotificationManager::class.java)
                val channel =
                    notificationManager.getNotificationChannel("device_${device.macAddress}")
                channel?.name = "Device ${metadata.name}"
                notificationManager.createNotificationChannel(channel)
            }
            previousMetadata = metadata
        }
    }

    fun showIsland(
        device: Device<*, *, *>,
        type: IslandType = IslandType.CONNECTED,
        reversed: Boolean = false,
        otherDeviceName: String? = null,
        statusText: String? = null
    ) {

        val state = device.state.value
        val settings = device.settings.value

        when (state) {
            is AppleState -> {
                val device = device as AppleDevice
                val state = device.state.value
                val settings = settings as AppleSettings
                val metadata = device.metadata.value

                if (state.componentState.isEmpty()) {
                    Log.w(TAG, "No component state available, can't show island")
                    return
                }

                if (settings.showIslandPopup) {
                    if (!Settings.canDrawOverlays(this)) {
                        Log.w(TAG, "No permission for SYSTEM_ALERT_WINDOW")
                        return
                    }


                    val leftBattery = state.battery.find { it.component == BatteryComponent.LEFT }?.level ?: 0
                    val rightBattery = state.battery.find { it.component == BatteryComponent.RIGHT }?.level ?: 0
                    val batteryPercentage = leftBattery.coerceAtMost(rightBattery)

                    islandWindow.show(
                        owner = device,
                        onConnect = { connectNearbyDevice(device) },
                        isAudioConnected = { isNearbyDeviceAudioConnected(device) },
                        deferConnectAction = { shouldDeferNearbyConnect(device) },
                        name = metadata.name,
                        batteryLevel = batteryPercentage,
                        type = type,
                        reversed = reversed,
                        otherDeviceName = otherDeviceName,
                        statusText = statusText,

                        openApp = {
                            val intent = Intent(
                                this,
                                MainActivity::class.java,
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                        },

                        showOffListeningMode = state.offListeningModeAvailable(device.settings.value, metadata),
                        noiseControlModeValue = state.listeningMode ?: 0,
                        onNoiseControlModeChanged = {
                            device.aacp.queueUiControl(ControlCommandIdentifier.LISTENING_MODE, byteArrayOf(it.toByte()))
                        },
                        adaptiveStrength = state.controlStates[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.getOrNull(0)?.toInt() ?: 50,
                        requestedAdaptiveStrength = state.requestedControls[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.firstOrNull()?.toInt(),
                        onAdaptiveStrengthChanged = {
                            device.aacp.queueUiControl(ControlCommandIdentifier.AUTO_ANC_STRENGTH, byteArrayOf(it.toByte()))
                        }
                    )
                }
            }

            else -> {
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(
                    TAG,
                    "Unsupported device state: ${device.state.value.javaClass.simpleName}, not showing island"
                )
                return
            }
        }
    }

    fun updateDeviceNotification(
        device: Device<*, *, *>
    ) {
        val notificationManager = getSystemService(NotificationManager::class.java)

        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notificationId = device.macAddress.toNotificationId()

        if (device.connectionState.value == ConnectionState.CONNECTED || device.connectionState.value == ConnectionState.AVAILABLE) {
            when (device) {
                is AppleDevice -> {
                    val state = device.state.value
                    val metadata = device.metadata.value
                    val batteryText = BatteryReadings(state.battery).notificationText(this)
                    val currentMode = (state.requestedControls[ControlCommandIdentifier.LISTENING_MODE]
                        ?: state.controlStates[ControlCommandIdentifier.LISTENING_MODE])?.firstOrNull()?.toInt()
                    val showOff = state.offListeningModeAvailable(device.settings.value, metadata)

                    // Android caps notification actions at three and left-aligns them, so the listening-mode
                    // buttons live in a custom expanded view: evenly spaced, centered, and with room for Off.
                    val expandedView = RemoteViews(packageName, R.layout.notification_noise_control).apply {
                        setTextViewText(R.id.notification_title, metadata.name)
                        setTextViewText(R.id.notification_battery, batteryText)
                        setViewVisibility(R.id.notification_off_button, if (showOff) View.VISIBLE else View.GONE)
                        NOTIFICATION_LISTENING_MODE_BUTTONS.forEach { (viewId, mode) ->
                            setOnClickPendingIntent(
                                viewId,
                                PendingIntent.getService(
                                    this@LibrePodsService,
                                    notificationId + mode,
                                    Intent(this@LibrePodsService, LibrePodsService::class.java).apply {
                                        action = "ACTION_SET_ANC_MODE"
                                        putExtra("MAC_ADDRESS", device.macAddress.toString())
                                        putExtra("ANC_MODE", mode)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                )
                            )
                            val selected = mode == currentMode
                            setInt(
                                viewId, "setBackgroundResource",
                                if (selected) R.drawable.shape_notification_mode_button_selected
                                else R.drawable.shape_notification_mode_button
                            )
                            setFloat(viewId, "setAlpha", if (selected) 1f else 0.7f)
                        }
                    }

                    val updatedNotificationBuilder =
                        NotificationCompat.Builder(this, "device_${device.macAddress}")
                            .setSmallIcon(R.drawable.ic_airpods)
                            .setContentTitle(metadata.name)
                            .setContentText(batteryText)
                            .setContentIntent(pendingIntent)
                            .setCategory(Notification.CATEGORY_STATUS)
                            .setPriority(NotificationCompat.PRIORITY_LOW)
                            .setOnlyAlertOnce(true)
                            .setOngoing(true)
                            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
                            .setCustomBigContentView(expandedView)

                    val updatedNotification = updatedNotificationBuilder.build()

                    notificationManager.notify(notificationId, updatedNotification)
                }
            }

        } else {
            notificationManager.cancel(notificationId)
        }
    }

    fun startForegroundNotification() {
        val disconnectedNotificationChannel = NotificationChannel(
            "foreground_service_status",
            getString(R.string.foreground_service_status),
            NotificationManager.IMPORTANCE_NONE
        )

        val hrmAlertChannel = NotificationChannel(
            "hrm_alert",
            getString(R.string.heart_rate_alert),
            NotificationManager.IMPORTANCE_HIGH
        )

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(disconnectedNotificationChannel)
        notificationManager.createNotificationChannel(hrmAlertChannel)
        val microphoneActive = microphoneOwners.isNotEmpty()
        val communicationReady = communicationArmed.isNotEmpty()
        val microphoneService = microphoneActive || communicationReady
        val callOwnsInput = communicationControllers.values.any { it.ownsSession }
        if (microphoneService) notificationManager.createNotificationChannel(NotificationChannel(
            "microphone_session", getString(R.string.pixel_microphone_title), NotificationManager.IMPORTANCE_LOW))

        val notificationSettingsIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, "foreground_service_status")
        }

        val pendingIntentNotifDisable = PendingIntent.getActivity(
            this,
            0,
            notificationSettingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, if (microphoneService) "microphone_session" else "foreground_service_status")
            .setSmallIcon(R.drawable.ic_airpods).setContentTitle(getString(R.string.service_running))
            .setContentText(getString(R.string.foreground_notification_description))
            .setContentIntent(pendingIntentNotifDisable).setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW).setOngoing(true)
            .apply {
                if (microphoneActive) {
                    setContentTitle(getString(R.string.pixel_microphone_title))
                    setContentText(getString(R.string.pixel_microphone_active))
                    val stop = PendingIntent.getService(this@LibrePodsService, 58,
                        Intent(this@LibrePodsService, LibrePodsService::class.java)
                            .setAction(if (callOwnsInput) STOP_COMMUNICATION else STOP_MICROPHONE),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    addAction(0, getString(R.string.pixel_microphone_stop), stop)
                } else if (communicationReady) {
                    setContentTitle(getString(R.string.communication_audio_title))
                    setContentText(getString(R.string.communication_audio_waiting))
                    val stop = PendingIntent.getService(this@LibrePodsService, 59,
                        Intent(this@LibrePodsService, LibrePodsService::class.java).setAction(STOP_COMMUNICATION),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    addAction(0, getString(R.string.pixel_microphone_stop), stop)
                }
            }.build()

        try {
            val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                (if (microphoneService) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            startForeground(1, notification, types)
        } catch (e: Exception) {
            if (microphoneService) throw e
            Log.w(TAG, "Could not start the connected-device notification", e)
        }
    }

    private fun updateWidgets() {
        if (destroying) return
        val device = devices.value.values.firstOrNull {
            it is AppleDevice && it.connectionState.value == ConnectionState.CONNECTED
        } as? AppleDevice
        BatteryWidget.publish(this, device?.state?.value?.battery.orEmpty())
    }

    @Synchronized private fun clearHeartRateAlert(device: AppleDevice? = null) {
        val owner = heartRateAlertOwner ?: return
        if (device != null && owner !== device) return
        heartRateAlertOwner = null
        getSystemService(NotificationManager::class.java).cancel(999)
    }

    @Synchronized private fun updateHeartRateAlert(device: AppleDevice) {
        val settings = device.settings.value
        val state = device.state.value
        val sample = state.currentHeartRate
        if (destroying || devices.value[device.macAddress] !== device ||
            device.connectionState.value != ConnectionState.CONNECTED ||
            !settings.hrmAlertEnabled || state.hrmState != BuddyState.ACTIVE ||
            sample == null || sample.bpm <= settings.hrmAlertThreshold) {
            clearHeartRateAlert(device)
            return
        }
        val notification = NotificationCompat.Builder(this, "hrm_alert")
            .setSmallIcon(R.drawable.ic_pulse_alert)
            .setContentTitle(getString(R.string.high_heart_rate))
            .setContentText(getString(R.string.high_heart_rate_notification_text, sample.bpm))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(999, notification)
        heartRateAlertOwner = device
    }

    private fun processHeartRateSample(device: AppleDevice, heartRateSample: HeartRateSample, interval: Duration) {
        if (destroying || devices.value[device.macAddress] !== device ||
            device.connectionState.value != ConnectionState.CONNECTED) return
        serviceScope.launch(Dispatchers.IO) {
            if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) >= 7) {
                if (checkSelfPermission(HealthPermission.getWritePermission(HeartRateRecord::class)) != PackageManager.PERMISSION_GRANTED) return@launch
                val healthConnectHeartRateSample = HeartRateRecord.Sample(
                    time = heartRateSample.timestamp.toJavaInstant(),
                    beatsPerMinute = heartRateSample.bpm.toLong()
                )

                val zoneOffset =
                    ZoneOffset.systemDefault().rules.getOffset(heartRateSample.timestamp.toJavaInstant())

                val heartRateRecord = HeartRateRecord(
                    startTime = (heartRateSample.timestamp - interval).toJavaInstant(),
                    endTime = heartRateSample.timestamp.toJavaInstant(),
                    startZoneOffset = zoneOffset,
                    endZoneOffset = zoneOffset,
                    samples = listOf(healthConnectHeartRateSample),
                    metadata = androidx.health.connect.client.records.metadata.Metadata.autoRecorded(
                        device = androidx.health.connect.client.records.metadata.Device(type = androidx.health.connect.client.records.metadata.Device.TYPE_HEARABLE)
                    )
                )

                if (healthConnectClient != null) {
                    serviceScope.launch(Dispatchers.IO) {
                        try {
                            healthConnectClient!!.insertRecords(listOf(heartRateRecord))
                        } catch (e: Exception) {
                            Log.e(TAG, "Error inserting heart rate record", e)
                        }
                    }
                }
            }
        }
    }

    // TODO: Shizuku
    private fun setAppleBluetoothMetadata(
        @Suppress("unused") device: AppleDevice
    ) {
        /* val macAddress = device.macAddress.value
        val metadata = device.metadata.value
        val spec = AirPodsSpecs.getSpec(metadata.model)

        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_MAIN_ICON,
            resToUri(spec.primaryImageRes).toString().toByteArray()
        )
        shizuku.setMetadata(
            macAddress, BluetoothMetadata.METADATA_MODEL_NAME, metadata.modelNumber.toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_DEVICE_TYPE,
            BluetoothMetadata.DEVICE_TYPE_UNTETHERED_HEADSET.toByteArray()
        )
        spec.caseImageRes?.let {
            shizuku.setMetadata(
                macAddress,
                BluetoothMetadata.METADATA_UNTETHERED_CASE_ICON,
                resToUri(it).toString().toByteArray()
            )
        }
//        shizuku.setMetadata(
//            macAddress,
//            BluetoothMetadata.METADATA_UNTETHERED_RIGHT_ICON,
//            resToUri(spec.components.find { it.type == DeviceComponent.RIGHT }.imageRes).toString().toByteArray()
//        )
//        shizuku.setMetadata(
//            macAddress,
//            BluetoothMetadata.METADATA_UNTETHERED_LEFT_ICON,
//            resToUri(spec.components.find { it.type == DeviceComponent.LEFT }.imageRes).toString().toByteArray()
//        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_MANUFACTURER_NAME,
            metadata.manufacturer.toByteArray()
        )
        shizuku.setMetadata(
            macAddress, BluetoothMetadata.METADATA_COMPANION_APP, "me.kavishdevar.librepods".toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_UNTETHERED_CASE_LOW_BATTERY_THRESHOLD,
            "20".toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_UNTETHERED_LEFT_LOW_BATTERY_THRESHOLD,
            "20".toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_UNTETHERED_RIGHT_LOW_BATTERY_THRESHOLD,
            "20".toByteArray()
        )
     */
    }
}

/** Save each confirmed control update even when the same emission also changes battery or wear state. */
internal suspend fun saveChangedControlCache(previous: AppleState, current: AppleState,
                                            save: suspend (AppleState) -> Unit) {
    if (current.controlStates.isNotEmpty() && current.controlStates != previous.controlStates) save(current)
}
