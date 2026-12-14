/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier.HPS_GAIN_SWIPE
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.bluetooth.att.types.SavedHearingDiagnostics
import me.kavishdevar.librepods.core.data.apple.BuddyState

/** Only a real device observation can serve as the baseline for a restore. */
class HearingReading internal constructor(
    val profile: HearingBackup,
    internal val session: Long,
    internal val owner: Any,
)

suspend fun AppleDevice.readHearingBackup(session: Long, pair: String): HearingReading? =
    withHearingBackup(session, pair, false) { it.reading() }

/** A saved-results read is independent of permission to read or replace a fitting. */
@ConsistentCopyVisibility
data class SavedDiagnosticsTarget internal constructor(
    val pair: String, internal val product: Int, internal val session: Long,
    internal val generation: Long, internal val primary: Int,
) {
    // Only the 9B47 Pro 3 path has a verified local history and calibration model.
    val supportsVentEstimate get() = product == 0x2027
}

fun AppleState.savedDiagnosticsTarget(address: String): SavedDiagnosticsTarget? {
    val info = liveFirmwareMetadata ?: return null
    if (controlSession <= 0 || stemPrimarySwitching) return null
    if (AirPodsModel.fromModelNumber(info.modelNumber) != info.model) return null
    val product = when (info.model) {
        AirPodsModel.AIRPODS_PRO_2_LIGHTNING -> 0x2014
        AirPodsModel.AIRPODS_PRO_2_USBC -> 0x2024
        AirPodsModel.AIRPODS_4_ANC -> 0x201b
        AirPodsModel.AIRPODS_PRO_3 -> if (info.publicFirmware == "9B47") 0x2027 else return null
        else -> return null
    }
    val primary = budRoleRaw.firstOrNull()?.takeIf { it in 1..2 } ?: return null
    val pair = info.hearingPairKey(address) ?: return null
    return SavedDiagnosticsTarget(pair, product, controlSession, stemActionGeneration, primary)
}

suspend fun AppleDevice.readSavedHearingDiagnostics(target: SavedDiagnosticsTarget): SavedHearingDiagnostics? =
    withHearingBackup(target.session, target.pair, false) { access ->
        fun permitted() = access.current() && state.value.savedDiagnosticsTarget(macAddress.value) == target
        att.readSavedDiagnostics(target.product, ::permitted)?.takeIf { permitted() }
    }

suspend fun AppleDevice.restoreHearingBackup(saved: HearingBackup, reviewed: HearingReading): HearingRestoreResult =
    withHearingBackup(reviewed.session, saved.pair, true) { access ->
        if (access.socket !== reviewed.owner) HearingRestoreResult.RECHECK
        else {
            var attempted = false
            var verified = false
            try {
                HearingRestore(saved, reviewed.profile).run(access::read) { before, step ->
                    attempted = true
                    access.apply(before, step)
                }.also { verified = it == HearingRestoreResult.RESTORED }
            } finally {
                if (attempted && !verified) updateState { live ->
                    if (live.controlSession == reviewed.session) live.copy(hearingRestoreUnconfirmed = true) else live
                }
            }
        }
    } ?: HearingRestoreResult.RECHECK

internal fun AppleState.backupReady(writing: Boolean): Boolean {
    if (!liveWearReport || hearingRestoreUnconfirmed || gainSwipeUnconfirmed || !localControlPermitted ||
        hearingModes.pending != null || hearingModes.uncertain != null ||
        accommodationsRequest.pending || accommodationsRequest.requested != null ||
        accommodationsRequest.result == AccommodationsResult.UNCONFIRMED ||
        hrmState != BuddyState.INACTIVE || headTrackingState != BuddyState.INACTIVE) return false
    return listOf(DeviceComponent.LEFT, DeviceComponent.RIGHT).all { side ->
        val status = componentState.singleOrNull { it.component == side }?.status
        status == ComponentStatus.OUT_OF_EAR || !writing && status == ComponentStatus.IN_EAR
    }
}

internal class HearingAccess(
    private val device: AppleDevice,
    val socket: BluetoothSocket,
    private val session: Long,
    private val pair: String,
    private val writing: Boolean,
    private val publish: (ATTHandle, ByteArray?) -> Unit,
) {
    private val att get() = device.att
    private val link get() = device.aacp
    private val state get() = device.state.value
    private val generation = state.stemOwnerGeneration
    private val ownerMetadata = state.liveFirmwareMetadata
    private val primary = state.budRoleRaw.firstOrNull()
    private var attOwner: Any? = null

    fun current(): Boolean = ownsRoute() && device.idleForStemTest()

    // The seal check has its own guarded player. Its audio must not invalidate its lease.
    fun ownsRoute(): Boolean {
        val live = state
        return live.controlSession == session && session > 0 && live.liveFirmwareMetadata == ownerMetadata &&
            generation == live.stemOwnerGeneration && live.budRoleRaw.firstOrNull() == primary &&
            device.connectionState.value == ConnectionState.CONNECTED &&
            link.captureSettingsSocket() === socket && (attOwner == null || att.ownsSession(attOwner)) &&
            !link.firmwareOperation.value.busy && live.backupReady(writing)
    }

    suspend fun reading(): HearingReading? = read()?.let { HearingReading(it, session, socket) }

    suspend fun read(): HearingBackup? {
        val start = state
        if (!current() || start.hearingBackupPair(device.macAddress.value) != pair) return null
        val fitting = att.readCharacteristic(ATTHandle.HEARING_AID, ::current) ?: return null
        if (attOwner == null) attOwner = att.sessionToken() ?: return null
        val transparency = att.readCharacteristic(ATTHandle.TRANSPARENCY, ::current) ?: return null
        val baseline = HearingBackup.capture(pair, start, fitting, transparency) ?: return null
        // Discard a torn snapshot if an independent editor or another host changed either record.
        if (!fitting.contentEquals(att.readCharacteristic(ATTHandle.HEARING_AID, ::current)) ||
            !transparency.contentEquals(att.readCharacteristic(ATTHandle.TRANSPARENCY, ::current)) ||
            !current() || !sameControls(baseline)) return null
        synchronized(link) {
            if (!link.ownsAudioSocket(socket) || state.controlSession != session) return null
            if (!state.hearingAidData.contentEquals(fitting)) publish(ATTHandle.HEARING_AID, fitting)
            if (!state.transparencyData.contentEquals(transparency)) publish(ATTHandle.TRANSPARENCY, transparency)
        }
        return baseline
    }

    private fun sameControls(before: HearingBackup): Boolean {
        val now = HearingBackup.capture(pair, state, before.fitting, before.transparency) ?: return false
        return before.changesFrom(now).isEmpty()
    }

    suspend fun apply(before: HearingBackup, step: HearingRestore.Step): Boolean {
        fun unchanged() = writing && current() && sameControls(before) &&
            state.hearingAidData.contentEquals(before.fitting) && state.transparencyData.contentEquals(before.transparency)
        if (!unchanged()) return false
        val handle = step.handle
        if (handle != null) {
            val expected = if (handle == ATTHandle.HEARING_AID) before.fitting else before.transparency
            try {
                return att.writeCharacteristic(handle, step.bytes, expected, ::unchanged)
            } finally {
                // Invalidate the editor baseline even on cancellation. read() repopulates it.
                synchronized(link) {
                    if (state.controlSession == session && link.ownsAudioSocket(socket)) publish(handle, null)
                }
            }
        }

        // Send only a validated, single-record change. A successful socket write isn't confirmation.
        val prior = state
        if (!current() || !link.sendAudioPacket(socket, step.bytes) { check(unchanged()) }) return false
        fun confirmed(): Boolean {
            val live = state
            val modes = live.hearingModes
            return when (step.field) {
                HearingChange.ACTIVATION -> modes.hearingRevision > prior.hearingModes.hearingRevision &&
                    modes.hearingReport.contentEquals(step.bytes)
                HearingChange.SOURCE -> modes.confirmsBackupSource(prior.hearingModes, step.bytes)
                HearingChange.DESTINATIONS -> modes.pmeRevision > prior.hearingModes.pmeRevision &&
                    modes.pmeReport?.let { it[10] == step.bytes[10] && it[11] == step.bytes[11] } == true
                HearingChange.GAIN_SWIPE -> live.controlStates[HPS_GAIN_SWIPE] !== prior.controlStates[HPS_GAIN_SWIPE] &&
                    live.controlStates[HPS_GAIN_SWIPE]?.singleOrNull() == step.bytes[7]
                else -> false
            }
        }
        suspend fun awaitReport(ms: Long): Boolean = withTimeoutOrNull(ms) {
            while (current() && !confirmed()) delay(75)
            current() && confirmed()
        } == true
        if (awaitReport(900)) return true
        return current() && link.sendNotificationRequest(socket) && awaitReport(1_800)
    }
}

// Switching the shared source changes the meaning and visibility of the PME curves.
internal fun HearingModes.confirmsBackupSource(before: HearingModes, command: ByteArray) =
    assistRevision > before.assistRevision && assistReport.contentEquals(command) &&
        pmeRevision > before.pmeRevision && pmeReport != null
