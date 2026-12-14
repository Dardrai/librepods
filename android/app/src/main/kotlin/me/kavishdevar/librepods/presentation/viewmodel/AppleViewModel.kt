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

package me.kavishdevar.librepods.presentation.viewmodel

import android.widget.Toast
import android.bluetooth.BluetoothSocket
import me.kavishdevar.librepods.R

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.audio.ExperimentalAudioController
import me.kavishdevar.librepods.audio.CommunicationAudioController
import me.kavishdevar.librepods.audio.NativeHeadTrackingController
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.bluetooth.att.types.parseTransparencySettingsResponse
import me.kavishdevar.librepods.core.bluetooth.att.types.parseHearingAidSettingsResponse
import me.kavishdevar.librepods.core.bluetooth.att.types.hearingAidSettingsWritable
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.ChargeToFullOutcome
import me.kavishdevar.librepods.core.devices.supportsChargeToFull
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.data.accommodationsPairKey
import me.kavishdevar.librepods.data.LiveRecordEditor
import me.kavishdevar.librepods.data.LiveRecordSource
import me.kavishdevar.librepods.data.LiveAccommodationsEditor
import me.kavishdevar.librepods.data.LiveAccommodationsSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.data.LiveValueEditor
import me.kavishdevar.librepods.data.LiveValueSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CustomEq
import me.kavishdevar.librepods.core.devices.noiseModeCycleValue
import me.kavishdevar.librepods.core.devices.validNoiseModeCycle
import me.kavishdevar.librepods.core.devices.supportedNoiseModeCycleMask
import me.kavishdevar.librepods.core.devices.effectiveAllowOff
import me.kavishdevar.librepods.core.devices.effectiveControl
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.data.recording.Recording
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AirPodsPro3OfferPackage
import me.kavishdevar.librepods.core.devices.FirmwareAsset
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOfferResult
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.HearingMode
import me.kavishdevar.librepods.core.devices.hasSameDisplayValues
import me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider
import me.kavishdevar.librepods.utils.BluetoothIdentitySettings
import me.kavishdevar.librepods.utils.NativeGameModeController
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.database.app.AppStateEntity
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.repository.RecordingRepository
import kotlin.time.Duration
import kotlin.time.Instant

internal fun sameDisplayedAppleState(previous: AppleState, current: AppleState): Boolean =
    previous.battery.hasSameDisplayValues(current.battery) && previous.copy(battery = current.battery) == current

internal fun AppleState.hearingEditorIdle(): Boolean =
    controlSession > 0 && !hearingRestoreUnconfirmed && !microphoneState.isActive &&
        !recordingState.isRecording && audioSource.type != AudioSourceType.CALL &&
        hearingModes.pending == null && hearingModes.uncertain == null && !accommodationsRequest.pending

data class AppleUiState(
    val state: AppleState = AppleState(),
    val settings: AppleSettings = AppleSettings(),
    val metadata: AppleMetadata = AppleMetadata(),

    val appState: AppStateEntity = AppStateEntity(),
    val appSettings: AppSettingsEntity = AppSettingsEntity(),

    val vendorIdHook: Boolean = false,
    val loudSoundReductionWritable: Boolean = false,
    val recordings: List<Recording> = emptyList(),

    val heartRateSamples: List<HeartRateSample> = emptyList(),

    val heartRateRange: ClosedRange<Long>? = null,
)

internal data class FullChargeFailure(val session: Long, val outcome: ChargeToFullOutcome) {
    fun forSession(current: Long) = outcome.takeIf { current > 0 && current == session }
}

class AppleViewModel(
    private val device: AppleDevice,
    private val appDataRepository: AppDataRepository,
    private val recordingRepository: RecordingRepository,
    private val heartRateRepository: HeartRateRepository,
    private val audioControllerProvider: () -> ExperimentalAudioController? = { null },
    private val gameModeControllerProvider: () -> NativeGameModeController? = { null },
    private val communicationControllerProvider: () -> CommunicationAudioController? = { null },
    private val headTrackingControllerProvider: () -> NativeHeadTrackingController? = { null },
) : ViewModel(), DeviceViewModel {
    val accommodationsPreferenceKey: String? get() = accommodationsPairKey(device.macAddress.value)
    val transparencyTransportAvailable: Boolean get() = device.transparencyTransportAvailable
    internal val hearingBackupDevice get() = device
    internal fun hearingEditorsIdle(): Boolean = hearingModeJob?.isActive != true && !_refreshingSettings.value &&
        attEditors.values.none { it.state.value.let { edit -> edit.pending || edit.requested != null } } &&
        accommodationsEditor?.state?.value?.let { it.pending || it.requested != null } != true
    val audioController: ExperimentalAudioController? get() = audioControllerProvider()
    val gameModeController: NativeGameModeController? get() = gameModeControllerProvider()
    val communicationController: CommunicationAudioController? get() = communicationControllerProvider()
    internal val headTrackingController: NativeHeadTrackingController? get() = headTrackingControllerProvider()
    internal fun motionDelivery() = device.aacp.motionDelivery()
    init { BluetoothIdentitySettings.initialize(device.context) }

    val events = device.events
    val connectionState = device.connectionState
    // The spatial row needs session identity, not diagnostic/history/remote-preference updates.
    internal val controlSession = device.state.map { it.controlSession }.distinctUntilChanged().stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), device.state.value.controlSession,
    )
    internal val spatialAudioAddress: String get() = device.macAddress.value
    internal fun captureSpatialAudioOwner(): Any? = device.aacp.captureAudioSocket()
        ?.takeIf { device.connectionState.value == ConnectionState.CONNECTED }
    internal fun ownsSpatialAudio(owner: Any): Boolean = captureSpatialAudioOwner() === owner
    private val _refreshingSettings = MutableStateFlow(false)
    val refreshingSettings = _refreshingSettings.asStateFlow()
    private var hearingModeJob: Job? = null
    private val _writingNoiseModeCycle = MutableStateFlow(false)
    val writingNoiseModeCycle = _writingNoiseModeCycle.asStateFlow()
    private val _writingCallControls = MutableStateFlow(false)
    val writingCallControls = _writingCallControls.asStateFlow()
    private val writingLoudSoundReduction = MutableStateFlow(false)
    private val _requestingFullCharge = MutableStateFlow(false)
    val requestingFullCharge = _requestingFullCharge.asStateFlow()
    private val _fullChargeFailure = MutableStateFlow<FullChargeFailure?>(null)
    internal val fullChargeFailure = _fullChargeFailure.asStateFlow()
    val fullChargeRequest get() = device.aacp.chargeToFullRequest
    // The main settings screen coalesces equal percentages. Charge feedback also needs
    // the timestamp when the exact same level is reported after a request.
    internal val chargeObservations = device.state.map { it.battery }.distinctUntilChanged()
    private var chargingReportRefreshSession: Long? = null

    fun refreshChargingReport() {
        val state = device.state.value
        val socket = device.aacp.captureAudioSocket() ?: return
        if (state.controlSession <= 0 || state.liveFirmwareMetadata?.supportsChargeToFull != true) return
        if (ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE in state.liveControlReports ||
            chargingReportRefreshSession == state.controlSession) return
        chargingReportRefreshSession = state.controlSession
        viewModelScope.launch {
            val sent = withContext(Dispatchers.IO) {
                device.state.value.controlSession == state.controlSession && device.aacp.captureAudioSocket() === socket &&
                    device.aacp.sendNotificationRequest(socket)
            }
            if (!sent && chargingReportRefreshSession == state.controlSession) chargingReportRefreshSession = null
        }
    }

    fun requestChargeToFull() {
        if (!_requestingFullCharge.compareAndSet(false, true)) return
        val session = device.state.value.controlSession
        _fullChargeFailure.value = null
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { device.aacp.requestChargeToFull(session) }
                if (result.outcome != ChargeToFullOutcome.SENT && result.outcome != ChargeToFullOutcome.ALREADY_REQUESTED)
                    _fullChargeFailure.value = FullChargeFailure(session, result.outcome)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (expected: Exception) {
                _fullChargeFailure.value = FullChargeFailure(session, ChargeToFullOutcome.WRITE_FAILED)
            } finally {
                _requestingFullCharge.value = false
            }
        }
    }

    fun refreshDeviceSettings(refresh: suspend (AppleDevice) -> DeviceSettingsRefreshResult) {
        if (device.state.value.hearingModes.pending != null || device.state.value.accommodationsRequest.pending) return
        if (!_refreshingSettings.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { refresh(device) }
                val message = when (result) {
                    DeviceSettingsRefreshResult.RECONNECTED -> R.string.refresh_device_settings_requested
                    DeviceSettingsRefreshResult.ALREADY_RUNNING -> R.string.refresh_device_settings_running
                    DeviceSettingsRefreshResult.NOT_CONNECTED -> R.string.refresh_device_settings_disconnected
                    DeviceSettingsRefreshResult.AUDIO_BUSY -> R.string.refresh_device_settings_audio_busy
                    DeviceSettingsRefreshResult.CALL_ACTIVE -> R.string.refresh_device_settings_call_active
                    DeviceSettingsRefreshResult.UNAVAILABLE -> R.string.refresh_device_settings_unavailable
                    DeviceSettingsRefreshResult.FAILED -> R.string.refresh_device_settings_failed
                }
                Toast.makeText(device.context, message, Toast.LENGTH_LONG).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(device.context, R.string.refresh_device_settings_failed, Toast.LENGTH_LONG).show()
            } finally {
                _refreshingSettings.value = false
            }
        }
    }

    private var attObserveJob: Job? = null
    private data class ATTEditorOwner(val socket: BluetoothSocket, val session: Long)
    private val attEditors = mutableMapOf<ATTHandle, LiveRecordEditor>()
    private var accommodationsEditor: LiveAccommodationsEditor? = null

    internal fun liveAccommodationsEditor(): LiveAccommodationsEditor = accommodationsEditor ?: run {
        fun source(): LiveAccommodationsSource {
            val state = device.state.value
            val report = state.hearingModes.accommodationsReport(state.controlSession)
            val ready = device.connectionState.value == ConnectionState.CONNECTED && device.transparencyTransportAvailable &&
                !state.hearingRestoreUnconfirmed &&
                !state.microphoneState.isActive && !device.aacp.isMicrophoneRequested() && !state.recordingState.isRecording &&
                state.audioSource.type != AudioSourceType.CALL && state.accommodationsRequest.copy(pending = false).editable(report)
            val owner = device.aacp.captureAudioSocket()?.takeIf { ready && state.controlSession > 0 }
                ?.let { ATTEditorOwner(it, state.controlSession) }
            return LiveAccommodationsSource(owner, report,
                state.hearingModes.receivedAccommodations(state.controlSession, state.accommodationsAudiogramSource),
                state.accommodationsRequest, ready, state.accommodationsAudiogramSource)
        }
        LiveAccommodationsEditor(viewModelScope, ::source) { captured, report, version, choice, curves ->
            val owner = captured as? ATTEditorOwner
            withContext(Dispatchers.IO) {
                if (owner == null) me.kavishdevar.librepods.core.devices.AccommodationsResult.NOT_SENT
                else device.setAccommodations(report, choice.phone, choice.media, choice.preset.takeIf { curves }, version,
                    curves && choice.audiogram, owner.socket, owner.session)
            }
        }.also { editor ->
            accommodationsEditor = editor
            viewModelScope.launch {
                combine(device.state, device.connectionState) { _, _ -> Unit }.collect { editor.observe() }
            }
        }
    }

    internal fun liveATTEditor(handle: ATTHandle): LiveRecordEditor = attEditors.getOrPut(handle) {
        fun source(): LiveRecordSource {
            val state = device.state.value
            val socket = device.aacp.captureAudioSocket()
            // Losing ownership clears both queued edits and the optimistic full-record preview.
            val owner = socket?.takeIf { device.connectionState.value == ConnectionState.CONNECTED &&
                state.hearingEditorIdle() && !device.aacp.isMicrophoneRequested() }
                ?.let { ATTEditorOwner(it, state.controlSession) }
            val data = if (handle == ATTHandle.HEARING_AID) state.hearingAidData else state.transparencyData
            val ready = owner != null && device.metadata.value.model != AirPodsModel.UNKNOWN &&
                (handle != ATTHandle.HEARING_AID || state.hearingModes.enrolled == true && state.hearingModes.clinicalReportsKnown)
            return LiveRecordSource(owner, data, ready)
        }
        fun valid(data: ByteArray): Boolean = if (handle == ATTHandle.HEARING_AID) hearingAidSettingsWritable(data)
            else data.size == 104 && parseTransparencySettingsResponse(data) != null
        fun matches(actual: ByteArray, target: ByteArray): Boolean = actual.contentEquals(target) ||
            handle == ATTHandle.HEARING_AID && valid(actual) && valid(target) &&
                actual.copyOfRange(0, 2).contentEquals(target.copyOfRange(0, 2)) &&
                actual.copyOfRange(4, 104).contentEquals(target.copyOfRange(4, 104))
        LiveRecordEditor(viewModelScope, ::source, ::valid, ::matches, write = { captured, expected, requested ->
            val owner = captured as? ATTEditorOwner
            val confirmed = withContext(Dispatchers.IO) {
                owner != null && device.writeATTCharacteristic(handle, requested, expected, owner.socket, owner.session)
            }
            if (!confirmed) Toast.makeText(device.context, R.string.att_setting_not_confirmed, Toast.LENGTH_LONG).show()
            confirmed
        }).also { editor ->
            viewModelScope.launch {
                combine(device.state, device.connectionState, device.metadata) { _, _, _ -> Unit }.collect { editor.observe() }
            }
        }
    }

    private val _heartRateRange = MutableStateFlow<ClosedRange<Long>?>(null)

    private val heartRateSamples: Flow<List<HeartRateSample>> = _heartRateRange
        .transformLatest { range ->
            if (range == null) {
                emit(emptyList())
            } else {
                val startInstant = Instant.fromEpochMilliseconds(range.start)
                val endInstant = Instant.fromEpochMilliseconds(range.endInclusive)
                val samples = heartRateRepository.get(startInstant, endInstant)
                emit(samples)
            }
        }

    private val deviceDetails = combine(
        device.state.distinctUntilChanged(::sameDisplayedAppleState),
        device.settings,
        device.metadata,
        writingLoudSoundReduction
    ) { state, settings, metadata, _ ->
        Triple(state, settings, metadata)
    }

    private val appData = combine(
        appDataRepository.state,
        appDataRepository.settings
    ) { appState, appSettings ->
        Pair(appState, appSettings)
    }

    /** Main settings only: diagnostic/history emissions and remote-preference reads stay off this list. */
    val settingsUiState = combine(
        device.state,
        device.settings,
        device.metadata,
        device.connectionState,
        writingLoudSoundReduction,
    ) { state, settings, metadata, _, writing ->
        AppleUiState(
            state = state.copy(controlStates = state.controlStates +
                (state.requestedControls - ControlCommandIdentifier.EAR_DETECTION_CONFIG)),
            settings = settings,
            metadata = metadata,
            loudSoundReductionWritable = !writing && device.loudSoundReductionWritable,
        )
    }.distinctUntilChanged(::sameAppleSettingsDisplay).stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppleUiState(
            state = device.state.value,
            settings = device.settings.value,
            metadata = device.metadata.value,
            loudSoundReductionWritable = device.loudSoundReductionWritable,
        ),
    )

    val uiState = combine(
        deviceDetails,
        appData,
        _heartRateRange,
        heartRateSamples,
        BluetoothIdentitySettings.state
    ) { (state, settings, metadata), (appState, appSettings), heartRateRange, heartRateSamples, _ ->
        AppleUiState(
            // Ear detection validates pending choices separately from the reported fallback.
            state = state.copy(controlStates = state.controlStates +
                (state.requestedControls - ControlCommandIdentifier.EAR_DETECTION_CONFIG),
                customEq = state.requestedCustomEq ?: state.customEq),
            settings = settings,
            metadata = metadata,
            loudSoundReductionWritable = !writingLoudSoundReduction.value && device.loudSoundReductionWritable,
            vendorIdHook = if (BluetoothIdentitySettings.usesNativeProperties) device.transparencyTransportAvailable
            else XposedRemotePrefProvider.create().getBoolean(
                "vendor_id_hook",
                false
            ),
            heartRateRange = heartRateRange,
            heartRateSamples = heartRateSamples,
            appState = appState,
            appSettings = appSettings
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppleUiState(
            state = device.state.value,
            settings = device.settings.value,
            metadata = device.metadata.value,
            loudSoundReductionWritable = device.loudSoundReductionWritable,
            vendorIdHook = if (BluetoothIdentitySettings.usesNativeProperties) device.transparencyTransportAvailable
                else XposedRemotePrefProvider.create().getBoolean("vendor_id_hook", false)
        )
    )

    fun disconnect() = device.disconnect()
    fun recordings(): List<Recording> = recordingRepository.recordings()

    fun setHearingMode(mode: HearingMode, enabled: Boolean) {
        val transport = device.aacp.captureAudioSocket()
        val session = device.state.value.controlSession
        hearingModeJob?.cancel()
        hearingModeJob = viewModelScope.launch {
            val confirmed = try {
                withContext(Dispatchers.IO) {
                    transport != null && device.aacp.captureAudioSocket() === transport && device.state.value.controlSession == session &&
                        when (mode) {
                            HearingMode.HEARING_AID -> device.setHearingAidEnabled(enabled, transport, session)
                            HearingMode.MEDIA_ASSIST -> device.setMediaAssistEnabled(enabled, transport, session)
                        }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) { false }
            if (!confirmed) Toast.makeText(device.context, R.string.hearing_mode_unconfirmed, Toast.LENGTH_LONG).show()
        }
    }

    fun setAccommodations(expected: me.kavishdevar.librepods.core.devices.AccommodationsReport,
        phone: Boolean?, media: Boolean?, preset: me.kavishdevar.librepods.core.devices.AccommodationsPreset?, editRevision: Long = 0,
        audiogram: Boolean = false) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { device.setAccommodations(expected, phone, media, preset, editRevision, audiogram) }
            if (result == me.kavishdevar.librepods.core.devices.AccommodationsResult.NOT_SENT)
                Toast.makeText(device.context, R.string.accommodations_not_sent, Toast.LENGTH_LONG).show()
        }
    }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: ByteArray): Boolean =
        device.aacp.queueUiControl(identifier, value)

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Byte): Boolean =
        setControlCommand(identifier, byteArrayOf(value))

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Int): Boolean =
        value in 0..255 && setControlCommand(identifier, value.toByte())

    fun setListeningModeFromUi(mode: Int): Boolean = setControlCommand(ControlCommandIdentifier.LISTENING_MODE, mode)

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Boolean): Boolean =
        setControlCommand(identifier, identifier.encodeBoolean(value))

    fun writeATTCharacteristic(handle: ATTHandle, value: ByteArray): Job = writeATTCharacteristic(handle, value, null)

    fun writeATTCharacteristic(handle: ATTHandle, value: ByteArray, expected: ByteArray?): Job {
        val request = value.copyOf()
        val baseline = expected?.copyOf()
        val transport = device.aacp.captureAudioSocket()
        val connection = device.connectionNumber.value
        return viewModelScope.launch {
            val loudSound = handle == ATTHandle.LOUD_SOUND_REDUCTION
            if (loudSound && !writingLoudSoundReduction.compareAndSet(false, true)) return@launch
            try {
                val confirmed = withContext(Dispatchers.IO) {
                    transport != null && device.aacp.captureAudioSocket() === transport &&
                        device.connectionNumber.value == connection && device.writeATTCharacteristic(handle, request, baseline)
                }
                if (!confirmed) {
                    Toast.makeText(device.context, R.string.att_setting_not_confirmed, Toast.LENGTH_LONG).show()
                }
            } finally {
                if (loudSound) writingLoudSoundReduction.value = false
            }
        }
    }

    fun observeATTCharacteristic(handle: ATTHandle) {
            attObserveJob = device.observeATTCharacteristic(handle)
    }
    fun stopObservingATTCharacteristic() {
        attObserveJob?.cancel()
        attObserveJob = null
    }

    fun startRecording() = device.startRecording(recordingRepository.createRecording())
    fun stopRecording() = device.stopRecording()

    private data class NativeValueOwner(val socket: BluetoothSocket, val session: Long, val metadata: AppleMetadata)
    private fun nativeValueOwner(): NativeValueOwner? = device.aacp.captureAudioSocket()?.takeIf {
        device.connectionState.value == ConnectionState.CONNECTED && device.state.value.controlSession > 0
    }?.let { NativeValueOwner(it, device.state.value.controlSession, device.metadata.value) }
    private fun ownsNativeValue(owner: NativeValueOwner) = device.aacp.captureAudioSocket() === owner.socket &&
        device.state.value.controlSession == owner.session && device.metadata.value === owner.metadata &&
        device.connectionState.value == ConnectionState.CONNECTED
    private fun <T : Any> observeNativeEditor(editor: LiveValueEditor<T>): LiveValueEditor<T> = editor.also {
        viewModelScope.launch { device.state.collect { editor.observe() } }
        viewModelScope.launch { device.connectionState.collect { editor.observe() } }
        viewModelScope.launch { device.metadata.collect { editor.observe() } }
    }
    private val noiseCycleEditor by lazy {
        fun source(): LiveValueSource<Int> {
            val owner = nativeValueOwner()
            val state = device.state.value
            return LiveValueSource(owner, noiseModeCycleValue(state.effectiveControl(
                ControlCommandIdentifier.LISTENING_MODE_CONFIGS, device.settings.value)), owner != null)
        }
        observeNativeEditor(LiveValueEditor(viewModelScope, ::source, { mask ->
            validNoiseModeCycle(mask, device.metadata.value.supportedNoiseModeCycleMask(
                device.state.value.effectiveAllowOff(device.settings.value, device.metadata.value.modelNumber)))
        }, write = { captured, mask ->
            val owner = captured as? NativeValueOwner
            _writingNoiseModeCycle.value = true
            try {
                val sent = withContext(Dispatchers.IO) { owner != null && ownsNativeValue(owner) &&
                    device.setListeningModeCycle(mask, owner.metadata, owner.socket) }
                if (!sent) Toast.makeText(device.context, R.string.noise_cycle_update_failed, Toast.LENGTH_LONG).show()
                sent
            } finally { _writingNoiseModeCycle.value = false }
        }))
    }
    internal fun liveNoiseCycleEditor(): LiveValueEditor<Int> = noiseCycleEditor
    fun setListeningModeCycle(mask: Int, metadata: AppleMetadata, expectedRevision: Long? = null) {
        if (device.metadata.value !== metadata) return
        noiseCycleEditor.edit(expectedRevision ?: noiseCycleEditor.state.value.revision, mask)
    }
    fun cancelListeningModeCycle(expectedRevision: Long? = null) {
        noiseCycleEditor.edit(expectedRevision ?: noiseCycleEditor.state.value.revision, null)
    }

    fun setCallControls(singlePress: Boolean, metadata: AppleMetadata) {
        if (!_writingCallControls.compareAndSet(false, true)) return
        val socket = device.aacp.captureAudioSocket()
        viewModelScope.launch {
            try {
                val sent = withContext(Dispatchers.IO) { device.setCallControls(singlePress, metadata, socket) }
                if (!sent) Toast.makeText(device.context, R.string.call_control_update_failed, Toast.LENGTH_LONG).show()
            } finally { _writingCallControls.value = false }
        }
    }

    private val holdActionMutex = Mutex()
    fun setLongPressAction(side: String, action: StemAction): Job {
        val owner = nativeValueOwner()
        return viewModelScope.launch {
            val sent = holdActionMutex.withLock {
                withContext(Dispatchers.IO) { owner != null && ownsNativeValue(owner) &&
                    device.setLongPressAction(side, action, owner.socket, owner.session) }
            }
            if (!sent) Toast.makeText(device.context, R.string.press_and_hold_update_failed, Toast.LENGTH_LONG).show()
        }
    }

    suspend fun renameDevice(newName: String,
        refresh: suspend (AppleDevice) -> DeviceSettingsRefreshResult): Boolean {
        val owner = nativeValueOwner() ?: return false
        val sent = withContext(Dispatchers.IO) {
            ownsNativeValue(owner) && device.renameDevice(newName, owner.socket)
        }
        if (!sent) return false
        fun current(socket: BluetoothSocket, session: Long) = device.aacp.captureAudioSocket() === socket &&
            device.state.value.controlSession == session && device.connectionState.value == ConnectionState.CONNECTED
        suspend fun reported(socket: BluetoothSocket, session: Long, timeout: Long): Boolean {
            withTimeoutOrNull(timeout) {
                device.metadata.first { it !== owner.metadata && it.name == newName || !current(socket, session) }
            }
            return current(socket, session) && device.metadata.value.let { it !== owner.metadata && it.name == newName }
        }
        // Allow the queued name SDU and a possible information report before retiring its control socket.
        if (reported(owner.socket, owner.session, 300)) return true
        if (!ownsNativeValue(owner)) return false
        val result = try { refresh(device) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return false }
        if (result != DeviceSettingsRefreshResult.RECONNECTED) return false
        val replacement = device.aacp.captureAudioSocket() ?: return false
        val session = device.state.value.controlSession
        if (replacement === owner.socket || session <= owner.session) return false
        return reported(replacement, session, 2_500)
    }


    fun startHeadTracking() = device.startHeadTracking()
    fun stopHeadTracking() = device.stopHeadTracking()
    fun startHeadTracking(owner: Any) = device.startHeadTracking(owner)
    fun stopHeadTracking(owner: Any) = device.stopHeadTracking(owner)

    fun setHeadGesturesEnabled(enabled: Boolean) = device.setHeadGesturesEnabled(enabled)

    private val customEqEditor by lazy {
        fun source(): LiveValueSource<CustomEq> {
            val owner = nativeValueOwner()
            val state = device.state.value
            return LiveValueSource(owner, state.requestedCustomEq ?: state.customEq, owner != null)
        }
        observeNativeEditor(LiveValueEditor(viewModelScope, ::source, { _: CustomEq -> true }, write = { captured, value ->
            val owner = captured as? NativeValueOwner
            withContext(Dispatchers.IO) { owner != null && ownsNativeValue(owner) &&
                device.aacp.setCustomEq(value, owner.socket) { ownsNativeValue(owner) } }
        }))
    }
    internal fun liveCustomEqEditor(): LiveValueEditor<CustomEq> = customEqEditor
    fun setCustomEqEnabled(enabled: Boolean, expectedRevision: Long? = null) {
        val editor = customEqEditor
        val value = editor.state.value.displayed ?: return
        editor.edit(expectedRevision ?: editor.state.value.revision, value.copy(state = if (enabled) 2 else 1))
    }
    fun setCustomEq(low: Int, mid: Int, high: Int, expectedRevision: Long? = null) {
        if (listOf(low, mid, high).any { it !in 0..100 }) return
        val editor = customEqEditor
        val value = editor.state.value.displayed ?: return
        editor.edit(expectedRevision ?: editor.state.value.revision, value.copy(low = low, mid = mid, high = high))
    }

    fun detectHeadGestures(callback: (Boolean) -> Unit) = device.detectHeadGestures(callback)
    fun detectHeadGestures(owner: Any, callback: (Boolean) -> Unit) = device.detectHeadGestures(owner, callback)

    fun setHeadGesturesVerticalOffset(offset: Int) = device.setHeadGesturesVerticalOffset(offset)
    fun setHeadGesturesHorizontalOffset(offset: Int) = device.setHeadGesturesHorizontalOffset(offset)
    fun setHeadTrackingInterval(interval: Duration) = device.setHeadTrackingInterval(interval)

    fun startHr() = device.startHr()
    fun stopHr() = device.stopHr()
    fun setHrRange(range: ClosedRange<Long>) {
        _heartRateRange.value = range
    }

    fun updateSettings( transform : (AppleSettings) -> AppleSettings) {
        device.updateSettings(transform)
    }

    fun sendRawPacket(data: ByteArray): Boolean = device.sendRawPacket(data)

    val firmwareEndpoints get() = device.aacp.firmwareHistory.endpoints
    val firmwareOperation get() = device.aacp.firmwareOperation
    val firmwareProgress get() = device.aacp.firmwareProgress
    fun startFirmwareUpdate(asset: FirmwareAsset, caseOnly: Boolean, explicitCaseRetry: Boolean = false) =
        device.aacp.beginFirmwareSession(asset, caseOnly = caseOnly, explicitCaseRetry = explicitCaseRetry)
    fun readFirmwareVersions() = device.aacp.readFirmwareVersions()

    internal suspend fun testFirmwareOffer(asset: FirmwareAsset): FirmwareOfferResult? {
        val socket = device.aacp.captureAudioSocket() ?: return null
        if (device.metadata.value.model != AirPodsModel.AIRPODS_PRO_3) return null
        val offer = AirPodsPro3OfferPackage.download(asset)?.offer ?: return null
        return device.aacp.probeFirmwareOffer(offer, socket)
    }
}
