package me.kavishdevar.librepods.core.devices

import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier

internal fun normalizedControl(value: ByteArray): ByteArray =
    value.dropLastWhile { it == 0.toByte() }.toByteArray().takeIf { it.isNotEmpty() } ?: byteArrayOf(0)

internal fun AppleState.withControlReport(id: ControlCommandIdentifier, rawValue: ByteArray): AppleState {
    val value = normalizedControl(rawValue)
    // Adaptive strength can apply silently and later report a rounded value.
    val confirmsRequest = when (id) {
        ControlCommandIdentifier.HPS_GAIN_SWIPE -> {
            if (id.decodeBoolean(rawValue) == null) return this
            true
        }
        ControlCommandIdentifier.AUTO_ANC_STRENGTH -> {
            if (rawValue.size !in 1..4 || value.size != 1 || (value[0].toInt() and 255) !in 0..100) return this
            true
        }
        ControlCommandIdentifier.ALLOW_OFF_OPTION -> {
            if (allowOffValue(rawValue) == null) return this
            true
        }
        // Some firmware applies Conversation Awareness silently; any fresh boolean report wins.
        ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG, ControlCommandIdentifier.EAR_DETECTION_CONFIG,
        ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG, ControlCommandIdentifier.PPE_TOGGLE_CONFIG -> {
            if (id.decodeBoolean(rawValue) == null) return this
            id == ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG || requestedControls[id]?.contentEquals(value) == true
        }
        else -> requestedControls[id]?.contentEquals(value) == true
    }
    return copy(gainSwipeUnconfirmed = gainSwipeUnconfirmed && id != ControlCommandIdentifier.HPS_GAIN_SWIPE,
        controlStates = controlStates + (id to value), liveControlReports = liveControlReports + id, requestedControls =
        if (confirmsRequest) requestedControls - id else requestedControls)
}

internal fun AppleState.withControlRequest(id: ControlCommandIdentifier, value: ByteArray,
    previousReport: ByteArray?): AppleState {
    // Reports received while a write was in progress remain authoritative.
    if (controlStates[id] !== previousReport) return this
    val requested = normalizedControl(value)
    // The optimistic switch expires after ten seconds. That timeout cannot make the
    // previously reported value suitable for comparing or restoring a hearing backup.
    return copy(gainSwipeUnconfirmed = gainSwipeUnconfirmed || id == ControlCommandIdentifier.HPS_GAIN_SWIPE,
        requestedControls = if (id != ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG &&
            controlStates[id]?.contentEquals(requested) == true)
        requestedControls - id else requestedControls + (id to requested))
}
