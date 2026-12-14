/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.util.Base64
import kotlinx.serialization.json.Json

/** Versioned, bounded export of complete collected records. No Bluetooth address or device name is added. */
object MticDiagnosticsExport {
    fun encode(state: MticDiagnosticsState): String {
        require(state.reports.size <= MticDiagnosticLimits.MAX_REPORTS && state.assets.size <= MticDiagnosticLimits.MAX_ASSETS &&
            state.assets.sumOf { it.asset.retainedBytes } <= MticDiagnosticLimits.MAX_ARCHIVE_BYTES)
        require(state.marks.size <= MticDiagnosticLimits.MAX_MARKS)
        return buildString {
            append("{\"format\":\"librepods-mtic-diagnostics\",\"version\":2,")
            append("\"rawEncoding\":\"base64\",\"captureEnabled\":${state.enabled},")
            append("\"completionStage\":\"locally-validated\",\"timestampSource\":\"host-wall-clock\",")
            append("\"retainedBytes\":${state.retainedBytes},\"evictedAssets\":${state.evictedAssets},")
            append("\"interpretation\":")
            quoted("9B47 reports can be cached. Nearby Android A2DP events are timing hints only. Raw fields may include identifiers. For stream 2 codec 3 at 48 kHz, raw73 counts timing corrections in 10-100, 110-200, 210-400, 410-800 and 810+ ms bins. Counters can wrap. Other arrays have unverified meanings. Zero or missing data cannot establish loss or latency. Listener taps can lag audio. elapsedMs uses Android elapsed realtime and offsetMs is relative to the observed A2DP start. Sender gaps describe host submissions only.")
            append(",\"reports\":").append(Json.encodeToString(state.reports))
            append(",\"marks\":").append(Json.encodeToString(state.marks))
            append(",\"assets\":[")
            state.assets.forEachIndexed { index, archived ->
                if (index > 0) append(',')
                asset(archived)
            }
            append("]}")
        }.also {
            check(it.toByteArray(Charsets.UTF_8).size <= MticDiagnosticLimits.MAX_EXPORT_BYTES) { "Diagnostic export exceeds limit" }
        }
    }

    private fun StringBuilder.asset(archived: ArchivedMticAsset) {
        val value = archived.asset
        append("{\"connectionGeneration\":${archived.connectionGeneration},\"retired\":${archived.retired},")
        append("\"sessionId\":"); quoted(value.sessionId)
        append(",\"sequence\":${value.sequence},\"routeGeneration\":${value.routeGeneration},")
        append("\"endpointId\":${value.endpointId},\"peerModel\":"); quoted(value.peerModel)
        append(",\"activeFirmware\":"); quoted(value.activeFirmware)
        append(",\"protocolVersion\":${value.protocolVersion},\"assetId\":${value.assetId},\"assetSize\":${value.assetSize},")
        append("\"assetVersion\":[${value.assetVersion.joinToString(",")}],")
        append("\"offeredAtMillis\":${value.offeredAtMillis},\"completedAtMillis\":${value.completedAtMillis},")
        append("\"descriptorCount\":${value.descriptorCount},\"omittedRows\":${value.omittedRows},")
        append("\"globalMetadataOmitted\":${value.globalMetadataOmitted},\"announcement\":"); binary(value.announcementBytes)
        append(",\"header\":"); binary(value.headerBytes)
        append(",\"globalMetadata\":"); binary(value.globalMetadataBytes)
        append(",\"rows\":[")
        value.rows.forEachIndexed { index, record ->
            if (index > 0) append(',')
            row(value, record)
        }
        append("]}")
    }

    private fun StringBuilder.row(asset: MticDiagnosticAsset, value: MticDiagnosticRow) {
        append("{\"index\":${value.index},\"tag\":${value.tag.toLong() and 0xffff_ffffL},")
        append("\"metadataOffset\":${value.metadataOffset},\"metadataLength\":${value.metadataLength},")
        append("\"payloadOffset\":${value.payloadOffset},\"payloadLength\":${value.payloadLength},\"descriptor\":")
        binary(value.descriptorBytes)
        append(",\"metadata\":"); binary(value.metadataBytes)
        append(",\"payload\":"); binary(value.payloadBytes)
        append(",\"omissions\":[")
        value.omissions.forEachIndexed { index, omission ->
            if (index > 0) append(',')
            quoted(omission.name)
        }
        append(']')
        value.identity?.let {
            append(",\"model\":"); quoted(it.model)
            append(",\"nativeEvent\":${it.event.toLong() and 0xffff_ffffL},\"nativeMetric\":${it.metric},\"nativeVersion\":${it.version}")
        }
        asset.audioQuality(value)?.let {
            append(",\"audioQuality9B47\":").append(Json.encodeToString(it))
        }
        append('}')
    }

    private fun StringBuilder.binary(bytes: ByteArray?) = quoted(bytes?.let { Base64.getEncoder().encodeToString(it) })

    private fun StringBuilder.quoted(value: String?) {
        if (value == null) { append("null"); return }
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 32) append("\\u${char.code.toString(16).padStart(4, '0')}") else append(char)
            }
        }
        append('"')
    }
}
