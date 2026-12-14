package me.kavishdevar.librepods.services

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.audio.ExperimentalAudioController
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.StemDiscoveryMode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.devices.AppleDevice
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "LibrePodsService"

/**
 * Reserves one control-session refresh per pair and closes it through a watchdog when the
 * pair, call or audio state stops allowing it. Other service work reads [anyActive] to stay out of its way.
 */
internal class SettingsRefresher(
    private val scope: CoroutineScope,
    private val destroying: () -> Boolean,
    private val audioController: (MacAddress) -> ExperimentalAudioController?,
    private val deviceIsCurrent: (AppleDevice) -> Boolean,
    private val callActive: () -> Boolean,
    /** Microphone ownership or a blocked BLE capture. */
    private val captureBusy: () -> Boolean,
    private val stemDiscoveryBusy: (AppleDevice, Boolean) -> Boolean,
) {
    private class StemRequest(val session: Long, val mode: StemDiscoveryMode, val media: AudioSource?)
    private class SettingsRefresh(val device: AppleDevice, val stem: StemRequest?, val caller: Job?) {
        var controller: ExperimentalAudioController? = null
        var deadline = if (stem != null) SystemClock.elapsedRealtime() + 25_000 else Long.MAX_VALUE
        val failure = AtomicReference<DeviceSettingsRefreshResult?>()
        val request = AtomicReference<AACPManager.ControlSessionRefresh?>()

        fun cancelRequest() {
            request.getAndSet(null)?.let { device.aacp.cancelControlSessionRefresh(it) }
        }
    }

    private val settingsRefreshes = ConcurrentHashMap<MacAddress, SettingsRefresh>()

    fun anyActive(): Boolean = settingsRefreshes.isNotEmpty()

    fun isRefreshing(address: MacAddress): Boolean = settingsRefreshes.containsKey(address)

    /** Null means that this exact device can currently refresh its control session. */
    fun readiness(device: AppleDevice): DeviceSettingsRefreshResult? {
        if (destroying() || !scope.isActive) return DeviceSettingsRefreshResult.UNAVAILABLE
        if (settingsRefreshes.containsKey(device.macAddress)) return DeviceSettingsRefreshResult.ALREADY_RUNNING
        if (!deviceIsCurrent(device) || device.aacp.captureAudioSocket() == null)
            return DeviceSettingsRefreshResult.NOT_CONNECTED
        if (callActive()) return DeviceSettingsRefreshResult.CALL_ACTIVE
        val controller = audioController(device.macAddress) ?: return DeviceSettingsRefreshResult.UNAVAILABLE
        if (captureBusy() || device.state.value.recordingState.isRecording ||
            device.state.value.microphoneState.isActive || !controller.canRefreshSettings())
            return DeviceSettingsRefreshResult.AUDIO_BUSY
        return null
    }

    private fun stemFailure(device: AppleDevice, stem: StemRequest): DeviceSettingsRefreshResult? {
        val state = device.state.value
        if (state.audioSource.type == AudioSourceType.CALL) return DeviceSettingsRefreshResult.CALL_ACTIVE
        // The source is intentionally empty between sockets. A fresh report must match.
        if (state.audioSource.type != AudioSourceType.NONE && state.audioSource != stem.media)
            return DeviceSettingsRefreshResult.AUDIO_BUSY
        if (!state.localControlPermitted || state.headTrackingState != BuddyState.INACTIVE ||
            state.hrmState != BuddyState.INACTIVE) return DeviceSettingsRefreshResult.AUDIO_BUSY
        return null
    }

    private fun refreshFailure(operation: SettingsRefresh): DeviceSettingsRefreshResult? {
        if (destroying() || !scope.isActive) return DeviceSettingsRefreshResult.UNAVAILABLE
        val device = operation.device
        if (settingsRefreshes[device.macAddress] !== operation || !deviceIsCurrent(device) ||
            audioController(device.macAddress) !== operation.controller) return DeviceSettingsRefreshResult.NOT_CONNECTED
        if (callActive()) return DeviceSettingsRefreshResult.CALL_ACTIVE
        if (captureBusy() || device.state.value.recordingState.isRecording ||
            device.state.value.microphoneState.isActive) return DeviceSettingsRefreshResult.AUDIO_BUSY
        return operation.stem?.let { stemFailure(device, it) }
    }

    suspend fun refresh(device: AppleDevice): DeviceSettingsRefreshResult = refresh(device, null)

    suspend fun refreshStemDiscovery(device: AppleDevice, session: Long, mode: StemDiscoveryMode): DeviceSettingsRefreshResult =
        refresh(device, StemRequest(session, mode, device.state.value.audioSource.takeIf {
            mode != StemDiscoveryMode.REOPEN && it.type == AudioSourceType.MEDIA
        }))

    private fun reserve(operation: SettingsRefresh): DeviceSettingsRefreshResult? {
        val device = operation.device
        readiness(device)?.let {
            if (operation.stem != null) Log.i(TAG, "Stem discovery unavailable: $it")
            return it
        }
        val stem = operation.stem
        if (stem != null && (stem.session <= 0 || device.state.value.controlSession != stem.session))
            return DeviceSettingsRefreshResult.NOT_CONNECTED
        val controller = audioController(device.macAddress) ?: return DeviceSettingsRefreshResult.UNAVAILABLE
        if (!controller.tryBeginSettingsRefresh()) return DeviceSettingsRefreshResult.AUDIO_BUSY
        operation.controller = controller
        if (settingsRefreshes.putIfAbsent(device.macAddress, operation) != null) {
            controller.endSettingsRefresh()
            return DeviceSettingsRefreshResult.ALREADY_RUNNING
        }
        return null
    }

    private fun current(operation: SettingsRefresh, pollAudio: Boolean = true): Boolean {
        if (operation.failure.get() != null) return false
        val reason = when {
            operation.caller?.isActive == false || SystemClock.elapsedRealtime() >= operation.deadline ->
                DeviceSettingsRefreshResult.FAILED
            else -> refreshFailure(operation) ?: if (pollAudio && operation.stem != null &&
                stemDiscoveryBusy(operation.device, operation.stem.media != null))
                DeviceSettingsRefreshResult.AUDIO_BUSY else null
        }
        if (reason != null && operation.failure.compareAndSet(null, reason) && operation.stem != null)
            Log.i(TAG, "Stem discovery blocked: $reason, source=${operation.device.state.value.audioSource.type}")
        return operation.failure.get() == null
    }

    private suspend fun reopen(operation: SettingsRefresh): DeviceSettingsRefreshResult {
        if (!current(operation)) return checkNotNull(operation.failure.get())
        val aacp = operation.device.aacp
        val stem = operation.stem
        // A declined trial must never fall back to an ordinary refresh.
        val refresh = (if (stem == null) aacp.prepareControlSessionRefresh()
            else aacp.prepareStemDiscoveryRefresh(stem.session, stem.mode))
            ?: return DeviceSettingsRefreshResult.NOT_CONNECTED
        operation.request.set(refresh)
        if (stem == null) operation.deadline = SystemClock.elapsedRealtime() + 10_000
        // The watchdog must outlive a cancelled caller or service to close a blocked socket.connect().
        return withContext(NonCancellable) {
            val watchdog = launch(Dispatchers.IO) {
                while (isActive) {
                    if (!current(operation)) {
                        operation.cancelRequest()
                        break
                    }
                    delay(100)
                }
            }
            val reopened = try {
                // AACPManager may hold its lock here. Only the surrounding IO checks and watchdog
                // query playback and recording. They latch refusal in failure.
                current(operation) && aacp.refreshControlSession(refresh) { current(operation, pollAudio = false) }
            } finally {
                watchdog.cancelAndJoin()
            }
            if (!current(operation)) {
                operation.cancelRequest()
                checkNotNull(operation.failure.get())
            } else if (reopened) DeviceSettingsRefreshResult.RECONNECTED else DeviceSettingsRefreshResult.FAILED
        }
    }

    private suspend fun refresh(device: AppleDevice, stem: StemRequest?): DeviceSettingsRefreshResult {
        val operation = SettingsRefresh(device, stem, currentCoroutineContext()[Job])
        try {
            val unavailable = withContext(Dispatchers.Main.immediate) { reserve(operation) }
            unavailable?.let { return it }
            val result = withContext(Dispatchers.IO) { reopen(operation) }
            operation.request.set(null)
            return result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Settings refresh failed: ${error.javaClass.simpleName}")
            return operation.failure.get() ?: DeviceSettingsRefreshResult.FAILED
        } finally {
            try {
                if (operation.request.get() != null) {
                    withContext(NonCancellable + Dispatchers.IO) { operation.cancelRequest() }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (settingsRefreshes.remove(device.macAddress, operation)) operation.controller?.endSettingsRefresh()
                }
            }
        }
    }
}
