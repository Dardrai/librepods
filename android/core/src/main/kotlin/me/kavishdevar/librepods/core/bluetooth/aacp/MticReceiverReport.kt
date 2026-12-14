/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Numeric fields from reviewed 9B47 TMAP layouts. No serial numbers or raw identifiers. */
@Serializable
sealed interface MticValues {
    @Serializable @SerialName("audio")
    data class Audio(val stream: Int, val codec: Int, val durationRaw: Int,
        val raw55: List<Int>, val raw5f: List<Int>, val raw69: List<Int>, val raw73: List<Int>,
        val silentPackets: Long, val loudPackets: Long, val swapRequests: Int, val swapsCompleted: Int) : MticValues {
        // Only this path was replayed at 48 kHz. A row does not independently establish the sample rate.
        val timingLayout get() = stream == 2 && codec == 3
    }

    @Serializable @SerialName("caseCharge")
    data class Charge(val source: Int, val minutes: Int, val case: Levels?, val left: Levels?, val right: Levels?) : MticValues
    @Serializable data class Levels(val start: Int, val end: Int)

    @Serializable @SerialName("dynamicCharge")
    data class DynamicCharge(val requests: Long, val sessions: Long, val sessionsWithoutUtc: Long) : MticValues

    @Serializable @SerialName("connection")
    data class Connection(val event: Int, val status: Int, val timeouts: Int, val sinceSwapRaw: Long,
        val connectionsSinceBoot: Int, val state: Int, val trigger: Int, val devices: Int, val audioState: Int) : MticValues

    @Serializable @SerialName("conversation")
    data class Conversation(val seconds: Int, val endReason: Int, val falseTransitions: Int,
        val quiesceMs: Int, val modeChangeMs: Int) : MticValues

    @Serializable @SerialName("conversationDaily")
    data class ConversationDaily(val triggers: Int, val falseStarts: Int, val falseTransitions: Int, val pauses: Int,
        val callPauses: Int, val sourcePauses: Int, val pauseSeconds: Long, val sessionSeconds: Long) : MticValues

    @Serializable @SerialName("personalizedVolume")
    data class Volume(val manual: Int, val automatic: Int, val more: Int, val less: Int, val undo: Int) : MticValues

    @Serializable @SerialName("dsp")
    data class Dsp(val worn: Int, val hostCode: Long, val ancCode: Long, val noiseRaw: Int,
        val attenuationRaw: Int, val adaptations: Int, val freezes: Int, val windRaw: Int) : MticValues

    @Serializable @SerialName("stem")
    data class Stem(val event: Int, val action: Int, val error: Int, val durationRaw: Int, val peakRaw: Int) : MticValues

    @Serializable @SerialName("swipe")
    data class Swipe(val event: Int, val action: Int, val error: Int, val predictionRaw: Int, val startRaw: Int,
        val endRaw: Int, val peakRaw: Int, val consecutive: Long) : MticValues
}

@Serializable
data class MticReport(val model: String, val event: Int, val side: Int?, val role: Int?, val values: MticValues)

/** Timing proximity is only a hint. Bud reports can predate the local audio session. */
@Serializable
data class MticHistoryEntry(
    val connectionGeneration: Long, val routeGeneration: Long, val sessionId: String,
    val sequence: Long, val row: Int, val offeredAtMillis: Long,
    val report: MticReport, val nearbyPlayback: MticPlaybackInterval?, val retired: Boolean = false,
    val previousRoute: Boolean = false,
) {
    fun sameRoute(other: MticHistoryEntry) = connectionGeneration == other.connectionGeneration &&
        sessionId == other.sessionId && routeGeneration == other.routeGeneration

    internal val currentBudReport: Boolean
        get() = !retired && !previousRoute && report.role != null && report.side != null

    fun comparableSource(other: MticHistoryEntry): Boolean {
        if (!currentBudReport || !other.currentBudReport || !sameRoute(other)) return false
        if (report.role != other.report.role || report.side != other.report.side) return false
        return report.model == other.report.model && report.event == other.report.event
    }
}

internal object MticReportParser {
    const val AUDIO = 0x00110001
    private val version = listOf(9L, 1L, 47L, 0L)
    private val caseBuild = "9B47".toByteArray().copyOf(12)
    private val sizes = mapOf(0x10000 to 595, AUDIO to 451, 0x140000 to 141, 0x100000 to 114,
        0x170000 to 111, 0x180000 to 107, 0x190000 to 155, 0x220000 to 132, 0x230000 to 141)

    fun parse(row: MticDiagnosticRow, peerModel: String?, activeFirmware: String?, assetVersion: List<Long>): MticReport? {
        if (row.tag != CaseMtic.TAG || assetVersion != version) return null
        val id = row.identity ?: return null
        val bytes = row.payloadBytes?.takeIf { it.size == row.payloadLength } ?: return null
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (id.model == "A3122") {
            // Cases can defer the active-version reply until after MTIC completion.
            if (peerModel != id.model || (activeFirmware != null && activeFirmware != "9B47")) return null
            return caseReport(id, data)
        }
        if (activeFirmware != "9B47" || peerModel !in firmwareBudModels || id.model != "A3064") return null
        return budReport(id, data)
    }

    private fun budReport(id: MticNativeIdentity, data: ByteBuffer): MticReport? {
        if (sizes[id.event] != data.limit()) return null
        if (data.getInt(0x40) != 0x9102f0 || data.getInt(0x4c) != id.event) return null
        val side = data.u8(0x35)
        val role = data.u8(0x50)
        if (side !in 1..2 || role !in 1..2) return null
        return MticReport(id.model, id.event, side, role, data.budValues(id.event) ?: return null)
    }

    private fun ByteBuffer.u8(at: Int) = get(at).toInt() and 255
    private fun ByteBuffer.i16(at: Int) = getShort(at).toInt()
    private fun ByteBuffer.u16(at: Int) = i16(at) and 65535
    private fun ByteBuffer.u32(at: Int) = getInt(at).toLong() and 0xffff_ffffL
    private fun ByteBuffer.words(at: Int) = List(5) { u16(at + it * 2) }

    private fun caseReport(id: MticNativeIdentity, data: ByteBuffer): MticReport? = with(data) {
        if (id.event != 0xf0001 || limit() != 61 || getInt(0x25) != id.event) return null
        if (!array().copyOfRange(0x15, 0x21).contentEquals(caseBuild)) return null
        fun levels(at: Int) = MticValues.Levels(u8(at), u8(at + 1)).takeIf { it.start <= 100 && it.end <= 100 }
        fun bud(at: Int) = if (u8(at) == 1) levels(at + 1) else null
        MticReport(id.model, id.event, null, null,
            MticValues.Charge(u8(0x29), u16(0x2f), levels(0x2a), bud(0x33), bud(0x38)))
    }

    private fun ByteBuffer.budValues(event: Int): MticValues? =
        when (event) {
            AUDIO -> MticValues.Audio(u8(0x51), u8(0x52), u16(0x53), words(0x55), words(0x5f), words(0x69),
                words(0x73), u32(0x7d), u32(0x81), u8(0x1b1), u8(0x1bd))
            0x10000 -> MticValues.Dsp(u8(0x51), u32(0x71), u32(0x90), i16(0x94), i16(0xac), u16(0xdc), u16(0xde), i16(0xe0))
            0x100000 -> MticValues.Volume(u16(0x52), u16(0x5a), u16(0x5e), u16(0x60), u16(0x62))
            0x140000 -> MticValues.DynamicCharge(u32(0x51), u32(0x82), u32(0x86))
            0x170000 -> MticValues.Connection(u8(0x51), u16(0x52), u8(0x5a), u32(0x5f), u16(0x63),
                u8(0x65), u8(0x66), u8(0x69), u8(0x6d))
            0x180000 -> MticValues.Conversation(u16(0x51), u8(0x53), u8(0x54), u16(0x59), u16(0x5b))
            0x190000 -> MticValues.ConversationDaily(u16(0x51), u16(0x53), u16(0x55), u16(0x5b),
                u16(0x61), u16(0x63), u32(0x65), u32(0x6d))
            0x220000 -> MticValues.Stem(u16(0x52), u16(0x54), u16(0x5a), u16(0x5c), getInt(0x70))
            0x230000 -> MticValues.Swipe(u16(0x52), u16(0x54), u16(0x5a), u16(0x5c), i16(0x5e),
                i16(0x60), i16(0x68), u32(0x75))
            else -> null
        }
}
