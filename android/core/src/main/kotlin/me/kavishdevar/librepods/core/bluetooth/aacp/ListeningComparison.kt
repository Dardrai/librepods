/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

/** Two full-stream summaries. Even a unique nearby offer may be a cached report. */
data class ListeningRun(val id: Long, val clean: Boolean, val audio: MticValues.Audio)
data class ListeningComparison(val latest: ListeningRun, val reference: ListeningRun?)

fun MticDiagnosticsState.listeningComparison(): ListeningComparison? {
    val latest = marks.lastOrNull()?.listeningId ?: return null
    val candidates = reports.filter { it.nearbyPlayback?.listeningId != null }
        .groupBy { it.nearbyPlayback?.listeningId }
    val groups = marks.groupBy { it.listeningId }
    fun match(id: Long): Pair<MticHistoryEntry, ListeningRun>? {
        val entry = candidates[id]?.singleOrNull() ?: return null
        if (!entry.currentBudReport) return null
        val audio = entry.report.values as? MticValues.Audio ?: return null
        if (!audio.timingLayout || audio.durationRaw <= 0) return null
        val clean = groups.getValue(id).all { it.kind == ListeningKind.CLEAN }
        return entry to ListeningRun(id, clean, audio)
    }
    val (current, run) = match(latest) ?: return null
    val reference = groups.keys.reversed().firstNotNullOfOrNull { id ->
        val (other, prior) = match(id) ?: return@firstNotNullOfOrNull null
        prior.takeIf { prior.clean != run.clean && current.comparableSource(other) &&
            current.nearbyPlayback?.primary == other.nearbyPlayback?.primary }
    }
    return ListeningComparison(run, reference)
}
