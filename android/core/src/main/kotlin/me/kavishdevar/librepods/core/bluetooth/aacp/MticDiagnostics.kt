/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.core.devices.AppleState

/** Limits apply to diagnostic copies only. The existing one-MiB UARP transfer limit is unchanged. */
object MticDiagnosticLimits {
    const val MAX_METADATA_BYTES = 4 * 1024
    const val MAX_PAYLOAD_BYTES = 64 * 1024
    const val MAX_ASSET_BYTES = 128 * 1024
    const val MAX_ROWS = 64
    const val MAX_ARCHIVE_BYTES = 1024 * 1024
    const val MAX_ASSETS = 16
    const val MAX_REPORTS = 64
    const val MAX_MARKS = 64
    const val MAX_EXPORT_BYTES = 4 * 1024 * 1024
}

enum class MticOmission { METADATA_LIMIT, PAYLOAD_LIMIT, ASSET_LIMIT }

/** Bytes are owned by the collector, never exposed as mutable arrays outside the core module. */
@ConsistentCopyVisibility
data class MticDiagnosticRow internal constructor(
    val index: Int,
    val tag: Int,
    val metadataOffset: Int,
    val metadataLength: Int,
    val payloadOffset: Int,
    val payloadLength: Int,
    internal val descriptorBytes: ByteArray,
    internal val metadataBytes: ByteArray?,
    internal val payloadBytes: ByteArray?,
    val omissions: Set<MticOmission>,
) {
    val identity: MticNativeIdentity? get() = metadataBytes?.let { MticNativeIdentity.parse(it) }
    val retainedBytes: Int get() = descriptorBytes.size + (metadataBytes?.size ?: 0) + (payloadBytes?.size ?: 0)
}

data class MticNativeIdentity(val model: String, val event: Int) {
    val metric: Int get() = event ushr 16
    val version: Int get() = event and 0xffff

    companion object {
        private const val MODEL_TAG = 0x20158200
        private const val EVENT_TAG = 0x20158201

        /** The reviewed metadata has exactly a five-byte model and a four-byte native type/version. */
        fun parse(bytes: ByteArray): MticNativeIdentity? {
            if (bytes.size != 25) return null
            val data = ByteBuffer.wrap(bytes)
            val first = field(data) ?: return null
            val second = field(data) ?: return null
            if (first.first == second.first || data.hasRemaining()) return null
            val model = if (first.first == MODEL_TAG) first.second else second.second
            if (model[0] != 'A'.code.toByte() || model.drop(1).any { it.toInt() !in 48..57 }) return null
            val event = if (first.first == EVENT_TAG) first.second else second.second
            return MticNativeIdentity(model.toString(Charsets.US_ASCII), ByteBuffer.wrap(event).int)
        }

        private fun field(data: ByteBuffer): Pair<Int, ByteArray>? {
            if (data.remaining() < 8) return null
            val type = data.int
            val expected = when (type) { MODEL_TAG -> 5; EVENT_TAG -> 4; else -> return null }
            if (data.int != expected || data.remaining() < expected) return null
            return type to ByteArray(expected).also(data::get)
        }
    }
}

/** A fully validated asset; rows omitted by a diagnostic cap do not change transfer success. */
@ConsistentCopyVisibility
data class MticDiagnosticAsset internal constructor(
    val captureToken: Long,
    val sessionId: String,
    val sequence: Long,
    val routeGeneration: Long,
    val endpointId: Int,
    val peerModel: String?,
    val activeFirmware: String?,
    val protocolVersion: Int,
    val assetId: Int,
    val assetSize: Int,
    val assetVersion: List<Long>,
    val offeredAtMillis: Long,
    val completedAtMillis: Long,
    val descriptorCount: Int,
    val rows: List<MticDiagnosticRow>,
    val omittedRows: Int,
    val globalMetadataOmitted: Boolean,
    internal val announcementBytes: ByteArray,
    internal val headerBytes: ByteArray,
    internal val globalMetadataBytes: ByteArray?,
) {
    val retainedBytes: Int get() = announcementBytes.size + headerBytes.size +
        (globalMetadataBytes?.size ?: 0) + rows.sumOf { it.retainedBytes }
    fun report(row: MticDiagnosticRow) = MticReportParser.parse(row, peerModel, activeFirmware, assetVersion)
    fun audioQuality(row: MticDiagnosticRow) = report(row)?.values as? MticValues.Audio
    val audioRecordCount: Int get() = rows.count { audioQuality(it) != null }
}

data class ArchivedMticAsset(val connectionGeneration: Long, val asset: MticDiagnosticAsset, val retired: Boolean = false)

data class MticDiagnosticsState(
    val enabled: Boolean = false,
    val assets: List<ArchivedMticAsset> = emptyList(),
    val retainedBytes: Int = 0,
    val evictedAssets: Long = 0,
    val reports: List<MticHistoryEntry> = emptyList(),
    val marks: List<ListeningMark> = emptyList(),
) {
    val audioRecordCount: Int get() = reports.count { it.report.values is MticValues.Audio }
    val rowCount: Int get() = assets.sumOf { it.asset.rows.size }

    internal fun contains(asset: MticDiagnosticAsset) =
        assets.any { it.asset.sessionId == asset.sessionId && it.asset.sequence == asset.sequence } ||
            reports.any { it.sessionId == asset.sessionId && it.sequence == asset.sequence }
}

/** Explicit opt-in, memory-only ring. Manual export is the only persistence path. */
class MticDiagnosticsArchive {
    private val mutableState = MutableStateFlow(MticDiagnosticsState())
    val state = mutableState.asStateFlow()
    internal val playback = MticPlayback()
    val listening = playback.state
    private var token = 0L
    private var retiredThrough = 0L
    private var lastMatchedId: Long? = null

    val isEnabled: Boolean get() = mutableState.value.enabled
    val captureToken: Long? @Synchronized get() = token.takeIf { isEnabled }

    @Synchronized internal fun observePlayback(state: AppleState, playing: Boolean?, atMillis: Long,
        elapsedMs: Long = atMillis, expectedToken: Long? = captureToken) {
        if (!isEnabled || expectedToken != token || state.controlSession in 1..retiredThrough) return
        playback.observe(token, state, playing, atMillis, elapsedMs)
    }

    /** Invalidate pending copies even when the new root reuses the control connection and route IDs. */
    @Synchronized internal fun routeChanged() {
        playback.clear()
        if (!isEnabled) return
        token++
        val prior = state.value
        mutableState.value = prior.copy(reports = prior.reports.map {
            if (it.retired || it.previousRoute) it else it.copy(previousRoute = true)
        })
    }

    fun observeSender(expectedId: Long, sample: ListeningSenderSample?) = playback.observeSender(expectedId, sample)

    @Synchronized fun markListening(expectedId: Long, kind: ListeningKind,
        atMillis: Long = System.currentTimeMillis(), elapsedMs: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
        val prior = state.value
        if (!prior.enabled) return false
        val mark = playback.mark(expectedId, kind, atMillis, elapsedMs) ?: return false
        mutableState.value = prior.copy(marks = (prior.marks + mark).takeLast(MticDiagnosticLimits.MAX_MARKS))
        return true
    }

    @Synchronized fun setEnabled(enabled: Boolean) {
        if (enabled == isEnabled) return
        playback.clear()
        token++
        mutableState.value = MticDiagnosticsState(enabled = enabled)
    }

    @Synchronized fun clear() {
        playback.clear()
        token++
        mutableState.value = MticDiagnosticsState(enabled = isEnabled)
    }

    /** Call within the current-socket publication guard, using that accepted control session. */
    @Synchronized fun retain(connectionGeneration: Long, asset: MticDiagnosticAsset): Boolean {
        val prior = mutableState.value
        if (!prior.enabled || asset.captureToken != token || connectionGeneration <= retiredThrough) return false
        if (asset.retainedBytes > MticDiagnosticLimits.MAX_ASSET_BYTES || asset.rows.size > MticDiagnosticLimits.MAX_ROWS) return false
        if (prior.contains(asset)) return false
        val kept = prior.assets.toMutableList()
        var bytes = prior.retainedBytes
        var evicted = prior.evictedAssets
        while (kept.isNotEmpty() && (kept.size >= MticDiagnosticLimits.MAX_ASSETS ||
                bytes + asset.retainedBytes > MticDiagnosticLimits.MAX_ARCHIVE_BYTES)) {
            bytes -= kept.removeAt(0).asset.retainedBytes
            evicted++
        }
        kept += ArchivedMticAsset(connectionGeneration, asset)
        // Validate the entire offer once, not once per audio row under the transport lock.
        val interval = nearbyPlayback(connectionGeneration, asset)
        val entries = asset.rows.mapNotNull { row ->
            val report = asset.report(row) ?: return@mapNotNull null
            val nearby = interval?.takeIf { it.matchesDuration(report.values) }
            MticHistoryEntry(connectionGeneration, asset.routeGeneration, asset.sessionId, asset.sequence,
                row.index, asset.offeredAtMillis, report, nearby)
        }
        mutableState.value = prior.copy(assets = kept.toList(), retainedBytes = bytes + asset.retainedBytes,
            evictedAssets = evicted, reports = appendReports(prior.reports, entries))
        return true
    }

    private fun appendReports(previous: List<MticHistoryEntry>, entries: List<MticHistoryEntry>): List<MticHistoryEntry> {
        val first = entries.firstOrNull() ?: return previous
        // The case and buds can finish in a different order from their offers. Sequence numbers
        // advance only within one UARP session and the rows in a single offer stay together.
        val later = previous.indexOfFirst { it.sessionId == first.sessionId && it.sequence > first.sequence }
        val ordered = if (later < 0) previous + entries else previous.take(later) + entries + previous.drop(later)
        val retained = ordered.takeLast(MticDiagnosticLimits.MAX_REPORTS)
        // Only the last stopped interval is eligible. A second offer makes both associations
        // ambiguous, even after the first row is evicted. Keep both reports and all listener taps.
        val id = entries.firstNotNullOfOrNull { it.nearbyPlayback?.listeningId } ?: return retained
        if (id == lastMatchedId) return retained.map {
            if (it.nearbyPlayback?.listeningId == id) it.copy(nearbyPlayback = null) else it
        }
        lastMatchedId = id
        return retained
    }

    private fun nearbyPlayback(generation: Long, asset: MticDiagnosticAsset): MticPlaybackInterval? {
        val interval = playback.interval(generation, asset) ?: return null
        if (asset.endpointId != 0 || asset.omittedRows != 0 || asset.globalMetadataOmitted) return null
        if (asset.rows.any { it.omissions.isNotEmpty() || it.identity == null }) return null
        if (asset.rows.count { it.identity?.metric == 0x11 } != 1) return null
        return interval
    }

    private fun MticPlaybackInterval.matchesDuration(audio: MticValues): Boolean {
        if (audio !is MticValues.Audio || !audio.timingLayout || audio.durationRaw == 0) return false
        // In three captured intervals the duration word tracked seconds, rounded up.
        return kotlin.math.abs(audio.durationRaw * 1000L - (stoppedAtMillis - startedAtMillis)) <= 1500
    }

    /** Keep completed history for review; reject delayed publication from retired generations. */
    @Synchronized fun retireSession(connectionGeneration: Long) {
        if (connectionGeneration <= retiredThrough) return
        if ((listening.value?.connectionGeneration ?: 0L) <= connectionGeneration) playback.clear()
        retiredThrough = connectionGeneration
        val prior = mutableState.value
        mutableState.value = prior.copy(reports = prior.reports.map {
            if (it.connectionGeneration <= retiredThrough) it.copy(retired = true) else it
        }, assets = prior.assets.map {
            if (it.connectionGeneration <= retiredThrough) it.copy(retired = true) else it
        })
    }

    fun exportJson(): String = MticDiagnosticsExport.encode(state.value)
}
