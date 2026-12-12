package me.kavishdevar.librepods.presentation.viewmodel

import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.hasSameDisplayValues
import me.kavishdevar.librepods.utils.NativeGameModeController

/**
 * The settings overview does not display packet history, recording progress or sensor diagnostics.
 * Keep those on the full uiState used by their own screens instead of invalidating this whole list.
 * Compare control bytes by value so an unchanged device echo also leaves the overview alone.
 */
internal fun sameAppleSettingsDisplay(previous: AppleUiState, current: AppleUiState): Boolean {
    if (previous.settings != current.settings || previous.metadata != current.metadata ||
        previous.loudSoundReductionWritable != current.loudSoundReductionWritable) return false
    val before = previous.state
    val after = current.state
    return before.battery.hasSameDisplayValues(after.battery) &&
        before.controlStates.sameControlDisplayValues(after.controlStates) &&
        before.requestedControls.sameControlDisplayValues(after.requestedControls) &&
        before.liveControlReports == after.liveControlReports &&
        before.loudSoundReductionEnabled == after.loudSoundReductionEnabled &&
        before.hrmState == after.hrmState &&
        before.currentHeartRate?.bpm == after.currentHeartRate?.bpm &&
        before.customEqReported == after.customEqReported
}

private fun Map<ControlCommandIdentifier, ByteArray>.sameControlDisplayValues(
    other: Map<ControlCommandIdentifier, ByteArray>,
): Boolean = size == other.size && all { (id, value) -> other[id]?.contentEquals(value) == true }

/** Receiver report counters/timestamps are diagnostic, not settings-overview content. */
internal fun sameGameModeSettingsDisplay(
    before: NativeGameModeController.State,
    after: NativeGameModeController.State,
): Boolean = before.available == after.available && before.active == after.active &&
    before.restoring == after.restoring && before.remoteRestorePending == after.remoteRestorePending &&
    before.issue == after.issue && before.hostSupported == after.hostSupported &&
    before.adaptiveBufferAvailable == after.adaptiveBufferAvailable &&
    before.requestedReceiverTargetMs == after.requestedReceiverTargetMs &&
    before.receiverTargetFeedbackPending == after.receiverTargetFeedbackPending
