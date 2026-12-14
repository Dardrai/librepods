/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.overlays

import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.types.hearingAidSettingsWritable
import me.kavishdevar.librepods.core.bluetooth.att.types.parseTransparencySettingsResponse
import me.kavishdevar.librepods.core.devices.*
import me.kavishdevar.librepods.audio.NativeHeadTrackingState
import me.kavishdevar.librepods.utils.NativeGameModeController
import me.kavishdevar.librepods.utils.NativeGameModePolicy
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.screens.apple.nativeGameModeDescription

internal enum class QuickSetting {
    CONVERSATION_AWARENESS, EAR_DETECTION, GAME_MODE, PERSONALIZED_VOLUME,
    LOUD_SOUND_REDUCTION, EN352_PROTECTION, HEARING_AID, MEDIA_ASSIST, SPATIAL_AUDIO, HEAD_TRACKING;

    val control: ControlCommandIdentifier? get() = when (this) {
        CONVERSATION_AWARENESS -> ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG
        EAR_DETECTION -> ControlCommandIdentifier.EAR_DETECTION_CONFIG
        PERSONALIZED_VOLUME -> ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG
        EN352_PROTECTION -> ControlCommandIdentifier.PPE_TOGGLE_CONFIG
        else -> null
    }
}

internal data class QuickSettingState(val setting: QuickSetting, val checked: Boolean?,
    val supported: Boolean, val enabled: Boolean, val pending: Boolean = false, val reading: Boolean = false, val requested: Boolean = false, val recoveryOff: Boolean = false, val retained: Boolean = false,
    val descriptionRes: Int? = null)

internal fun nativeQuickSettings(metadata: AppleMetadata, state: AppleState, settings: AppleSettings,
    game: NativeGameModeController.State?, loudSoundWritable: Boolean, profileAvailable: Boolean,
    pending: Set<QuickSetting> = emptySet(), connected: Boolean = true,
    canWrite: (ControlCommandIdentifier) -> Boolean = { true }, ordinaryBusy: Boolean = false,
    protectedSettingsSupported: Boolean = false, spatial: NativeHeadTrackingState? = null): List<QuickSettingState> {
    // Host/model support is stable; transport readiness only controls whether a visible tile can write.
    val idle = connected && !state.microphoneState.isActive && !state.recordingState.isRecording && state.audioSource.type != AudioSourceType.CALL
    val savedGameMode = settings.nativeGameModeEnabled && metadata.model == AirPodsModel.AIRPODS_PRO_3
    val gameSupported = game != null && (savedGameMode ||
        (NativeGameModePolicy.supportsReceiver(metadata) && (game.hostSupported || game.available)))
    val gameToggle = QuickSettingState(QuickSetting.GAME_MODE, settings.nativeGameModeEnabled.takeIf { gameSupported },
        gameSupported, gameSupported && idle && pending.isEmpty() && (savedGameMode || game.available),
        game?.restoring == true || game?.let { it.desiredOn && !it.active && it.issue in setOf(
                NativeGameModeController.Issue.WAITING_FOR_AUDIO, NativeGameModeController.Issue.WAITING_FOR_TIMING) } == true,
        descriptionRes = game?.let { nativeGameModeDescription(it, settings.nativeGameModeEnabled) }?.takeIf {
            it == R.string.native_game_mode_start_failed || it == R.string.native_game_mode_restore_failed ||
                it == R.string.native_game_mode_stopping
        })
    val knownModel = metadata.model != AirPodsModel.UNKNOWN
    val capabilities = if (knownModel) AirPodsSpecs.getSpec(metadata.model).baseCapabilities else emptySet()
    val loudSupported = BaseCapability.LOUD_SOUND_REDUCTION in capabilities &&
        (protectedSettingsSupported || state.loudSoundReductionEnabled)
    val loud = QuickSettingState(QuickSetting.LOUD_SOUND_REDUCTION,
        state.loudSoundReductionEnabled.takeIf { state.loudSoundReductionReadStatus == SettingsReadStatus.AVAILABLE },
        loudSupported, loudSupported && idle && !ordinaryBusy && loudSoundWritable && state.loudSoundReductionReadStatus == SettingsReadStatus.AVAILABLE && pending.isEmpty(), QuickSetting.LOUD_SOUND_REDUCTION in pending,
        state.loudSoundReductionReadStatus == SettingsReadStatus.READING)
    val spatialSupported = knownModel && spatial?.spatialSupported == true
    val trackingSupported = knownModel &&
        spatial?.let { it.calibrated || it.enabled == true } == true
    val audioBusy = spatial?.let { it.busy || it.spatialBusy } == true
    val spatialRecovery = spatialSupported && spatial?.spatialEnabled == null &&
        (spatial?.spatialAvailable == true || spatial?.desiredSpatialEnabled != null)
    val trackingRecovery = trackingSupported && spatial?.enabled == null && spatial?.desiredTrackingEnabled != null
    fun ordinary(setting: QuickSetting, supported: Boolean): QuickSettingState {
        val id = checkNotNull(setting.control)
        val reported = id.decodeBoolean(state.controlStates[id]?.takeIf { id in state.liveControlReports })
        val choice = if (setting == QuickSetting.EAR_DETECTION) state.effectiveEarDetection(settings).takeIf { supported }
            else id.decodeBoolean(state.effectiveControl(id, settings))
        return QuickSettingState(setting, choice, supported,
            enabled = supported && choice != null && idle && pending.isEmpty() && canWrite(id),
            requested = choice != null && reported != choice)
    }
    val canReadProfile = profileAvailable && hearingAidSettingsWritable(state.hearingAidData) &&
        parseTransparencySettingsResponse(state.transparencyData)?.enabled == false
    fun hearing(setting: QuickSetting, mode: HearingMode): QuickSettingState {
        val reported = if (mode == HearingMode.HEARING_AID) state.hearingModes.hearingAidEnabled else state.hearingModes.mediaAssistEnabled
        val supported = BaseCapability.HEARING_AID in capabilities &&
            (protectedSettingsSupported || reported == true || state.hearingModes.uncertain == mode)
        val canChange = supported && idle && !ordinaryBusy && pending.isEmpty()
        if (state.hearingModes.uncertain == mode) return QuickSettingState(setting, null, supported,
            canChange && state.hearingModeRequestAllowed(false) && state.hearingModes.canChange(mode, false),
            pending = state.hearingModes.pending == mode || setting in pending, recoveryOff = true)
        return QuickSettingState(setting, reported, supported, canChange && reported != null && state.hearingModeRequestAllowed(!reported) &&
            state.hearingModes.canChange(mode, !reported) && (reported || canReadProfile),
            state.hearingModes.pending == mode || setting in pending)
    }
    return listOf(ordinary(QuickSetting.CONVERSATION_AWARENESS, BaseCapability.CONVERSATION_AWARENESS in capabilities),
        ordinary(QuickSetting.EAR_DETECTION, knownModel), gameToggle,
        ordinary(QuickSetting.PERSONALIZED_VOLUME, BaseCapability.ADAPTIVE_VOLUME in capabilities), loud,
        ordinary(QuickSetting.EN352_PROTECTION, BaseCapability.PPE in capabilities),
        hearing(QuickSetting.HEARING_AID, HearingMode.HEARING_AID), hearing(QuickSetting.MEDIA_ASSIST, HearingMode.MEDIA_ASSIST),
        QuickSettingState(QuickSetting.SPATIAL_AUDIO, spatial?.spatialEnabled.takeIf { spatialSupported }, spatialSupported,
            spatialSupported && connected && pending.isEmpty() && !audioBusy && (spatialRecovery || spatial?.spatialEnabled != null &&
                (spatial.spatialAvailable || spatial.spatialEnabled == true)), pending = audioBusy, recoveryOff = spatialRecovery),
        QuickSettingState(QuickSetting.HEAD_TRACKING, spatial?.enabled.takeIf { trackingSupported }, trackingSupported,
            trackingSupported && connected && pending.isEmpty() && !audioBusy && (trackingRecovery || spatial?.enabled != null &&
                (spatial.enabled == true || spatial.available)), pending = audioBusy, recoveryOff = trackingRecovery))
}

/** Keep an owned clinical reconnect readable without turning remembered presentation into live proof. */
internal fun retainQuickPresentation(previous: ListeningModeSnapshot?, current: ListeningModeSnapshot,
    ownedRefresh: Boolean, reading: Boolean = true): ListeningModeSnapshot {
    if (!ownedRefresh || previous == null) return current
    return current.copy(quickSettings = current.quickSettings.map { value ->
        val known = previous.quickSettings.firstOrNull { it.setting == value.setting }
        if (!value.supported || value.recoveryOff || value.checked != null || known?.checked == null) value else value.copy(checked = known.checked,
            enabled = false, reading = reading, requested = false, retained = true)
    })
}
