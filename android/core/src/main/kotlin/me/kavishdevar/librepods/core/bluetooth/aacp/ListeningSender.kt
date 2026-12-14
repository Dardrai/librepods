/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.serialization.Serializable

/** Sender observations only. An absent value means no usable evidence for this mark. */
@Serializable
data class ListeningSenderEvidence(
    val gapUs: Long? = null,
    val gapAgeMs: Long? = null,
    val expiredUnitsDelta: Long? = null,
    val expiredWindowMs: Long? = null,
)

/** In-memory stream key and counters. All times use Android elapsed realtime. */
class ListeningSenderSample(
    val stream: Any,
    val elapsedMs: Long,
    val gapEndUs: Long? = null,
    val gapUs: Long? = null,
    val expiredUnits: Long? = null,
)

/** Serialized by MticPlayback. The first receipt after a discontinuity starts a fresh baseline. */
internal class ListeningSenderWindow {
    private val samples = ArrayDeque<ListeningSenderSample>()
    private var continuousSinceMs = 0L

    fun clear() = samples.clear()

    fun observe(sample: ListeningSenderSample?) {
        if (sample == null || sample.elapsedMs < 0) return clear()
        val last = samples.lastOrNull()
        if (last != null && !continuous(last, sample)) clear()
        if (samples.isEmpty()) continuousSinceMs = sample.elapsedMs
        while (samples.size >= 40 || samples.isNotEmpty() && sample.elapsedMs - samples.first().elapsedMs > WINDOW_MS) {
            samples.removeFirst()
        }
        samples.addLast(sample)
    }

    private fun continuous(last: ListeningSenderSample, next: ListeningSenderSample): Boolean {
        if (last.stream != next.stream || next.elapsedMs - last.elapsedMs !in 0..MAX_AGE_MS) return false
        val previous = last.expiredUnits
        val current = next.expiredUnits
        return if (previous == null || current == null) previous == current else current >= previous
    }

    fun at(elapsedMs: Long): ListeningSenderEvidence? {
        val last = samples.lastOrNull() ?: return null
        if (elapsedMs - last.elapsedMs !in 0..MAX_AGE_MS) return null
        val first = samples.firstOrNull { elapsedMs - it.elapsedMs <= WINDOW_MS } ?: return null
        val span = last.elapsedMs - first.elapsedMs
        val delta = first.expiredUnits?.let { baseline -> last.expiredUnits?.minus(baseline) }?.takeIf { span > 0 }
        // A gap can precede the first poll still in the ring. Only the counter delta needs that poll.
        val since = maxOf(continuousSinceMs, elapsedMs - WINDOW_MS)
        val peak = samples.asSequence().filter { it.hasGapSince(since) }
            .maxWithOrNull(compareBy<ListeningSenderSample> { it.gapUs }.thenBy { it.gapEndUs })
        if (peak == null && delta == null) return null
        return ListeningSenderEvidence(peak?.gapUs, peak?.gapEndUs?.let { elapsedMs - it / 1000 },
            delta, span.takeIf { delta != null })
    }

    private fun ListeningSenderSample.hasGapSince(fromMs: Long): Boolean {
        val duration = gapUs ?: return false
        val end = gapEndUs ?: return false
        return duration >= 15_000 && end >= duration && end / 1000 <= elapsedMs && (end - duration) / 1000 >= fromMs
    }

    private companion object {
        const val WINDOW_MS = 3_000L
        const val MAX_AGE_MS = 500L
    }
}
