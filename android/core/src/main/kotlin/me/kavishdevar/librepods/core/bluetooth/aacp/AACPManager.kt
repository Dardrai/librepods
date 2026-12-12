/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.core.bluetooth.aacp

import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothDevice
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacketType
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AudioSourcePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.parseNearbyUiRequest
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.parseRoutingRequest
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.routingRequestPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.BatteryInfoPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.ConnectedDevicesPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.ControlCommandPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.CustomEqPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.EarDetectionResponsePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.InformationPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.MagicKeyResponsePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RenamePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.StemPressPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.hostClockPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.chargeToFullPlan
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.Capability
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CapabilityEntry
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommand
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CustomEq
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.audio.MicrophoneFrame
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.FirmwareAsset
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.HearingModes
import me.kavishdevar.librepods.core.devices.HearingMode
import me.kavishdevar.librepods.core.devices.AccommodationsRequestState
import me.kavishdevar.librepods.core.devices.QuietListeningModeReport
import me.kavishdevar.librepods.core.devices.SettingsReadStatus
import me.kavishdevar.librepods.core.devices.ChargeToFullOutcome
import me.kavishdevar.librepods.core.devices.ChargeToFullResult
import me.kavishdevar.librepods.core.devices.chargeToFullAvailability
import me.kavishdevar.librepods.core.devices.cachedControlStates
import me.kavishdevar.librepods.core.devices.withAudioRoute
import me.kavishdevar.librepods.core.devices.withControlReport
import me.kavishdevar.librepods.core.devices.withControlRequest
import me.kavishdevar.librepods.core.devices.mergeBatteryReports
import me.kavishdevar.librepods.core.devices.bothBudsInCase
import me.kavishdevar.librepods.core.devices.normalizedControl
import me.kavishdevar.librepods.core.utils.HeadTracking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import java.util.function.LongSupplier
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal fun AppleMetadata.supportsDirectedMotion(shortMotionPublished: Boolean) =
    shortMotionPublished && supportsDirectedMotionFirmware

class AACPManager(private val device: AppleDevice,
    private val socketFactory: () -> BluetoothSocket = {
        device.createSocket(ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a"), 4097)
    }
) {
    private val TAG = "AACPManager"

    @Volatile private var socket: BluetoothSocket? = null
    private class PendingConnect(val socket: BluetoothSocket, val preserveNearbyBattery: Boolean) { var cancelled = false }
    @Volatile private var pendingConnect: PendingConnect? = null
    @Volatile private var connectionScope: CoroutineScope? = null
    private val uiLock = Any()
    private var uiWriter: UiWriter? = null
    private val connectLock = java.util.concurrent.locks.ReentrantLock()
    private val connectionEpoch = AtomicLong()
    private var hostClockEpoch: Long? = null
    private val chargeToFullBusy = AtomicBoolean()
    private val lastChargeToFullRequest = MutableStateFlow<ChargeToFullResult?>(null)
    /** Host request history survives socket retirement; it is never an accessory status report. */
    val chargeToFullRequest = lastChargeToFullRequest.asStateFlow()
    private var chargeToFullSentAt: Long? = null
    private class SettingsStartup(val socket: BluetoothSocket, val session: Long) {
        @Volatile var sent = false
        @Volatile var received = false
        var scope: CoroutineScope? = null
        var waitFinished = false
        var readStarted = false
    }
    @Volatile private var settingsStartup: SettingsStartup? = null
    private val controlTimeouts = ConcurrentHashMap<ControlCommandIdentifier, Job>()
    private class ListeningModeWrite(val value: ByteArray, val quiet: Boolean) {
        val written = CompletableDeferred<Boolean>()
        @Volatile var order = 0L
        @Volatile var expiresAt = Long.MAX_VALUE
    }
    private val listeningModeWrites = mutableListOf<ListeningModeWrite>()
    private val listeningModeWriteOrder = AtomicLong()
    private var eqTimeout: Job? = null
    @Volatile var microphonePacketCallback: ((BluetoothSocket, ByteArray) -> Unit)? = null
    @Volatile var shortMotionPublished: (() -> Boolean)? = null
    @Volatile private var firmwareProbe: Pair<BluetoothSocket, FirmwareOfferProbe>? = null
    val firmwareHistory by lazy { FirmwareUpdateHistory(device.context, device.macAddress.value) }
    private val updateController = lazy {
        FirmwareUpdateController(firmwareHistory, ::sendAudioPacket, resumeDevice = device.bluetoothDevice,
            diagnosticsCapture = { device.audioDiagnostics.captureToken },
            onMticDiagnostics = { expected, asset ->
                val session = device.state.value.controlSession
                connectionScope?.launch {
                    publishForTransport(this@AACPManager, expected, ::captureSettingsSocket) {
                        if (device.state.value.controlSession == session) device.audioDiagnostics.retain(session, asset)
                    }
                }
            },
            onBatteryHealth = { expected, reading ->
                connectionScope?.launch {
                    publishForTransport(this@AACPManager, expected, ::captureSettingsSocket) {
                        device.onBatteryHealthReported(reading)
                    }
                }
            })
    }
    val firmwareOperation get() = updateController.value.operation
    val firmwareProgress get() = updateController.value.progress

    @android.annotation.SuppressLint("MissingPermission")
    private fun firmwareSettingsSocket(): BluetoothSocket? = captureSettingsSocket()?.takeIf {
        firmwareProbe == null && device.metadata.value.model == AirPodsModel.AIRPODS_PRO_3 &&
            device.bluetoothDevice.bondState == BluetoothDevice.BOND_BONDED
    }

    @Synchronized fun beginFirmwareSession(asset: FirmwareAsset? = null, caseOnly: Boolean = false,
        explicitCaseRetry: Boolean = false): Boolean {
        val scope = connectionScope ?: return false
        val expected = firmwareSettingsSocket() ?: return false
        return updateController.value.begin(expected, asset, scope, caseOnly, explicitCaseRetry = explicitCaseRetry)
    }

    @Synchronized fun readFirmwareVersions(): Boolean {
        val scope = connectionScope ?: return false
        val expected = firmwareSettingsSocket() ?: return false
        return updateController.value.refreshVersions(expected, scope)
    }

    fun disallowFirmwareResume() {
        if (updateController.isInitialized()) updateController.value.disallowResume()
    }

    private fun resetFirmwareConnection(temporary: Boolean) {
        if (updateController.isInitialized()) updateController.value.disconnected(temporary)
        firmwareRouteChanged()
    }
    @Volatile private var firmwareRouteChangedAt = 0L
    private var nextFirmwareAsset = 1
    @Volatile private var microphoneRequested: BluetoothSocket? = null
    fun isMicrophoneRequested(): Boolean = microphoneRequested != null

    @android.annotation.SuppressLint("MissingPermission")
    suspend fun probeFirmwareOffer(offer: FirmwareOffer, expected: BluetoothSocket): FirmwareOfferResult = withContext(Dispatchers.IO) {
        val probe = synchronized(this@AACPManager) {
            if (captureSettingsSocket() !== expected || device.bluetoothDevice.bondState != BluetoothDevice.BOND_BONDED)
                return@withContext FirmwareOfferResult(FirmwareOfferOutcome.UNAVAILABLE)
            if (device.metadata.value.model != AirPodsModel.AIRPODS_PRO_3)
                return@withContext FirmwareOfferResult(FirmwareOfferOutcome.INCOMPATIBLE)
            val lastChange = firmwareRouteChangedAt
            if (firmwareProbe != null || SystemClock.elapsedRealtime() - lastChange < 5_000 ||
                !updateController.value.releaseReadOnly())
                return@withContext FirmwareOfferResult(FirmwareOfferOutcome.BUSY)
            val session = FirmwareOfferProbe(nextFirmwareAsset, { Log.i("LibrePodsFirmware", it) }) { packet ->
                sendAudioPacket(expected, packet) {
                    check(firmwareRouteChangedAt == lastChange && captureSettingsSocket() === expected)
                }
            }
            nextFirmwareAsset = nextFirmwareAsset % 65534 + 1
            firmwareProbe = expected to session
            session
        }
        try { probe.run(offer) } finally {
            synchronized(this@AACPManager) {
                if (firmwareProbe?.second === probe) firmwareProbe = null
                probe.close()
                if (ownsAudioSocket(expected)) beginFirmwareSession()
            }
        }
    }

    private fun firmwareRouteChanged() {
        firmwareRouteChangedAt = SystemClock.elapsedRealtime()
        firmwareProbe?.second?.close()
    }

    fun captureAudioSocket(): BluetoothSocket? = socket?.takeIf { pendingConnect?.socket !== it && it.isConnected }
    fun ownsAudioSocket(expected: BluetoothSocket): Boolean =
        socket === expected && pendingConnect?.socket !== expected && expected.isConnected

    internal fun captureSettingsSocket(): BluetoothSocket? = settingsStartup?.takeIf {
        it.sent && it.received && ownsAudioSocket(it.socket) && device.state.value.controlSession == it.session
    }?.socket

    /** Blocking transport operation. The caller captures its UI session before dispatching to IO. */
    fun requestChargeToFull(expectedSession: Long): ChargeToFullResult {
        if (!chargeToFullBusy.compareAndSet(false, true)) return ChargeToFullResult(ChargeToFullOutcome.BUSY)
        try {
            val expected = captureSettingsSocket() ?: return ChargeToFullResult(ChargeToFullOutcome.NOT_READY)
            // Hold only the socket lock during I/O so retirement can still close a blocked socket.
            return synchronized(expected) { sendChargeToFullRequest(expected, expectedSession) }
        } finally {
            chargeToFullBusy.set(false)
        }
    }

    private fun chargeToFullUnavailable(expected: BluetoothSocket, session: Long): ChargeToFullOutcome? = synchronized(this) {
        if (captureSettingsSocket() !== expected || device.state.value.controlSession != session)
            ChargeToFullOutcome.NOT_READY
        else chargeToFullAvailability(device.state.value)
    }

    private fun sendChargeToFullRequest(expected: BluetoothSocket, session: Long): ChargeToFullResult {
        chargeToFullUnavailable(expected, session)?.let { return ChargeToFullResult(it) }
        val now = Instant.now()
        recentChargeToFullRequest(now)?.let { return it }
        val plan = chargeToFullPlan(now) ?: return ChargeToFullResult(ChargeToFullOutcome.INVALID_CLOCK)
        var written = 0
        for (packet in plan.packets) {
            val unavailable = chargeToFullUnavailable(expected, session)
            if (unavailable != null) return ChargeToFullResult(
                if (written == 0) unavailable else ChargeToFullOutcome.WRITE_FAILED, packetsWritten = written)
            val sent = sendAudioPacket(expected, packet.rawPacket) {
                check(chargeToFullUnavailable(expected, session) == null)
            }
            if (!sent) return ChargeToFullResult(ChargeToFullOutcome.WRITE_FAILED, packetsWritten = written)
            written++
            if (!recordChargeToFullPacket(expected, session, packet))
                return ChargeToFullResult(ChargeToFullOutcome.WRITE_FAILED, packetsWritten = written)
        }
        val result = ChargeToFullResult(ChargeToFullOutcome.SENT, plan.expiresAtSeconds, written)
        return publishChargeToFullRequest(expected, session, result)
    }

    private fun publishChargeToFullRequest(expected: BluetoothSocket, session: Long, result: ChargeToFullResult): ChargeToFullResult {
        var published = false
        publishForTransport(this, expected, ::captureSettingsSocket) {
            if (chargeToFullUnavailable(expected, session) == null) {
                lastChargeToFullRequest.value = result
                chargeToFullSentAt = SystemClock.elapsedRealtime()
                published = true
            }
        }
        return if (published) result else ChargeToFullResult(ChargeToFullOutcome.WRITE_FAILED, packetsWritten = result.packetsWritten)
    }

    private fun recentChargeToFullRequest(now: Instant): ChargeToFullResult? {
        val previous = lastChargeToFullRequest.value ?: return null
        val sentAt = chargeToFullSentAt ?: return null
        val elapsed = SystemClock.elapsedRealtime() - sentAt
        if (elapsed !in 0L until 5_000L || (previous.expiresAtSeconds ?: 0) <= now.epochSecond) return null
        return ChargeToFullResult(ChargeToFullOutcome.ALREADY_REQUESTED, previous.expiresAtSeconds)
    }

    private fun recordChargeToFullPacket(expected: BluetoothSocket, session: Long, packet: AACPPacket): Boolean {
        return publishForTransport(this, expected, ::captureSettingsSocket) {
            if (device.state.value.controlSession != session) return false
            device.updateState { it.copy(aacpPackets = it.aacpPackets + packet) }
        }
    }

    private fun settingsStartup(expected: BluetoothSocket): SettingsStartup? = synchronized(this) {
        val session = device.state.value.controlSession
        if (!ownsAudioSocket(expected) || session <= 0) return@synchronized null
        settingsStartup?.takeIf { it.socket === expected && it.session == session }
            ?: SettingsStartup(expected, session).also { settingsStartup = it }
    }

    private fun settingsReady(expected: BluetoothSocket) = synchronized(this) {
        val startup = settingsStartup(expected) ?: return@synchronized
        startup.received = true
        if (startup.waitFinished) startInitialSettingsRead(startup)
    }

    private fun startInitialSettingsRead(startup: SettingsStartup) = synchronized(this) {
        val scope = startup.scope ?: return@synchronized
        if (settingsStartup !== startup || captureSettingsSocket() !== startup.socket ||
            startup.readStarted || !scope.isActive) return@synchronized
        startup.readStarted = true
        scope.launch { device.readInitialATTCharacteristics(startup.socket) }
        beginFirmwareSession()
    }

    /** Captured-transport writes never enter packet history or raw logs. */
    fun sendAudioPacket(expected: BluetoothSocket, packet: ByteArray, beforeWrite: (() -> Unit)? = null): Boolean = synchronized(expected) {
        if (!ownsAudioSocket(expected)) return@synchronized false
        try {
            beforeWrite?.invoke()
            expected.outputStream.write(packet)
            expected.outputStream.flush()
            ownsAudioSocket(expected)
        } catch (error: Exception) {
            Log.w(TAG, "Audio transport write failed: ${error.javaClass.simpleName}")
            false
        }
    }

    @Volatile private var rtBuddyManager: RTBuddyManager? = null
    @Volatile private var motionSourceTiming = MotionSourceTiming()
    private val sourceClockNanos = LongSupplier { SystemClock.elapsedRealtimeNanos() }
    @Volatile private var motionOwners = MotionOwners()
    private val legacyMotionOwner = Any()

    /** Per-connection, constant-space counters before the latest-value motion flow. */
    fun motionSourceTimingSnapshot(): Map<String, Long> = motionSourceTiming.snapshot()

    private fun createSensorSession(expected: BluetoothSocket, timing: MotionSourceTiming): RTBuddyManager {
        val read = HeadTracking.Read()
        return RTBuddyManager(
            sendPacket = { packet -> timing.measure(MotionSourceTiming.Stage.SENSOR_SEND, sourceClockNanos) {
                sendPacket(packet, expected)
            } },
            sendRaw = { bytes -> timing.measure(MotionSourceTiming.Stage.SENSOR_SEND, sourceClockNanos) {
                sendAudioPacket(expected, bytes)
            } },
            isCurrent = { ownsAudioSocket(expected) },
            firmwareMajor = { device.metadata.value.firmwareMajor },
            onMotion = { report, readAtNanos ->
                timing.publication(this, sourceClockNanos) {
                    publishForTransport(this, expected, ::captureAudioSocket) {
                        HeadTracking.addMotion(report.report, report.vertical.toFloat(), report.horizontal.toFloat(), readAtNanos, read)
                    }
                }
            },
            onHeartRate = { report ->
                publishForTransport(this, expected, ::captureAudioSocket) {
                    device.updateState { it.copy(currentHeartRate = HeartRateSample(report.bpm, Clock.System.now())) }
                }
            },
            onMotionState = { state ->
                timing.publication(this, sourceClockNanos) {
                    publishForTransport(this, expected, ::captureAudioSocket) {
                        if (state != BuddyState.ACTIVE) { read.finish(false); HeadTracking.reset() }
                        if (needsMotionStateUpdate(device.state.value.headTrackingState, state))
                            device.updateState { it.copy(headTrackingState = state) }
                    }
                }
            },
            onHeartRateState = { state ->
                publishForTransport(this, expected, ::captureAudioSocket) {
                    device.updateState { it.copy(hrmState = state, currentHeartRate = if (state == BuddyState.ACTIVE) it.currentHeartRate else null) }
                }
            },
            remoteAllowed = { device.metadata.value.model == AirPodsModel.AIRPODS_3 },
            directedMotionAllowed = {
                device.metadata.value.supportsDirectedMotion(shortMotionPublished?.invoke() == true)
            },
            motionIntervalUs = device.settings.value.takeIf { it.headTrackingIntervalConfigured }
                ?.headTrackingInterval?.inWholeMicroseconds?.takeIf { it in 20_000..1_000_000 && it % 1000 == 0L }?.toInt(),
            sharedMotionOwners = motionOwners,
            onReadFinished = { completed ->
                if (read.pending) synchronized(this) { read.finish(completed && ownsAudioSocket(expected)) }
            },
            sourceTiming = timing,
            sourceClockNanos = sourceClockNanos,
        )
    }

    private suspend fun sendDelayedInitPackets(expected: BluetoothSocket, settings: me.kavishdevar.librepods.core.devices.AppleSettings): Boolean {
        if (ownsAudioSocket(expected)) {
            Log.i(TAG, "initializing connection hearingSupport=${settings.experimentalHearingCapability} " +
                "macSource=${settings.experimentalMacSourceAnnouncement}")

            if (!connectService4(expected)) return false
            delay(200.milliseconds)
            if (!sendSourceFeatureCapabilities(expected, settings.experimentalHearingCapability)) return false
            if (settings.experimentalMacSourceAnnouncement && !sendPacket(AACPPacket.createUnknownPacket(
                    MessageOpcode.DEVICE_INFO, macSourceAnnouncementPayload()), expected)) return false
            delay(200.milliseconds)
            if (!sendNotificationRequest(expected)) return false
            if (!sendCapabilitiesRequest(expected)) return false
            if (!device.configureHoldActions(expected)) return false
            delay(200.milliseconds)
            if (!sendCountryCode(expected)) return false
            delay(200.milliseconds)
            if (!sendRequestMagicKeys((MagicKeyType.IRK.value + MagicKeyType.ENC_KEY.value).toByte(), expected)) return false
            if (ownsAudioSocket(expected)) rtBuddyManager?.requestDescriptors()
            return ownsAudioSocket(expected)
        }
        return false
    }

    private suspend fun initializeConnection(expected: BluetoothSocket, scope: CoroutineScope) {
        val settings = device.settings.value
        var initialAttStarted = false
        repeat(2) { pass ->
            if (pass != 0 && captureSettingsSocket() === expected) return
            val initialized = sendDelayedInitPackets(expected, settings)
            currentCoroutineContext().ensureActive()
            if (!ownsAudioSocket(expected)) return
            if (initialized && !initialAttStarted) {
                initialAttStarted = true
                val startup = settingsStartup(expected) ?: return
                synchronized(this) {
                    startup.scope = scope
                    startup.sent = true
                }
                // Successful host writes do not prove the peer has accepted service 4 yet.
                scope.launch {
                    fun current() = ownsAudioSocket(expected) && device.state.value.controlSession == startup.session
                    withTimeoutOrNull(12.seconds) {
                        while (current() && !startup.received) delay(50.milliseconds)
                    }
                    synchronized(this@AACPManager) {
                        startup.waitFinished = true
                        if (!current()) return@synchronized
                        // A later accepted reply resumes loading once, without another polling job.
                        if (captureSettingsSocket() === expected) startInitialSettingsRead(startup)
                        else device.updateState { it.copy(
                            hearingAidReadStatus = if (it.hearingAidReadStatus == SettingsReadStatus.WAITING) SettingsReadStatus.UNAVAILABLE else it.hearingAidReadStatus,
                            transparencyReadStatus = if (it.transparencyReadStatus == SettingsReadStatus.WAITING) SettingsReadStatus.UNAVAILABLE else it.transparencyReadStatus,
                            loudSoundReductionReadStatus = if (it.loudSoundReductionReadStatus == SettingsReadStatus.WAITING) SettingsReadStatus.UNAVAILABLE else it.loudSoundReductionReadStatus) }
                    }
                }
            }
            if (pass == 0) delay(3.seconds)
        }
    }

    fun connect(): Boolean = connectRequest({ true }, {}, preserveNearbyBattery = false)

    fun connect(stillCurrent: () -> Boolean, onPendingSocket: (BluetoothSocket) -> Unit): Boolean =
        connectRequest(stillCurrent, onPendingSocket, preserveNearbyBattery = true)

    private fun connectRequest(stillCurrent: () -> Boolean, onPendingSocket: (BluetoothSocket) -> Unit,
        preserveNearbyBattery: Boolean): Boolean {
        val current = { runCatching(stillCurrent).getOrDefault(false) }
        val requestEpoch = connectionEpoch.get()
        connectLock.lock()
        return try {
            if (requestEpoch != connectionEpoch.get() || !current()) false
            else connect(requestEpoch, preserveControlState = preserveNearbyBattery,
                stillCurrent = current, onPendingSocket = onPendingSocket, preserveNearbyBattery = preserveNearbyBattery)
        }
        finally { connectLock.unlock() }
    }

    /** Cancels only an unpublished control connection, never a live or replacement transport. */
    fun cancelPendingConnect(expected: BluetoothSocket): Boolean = cancelPendingConnect(expected, null)

    private fun cancelPendingConnect(expected: BluetoothSocket, hearingRefresh: ControlSessionRefresh?): Boolean {
        synchronized(this) {
            val pending = pendingConnect ?: return false
            if (pending.socket !== expected || socket !== expected) return false
            pending.cancelled = true
        }
        return disconnectInternal(expected, notifyDevice = true, preserveControlState = true, hearingRefresh = hearingRefresh)
    }

    class ControlSessionRefresh internal constructor(internal val original: BluetoothSocket,
        internal val confirmationOwner: Any? = null, internal val hearingMode: HearingMode? = null) {
        @Volatile internal var cancelled = false
        internal var epoch: Long? = null
        @Volatile internal var replacement: BluetoothSocket? = null
    }

    fun prepareControlSessionRefresh(): ControlSessionRefresh? = synchronized(this) {
        if (device.attOperationPending || (device.state.value.hearingModes.pending != null || device.state.value.accommodationsRequest.pending)) null
        else captureAudioSocket()?.let(::ControlSessionRefresh)
    }

    internal fun prepareHearingConfirmationRefresh(original: BluetoothSocket, owner: Any, mode: HearingMode): ControlSessionRefresh? {
        if (!refreshAllowed(owner, mode)) return null
        return synchronized(this) {
            if (ownsAudioSocket(original) && refreshAllowed(owner, mode)) ControlSessionRefresh(original, owner, mode) else null
        }
    }

    internal fun prepareAccommodationsConfirmationRefresh(original: BluetoothSocket, owner: Any): ControlSessionRefresh? {
        if (!refreshAllowed(owner, null)) return null
        return synchronized(this) {
            if (ownsAudioSocket(original) && refreshAllowed(owner, null)) ControlSessionRefresh(original, owner) else null
        }
    }

    private fun refreshAllowed(owner: Any?, mode: HearingMode?): Boolean = !device.attOperationPending && when {
        owner == null -> !device.state.value.accommodationsRequest.pending && device.state.value.hearingModes.pending == null
        mode != null -> !device.state.value.accommodationsRequest.pending && device.canRefreshHearingConfirmation(owner, mode)
        else -> device.state.value.hearingModes.pending == null && device.canRefreshAccommodationsConfirmation(owner)
    }

    private fun hearingStateAfterRefresh(request: ControlSessionRefresh?): HearingModes =
        if (request?.confirmationOwner != null && request.hearingMode != null &&
            device.ownsHearingConfirmation(request.confirmationOwner, request.hearingMode))
            HearingModes(pending = request.hearingMode, uncertain = request.hearingMode) else HearingModes()

    private fun accommodationsStateAfterRefresh(request: ControlSessionRefresh?): AccommodationsRequestState =
        if (request?.confirmationOwner != null && request.hearingMode == null &&
            device.ownsAccommodationsConfirmation(request.confirmationOwner)) device.state.value.accommodationsRequest
        else AccommodationsRequestState()

    /** Reopen only AACP; native media/call profiles and the last confirmed settings are retained. */
    fun refreshControlSession(request: ControlSessionRefresh, stillCurrent: () -> Boolean): Boolean {
        if (!connectLock.tryLock(10, java.util.concurrent.TimeUnit.SECONDS)) return false
        try {
            val sensorState = device.state.value
            val heartWanted = sensorState.hrmState != BuddyState.INACTIVE
            if (!stillCurrent()) return false
            synchronized(this) {
                if (request.cancelled || !stillCurrent() || !ownsAudioSocket(request.original) ||
                    !refreshAllowed(request.confirmationOwner, request.hearingMode)) return false
                request.epoch = connectionEpoch.get() + 1
            }
            if (!disconnectInternal(request.original, preserveControlState = true, hearingRefresh = request, temporaryFirmwareLoss = true)) return false
            if (request.cancelled || !stillCurrent()) {
                cancelControlSessionRefresh(request)
                return false
            }
            val connected = connect(checkNotNull(request.epoch), preserveControlState = true,
                stillCurrent = stillCurrent, onPendingSocket = { request.replacement = it }, hearingRefresh = request)
            if (!connected || request.cancelled || !stillCurrent()) {
                cancelControlSessionRefresh(request)
                return false
            }
            val sensors = synchronized(this) {
                rtBuddyManager.takeIf {
                    !request.cancelled && request.epoch == connectionEpoch.get() && stillCurrent() && captureAudioSocket() != null
                }
            }
            if (sensors == null) {
                cancelControlSessionRefresh(request)
                return false
            }
            // The captured manager only writes to its captured replacement socket.
            sensors.reconcileHeadTracking()
            if (heartWanted) sensors.setHeartRateEnabled(true)
            val current = !request.cancelled && request.epoch == connectionEpoch.get() && stillCurrent() && captureAudioSocket() != null
            if (!current) cancelControlSessionRefresh(request)
            return current
        } finally { connectLock.unlock() }
    }

    /** Also invalidates a socket creation that has not reached connect() yet. */
    fun cancelControlSessionRefresh(request: ControlSessionRefresh) {
        val owned = synchronized(this) {
            request.cancelled = true
            if (request.epoch != connectionEpoch.get()) return
            connectionEpoch.incrementAndGet()
            socket
        }
        disconnectInternal(owned, notifyDevice = true, preserveControlState = true, hearingRefresh = request)
    }

    private fun connect(requestEpoch: Long, preserveControlState: Boolean = false,
        stillCurrent: () -> Boolean = { true }, onPendingSocket: (BluetoothSocket) -> Unit = {},
        preserveNearbyBattery: Boolean = false, hearingRefresh: ControlSessionRefresh? = null): Boolean {
        if (requestEpoch != connectionEpoch.get() || !stillCurrent()) return false
        if (captureAudioSocket() != null) {
            Log.i(TAG, "Already connected")
            return true
        }
        val connectingSocket = try {
            socketFactory()
        } catch (e: Exception) {
            Log.e(TAG, "failed to create socket: ${e.javaClass.simpleName}")
            return false
        }

        val pending = PendingConnect(connectingSocket, preserveNearbyBattery)
        if (!stillCurrent()) { runCatching { connectingSocket.close() }; return false }
        val previous = synchronized(this) {
            if (requestEpoch != connectionEpoch.get() || !stillCurrent()) null else {
                val retired = socket to rtBuddyManager
                if (hearingRefresh == null) {
                    motionOwners.clear()
                    motionOwners = MotionOwners()
                }
                socket = connectingSocket
                pendingConnect = pending
                rtBuddyManager = null
                retired
            }
        } ?: run {
            runCatching { connectingSocket.close() }
            return false
        }
        // Closing the transport first releases any sensor writer waiting on the old socket.
        runCatching { previous.first?.close() }
        device.att.disconnect()
        previous.second?.close()
        connectingSocket.let { socket ->
            try {
                onPendingSocket(socket)
                val allowed = stillCurrent()
                val current = synchronized(this) {
                    this.socket === socket && pendingConnect === pending && !pending.cancelled &&
                        requestEpoch == connectionEpoch.get() && allowed && stillCurrent()
                }
                if (!current) {
                    cancelPendingConnect(socket, hearingRefresh)
                    return false
                }
                Log.i(TAG, "connecting...")
                socket.connect()
            } catch (e: Exception) {
                Log.e(TAG, "failed to connect: ${e.javaClass.simpleName}")
                disconnectInternal(socket, notifyDevice = preserveControlState, preserveControlState = preserveControlState,
                    hearingRefresh = hearingRefresh, temporaryFirmwareLoss = true)
                return false
            }

            if (!socket.isConnected) {
                disconnectInternal(socket, notifyDevice = preserveControlState, preserveControlState = preserveControlState,
                    hearingRefresh = hearingRefresh, temporaryFirmwareLoss = true)
                return false
            }

            if (socket.isConnected) {
                Log.i(TAG, "connected!")
            }

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val sourceTiming = MotionSourceTiming()
            val allowed = stillCurrent()
            val published = synchronized(this) {
                if (this.socket !== socket || pendingConnect !== pending || pending.cancelled ||
                    requestEpoch != connectionEpoch.get() || !allowed || !stillCurrent()) false else {
                    resetFirmwareConnection(temporary = true)
                    connectionScope?.cancel()
                    connectionScope = scope
                    pendingConnect = null
                    hostClockEpoch = null
                    settingsStartup = null
                    device.updateState { it.copy(capabilities = emptySet(), customEqReported = false, hearingModes = hearingStateAfterRefresh(hearingRefresh), controlSession = requestEpoch + 1, accommodationsRequest = accommodationsStateAfterRefresh(hearingRefresh), budRoleRaw = emptyList(), caseInfo = null,
                        liveFirmwareMetadata = null, hearingAidData = byteArrayOf(), transparencyData = byteArrayOf(),
                        hearingAidReadStatus = SettingsReadStatus.WAITING, transparencyReadStatus = SettingsReadStatus.WAITING,
                        loudSoundReductionReadStatus = SettingsReadStatus.WAITING) }
                    motionSourceTiming = sourceTiming
                    rtBuddyManager = createSensorSession(socket, sourceTiming)
                    true
                }
            }
            if (!published) {
                scope.cancel()
                cancelPendingConnect(socket, hearingRefresh)
                return false
            }
            scope.launch {
                initializeConnection(socket, scope)
            }

            scope.launch {
                Log.i(TAG, "starting to read data...")
                val buffer = ByteArray(65_535)
                try {
                while (this@AACPManager.socket === socket && socket.isConnected) {
                    try {
                        val readStartedAtNanos = SystemClock.elapsedRealtimeNanos()
                        val bytesRead = socket.inputStream.read(buffer)
                        val readAtNanos = SystemClock.elapsedRealtimeNanos()
                        var data: ByteArray
                        if (bytesRead > 0) {
                            if (ownsAudioSocket(socket)) sourceTiming.readReturned(readAtNanos, bytesRead, readStartedAtNanos)
                            data = buffer.copyOfRange(0, bytesRead)
                            try {
                                processPacket(data, socket, readAtNanos)
                            } catch (e: Exception) {
                                Log.e(TAG, "Error processing received packet: ${e.javaClass.simpleName}")
                            } finally {
                                sourceTiming.readProcessed(readAtNanos, SystemClock.elapsedRealtimeNanos())
                            }

                        } else if (bytesRead == -1) {
                            Log.i("AirPodsService", "socket closed (bytesRead = -1)")
                            break
                        }
                    } catch (e: Exception) {
                        Log.i(TAG, "Error reading data, we have probably disconnected.")
                        break
                    }
                }
                } finally {
                    disconnect(socket, notifyDevice = true, temporaryFirmwareLoss = true)
                }
            }
        }
        return true
    }

    fun sendRawPacket(data: ByteArray): Boolean {
        if (!validRawAacpPacket(data) || data[4] == 0x53.toByte()) return false
        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.fromByte(data[4]),
            payload = data.copyOfRange(6, data.size),
            type = AACPPacketType.fromByte(data[0]),
            service = data[2]
        )
        return sendPacket(packet)
    }

    fun sendPacket(packet: AACPPacket, expected: BluetoothSocket? = captureAudioSocket()): Boolean {
        try {
            val privatePacket = packet.rawPacket.getOrNull(4) in listOf(0x31.toByte(), 0x58.toByte())
            if (!privatePacket && Log.isLoggable(TAG, Log.DEBUG))
                Log.d(TAG, "Sending packet opcode=${packet.rawPacket.getOrNull(4)}")

            val socket = expected ?: run {
                Log.e(TAG, "Can't send packet: Socket is null")
                return false
            }

            if (socket.isConnected) {
                if (!sendAudioPacket(socket, packet.rawPacket)) return false

                return publishForTransport(this, socket, ::captureAudioSocket) {
                    if (!privatePacket) device.updateState { it.copy(aacpPackets = it.aacpPackets + packet) }
                }
            } else {
                Log.d(TAG, "Can't send packet: Socket not initialized or connected")
                return false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending packet: ${e.javaClass.simpleName}")
            return false
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun processPacket(packet: ByteArray, sourceSocket: BluetoothSocket? = captureAudioSocket(), readAtNanos: Long = 0) {
        if (sourceSocket == null || !ownsAudioSocket(sourceSocket)) return
        // A logical close is terminal even while the physical socket survives. Do this before
        // sensor reconciliation, which can itself send ordinary start/stop commands.
        if (settingsDisconnectRequest(packet)) {
            disconnectInternal(sourceSocket, notifyDevice = true, temporaryFirmwareLoss = true,
                peerServiceClose = true)
            return
        }
        // A protobuf record can span reads; feed continuation bytes before the AACP header guard.
        val sensors = synchronized(this) {
            if (ownsAudioSocket(sourceSocket)) rtBuddyManager else null
        }
        sensors?.feed(packet, readAtNanos)
        if (successfulSettingsConnectResponse(packet)) {
            settingsReady(sourceSocket)
            return
        }
        if (!validAacpMessage(packet)) {
            Log.w(TAG, "Ignoring malformed AACP message (${packet.size} bytes)")
            return
        }
        val opcode = packet[4]
        if (opcode.toInt() in 0x47..0x4a) publishForTransport(this, sourceSocket, ::captureAudioSocket) {
            firmwareRouteChanged()
            if (opcode.toInt() in 0x47..0x48) {
                if (updateController.isInitialized()) updateController.value.primaryChanged(sourceSocket)
            } else if (device.metadata.value.model == AirPodsModel.AIRPODS_PRO_3) beginFirmwareSession()
        }
        when (MessageOpcode.fromByte(opcode)) {
            MessageOpcode.UARP_DATA -> {
                val probe = firmwareProbe
                if (probe?.first === sourceSocket) probe.second.feed(packet)
                else if (updateController.isInitialized()) updateController.value.feed(sourceSocket, packet)
            }
            MessageOpcode.BUD_ROLE -> {
                if (packet.size != 10) return
                val payload = packet.copyOfRange(6, packet.size)
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.BUD_ROLE,
                    payload = payload
                )

                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    val oldRole = device.state.value.budRoleRaw.firstOrNull()
                    if (oldRole != (payload[0].toInt() and 255)) {
                        firmwareRouteChanged()
                        if (oldRole != null) {
                            if (updateController.isInitialized()) updateController.value.primaryChanged(sourceSocket)
                            beginFirmwareSession()
                        }
                    }
                    device.updateState {
                        it.copy(
                            leftIsPrimary = when (payload[0].toInt() and 255) { 1 -> true; 2 -> false; else -> it.leftIsPrimary },
                            budRoleRaw = payload.map { byte -> byte.toInt() and 255 },
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                }
            }
            MessageOpcode.CASE_INFO -> {
                val report = parseCaseInfoReport(packet) ?: return
                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    device.updateState { it.copy(caseInfo = report) }
                    if (report.isPro3Case()) firmwareHistory.observeCase(report)
                }
            }
            MessageOpcode.CAPABILITIES -> {
                val capabilities = try { parseCapabilitiesResponse(packet) }
                    catch (_: IllegalArgumentException) { Log.w(TAG, "Ignoring malformed capabilities report"); return }
                val payload = packet.copyOfRange(6, packet.size)
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.CAPABILITIES,
                    payload = payload
                )

                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    settingsReady(sourceSocket)
                    device.updateState {
                        it.copy(
                            capabilities = capabilities,
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                }
            }
            MessageOpcode.BATTERY_INFO -> {
                val batteryPacket = BatteryInfoPacket.parse(packet)
                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    device.updateState { state -> state.copy(
                        battery = mergeBatteryReports(state.battery, batteryPacket.batteries,
                            device.settings.value.cacheDisconnectedComponentBattery),
                        aacpPackets = state.aacpPackets + batteryPacket
                    ) }
                }
            }

            MessageOpcode.CONTROL_COMMAND -> {
                val controlCommandPacket = try { ControlCommandPacket.parse(packet) }
                    catch (_: IllegalArgumentException) { Log.w(TAG, "Ignoring malformed control report"); return }
                val controlCommand = controlCommandPacket.controlCommand
                if (controlCommand.identifier == ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG &&
                    controlCommand.value.singleOrNull() !in listOf(1.toByte(), 2.toByte())) {
                    Log.w(TAG, "Ignoring invalid conversation awareness setting")
                    return
                }

                if (Log.isLoggable(TAG, Log.DEBUG))
                    Log.d(TAG, "Received control command: ${controlCommand.identifier}")

                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    val modeWrite = if (controlCommand.identifier == ControlCommandIdentifier.LISTENING_MODE) {
                        val value = normalizedControl(controlCommand.value)
                        listeningModeWrites.removeAll { it.expiresAt <= SystemClock.elapsedRealtime() }
                        val request = listeningModeWrites.filter { it.order > 0 && it.value.contentEquals(value) }
                            .minByOrNull { it.order }
                        // A fresh independent report retires old intentions; only this exact echo stays quiet.
                        listeningModeWrites.removeAll { it.order > 0 && (request == null || it.order <= request.order) }
                        request
                    } else null
                    device.updateState {
                        it.withControlReport(controlCommand.identifier, controlCommand.value).let { state ->
                            when (controlCommand.identifier) {
                                ControlCommandIdentifier.OWNS_CONNECTION -> state.copy(owns = controlCommand.value[0] == 0x01.toByte())
                                ControlCommandIdentifier.LISTENING_MODE -> {
                                    val value = state.controlStates[controlCommand.identifier]
                                    state.copy(quietListeningModeReport = modeWrite?.takeIf { it.quiet }?.let {
                                        QuietListeningModeReport(requireNotNull(value), it.written)
                                    })
                                }
                                else -> state
                            }
                        }.let { it.copy(aacpPackets = it.aacpPackets + controlCommandPacket,
                            hearingModes = it.hearingModes.withReport(packet), controlSession = connectionEpoch.get() + 1) }
                    }
                    if (controlCommand.identifier == ControlCommandIdentifier.ALLOW_OFF_OPTION)
                        device.rememberAllowOffReport(controlCommand.value)
                    if (controlCommand.identifier !in device.state.value.requestedControls)
                        controlTimeouts.remove(controlCommand.identifier)?.cancel()
                }
            }

            MessageOpcode.EAR_DETECTION -> {
                if (packet.size < 8) return
                var sensorsInCase: RTBuddyManager? = null
                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    val earDetectionResponsePacket = EarDetectionResponsePacket.parse(packet, device.state.value.leftIsPrimary)
                    device.updateState {
                        it.copy(
                            componentState = earDetectionResponsePacket.componentStates,
                            aacpPackets = it.aacpPackets + earDetectionResponsePacket
                        )
                    }
                    if (earDetectionResponsePacket.componentStates.bothBudsInCase()) {
                        motionOwners.clear()
                        sensorsInCase = rtBuddyManager
                    }
                }
                sensorsInCase?.reconcileHeadTracking()
            }

            MessageOpcode.CONVERSATION_AWARENESS -> {
                if (packet.size < 10) return
                val payload = packet.copyOfRange(6, packet.size)
                val stage = payload[3].toInt()
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.CONVERSATION_AWARENESS,
                    payload = packet.copyOfRange(6, packet.size)
                )
                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    device.updateState {
                        it.copy(
                            conversationAwarenessState = stage,
                            conversationAwarenessSequence = it.conversationAwarenessSequence + if (stage in 1..3) 1L else 0L,
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                    connectionScope?.launch(start = CoroutineStart.UNDISPATCHED) {
                        device.emitEvent(AppleEvent.ConversationAwareness(stage, sourceSocket))
                    }
                }
            }

            MessageOpcode.BUDDY_COMMAND -> Unit // Already framed and validated by the captured sensor session.

            MessageOpcode.MAGIC_KEYS_RESPONSE -> {
                val packet = MagicKeyResponsePacket.parse(packet)
                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    device.updateState { it.copy(magicKeys = packet.magicKeys) }
                }
            }

            MessageOpcode.STEM_PRESS -> {
                val packet = StemPressPacket.parse(packet)
                var eventScope: CoroutineScope? = null
                var sourceSession = 0L
                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    sourceSession = device.state.value.controlSession
                    eventScope = connectionScope
                    device.updateState {
                        it.copy(
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                }
                // Subscriber callbacks may acquire the stem owner. Never invoke them under the manager monitor.
                // Capturing the old scope also lets retirement cancel a suspended emission.
                eventScope?.launch(start = CoroutineStart.UNDISPATCHED) {
                    device.emitEvent(AppleEvent.StemPress(packet.stemPressType, packet.stemPressBud,
                        sourceSocket, sourceSession))
                }
            }

            MessageOpcode.AUDIO_SOURCE -> {
                try {
                    val packet = AudioSourcePacket.parse(packet)

                    publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                        device.updateState {
                            it.withAudioRoute(source = packet.audioSource).copy(aacpPackets = it.aacpPackets + packet)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing audio source response: ${e.javaClass.simpleName}")
                }
            }

            MessageOpcode.CONNECTED_DEVICES -> {
                try {
                    val packet = ConnectedDevicesPacket.parse(packet)

                    publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                        device.updateState {
                            it.withAudioRoute(hosts = packet.connectedDevices).copy(aacpPackets = it.aacpPackets + packet)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing connected devices response: ${e.javaClass.simpleName}")
                }
            }

            MessageOpcode.SMART_ROUTING_RESPONSE -> {
                val connected = device.state.value.connectedDevices.map { it.macAddress }.toSet()
                val routing = parseRoutingRequest(packet, connected)
                val nearby = parseNearbyUiRequest(packet, connected)
                if (routing == null && nearby == null) return
                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    if (routing != null) device.updateState { it.withAudioRoute(request = routing) }
                    connectionScope?.launch(start = CoroutineStart.UNDISPATCHED) {
                        if (routing != null) device.emitEvent(AppleEvent.OwnershipToFalseRequest(
                            sender = routing.sender.value, reverseTapped = routing.reverseTapped))
                        if (nearby != null) device.emitEvent(AppleEvent.ShowNearbyUi(
                            sender = nearby.sender.value, deviceName = nearby.deviceName))
                    }
                }
            }

            MessageOpcode.HEADPHONE_ACCOMMODATION -> {
                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    device.updateState {
                        it.copy(hearingModes = it.hearingModes.withReport(packet), controlSession = connectionEpoch.get() + 1)
                    }
                }
            }

            MessageOpcode.INFORMATION -> {
                val informationPacket = InformationPacket.parse(packet)
                var clockPacket: AACPPacket? = null
                var clockEpoch: Long? = null

                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    device.updateState { it.copy(liveFirmwareMetadata = informationPacket.metadata) }
                    device.updateMetadata { informationPacket.metadata }
                    if (informationPacket.metadata.model == AirPodsModel.AIRPODS_PRO_3) beginFirmwareSession()
                    val model = informationPacket.metadata.model
                    val epoch = connectionEpoch.get()
                    if (model != AirPodsModel.UNKNOWN &&
                        BaseCapability.HEARING_AID in AirPodsSpecs.getSpec(model).baseCapabilities &&
                        hostClockEpoch != epoch) {
                        clockPacket = hostClockPacket()
                        clockEpoch = epoch
                    }
                }
                if (clockPacket?.let { sendPacket(it, sourceSocket) } == true) {
                    publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                        if (connectionEpoch.get() == clockEpoch) hostClockEpoch = clockEpoch
                    }
                }
            }

            MessageOpcode.CUSTOM_EQ -> {
                try {
                    val customEqPacket = CustomEqPacket.parse(packet)

                    val customEq = customEqPacket.customEq

                    publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                        device.updateState { it.copy(customEq = customEq, customEqReported = true,
                            requestedCustomEq = it.requestedCustomEq?.takeUnless { request -> request == customEq },
                            aacpPackets = it.aacpPackets + customEqPacket) }
                        if (device.state.value.requestedCustomEq == null) { eqTimeout?.cancel(); eqTimeout = null }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse custom EQ packet: ${e.javaClass.simpleName}")
                }
            }

            MessageOpcode.MICROPHONE_STREAM -> {
                val audio = microphonePacketCallback
                if (audio != null) {
                    publishForTransport(this, sourceSocket, ::captureAudioSocket) { audio(sourceSocket, packet) }
                    return
                }
                try {
                    val frames = MicrophoneFrame.parsePacket(packet)
                    publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                        frames.forEach { frame ->
                            connectionScope?.launch(start = CoroutineStart.UNDISPATCHED) {
                                device.emitMicrophoneFrame(frame)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse microphoneState packet: ${e.javaClass.simpleName}")
                }
            }

            MessageOpcode.MAC_ADDRESS -> Unit

            else -> {
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.fromByte(opcode),
                    payload = packet.copyOfRange(6, packet.size)
                )
                publishForTransport(this, sourceSocket, ::captureAudioSocket) {
                    device.updateState {
                        it.copy(
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                }
                if (Log.isLoggable(TAG, Log.DEBUG))
                    Log.d(TAG, "Unhandled messageOpcode received: ${opcode.toHexString()}")
            }
        }
    }

    /** One ordered writer for the list, device screens and island. Never lock the socket on Main. */
    private inner class UiWriter(val socket: BluetoothSocket, val scope: CoroutineScope, val session: Long) {
        private val pending = linkedMapOf<ControlCommandIdentifier, ByteArray>()
        private val wake = Channel<Unit>(Channel.CONFLATED)

        fun current() = scope.isActive && connectionScope === scope &&
            captureAudioSocket() === socket && device.state.value.controlSession == session

        // Called with uiLock. Each setting has at most one replaceable unsent value.
        fun enqueue(id: ControlCommandIdentifier, bytes: ByteArray) {
            if (id == ControlCommandIdentifier.LISTENING_MODE && bytes.first().toInt() != 4)
                pending.remove(ControlCommandIdentifier.AUTO_ANC_STRENGTH)
            pending.remove(id)
            pending[id] = bytes.copyOf()
            wake.trySend(Unit)
        }

        init {
            scope.launch(Dispatchers.IO) {
                while (wake.receiveCatching().isSuccess) {
                    while (current()) {
                        val id = synchronized(uiLock) { pending.keys.firstOrNull() } ?: break
                        // Keep the latest drag value, including the final one after the finger lifts.
                        if (id == ControlCommandIdentifier.AUTO_ANC_STRENGTH) delay(100)
                        val bytes = synchronized(uiLock) {
                            if (pending.keys.firstOrNull() == id) pending.remove(id) else null
                        }
                        if (bytes != null) sendControlCommand(id.value, bytes,
                            quietListeningMode = id == ControlCommandIdentifier.LISTENING_MODE,
                            expectedSocket = socket, isValid = ::current)
                    }
                    if (!current()) break
                }
            }
        }
    }

    /** True means queued for this connection, not acknowledged by the accessory. */
    fun queueUiControl(id: ControlCommandIdentifier, bytes: ByteArray): Boolean {
        if (bytes.size !in 1..4) return false
        if (id == ControlCommandIdentifier.LISTENING_MODE && bytes[0].toInt() !in 1..4) return false
        if (id == ControlCommandIdentifier.AUTO_ANC_STRENGTH && bytes[0].toInt() !in 0..100) return false
        val scope = connectionScope ?: return false
        val owner = captureAudioSocket() ?: return false
        val session = device.state.value.controlSession
        synchronized(uiLock) {
            if (scope !== connectionScope || !scope.isActive) return false
            if (captureAudioSocket() !== owner || session != device.state.value.controlSession) return false
            val writer = uiWriter?.takeIf { it.current() } ?: UiWriter(owner, scope, session).also { uiWriter = it }
            writer.enqueue(id, bytes)
        }
        return true
    }

    fun sendControlCommand(identifier: Byte, value: ByteArray, quietListeningMode: Boolean = false,
                           expectedSocket: BluetoothSocket? = captureAudioSocket(),
                           beforeWrite: (() -> Unit)? = null, isValid: () -> Boolean = { true }): Boolean {
        if (value.isEmpty() || value.size > 4) return false
        val controlCommand = ControlCommand(ControlCommandIdentifier.fromByte(identifier) ?: return false, value)
        // Hearing modes share a gate and need a current report/fitting transaction.
        if (controlCommand.identifier in setOf(ControlCommandIdentifier.HEARING_AID,
                ControlCommandIdentifier.HEARING_ASSIST_CONFIG)) return false

        val packet = ControlCommandPacket.create(controlCommand)

        val originalSocket = expectedSocket ?: return false
        var previousReport: ByteArray? = null
        val modeWrite = if (controlCommand.identifier == ControlCommandIdentifier.LISTENING_MODE)
            ListeningModeWrite(normalizedControl(value), quietListeningMode) else null
        val admitted = synchronized(this) {
            if (!ownsAudioSocket(originalSocket) || !isValid()) false else {
                previousReport = device.state.value.controlStates[controlCommand.identifier]
                if (modeWrite != null) {
                    listeningModeWrites += modeWrite
                    listeningModeWrites.removeAll { it.expiresAt <= SystemClock.elapsedRealtime() }
                    // shortcut: retain 16 unacknowledged crossings; raise only if real transports exceed this backlog.
                    if (listeningModeWrites.size > 16) listeningModeWrites.removeAt(0)
                }
                true
            }
        }
        if (!admitted) return false
        // Disconnect must remain able to close a socket whose write is blocked.
        val written = synchronized(originalSocket) {
            val current = synchronized(this) { ownsAudioSocket(originalSocket) && isValid() }
            current && sendAudioPacket(originalSocket, packet.rawPacket) {
                beforeWrite?.invoke()
                modeWrite?.apply {
                    expiresAt = SystemClock.elapsedRealtime() + 10_000
                    order = listeningModeWriteOrder.incrementAndGet()
                }
            }
        }
        modeWrite?.written?.complete(written)
        if (!written) {
            publishForTransport(this, originalSocket, ::captureAudioSocket) { listeningModeWrites.remove(modeWrite) }
            return false
        }
        return publishForTransport(this, originalSocket, ::captureAudioSocket) {
            if (!isValid()) return false
            device.updateState {
                val requested = it.withControlRequest(controlCommand.identifier, value, previousReport)
                if (controlCommand.identifier == ControlCommandIdentifier.LISTENING_MODE)
                    requested.copy(lastListeningModeRequest = normalizedControl(value)) else requested
            }
            // A write of the already reported mode cannot quiet a later physical return to that mode.
            if (modeWrite != null && device.state.value.controlStates[controlCommand.identifier] === previousReport &&
                modeWrite.value.contentEquals(previousReport) &&
                listeningModeWrites.none { it !== modeWrite && it.order in 1 until modeWrite.order })
                listeningModeWrites.remove(modeWrite)
            if (controlCommand.identifier == ControlCommandIdentifier.ALLOW_OFF_OPTION)
                device.rememberAllowOffRequest(value, previousReport)
            device.rememberSavedControlRequest(controlCommand.identifier, value)
            controlTimeouts.remove(controlCommand.identifier)?.cancel()
            val request = device.state.value.requestedControls[controlCommand.identifier]
            if (request != null && controlCommand.identifier !in setOf(ControlCommandIdentifier.ALLOW_OFF_OPTION,
                    ControlCommandIdentifier.AUTO_ANC_STRENGTH, ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG)) {
                controlTimeouts[controlCommand.identifier] = CoroutineScope(Dispatchers.Default).launch {
                    delay(10.seconds)
                    publishForTransport(this@AACPManager, originalSocket, ::captureAudioSocket) {
                        val expires = device.state.value.requestedControls[controlCommand.identifier] === request
                        device.updateState { state ->
                            if (state.requestedControls[controlCommand.identifier] !== request) state
                            else state.copy(requestedControls = state.requestedControls - controlCommand.identifier,
                                lastListeningModeRequest = if (controlCommand.identifier == ControlCommandIdentifier.LISTENING_MODE)
                                    null else state.lastListeningModeRequest)
                        }
                        if (expires && controlCommand.identifier == ControlCommandIdentifier.LISTENING_MODE)
                            listeningModeWrites.removeAll { it.order > 0 && it.order <= requireNotNull(modeWrite).order }
                    }
                }
            }
        }
    }

    fun sendControlCommand(identifier: Byte, value: Byte): Boolean = sendControlCommand(identifier, byteArrayOf(value))
    fun sendControlCommand(identifier: Byte, value: Boolean): Boolean {
        val control = ControlCommandIdentifier.fromByte(identifier) ?: return false
        return sendControlCommand(identifier, control.encodeBoolean(value))
    }
    fun sendControlCommand(identifier: Byte, value: Int): Boolean =
        value in 0..255 && sendControlCommand(identifier, byteArrayOf(value.toByte()))

    fun sendRequestMagicKeys(type: Byte, expected: BluetoothSocket? = captureAudioSocket()): Boolean {
        Log.d(TAG, "Requesting proximity keys of type: ${type.toString(16)}")

        val payload = byteArrayOf(type, 0x00)

        val packet = AACPPacket.createUnknownPacket(
            MessageOpcode.MAGIC_KEYS_REQUEST,
            payload
        )

        return sendPacket(packet, expected)
    }

    fun sendNotificationRequest(expected: BluetoothSocket? = captureAudioSocket()): Boolean {
        // note to self #1: third byte is 0xfd when ear detection is disabled
        // note to self #2: this can be sent any time, not just at the start of the aacp connection
        val payload = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val packet = AACPPacket.createUnknownPacket(
            MessageOpcode.REQUEST_NOTIFICATIONS,
            payload
        )

        return sendPacket(packet, expected)
    }

    fun sendCapabilitiesRequest(expected: BluetoothSocket? = captureAudioSocket()): Boolean = sendPacket(
        AACPPacket.createUnknownPacket(MessageOpcode.CAPABILITIES_REQUEST, byteArrayOf(0x08)), expected)

    fun sendSourceFeatureCapabilities(expected: BluetoothSocket? = captureAudioSocket(), hearing: Boolean = false): Boolean {
        val payload = sourceFeatureCapabilitiesPayload(hearing)
        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SOURCE_FEATURE_CAPABILITIES,
            payload
        )
        return sendPacket(packet, expected)
    }

    fun connectService4(expected: BluetoothSocket? = captureAudioSocket()): Boolean {
        return sendPacket(settingsConnectPacket(), expected)
    }

    fun setHeadTrackingEnabled(enabled: Boolean, owner: Any = legacyMotionOwner, interval: Duration? = null): Boolean {
        if (enabled) {
            if (interval != null && device.metadata.value.model != AirPodsModel.AIRPODS_PRO_3) return false
            if (device.state.value.componentState.bothBudsInCase()) return false
            val sensors = rtBuddyManager ?: return false
            val accepted = sensors.setHeadTrackingEnabled(true, owner, interval)
            if (device.state.value.componentState.bothBudsInCase()) {
                motionOwners.clear()
                sensors.reconcileHeadTracking()
                return false
            }
            return accepted
        }
        // Release remains authoritative while a control refresh has no sensor manager.
        motionOwners.set(owner, false)
        return rtBuddyManager?.reconcileHeadTracking() ?: true
    }
    fun setHeadTrackingInterval(interval: Duration): Boolean = rtBuddyManager?.setMotionInterval(interval) ?: false
    fun setHeartRateEnabled(enabled: Boolean): Boolean = rtBuddyManager?.setHeartRateEnabled(enabled) ?: false
    fun setSensorsSuspended(suspended: Boolean) { rtBuddyManager?.setSuspended(suspended) }

    fun sendRename(name: String, expected: BluetoothSocket? = captureAudioSocket()): Boolean {
        val packet = try { RenamePacket.create(name) } catch (_: IllegalArgumentException) { return false }
        return sendPacket(packet, expected)
    }

    fun sendMediaInformationNewDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) || targetMacAddress.length != 17 || !targetMacAddress.matches(
                Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
            )
        ) {
            Log.w(
                TAG,
                "Invalid MAC address format"
            )
            return false
        }

        Log.d(TAG, "Sending Media Information packet")

        val buffer = ByteBuffer.allocate(116)

        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x6C, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A))
        buffer.put("playingApp".toByteArray())
        buffer.put(0x42)
        buffer.put("NA".toByteArray())
        buffer.put(0x52)
        buffer.put("hostStreamingState".toByteArray())
        buffer.put(0x42)
        buffer.put("NO".toByteArray())
        buffer.put(0x49)
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x58)
        buffer.put("otherDevice".toByteArray())
        buffer.put("AudioCategory".toByteArray())
        buffer.put(byteArrayOf(0x30, 0x64))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendHijackRequest(selfMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            Log.w(TAG, "Invalid MAC address format")
            return false
        }
        var success = false
        for (connectedDevice in device.state.value.connectedDevices) {
            if (connectedDevice.macAddress.value != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Request packet")
                success = sendPacket(createHijackRequestPacket(connectedDevice.macAddress.value)) || success
            }
        }
        return success
    }

    fun createHijackRequestPacket(targetMacAddress: String): AACPPacket = routingRequestPacket(targetMacAddress, false)

    fun sendMediaInformataion(selfMacAddress: String, streamingState: Boolean = false): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.d(TAG, "Invalid MAC address format")
            return false
        }

        val targetMac = device.state.value.connectedDevices.find { it.macAddress.value != selfMacAddress }?.macAddress
        if (targetMac == null) {
            Log.w(TAG, "Cannot send Media Information packet: No connected device found")
            return false
        }
        Log.d(TAG, "Sending Media Information packet")

        val buffer = ByteBuffer.allocate(138)
        buffer.put(
            targetMac.value.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(
            byteArrayOf(
                0x82.toByte(), // related to the length
                0x00
            )
        )
        buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A)) // unknown, constant
        buffer.put("PlayingApp".toByteArray())
        buffer.put(byteArrayOf(0x56)) // 'V', seems like an identifier or a separator
        buffer.put("com.google.ios.youtube".toByteArray()) // package name, hardcoding for now, aforementioned reason
        buffer.put(byteArrayOf(0x52)) // 'R'
        buffer.put("HostStreamingState".toByteArray())
        buffer.put(byteArrayOf(0x42)) // 'B'
        buffer.put((if (streamingState) "YES" else "NO").toByteArray()) // streaming state
        buffer.put(0x49) // 'I'
        buffer.put("btAddress".toByteArray()) // self MAC
        buffer.put(0x51) // 'Q'
        buffer.put(selfMacAddress.toByteArray()) // self MAC
        buffer.put("btName".toByteArray()) // self name
        buffer.put(0x47) // 'D'
        buffer.put("Android".toByteArray()) // if set to iPad, shows "Moved to iPad", but most likely we're running on a phone. setting to anything else of the same length will show iPhone instead.
        buffer.put(0x58) // 'X'
        buffer.put("otherDevice".toByteArray())
        buffer.put("AudioCategory".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D, 0x01))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendSmartRoutingShowUI(selfMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(TAG, "Invalid MAC address format")
            return false
        }

        val targetMac = device.state.value.connectedDevices.find { it.macAddress.value != selfMacAddress }?.macAddress
        if (targetMac == null) {
            Log.w(TAG, "Cannot send Smart Routing Show UI packet: No connected device found")
            return false
        }
        Log.d(TAG, "Sending Smart Routing Show UI packet")

        val buffer = ByteBuffer.allocate(134)
        buffer.put(
            targetMac.value.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x7E, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE6.toByte(), 0x5B))
        buffer.put("SmartRoutingKeyShowNearbyUI".toByteArray())
        buffer.put(0x01) // separator?
        buffer.put(0x4A)
        buffer.put("localscore".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D))
        buffer.put(0x01)
        buffer.put(0x46)
        buffer.put("reasonHhijackv2".toByteArray())
        buffer.put(0x51.toByte())
        buffer.put("audioRoutingScore".toByteArray())
        buffer.put(0xA2.toByte())
        buffer.put(0x5F)
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x4B)
        buffer.put("remotescore".toByteArray())
        buffer.put(0xA2.toByte())

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendHijackReversed(selfMacAddress: String): Boolean {
        var success = false
        for (connectedDevice in device.state.value.connectedDevices) {
            if (connectedDevice.macAddress.value != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Reversed packet")
                success = sendPacket(createHijackReversedPacket(connectedDevice.macAddress.value)) || success
            }
        }
        return success
    }

    fun createHijackReversedPacket(targetMacAddress: String): AACPPacket = routingRequestPacket(targetMacAddress, true)

    fun sendAddTiPiDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) || targetMacAddress.length != 17 || !targetMacAddress.matches(
                Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
            )
        ) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(
                TAG,
                "Invalid MAC address format"
            )
            return false
        }
        Log.d(TAG, "Sending Add TiPi Device packet")

        val buffer = ByteBuffer.allocate(90)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x52, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte()))
        buffer.put(0x48) // 'H'
        buffer.put("idleTime".toByteArray())
        buffer.put(byteArrayOf(0x08, 0x47))
        buffer.put("newTipi".toByteArray())
        buffer.put(byteArrayOf(0x01, 0x49))
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x50)
        buffer.put("nearbyAudioScore".toByteArray())
        buffer.put(byteArrayOf(0x0E))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendRawGesturesConfig(
        singlePressCustomized: Boolean = false,
        doublePressCustomized: Boolean = false,
        triplePressCustomized: Boolean = false,
        longPressCustomized: Boolean = false
    ): Boolean {
        val value = (
            (if (singlePressCustomized) 0x01 else 0) or
            (if (doublePressCustomized) 0x02 else 0) or
            (if (triplePressCustomized) 0x04 else 0) or
            (if (longPressCustomized) 0x08 else 0)
        ).toByte()

        return sendControlCommand(
            ControlCommandIdentifier.RAW_GESTURES_CONFIG.value, value
        )
    }

    fun sendCountryCode(expected: BluetoothSocket? = captureAudioSocket()): Boolean {
        val payload = byteArrayOf(
            0x00, 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SET_COUNTRY_CODE,
            payload = payload
        )

        return sendPacket(packet, expected)
    }

    fun disconnect(expected: BluetoothSocket? = socket, notifyDevice: Boolean = false,
        preserveControlState: Boolean = false, temporaryFirmwareLoss: Boolean = false,
        clearStemDelegation: Boolean = false): Boolean =
        disconnectInternal(expected, notifyDevice, preserveControlState, temporaryFirmwareLoss = temporaryFirmwareLoss,
            clearStemDelegation = clearStemDelegation)

    private fun disconnectInternal(expected: BluetoothSocket?, notifyDevice: Boolean = false,
        preserveControlState: Boolean = false, hearingRefresh: ControlSessionRefresh? = null,
        temporaryFirmwareLoss: Boolean = false, peerServiceClose: Boolean = false,
        clearStemDelegation: Boolean = false): Boolean {
        var retiredSensors: RTBuddyManager? = null
        var finalPackets: List<ByteArray> = emptyList()
        val retired = retireForTransport(this, expected, { socket }) {
            finalPackets = finalServicePackets(expected, peerServiceClose, clearStemDelegation)
            device.audioDiagnostics.retireSession(device.state.value.controlSession)
            val preserveNearbyBattery = pendingConnect?.takeIf { it.socket === expected }?.preserveNearbyBattery == true
            retiredSensors = rtBuddyManager
            if (hearingRefresh == null || hearingRefresh.cancelled) {
                motionOwners.clear()
                motionOwners = MotionOwners()
            }
            HeadTracking.reset()
            resetFirmwareConnection(temporary = temporaryFirmwareLoss)
            socket = null
            pendingConnect = null
            rtBuddyManager = null
            settingsStartup = null
            microphoneRequested = null
            connectionEpoch.incrementAndGet()
            device.att.disconnect()
            connectionScope?.cancel()
            connectionScope = null
            synchronized(uiLock) { uiWriter = null }
            controlTimeouts.values.forEach { it.cancel() }
            controlTimeouts.clear()
            listeningModeWrites.clear()
            eqTimeout?.cancel()
            eqTimeout = null
            device.updateState {
                val retainedBatteries = batteryAfterDisconnect(it.battery,
                    preserveNearbyBattery || (preserveControlState && !notifyDevice))
                it.copy(battery = retainedBatteries, connectedDevices = emptyList(), capabilities = emptySet(), budRoleRaw = emptyList(), caseInfo = null,
                    conversationAwarenessState = 0, conversationAwarenessSequence = 0, lastListeningModeRequest = null,
                    quietListeningModeReport = null,
                    controlStates = if (preserveControlState)
                        it.cachedControlStates(device.settings.value, device.metadata.value.modelNumber) else emptyMap(),
                    requestedControls = emptyMap(), liveControlReports = emptySet(), requestedCustomEq = null, customEqReported = false,
                    aacpPackets = emptyList(), liveFirmwareMetadata = null,
                    hearingModes = hearingStateAfterRefresh(hearingRefresh), controlSession = 0, accommodationsRequest = accommodationsStateAfterRefresh(hearingRefresh), hearingAidData = byteArrayOf(), transparencyData = byteArrayOf(),
                    hearingAidReadStatus = SettingsReadStatus.WAITING, transparencyReadStatus = SettingsReadStatus.WAITING,
                    loudSoundReductionReadStatus = SettingsReadStatus.WAITING,
                    headTrackingState = BuddyState.INACTIVE, hrmState = BuddyState.INACTIVE, currentHeartRate = null)
            }
            // The notification belongs to this retirement, before a replacement can be published.
            if (notifyDevice) runCatching { device.onAacpDisconnected() }.onFailure {
                Log.w(TAG, "Disconnect notification failed: ${it.javaClass.simpleName}")
            }
        }
        if (!retired) return false
        closeRetiredTransport(expected, finalPackets)
        // Outside the manager monitor and after close releases any in-flight gesture writer.
        if (expected != null) device.retireStemGestures(expected)
        retiredSensors?.close()
        Log.i(TAG, "disconnected")
        return true
    }

    private fun batteryAfterDisconnect(battery: Set<Battery>, preserveReports: Boolean): Set<Battery> {
        val known = battery.filter {
            it.level in 0..100 && it.observedAt != null && it.observedAt >= 0 && it.status != BatteryStatus.UNKNOWN
        }
        return when {
            preserveReports -> known.toSet()
            device.settings.value.cacheDisconnectedComponentBattery -> known.map {
                it.copy(status = BatteryStatus.DISCONNECTED, present = false)
            }.toSet()
            else -> emptySet()
        }
    }

    /** Called under retirement's publication guard, before readiness is cleared. */
    private fun finalServicePackets(expected: BluetoothSocket?, peerServiceClose: Boolean,
        clearStemDelegation: Boolean): List<ByteArray> {
        if (expected == null || captureSettingsSocket() !== expected) return emptyList()
        return when {
            peerServiceClose -> listOf(settingsDisconnectResponse())
            clearStemDelegation -> buildList {
                if (device.needsStemButtonSendCleanup(expected)) add(stemButtonSendReleasePacket())
                add(stemGestureReleasePacket())
            }
            else -> emptyList()
        }
    }

    /** Only captured terminal packets may be written after retirement; ordinary sends are already disabled. */
    private fun closeRetiredTransport(expected: BluetoothSocket?, closingPackets: List<ByteArray>) {
        val closeSocket = {
            runCatching { expected?.close() }.onFailure { error ->
                Log.e(TAG, "Error closing socket: ${error.javaClass.simpleName}")
            }
            Unit
        }
        if (closingPackets.isNotEmpty() && expected != null) {
            runCatching {
                finishLogicalServiceClose(writeResponse = {
                    synchronized(expected) {
                        if (expected.isConnected) {
                            for (packet in closingPackets) {
                                expected.outputStream.write(packet)
                                expected.outputStream.flush()
                            }
                        }
                    }
                }, close = closeSocket)
            }.onFailure { error ->
                Log.w(TAG, "Final service write failed: ${error.javaClass.simpleName}")
            }
        } else closeSocket()
    }

    fun setCustomEq(customEq: CustomEq, expectedSocket: BluetoothSocket? = captureAudioSocket(),
        canSend: () -> Boolean = { true }): Boolean {
        val originalSocket = expectedSocket?.takeIf { ownsAudioSocket(it) && canSend() } ?: return false
        val previousReport = device.state.value.customEq
        val payload = customEq.toAACPPayload()

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.CUSTOM_EQ,
            payload = payload
        )

        if (!sendAudioPacket(originalSocket, packet.rawPacket) {
            check(canSend()) { "Settings source changed." }
        }) return false
        var published = false
        val ownerCurrent = publishForTransport(this, originalSocket, ::captureAudioSocket) {
            if (!canSend()) return@publishForTransport
            published = true
            device.updateState { state ->
                if (state.customEq != previousReport) state
                else state.copy(requestedCustomEq = customEq.takeUnless { it == state.customEq })
            }
            eqTimeout?.cancel()
            eqTimeout = CoroutineScope(Dispatchers.Default).launch {
                delay(10.seconds)
                publishForTransport(this@AACPManager, originalSocket, ::captureAudioSocket) {
                    device.updateState { state ->
                        if (state.requestedCustomEq !== customEq) state else state.copy(requestedCustomEq = null)
                    }
                }
            }
        }
        return ownerCurrent && published
    }

    fun requestMicrophoneStream(expected: BluetoothSocket? = captureAudioSocket()): Boolean {
        if (expected == null) return false
        val reserved = synchronized(this) {
            if (!ownsAudioSocket(expected) || device.attOperationPending || (device.state.value.hearingModes.pending != null || device.state.value.accommodationsRequest.pending)) false
            else { microphoneRequested = expected; true }
        }
        if (!reserved) return false
        val payload = byteArrayOf(
            0x00, 0x00,
            0x09, 0x00, // length
            0x00, 0x01,
            0x82.toByte(), 0x00,
            0x00, 0x00,
            0x04, 0x96.toByte(),
            0x00
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.MICROPHONE_STREAM,
            payload = payload
        )

        val success = sendAudioPacket(expected, packet.rawPacket)
        if (!success) synchronized(this) { if (microphoneRequested === expected) microphoneRequested = null }
        return success
    }

    fun endMicrophoneStream(expected: BluetoothSocket? = captureAudioSocket()): Boolean {
        val payload = byteArrayOf(
            0x00, 0x00,
            0x02, 0x00, // length
            0x03, 0x01
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.MICROPHONE_STREAM,
            payload = payload
        )

        val success = expected != null && sendAudioPacket(expected, packet.rawPacket)
        if (success) synchronized(this) { if (microphoneRequested === expected) microphoneRequested = null }
        return success
    }

    fun parseCapabilitiesResponse(packet: ByteArray): Set<CapabilityEntry> {
        require(packet.size >= 7 && validAacpMessage(packet) && packet[4] == MessageOpcode.CAPABILITIES.value) {
            "Not a capabilities packet"
        }

        var offset = 6
        val capabilityCount = packet[offset++].toInt() and 0xFF

        val capabilities = mutableSetOf<CapabilityEntry>()

        repeat(capabilityCount) {
            if (offset >= packet.size) {
                throw IllegalArgumentException("Unexpected end of packet")
            }

            val capabilityId = packet[offset++]
            val capability = Capability.fromByte(capabilityId)
                ?: throw IllegalArgumentException(
                    "Unknown capability 0x%02X".format(capabilityId.toInt() and 0xFF)
                )

            require(capabilities.none { it.capability == capability }) { "Duplicate capability" }

            if (offset + capability.valueSize > packet.size) {
                throw IllegalArgumentException("Truncated packet")
            }

            capabilities += CapabilityEntry(
                capability,
                packet.copyOfRange(offset, offset + capability.valueSize)
            )

            offset += capability.valueSize
        }

        require(offset == packet.size) { "Trailing capabilities data" }

        if (Log.isLoggable(TAG, Log.DEBUG)) {
            for (capability in capabilities) Log.d(TAG, "Capability: ${capability.capability.name}")
        }

        return capabilities
    }

}
