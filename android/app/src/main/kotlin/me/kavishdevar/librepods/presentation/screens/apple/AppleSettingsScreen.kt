/*
    LibrePods - AirPods liberated from Appleâ€™s ecosystem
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

package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.runtime.getValue
import android.annotation.SuppressLint
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.bluetooth.DeviceSettingsRefreshResult
import me.kavishdevar.librepods.audio.ExperimentalAudioController
import me.kavishdevar.librepods.audio.NativeHeadTrackingState
import me.kavishdevar.librepods.audio.nativeSpatialVersion
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.PacketDestination
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.effectiveControl
import me.kavishdevar.librepods.core.devices.legacyEndCallSinglePress
import me.kavishdevar.librepods.core.devices.supportsCallControls
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.CustomEqPacket
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.effectiveAllowOff
import me.kavishdevar.librepods.core.devices.offListeningModeAvailable
import me.kavishdevar.librepods.core.devices.effectiveEarDetection
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.presentation.components.apple.AboutCard
import me.kavishdevar.librepods.presentation.components.apple.AdaptiveAudioStrengthSlider
import me.kavishdevar.librepods.presentation.components.apple.AudioSettings
import me.kavishdevar.librepods.presentation.components.apple.BatteryView
import me.kavishdevar.librepods.presentation.components.apple.CallControlSettings
import me.kavishdevar.librepods.presentation.components.apple.ConnectionSettings
import me.kavishdevar.librepods.presentation.components.apple.HearingHealthSettings
import me.kavishdevar.librepods.presentation.components.apple.NoiseControlSettings
import me.kavishdevar.librepods.presentation.components.apple.PressAndHoldSettings
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledListScope
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.design.LocalDesignSystem
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.utils.NativeGameModeController
import me.kavishdevar.librepods.utils.NativeGameModePolicy
import kotlinx.coroutines.flow.MutableStateFlow

@Composable
fun AppleSettingsRoute(
    viewModel: AppleViewModel,
    refreshDeviceSettings: suspend (AppleDevice) -> DeviceSettingsRefreshResult,
    navigateBack: (() -> Unit)?,
    navigateToRename: () -> Unit,
    navigateToHearingProtection: () -> Unit,
    navigateToHearingAid: () -> Unit,
    navigateToLeftLongPress: () -> Unit,
    navigateToRightLongPress: () -> Unit,
    navigateToEqualizer: () -> Unit,
    navigateToHeadTracking: () -> Unit,
    navigateToAccessibility: () -> Unit,
    navigateToVersion: () -> Unit,
    navigateToBatteryHealth: () -> Unit,
    navigateToCallControlScreen: (action: String) -> Unit,
    navigateToMicrophoneSettings: () -> Unit,
    navigateToRecordingScreen: () -> Unit,
    navigateToDebugScreen: () -> Unit,
    navigateToHeartRateScreen: () -> Unit,
    navigateToSpatialCalibration: () -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsState()
    val gameMode by (viewModel.gameModeController?.state ?:
        remember { MutableStateFlow(NativeGameModeController.State()) }).collectAsState()
    val spatialSupported = supportsNativeSpatialAudio()
    val calibrationSupported = nativeSpatialVersion && uiState.metadata.model == AirPodsModel.AIRPODS_PRO_3
    val headTrackingController = viewModel.headTrackingController
    val headTracking by (headTrackingController?.state ?:
        remember { MutableStateFlow(NativeHeadTrackingState()) }).collectAsState()
    val connection by viewModel.connectionState.collectAsState()

    AppleSettingsScreen(
        uiState = uiState,
        setControlCommandInt = { id, value ->
            if (id == ControlCommandIdentifier.LISTENING_MODE) viewModel.setListeningModeFromUi(value)
            else viewModel.setControlCommand(id, value)
        },
        setControlCommandBoolean = { id, value -> viewModel.setControlCommand(id, value) },
//            setControlCommandByte = { id, value -> viewModel.setControlCommand(id, value) },
//            setControlCommandValue = { id, value -> viewModel.setControlCommand(id, value) },

        writeATTCharacteristic = viewModel::writeATTCharacteristic,

        updateSettings = viewModel::updateSettings,

//            onAutomaticConnectionChanged = viewModel::setAutomaticConnectionEnabled,
        disconnect = viewModel::disconnect,

        navigateBack = navigateBack,
        navigateToRename = navigateToRename,
        navigateToHearingProtection = navigateToHearingProtection,
        navigateToHearingAid = navigateToHearingAid,
        navigateToLeftLongPress = navigateToLeftLongPress,
        navigateToRightLongPress = navigateToRightLongPress,
        navigateToEqualizer = navigateToEqualizer,
        navigateToHeadTracking = navigateToHeadTracking,
        navigateToAccessibility = navigateToAccessibility,
        navigateToVersion = navigateToVersion,
        navigateToBatteryHealth = navigateToBatteryHealth,
        navigateToCallControlScreen = navigateToCallControlScreen,
        navigateToMicrophoneSettings = navigateToMicrophoneSettings,
        navigateToRecordingScreen = navigateToRecordingScreen,
        navigateToHeartRateScreen = navigateToHeartRateScreen,
        navigateToDebugScreen = navigateToDebugScreen,
        gameMode = gameMode,
        spatialAudioContent = if (spatialSupported) ({
            NativeSpatialAudioSetting(viewModel)
            if (calibrationSupported) {
                NativeHeadTrackingSetting(headTracking,
                    connected = connection == ConnectionState.CONNECTED,
                    change = { headTrackingController?.setEnabled(it) }, setup = navigateToSpatialCalibration)
                if (headTracking.calibrated || headTracking.enabled == true) {
                    styledListItem(contentText = stringResource(if (headTracking.calibrated)
                        R.string.spatial_head_tracking_recalibrate else R.string.spatial_calibration_entry_description),
                        onClick = navigateToSpatialCalibration,
                        enabled = connection == ConnectionState.CONNECTED && !headTracking.busy)
                }
            }
        }) else null,
    )
}

@SuppressLint("MissingPermission", "UnspecifiedRegisterReceiverFlag")
@Composable
fun AppleSettingsScreen(
    uiState: AppleUiState,

    setControlCommandInt: (ControlCommandIdentifier, Int) -> Unit,
    setControlCommandBoolean: (ControlCommandIdentifier, Boolean) -> Unit,
//        setControlCommandByte: (ControlCommandIdentifier, Byte) -> Unit,
//        setControlCommandValue: (ControlCommandIdentifier, ByteArray) -> Unit,

    writeATTCharacteristic: (ATTHandle, ByteArray) -> Unit,

    updateSettings: (transform: (AppleSettings) -> AppleSettings) -> Unit,

//    onAutomaticEarDetectionChanged: (Boolean) -> Unit,
//    onAutomaticConnectionChanged: (Boolean) -> Unit,

    disconnect: () -> Unit,

    navigateBack: (() -> Unit)?,
    navigateToRename: () -> Unit,
    navigateToHearingProtection: () -> Unit,
    navigateToHearingAid: () -> Unit,
    navigateToLeftLongPress: () -> Unit,
    navigateToRightLongPress: () -> Unit,
    navigateToEqualizer: () -> Unit,
    navigateToHeadTracking: () -> Unit,
    navigateToAccessibility: () -> Unit,
    navigateToVersion: () -> Unit,
    navigateToCallControlScreen: (action: String) -> Unit,
    navigateToMicrophoneSettings: () -> Unit,
    navigateToRecordingScreen: () -> Unit,
    navigateToHeartRateScreen: () -> Unit,
    navigateToDebugScreen: () -> Unit,
    gameMode: NativeGameModeController.State = NativeGameModeController.State(),
    dongle: Boolean = false,
    canWriteControl: (ControlCommandIdentifier) -> Boolean = { true },
    navigateToDongleSettings: (() -> Unit)? = null,
    spatialAudioContent: (@Composable StyledListScope.() -> Unit)? = null,
    navigateToBatteryHealth: (() -> Unit)? = null,
) {
    val state = uiState.state
    val settings = uiState.settings
    val metadata = uiState.metadata

    val spec = AirPodsSpecs.getSpec(metadata.model)

    val baseCapabilities = spec.baseCapabilities

    val debugMode = LocalDebugMode.current

    StyledScaffold(
        title = uiState.metadata.name,
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        LazyColumn(
            modifier = Modifier.padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item(key = "top_padding") { Spacer(modifier = Modifier.height(topPadding)) }

            item(key = "spacer_battery") { Spacer(modifier = Modifier.height(16.dp)) }
            item(key = "battery") {
                BatteryView(
                    batteryList = state.battery,
                    primaryImageRes = spec.primaryImageRes,
                    caseImageRes = spec.caseImageRes
                )
            }

            if (!dongle) {
                item(key = "spacer_name") { Spacer(modifier = Modifier.height(16.dp)) }
                item(key = "name") {
                    val showFirmwareUpdate = metadata.model != AirPodsModel.UNKNOWN
                    StyledList(key = showFirmwareUpdate) {
                        styledListItem(
                            contentText = stringResource(R.string.name),
                            supportingText = metadata.name,
                            onClick = navigateToRename,
                        )
                        if (showFirmwareUpdate) {
                            styledListItem(
                                contentText = stringResource(R.string.firmware_update_status),
                                onClick = navigateToVersion,
                            )
                        }
                    }
                }
            }

            navigateToDongleSettings?.let { open ->
                item(key = "dongle_settings") {
                    StyledListItem(contentText = stringResource(R.string.dongle_title), onClick = open)
                }
            }

            val hasHearingAidCapability = baseCapabilities.contains(BaseCapability.HEARING_AID)
            val hasPPECapability = !dongle && baseCapabilities.contains(BaseCapability.PPE)

            if (hasHearingAidCapability || hasPPECapability) {
                item(key = "spacer_hearing_health") {
                    Spacer(modifier = Modifier.height(24.dp))
                }
                item(key = "hearing_health") {
                    HearingHealthSettings(
                        hasPPECapability = hasPPECapability,
                        hasHearingAidCapability = hasHearingAidCapability,
                        navigateToHearingProtection = navigateToHearingProtection,
                        navigateToHearingAid = navigateToHearingAid
                    )
                }
            }

            if (baseCapabilities.contains(BaseCapability.LISTENING_MODE)) {
                item(key = "spacer_noise") {
                    Spacer(modifier = Modifier.height(16.dp))
                }
                item(key = "noise_control") {
                    if (dongle && state.effectiveControl(ControlCommandIdentifier.LISTENING_MODE, settings) == null)
                        Text(stringResource(R.string.dongle_unknown), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else NoiseControlSettings(
                        modifier = Modifier.heightIn(min = 108.dp),
                        enabled = canWriteControl(ControlCommandIdentifier.LISTENING_MODE),
                        showOffListeningMode = state.offListeningModeAvailable(settings, metadata),
                        showAdaptiveMode = BaseCapability.ADAPTIVE_AUDIO in baseCapabilities,
                        noiseControlModeValue = (state.requestedControls[ControlCommandIdentifier.LISTENING_MODE]
                            ?: state.controlStates[ControlCommandIdentifier.LISTENING_MODE])?.firstOrNull()?.toInt() ?: 3,
                        onNoiseControlModeChanged = {
                            setControlCommandInt(
                                ControlCommandIdentifier.LISTENING_MODE, it
                            )
                        },
                        adaptiveStrength = state.controlStates[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.getOrNull(0)?.toInt() ?: 50,
                        requestedAdaptiveStrength = state.requestedControls[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.firstOrNull()?.toInt(),
                        onAdaptiveStrengthChanged = {
                            setControlCommandInt(
                                ControlCommandIdentifier.AUTO_ANC_STRENGTH, it
                            )
                        }
                    )
                }

                if (baseCapabilities.contains(BaseCapability.ADAPTIVE_AUDIO)) {
                    item(key = "adaptive_strength") {
                        AnimatedVisibility(
                            visible = state.controlStates[ControlCommandIdentifier.LISTENING_MODE]?.getOrNull(0)?.toInt() == 4 && LocalDesignSystem.current == DesignSystem.Material,
                            enter = remember {
                                fadeIn() + slideInVertically()
                            },
                            exit = remember {
                                fadeOut() + slideOutVertically()
                            }
                        ) {
                            AdaptiveAudioStrengthSlider(
                                adaptiveStrength = state.controlStates[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.firstOrNull()?.toInt() ?: 50,
                                requestedAdaptiveStrength = state.requestedControls[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.firstOrNull()?.toInt(),
                                onAdaptiveStrengthChanged = {
                                    setControlCommandInt(ControlCommandIdentifier.AUTO_ANC_STRENGTH, it)
                                },
                                enabled = canWriteControl(ControlCommandIdentifier.AUTO_ANC_STRENGTH)
                            )

                            Spacer(modifier = Modifier.height(16.dp))
                        }
                    }
                }
            }

            val allowOffReported = ControlCommandIdentifier.ALLOW_OFF_OPTION in state.liveControlReports
            if (baseCapabilities.contains(BaseCapability.LOUD_SOUND_REDUCTION) &&
                ((metadata.firmwareMajor ?: 0) >= 8 || allowOffReported)) {
                item(key = "spacer_off_listening") { Spacer(modifier = Modifier.height(16.dp)) }
                item(key = "off_listening") {
                    val id = ControlCommandIdentifier.ALLOW_OFF_OPTION
                    StyledToggle(
                        label = stringResource(R.string.off_listening_mode),
                        description = stringResource(R.string.off_listening_mode_description),
                        checked = state.effectiveAllowOff(settings, metadata.modelNumber) == true,
                        enabled = canWriteControl(id),
                        onCheckedChange = { setControlCommandBoolean(id, it) }
                    )
                }
            }

            val recorderVisible = metadata.firmwareMajor?.let { it >= 8 }
                ?: (metadata.modelNumber in ExperimentalAudioController.MICROPHONE_MODELS)
            if (!dongle && recorderVisible) {
                item(key = "spacer_recording") {
                    Spacer(modifier = Modifier.height(16.dp))
                }
                item(key = "recording") {
                    StyledListItem(
                        contentText = stringResource(R.string.recorder),
                        supportingText = stringResource(R.string.recorder_description),
                        onClick = navigateToRecordingScreen,
                        orientation = StyledListItemOrientation.Vertical
                    )
                }
            }

            if (!dongle && baseCapabilities.contains(BaseCapability.HRM)) {
                val showAlertDisabledMessage = state.hrmState != BuddyState.ACTIVE && settings.hrmAlertEnabled
                item(key = "spacer_heart_rate") {
                    Spacer(modifier = Modifier.height(16.dp))
                }
                item(key = "heart_rate") {
                    StyledListItem(
                        contentText = stringResource(R.string.heart_rate),
                        onClick = navigateToHeartRateScreen,
                        supportingText = if (showAlertDisabledMessage) stringResource(R.string.heart_rate_alerts_disabled_warning) else state.currentHeartRate?.let { "${it.bpm} bpm" },
                        orientation = if (showAlertDisabledMessage) StyledListItemOrientation.Vertical else StyledListItemOrientation.Horizontal
                    )
                }
            }

            if (baseCapabilities.contains(BaseCapability.STEM_CONFIG)) {
                item(key = "spacer_press_hold") {
                    Spacer(modifier = Modifier.height(16.dp))
                }
                item(key = "press_hold") {
                    PressAndHoldSettings(
                        leftAction = settings.leftLongPressAction,
                        rightAction = settings.rightLongPressAction,
                        navigateToLeftLongPress = navigateToLeftLongPress,
                        navigateToRightLongPress = navigateToRightLongPress
                    )
                }
            }

            if (uiState.metadata.supportsCallControls()) {
                item(key = "spacer_call") {
                    Spacer(modifier = Modifier.height(16.dp))
                }
                item(key = "call_control") {
                    CallControlSettings(
                        endCallSinglePress = state.legacyEndCallSinglePress(),
                        navigateToCallControlScreen = navigateToCallControlScreen
                    )
                }
            }

//                if (baseCapabilities.contains(BaseCapability.RAW_GESTURES_CONFIG)) {
//                    item(key = "spacer_camera") { Spacer(modifier = Modifier.height(16.dp)) }
//                    item(key = "camera_control") {
//                        StyledListItem(
//                            to = "camera_control",
//                            contentText = stringResource(R.string.camera_remote),
//                            descriptionRes = stringResource(R.string.camera_control_description),
//                            titleRes = stringResource(R.string.camera_control),
//                            navController = navController
//                        )
//                    }
//                }


            item(key = "spacer_audio") { Spacer(modifier = Modifier.height(16.dp)) }
            item(key = "audio") {
                val adaptiveVolumeCapability = baseCapabilities.contains(BaseCapability.ADAPTIVE_VOLUME)
                val conversationAwarenessCapability = baseCapabilities.contains(BaseCapability.CONVERSATION_AWARENESS)
                val loudSoundReductionCapability = !dongle && baseCapabilities.contains(BaseCapability.LOUD_SOUND_REDUCTION)
                val gameModeSupported = dongle || NativeGameModePolicy.supportsReceiver(metadata)

                val adaptiveVolumeChecked = state.effectiveControl(ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG, settings)?.getOrNull(0) == 0x01.toByte()
                val conversationAwarenessChecked = state.effectiveControl(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG, settings)?.getOrNull(0) == 0x01.toByte()

                AudioSettings(
                    adaptiveVolumeCapability = adaptiveVolumeCapability,
                    conversationAwarenessCapability = conversationAwarenessCapability,
                    loudSoundReductionCapability = loudSoundReductionCapability,
                    customEqCapability = !dongle && metadata.model == AirPodsModel.AIRPODS_PRO_3 &&
                        ((metadata.firmwareMajor ?: 0) >= 9 ||
                            state.aacpPackets.any { it is CustomEqPacket && it.destination == PacketDestination.HOST }),
                    adaptiveVolumeChecked = adaptiveVolumeChecked,
                    onAdaptiveVolumeCheckedChange = { checked ->
                        setControlCommandBoolean(
                            ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG,
                            checked
                        )
                    },
                    conversationAwarenessChecked = conversationAwarenessChecked,
                    onConversationAwarenessCheckedChange = { checked ->
                        setControlCommandBoolean(
                            ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG,
                            checked
                        )
                    },
                    loudSoundReductionChecked = state.loudSoundReductionEnabled,
                    loudSoundReductionEnabled = uiState.loudSoundReductionWritable,
                    onLoudSoundReductionCheckedChange = { checked ->
                        writeATTCharacteristic(
                            ATTHandle.LOUD_SOUND_REDUCTION,
                            byteArrayOf(if (checked) 0x01.toByte() else 0x00.toByte())
                        )
                    },
                    navigateToEqualizer = navigateToEqualizer,
                    gameModeVisible = (gameModeSupported && (gameMode.hostSupported || gameMode.available)) || settings.nativeGameModeEnabled,
                    gameModeEnabled = gameModeSupported && gameMode.available,
                    gameModeChecked = settings.nativeGameModeEnabled,
                    gameModeDescription = stringResource(nativeGameModeDescription(gameMode, settings.nativeGameModeEnabled)),
                    onGameModeChanged = { enabled -> updateSettings { it.copy(nativeGameModeEnabled = enabled) } },
                    adaptiveVolumeEnabled = canWriteControl(ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG),
                    conversationAwarenessEnabled = canWriteControl(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG),
                    spatialAudioContent = spatialAudioContent.takeUnless { dongle },
                    gameModeTargetMs = NativeGameModePolicy.configuredTargetMs(settings.nativeGameReceiverTargetMs),
                    onGameModeTargetChanged = { targetMs -> updateSettings { it.copy(nativeGameReceiverTargetMs = targetMs) } },
                    gameModeAdaptiveBuffer = settings.nativeGameAdaptiveBuffer.takeIf { gameMode.adaptiveBufferAvailable },
                    gameModeActiveTargetMs = gameMode.requestedReceiverTargetMs.takeIf { gameMode.active && it > 0 },
                    gameModeTargetFeedback = stringResource(when {
                        gameMode.receiverTargetFeedbackPending -> R.string.native_game_mode_target_waiting_feedback
                        gameMode.issue == NativeGameModeController.Issue.RETARGET_UNCONFIRMED -> R.string.native_game_mode_retarget_unconfirmed
                        else -> R.string.native_game_mode_target_received_feedback
                    }),
                    onGameModeAdaptiveBufferChanged = { enabled -> updateSettings { it.copy(nativeGameAdaptiveBuffer = enabled) } },
                )
            }

            item(key = "spacer_connection") { Spacer(modifier = Modifier.height(16.dp)) }
            item(key = "connection") {
                ConnectionSettings(
                    earDetectionEnabled = canWriteControl(ControlCommandIdentifier.EAR_DETECTION_CONFIG),
                    showAutomaticConnection = !dongle || ControlCommandIdentifier.SMART_ROUTING_MODE in state.controlStates,
                    automaticConnectionWritable = canWriteControl(ControlCommandIdentifier.SMART_ROUTING_MODE),
                    earDetectionDescription = if (dongle && state.effectiveControl(ControlCommandIdentifier.EAR_DETECTION_CONFIG, settings) == null)
                        stringResource(R.string.dongle_unknown) else null,
                    automaticEarDetectionEnabled = state.effectiveEarDetection(settings),
                    onAutomaticEarDetectionChanged = { enabled -> setControlCommandBoolean(ControlCommandIdentifier.EAR_DETECTION_CONFIG, enabled); updateSettings { it.copy(earDetectionEnabled = enabled, hostAutoPause = enabled) } },
                    automaticConnectionEnabled = state.effectiveControl(ControlCommandIdentifier.SMART_ROUTING_MODE, settings)?.getOrNull(0) == 0x01.toByte(),
                    onAutomaticConnectionChanged = { setControlCommandBoolean(ControlCommandIdentifier.SMART_ROUTING_MODE, it) },
                    takeoverWhenDisconnected = settings.takeoverWhenDisconnected,
                    onTakeoverWhenDisconnectedChanged = { enabled -> updateSettings { it.copy(takeoverWhenDisconnected = enabled) } },
                    takeoverWhenIdle = settings.takeoverWhenIdle,
                    onTakeoverWhenIdleChanged = { enabled -> updateSettings { it.copy(takeoverWhenIdle = enabled) } },
                    takeoverWhenMusic = settings.takeoverWhenMusic,
                    onTakeoverWhenMusicChanged = { enabled -> updateSettings { it.copy(takeoverWhenMusic = enabled) } },
                    takeoverWhenCall = settings.takeoverWhenCall,
                    onTakeoverWhenCallChanged = { enabled -> updateSettings { it.copy(takeoverWhenCall = enabled) } },

                    takeoverWhenRingingCall = settings.takeoverWhenRingingCall,
                    onTakeoverWhenRingingCallChanged = { enabled -> updateSettings { it.copy(takeoverWhenRingingCall = enabled) } },
                    takeoverWhenMediaStart = settings.takeoverWhenMediaStart,
                    onTakeoverWhenMediaStartChanged = { enabled -> updateSettings { it.copy(takeoverWhenMediaStart = enabled) } },
                )
            }

            item(key = "spacer_microphone") { Spacer(modifier = Modifier.height(16.dp)) }
            item(key = "microphoneState") {
                val id = ControlCommandIdentifier.MIC_MODE

                val selectedModeText =
                    when (state.effectiveControl(id, settings)?.getOrNull(0) ?: if (dongle) null else 0x00.toByte()) {
                        null -> stringResource(R.string.dongle_unknown)
                        0x00.toByte() -> stringResource(R.string.microphone_automatic)
                        0x01.toByte() -> stringResource(R.string.microphone_always_right)
                        0x02.toByte() -> stringResource(R.string.microphone_always_left)
                        else -> stringResource(R.string.microphone_automatic)
                    }

                StyledListItem(
                    contentText = stringResource(R.string.microphone_mode),
                    supportingText = selectedModeText,
                    onClick = navigateToMicrophoneSettings,
                    enabled = !dongle || canWriteControl(id),
                )
            }

            if (baseCapabilities.contains(BaseCapability.SLEEP_DETECTION)) {
                item(key = "spacer_sleep") { Spacer(modifier = Modifier.height(16.dp)) }
                item(key = "sleep_detection") {
                    val id = ControlCommandIdentifier.SLEEP_DETECTION_CONFIG
                    StyledToggle(
                        label = stringResource(R.string.sleep_detection),
                        checked = state.effectiveControl(id, settings)?.getOrNull(0) == 0x01.toByte(),
                        enabled = canWriteControl(id),
                        onCheckedChange = { setControlCommandBoolean(id, it) },
                    )
                }
            }

            if (!dongle && baseCapabilities.contains(BaseCapability.HEAD_GESTURES)) {
                item(key = "spacer_head_tracking") { Spacer(modifier = Modifier.height(16.dp)) }
                item(key = "head_tracking") {
                    StyledListItem(
                        contentText = stringResource(R.string.head_gestures),
                        supportingText = if (settings.headGesturesEnabled) stringResource(R.string.on) else stringResource(R.string.off),
                        onClick = navigateToHeadTracking
                    )
                }
            }

            if (!dongle || ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE in state.controlStates) {
            item(key = "spacer_dynamic_end_of_charge") { Spacer(modifier = Modifier.height(16.dp)) }
            item(key = "dynamic_end_of_charge") {
                StyledToggle(
                    label = stringResource(R.string.optimized_charging),
                    description = stringResource(R.string.optimized_charging_description),
                    enabled = canWriteControl(ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE),
                    checked = state.effectiveControl(ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE, settings)?.getOrNull(0) == 0x01.toByte(),
                    onCheckedChange = { setControlCommandBoolean(ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE, it) }
                )
            }

            }

            if (!dongle && metadata.model == AirPodsModel.AIRPODS_PRO_3 && navigateToBatteryHealth != null) {
                item(key = "spacer_battery_health") { Spacer(modifier = Modifier.height(16.dp)) }
                item(key = "battery_health") {
                    StyledListItem(
                        contentText = stringResource(R.string.battery_health_title),
                        onClick = navigateToBatteryHealth,
                    )
                }
            }

            item(key = "spacer_accessibility") { Spacer(modifier = Modifier.height(16.dp)) }
            item(key = "accessibility") {
                StyledListItem(
                    contentText = stringResource(R.string.accessibility), onClick = navigateToAccessibility
                )
            }

            item(key = "spacer_about") { Spacer(modifier = Modifier.height(32.dp)) }
            item(key = "about") {
                AboutCard(
                    modelName = metadata.modelName,
                    actualModel = metadata.modelNumber,
                    serialNumbers = listOf(metadata.serialNumber, metadata.leftSerialNumber, metadata.rightSerialNumber),
                    version = metadata.publicFirmware,
                    navigateToVersion = navigateToVersion
                )
            }

            if (!dongle) {
            item(key = "spacer_disconnect") { Spacer(modifier = Modifier.height(16.dp)) }
            item(key = "disconnect_button") {
                StyledButton(
                    onClick = disconnect,
                    backdrop = rememberLayerBackdrop(),
                    isInteractive = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                ) {
                    Text(
                        text = stringResource(R.string.disconnect),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Start,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            item(key = "spacer_debug") { Spacer(modifier = Modifier.height(16.dp)) }

            if (debugMode) {
                item(key = "show_cached_battery") {
                    StyledToggle(
                        label = "show cached battery",
                        checked = settings.cacheDisconnectedComponentBattery,
                        onCheckedChange = { enabled ->
                            updateSettings { it.copy(cacheDisconnectedComponentBattery = enabled) }
                        }
                    )
                }
                item(key = "debug_button") {
                    StyledListItem(
                        contentText = "debug",
                        onClick = navigateToDebugScreen
                    )
                }
            }

            }

            item(key = "bottom_padding") { Spacer(modifier = Modifier.height(bottomPadding)) }
        }
    }
}

internal fun nativeGameModeDescription(state: NativeGameModeController.State, enabled: Boolean): Int = when {
    enabled && !state.active && state.issue in setOf(
        NativeGameModeController.Issue.REQUEST_FAILED,
        NativeGameModeController.Issue.REPORT_UNCONFIRMED,
        NativeGameModeController.Issue.CLOCK_UNCONFIRMED,
        NativeGameModeController.Issue.RESTORE_UNCONFIRMED,
        NativeGameModeController.Issue.OWNER_LOST) -> R.string.native_game_mode_start_failed
    state.restoring -> if (enabled) R.string.native_game_mode_starting else R.string.native_game_mode_stopping
    state.issue == NativeGameModeController.Issue.RESTORE_UNCONFIRMED ||
        (state.remoteRestorePending && !state.active && state.issue in setOf(
            NativeGameModeController.Issue.REQUEST_FAILED,
            NativeGameModeController.Issue.REPORT_UNCONFIRMED,
            NativeGameModeController.Issue.CLOCK_UNCONFIRMED,
            NativeGameModeController.Issue.OWNER_LOST)) -> R.string.native_game_mode_restore_failed
    !state.available -> R.string.native_game_mode_unavailable
    else -> when (state.issue) {
        NativeGameModeController.Issue.WAITING_FOR_AUDIO -> R.string.native_game_mode_waiting
        NativeGameModeController.Issue.WAITING_FOR_TIMING -> R.string.native_game_mode_waiting_timing
        NativeGameModeController.Issue.RETARGET_UNCONFIRMED -> R.string.native_game_mode_retarget_unconfirmed
        NativeGameModeController.Issue.REQUEST_FAILED,
        NativeGameModeController.Issue.REPORT_UNCONFIRMED,
        NativeGameModeController.Issue.CLOCK_UNCONFIRMED -> R.string.native_game_mode_description
        NativeGameModeController.Issue.NONE -> if (enabled && !state.active) R.string.native_game_mode_starting
            else R.string.native_game_mode_description
        else -> R.string.native_game_mode_unavailable
    }
}

@Preview(name = "Apple")
@Composable
fun AppleSettingsScreenPreviewApple() {
    LibrePodsTheme(
        designSystem = DesignSystem.Apple
    ) {
        Box(
            modifier = Modifier
                .background(MaterialTheme.colorScheme.surfaceContainer)
        ) {
            AppleSettingsScreen(
                uiState = AppleUiState(),

                setControlCommandInt = { _, _ -> },
                setControlCommandBoolean = { _, _ -> },
                writeATTCharacteristic = { _, _ -> },

                updateSettings = { _ -> },

                disconnect = {},

                navigateBack = null,
                navigateToRename = {},
                navigateToHearingProtection = {},
                navigateToHearingAid = {},
                navigateToLeftLongPress = {},
                navigateToRightLongPress = {},
                navigateToEqualizer = {},
                navigateToHeadTracking = {},
                navigateToAccessibility = {},
                navigateToVersion = {},
                navigateToCallControlScreen = {},
                navigateToMicrophoneSettings = {},
                navigateToRecordingScreen = {},
                navigateToHeartRateScreen = {},
                navigateToDebugScreen = {}
            )
        }
    }
}


@Preview(name = "Material")
@Composable
fun AppleSettingsScreenPreviewMaterial() {
    LibrePodsTheme(
        designSystem = DesignSystem.Material
    ) {
        Box(
            modifier = Modifier
                .background(MaterialTheme.colorScheme.surfaceContainer)
        ) {
            AppleSettingsScreen(
                uiState = AppleUiState(),

                setControlCommandInt = { _, _ -> },
                setControlCommandBoolean = { _, _ -> },
                writeATTCharacteristic = { _, _ -> },

                updateSettings = { _ -> },

                disconnect = {},

                navigateBack = null,
                navigateToRename = {},
                navigateToHearingProtection = {},
                navigateToHearingAid = {},
                navigateToLeftLongPress = {},
                navigateToRightLongPress = {},
                navigateToEqualizer = {},
                navigateToHeadTracking = {},
                navigateToAccessibility = {},
                navigateToVersion = {},
                navigateToCallControlScreen = {},
                navigateToMicrophoneSettings = {},
                navigateToRecordingScreen = {},
                navigateToHeartRateScreen = {},
                navigateToDebugScreen = {}
            )
        }
    }
}
