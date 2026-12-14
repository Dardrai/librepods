/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier.HEARING_AID_GENERIC
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier.HPS_GAIN_SWIPE
import me.kavishdevar.librepods.core.bluetooth.att.types.parseHearingAidSettingsResponse
import me.kavishdevar.librepods.core.bluetooth.att.types.parseTransparencySettingsResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

enum class HearingChange { FITTING, TRANSPARENCY, ACTIVATION, SOURCE, DESTINATIONS, CURVES, GAIN_SWIPE, SUPPORT }
enum class HearingRestoreResult { RESTORED, RECHECK, PARTIAL }

/** Use the live information packet, never the friendly name, current primary or a cached identity. */
fun AppleState.hearingBackupPair(address: String): String? {
    val info = liveFirmwareMetadata ?: return null
    if (controlSession <= 0 || info.model != AirPodsModel.AIRPODS_PRO_3 || info.publicFirmware != "9B47") return null
    return info.hearingPairKey(address)
}

internal fun AppleMetadata.hearingPairKey(address: String): String? {
    val ids = listOf(address, serialNumber, leftSerialNumber, rightSerialNumber)
    if (ids.any { it.isBlank() || '|' in it } || leftSerialNumber == rightSerialNumber) return null
    return MessageDigest.getInstance("SHA-256").digest(ids.joinToString("|").encodeToByteArray()).toHexString()
}

/** Kept in a pair-specific file in app-private storage. No toString of fitting data.
 * Format 1 is specific to the Pro 3 / 9B47 layouts. Keep incoming bytes, including opaque PME values. */
class HearingBackup private constructor(
    val pair: String,
    internal val fitting: ByteArray,
    internal val transparency: ByteArray,
    internal val hearing: ByteArray,
    internal val source: ByteArray,
    internal val pme: ByteArray,
    internal val gain: Byte?,
    internal val support: ByteArray?,
) {
    val hasGainSwipe get() = gain != null
    val hasSupport get() = support != null

    // Private on-device storage check. Recreate this from the immutable original on each
    // connection. Only the sixteen float fields differ, never the fine adjustments.
    fun temporaryAudiogram(): HearingBackup? {
        val copy = fitting.copyOf()
        val bytes = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
        for (start in intArrayOf(4, 52)) for (i in 0 until 8) {
            val offset = start + i * 4
            val original = bytes.getFloat(offset)
            if (original !in 0f..90f) return null
            bytes.putFloat(offset, if (original >= 1f) original - 1f else original + 1f)
        }
        val trial = checked(pair, copy, transparency, modes, gain, support) ?: return null
        return trial.takeIf { it.restorableFrom(this) && restorableFrom(it) }
    }

    /** One direction per consent. Reject a different fitting even when it also differs by 16 points. */
    fun trialTarget(reviewed: HearingBackup, replacing: Boolean): HearingBackup? {
        val trial = temporaryAudiogram() ?: return null
        val expected = if (replacing) this else trial
        if (expected.changesFrom(reviewed).isNotEmpty()) return null
        return if (replacing) trial else this
    }

    fun onlyOwnVoiceChangedInFitting(live: HearingBackup): Boolean =
        pair == live.pair && (0 until 100).all { it == 2 || fitting[it] == live.fitting[it] } &&
            (100 until 104).any { fitting[it] != live.fitting[it] }
    fun stillMatches(state: AppleState): Boolean = capture(pair, state, state.hearingAidData, state.transparencyData)
        ?.let { changesFrom(it).isEmpty() } == true
    internal val shared get() = source[7].toInt() == 1
    internal val active get() = hearing[8].toInt() == 1
    internal val custom get() = parseTransparencySettingsResponse(transparency)?.enabled == true
    internal val modes get() = HearingModes().withReport(hearing).withReport(source).withReport(pme)

    fun encode(): ByteArray = ByteBuffer.allocate(SIZE).apply {
        put(VERSION).put(pair.hexToByteArray())
        put(fitting).put(transparency).put(hearing).put(source).put(pme)
        put(gain ?: 0).put(if (support == null) 0 else 1).put(support ?: ByteArray(4))
    }.array()

    fun changesFrom(live: HearingBackup): Set<HearingChange> = buildSet {
        if (pair != live.pair || !support.contentEquals(live.support) || hearing[7] != live.hearing[7] ||
            pme[9] != live.pme[9]) add(HearingChange.SUPPORT)
        if (!sameFitting(fitting, live.fitting)) add(HearingChange.FITTING)
        if (!transparency.contentEquals(live.transparency)) add(HearingChange.TRANSPARENCY)
        if (active != live.active) add(HearingChange.ACTIVATION)
        if (shared != live.shared) add(HearingChange.SOURCE)
        if (pme[10] != live.pme[10] || pme[11] != live.pme[11]) add(HearingChange.DESTINATIONS)
        if (!(12 until 140).all { pme[it] == live.pme[it] }) add(HearingChange.CURVES)
        if (gain != live.gain) add(HearingChange.GAIN_SWIPE)
    }

    /** Do not provision enrollment or region, or guess what an unavailable control used to be. */
    fun restorableFrom(live: HearingBackup): Boolean {
        val changes = changesFrom(live)
        if (changes.isEmpty() || HearingChange.SUPPORT in changes || hasGainSwipe != live.hasGainSwipe) return false
        if (custom && shared || live.custom && live.shared) return false
        if (shared && live.shared && HearingChange.CURVES in changes) return false
        // A shared-source PME report hides the legacy curves. Never copy those zeros to legacy storage.
        if (shared && (12 until 140).any { pme[it].toInt() != 0 } &&
            (HearingChange.CURVES in changes || HearingChange.SOURCE in changes)) return false
        if (!shared && (HearingChange.CURVES in changes || HearingChange.DESTINATIONS in changes) &&
            !validLegacyAccommodationsPacket(pme)) return false
        return true
    }

    companion object {
        private const val VERSION: Byte = 1
        private const val SIZE = 1 + 32 + 104 + 104 + 11 + 11 + 140 + 1 + 1 + 4

        internal fun sameFitting(a: ByteArray, b: ByteArray) =
            a.size == 104 && b.size == 104 && a[0] == b[0] && a[1] == b[1] &&
                a[2] in byteArrayOf(0x60, 0x64) && b[2] in byteArrayOf(0x60, 0x64) &&
                (3..103).all { a[it] == b[it] }

        internal fun capture(pair: String, state: AppleState, fitting: ByteArray, transparency: ByteArray): HearingBackup? {
            val modes = state.hearingModes
            if (modes.pending != null || modes.uncertain != null || state.controlSession <= 0 ||
                modes.hearingRevision <= 0 || modes.assistRevision <= 0 || modes.pmeRevision <= 0 ||
                state.gainSwipeUnconfirmed || HPS_GAIN_SWIPE in state.requestedControls ||
                HEARING_AID_GENERIC in state.requestedControls) return null
            fun reported(id: ControlCommandIdentifier) = state.controlStates[id]?.takeIf { id in state.liveControlReports }
            val swipe = reported(HPS_GAIN_SWIPE)
            if (swipe != null && HPS_GAIN_SWIPE.decodeBoolean(swipe) == null) return null
            val region = reported(HEARING_AID_GENERIC)
            if (region != null && region.size !in 1..4) return null
            return checked(pair, fitting, transparency, modes, swipe?.first(), region?.copyOf(4))
        }

        fun decode(pair: String, bytes: ByteArray): HearingBackup? {
            if (bytes.size != SIZE) return null
            val input = ByteBuffer.wrap(bytes)
            fun take(n: Int) = ByteArray(n).also { input.get(it) }
            if (input.get() != VERSION || take(32).toHexString() != pair) return null
            val fitting = take(104)
            val transparency = take(104)
            val modes = HearingModes().withReport(take(11)).withReport(take(11)).withReport(take(140))
            val swipe = input.get().takeUnless { it.toInt() == 0 }
            val present = input.get().toInt()
            val support = take(4)
            if (present !in 0..1 || present == 0 && support.any { it.toInt() != 0 }) return null
            return checked(pair, fitting, transparency, modes, swipe, support.takeIf { present == 1 })
                ?.takeIf { it.encode().contentEquals(bytes) }
        }

        private fun checked(pair: String, fitting: ByteArray, transparency: ByteArray, modes: HearingModes,
                            gain: Byte?, support: ByteArray?): HearingBackup? {
            val parsed = parseHearingAidSettingsResponse(fitting) ?: return null
            if (fitting[1].toInt() != 2 || parsed.leftConversationBoost != parsed.rightConversationBoost ||
                transparency.size != 104 || parseTransparencySettingsResponse(transparency) == null ||
                modes.enrolled != true || modes.hearingAidEnabled == null || modes.mediaAssistEnabled == null ||
                !modes.clinicalReportsKnown || gain != null && gain.toInt() !in 1..2) return null
            val hearing = modes.hearingReport ?: return null
            val source = modes.assistReport ?: return null
            val pme = modes.pmeReport ?: return null
            return HearingBackup(pair, fitting.copyOf(), transparency.copyOf(), hearing.copyOf(), source.copyOf(),
                pme.copyOf(), gain, support?.copyOf())
        }
    }
}
