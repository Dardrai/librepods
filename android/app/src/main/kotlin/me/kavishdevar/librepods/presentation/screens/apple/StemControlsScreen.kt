/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.StemCameraAction
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.core.data.StemSwipeAction
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.StemGestureControlState
import me.kavishdevar.librepods.core.devices.legacyEndCallSinglePress
import me.kavishdevar.librepods.core.devices.supportsCallControls
import me.kavishdevar.librepods.core.devices.supportsStemSwipeScrolling
import me.kavishdevar.librepods.presentation.components.apple.CallControlSettings
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem

@Composable
fun StemControlsScreen(
    device: AppleDevice,
    navigateBack: (() -> Unit)?,
    navigateToPressAction: (String, StemPressType) -> Unit,
    navigateToLongPress: (String) -> Unit,
    navigateToCameraControl: () -> Unit,
    navigateToCallControl: (String) -> Unit,
    navigateToGestureSettings: () -> Unit,
    navigateToAppRules: () -> Unit,
    navigateToSwipeAction: () -> Unit,
) {
    val settings by device.settings.collectAsState()
    val state by device.state.collectAsState()
    val metadata by device.metadata.collectAsState()
    val connection by device.connectionState.collectAsState()
    val controls by device.stemGestureControlState.collectAsState()
    val supportsSwipeActions = supportsStemSwipeScrolling(metadata)
    StemControlsContent(
        settings = settings,
        connected = connection == ConnectionState.CONNECTED && state.controlSession > 0,
        supportsCallControls = metadata.supportsCallControls(),
        endCallSinglePress = state.legacyEndCallSinglePress(),
        navigateBack = navigateBack,
        navigateToPressAction = navigateToPressAction,
        navigateToLongPress = navigateToLongPress,
        navigateToCameraControl = navigateToCameraControl,
        navigateToCallControl = navigateToCallControl,
        navigateToGestureSettings = navigateToGestureSettings,
        supportsConversationAwareness = BaseCapability.CONVERSATION_AWARENESS in
            AirPodsSpecs.getSpec(metadata.model).baseCapabilities,
        navigateToAppRules = navigateToAppRules,
        navigateToSwipeAction = navigateToSwipeAction,
        supportsSwipeActions = supportsSwipeActions,
        actionNotice = stemActionNotice(state, controls, supportsSwipeActions),
    )
}

/** A matching request records a socket write only. Never present it as accessory confirmation. */
@StringRes
internal fun stemActionNotice(state: AppleState, controls: StemGestureControlState, supportsSwipeActions: Boolean): Int? {
    if (state.stemPrimarySwitching) return R.string.stem_ui_primary_change
    if (!state.localControlPermitted) return R.string.stem_ui_paused
    if (controls.session != state.controlSession || controls.ownerGeneration != state.stemActionGeneration)
        return R.string.stem_ui_unapplied
    if (!controls.eligible) return R.string.stem_ui_paused
    val managesSwipes = supportsSwipeActions || controls.desiredButtonSend || controls.requestedButtonSend != null
    return if (controls.requestedMask != controls.desiredMask ||
        (managesSwipes && controls.requestedButtonSend != controls.desiredButtonSend))
        R.string.stem_ui_unapplied else null
}

internal val stemClickTypes = listOf(
    StemPressType.SINGLE_PRESS, StemPressType.DOUBLE_PRESS, StemPressType.TRIPLE_PRESS,
)

@StringRes
internal fun StemPressType.stemPressLabel(): Int = when (this) {
    StemPressType.SINGLE_PRESS -> R.string.stem_press_single
    StemPressType.DOUBLE_PRESS -> R.string.stem_press_double
    StemPressType.TRIPLE_PRESS -> R.string.stem_press_triple
    else -> R.string.stem_press_hold
}

@StringRes
internal fun StemAction.stemActionLabel(): Int = when (this) {
    StemAction.NATIVE -> R.string.stem_action_native
    StemAction.DO_NOTHING -> R.string.stem_action_nothing
    StemAction.PLAY_PAUSE -> R.string.stem_action_play_pause
    StemAction.PREVIOUS_TRACK -> R.string.stem_action_previous
    StemAction.NEXT_TRACK -> R.string.stem_action_next
    StemAction.DIGITAL_ASSISTANT -> R.string.stem_action_assistant
    StemAction.CYCLE_NOISE_CONTROL_MODES -> R.string.stem_action_noise
    StemAction.TOGGLE_CONVERSATION_AWARENESS -> R.string.stem_ui_conversation_awareness
    StemAction.CAMERA_SHUTTER -> R.string.stem_camera_title
    StemAction.SCROLL_UP -> R.string.stem_swipe_scroll_up
    StemAction.SCROLL_DOWN -> R.string.stem_swipe_scroll_down
}

@StringRes
private fun StemCameraAction.stemCameraLabel(): Int = when (this) {
    StemCameraAction.OFF -> R.string.stem_camera_off
    StemCameraAction.SINGLE -> R.string.stem_press_single
    StemCameraAction.HOLD -> R.string.stem_press_hold
}

internal fun AppleSettings.stemClickAction(side: String, type: StemPressType): StemAction {
    val left = side == "left"
    return when (type) {
        StemPressType.SINGLE_PRESS -> if (left) leftSinglePressAction else rightSinglePressAction
        StemPressType.DOUBLE_PRESS -> if (left) leftDoublePressAction else rightDoublePressAction
        StemPressType.TRIPLE_PRESS -> if (left) leftTriplePressAction else rightTriplePressAction
        else -> StemAction.NATIVE
    }.takeIf { it in StemAction.clickActions } ?: StemAction.NATIVE
}

internal fun displayedStemAction(action: StemAction, type: StemPressType): StemAction =
    if (action == StemAction.NATIVE) StemAction.defaultActions.getValue(type) else action

@Composable
internal fun StemControlsContent(
    settings: AppleSettings,
    connected: Boolean,
    supportsCallControls: Boolean,
    endCallSinglePress: Boolean?,
    navigateBack: (() -> Unit)?,
    navigateToPressAction: (String, StemPressType) -> Unit,
    navigateToLongPress: (String) -> Unit,
    navigateToCameraControl: () -> Unit,
    navigateToCallControl: (String) -> Unit,
    navigateToGestureSettings: () -> Unit,
    supportsConversationAwareness: Boolean = false,
    navigateToAppRules: () -> Unit = {},
    navigateToSwipeAction: () -> Unit = {},
    supportsSwipeActions: Boolean = false,
    @StringRes actionNotice: Int? = null,
) {
    StyledScaffold(title = stringResource(R.string.stem_controls_title), navigateBack = navigateBack) { top, bottom ->
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
                .padding(top = top + 8.dp, bottom = bottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (!connected) StemControlNote(R.string.stem_controls_connect)
            else if (actionNotice != null) StemControlNote(actionNotice)
            for ((side, title) in listOf("left" to R.string.left, "right" to R.string.right)) {
                StemSideControls(settings, side, title, supportsConversationAwareness,
                    navigateToPressAction, navigateToLongPress)
            }
            StyledList(key = settings to supportsSwipeActions) {
                styledListItem(modifier = Modifier.testTag("stem-app-rules"),
                    contentText = stringResource(R.string.stem_app_rules_title),
                    supportingText = if (settings.stemAppRules.isEmpty()) stringResource(R.string.stem_app_rules_none)
                        else pluralStringResource(R.plurals.stem_app_rules_count, settings.stemAppRules.size, settings.stemAppRules.size),
                    onClick = navigateToAppRules)
                if (supportsSwipeActions || settings.stemSwipeAction == StemSwipeAction.SCROLL_SCREEN)
                    styledListItem(modifier = Modifier.testTag("stem-swipe-action"),
                    contentText = stringResource(R.string.stem_swipe_action_title),
                    supportingText = if (supportsSwipeActions) stringResource(settings.stemSwipeAction.stemSwipeLabel())
                        else stringResource(R.string.stem_ui_unavailable_summary, stringResource(settings.stemSwipeAction.stemSwipeLabel())),
                    onClick = navigateToSwipeAction)
                styledListItem(
                    modifier = Modifier.testTag("stem-camera-control"),
                    contentText = stringResource(R.string.stem_camera_title),
                    supportingText = stringResource(settings.cameraAction.stemCameraLabel()),
                    onClick = navigateToCameraControl,
                )
            }
            if (supportsCallControls) CallControlSettings(endCallSinglePress, navigateToCallControl)
            StyledList {
                styledListItem(
                    modifier = Modifier.testTag("stem-gesture-settings"),
                    contentText = stringResource(R.string.stem_press_swipe_settings),
                    onClick = navigateToGestureSettings,
                )
            }
            StemControlNote(R.string.stem_ui_scope)
        }
    }
}

@Composable
private fun StemSideControls(
    settings: AppleSettings,
    side: String,
    @StringRes title: Int,
    supportsConversationAwareness: Boolean,
    navigateToPressAction: (String, StemPressType) -> Unit,
    navigateToLongPress: (String) -> Unit,
) {
    StyledList(title = stringResource(title), key = Triple(settings, side, supportsConversationAwareness)) {
        for (type in stemClickTypes) {
            val action = displayedStemAction(settings.stemClickAction(side, type), type)
            val label = stringResource(action.stemActionLabel())
            val summary = if (action == StemAction.TOGGLE_CONVERSATION_AWARENESS && !supportsConversationAwareness)
                stringResource(R.string.stem_ui_unavailable_summary, label) else label
            styledListItem(
                modifier = Modifier.testTag("stem-$side-${type.name}"),
                contentText = stringResource(type.stemPressLabel()),
                supportingText = summary,
                onClick = { navigateToPressAction(side, type) },
            )
        }
        val holdAction = if (side == "left") settings.leftLongPressAction else settings.rightLongPressAction
        val holdLabel = if (holdAction == StemAction.DIGITAL_ASSISTANT) R.string.digital_assistant else R.string.noise_control
        styledListItem(
            modifier = Modifier.testTag("stem-$side-${StemPressType.LONG_PRESS.name}"),
            contentText = stringResource(R.string.stem_press_hold),
            supportingText = stringResource(holdLabel),
            onClick = { navigateToLongPress(side) },
        )
    }
}

@Composable
internal fun StemControlNote(@StringRes text: Int) {
    Text(stringResource(text), modifier = Modifier.padding(horizontal = 16.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
