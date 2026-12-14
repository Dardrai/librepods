/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.att.types

import java.time.Instant
import java.time.ZoneOffset

/** Local observations for one physical 9B47 pair. No audiogram or calibration authority. */
data class EarFaultHistory(val timestamp: Long, val streaks: List<Int>) {
    init {
        require(timestamp > 0 && streaks.size == 8 && streaks.all { it in 0..3 })
    }

    // Same physical order as result bits 7..14. Never re-index by primary role.
    val rearVent get() = streaks[3]
    internal fun blocks(limit: Int) = listOf(0, 1, 2, 4, 7).any { streaks[it] >= limit }
    internal fun bothExternalMics(limit: Int) = streaks[5] >= limit && streaks[6] >= limit
}

enum class VentSelection { NORMAL, LEFT, RIGHT, BOTH, INSUFFICIENT, BLOCKED }

data class HearingDiagnosticHistory(val updates: Int, val left: EarFaultHistory, val right: EarFaultHistory) {
    init {
        require(updates in 1..3 && (left.streaks + right.streaks).all { it <= updates })
    }

    /** Mirrors the fresh-manager decision, separate from the request for another measurement. */
    val estimate: VentSelection get() {
        val threshold = if (updates == 3) 3 else 1
        val blocked = left.blocks(threshold) || right.blocks(threshold) ||
            (left.bothExternalMics(threshold) && right.bothExternalMics(threshold))
        return when {
            blocked && updates < 3 -> VentSelection.INSUFFICIENT
            blocked -> VentSelection.BLOCKED
            left.rearVent >= threshold && right.rearVent >= threshold -> VentSelection.BOTH
            left.rearVent >= threshold -> VentSelection.LEFT
            right.rearVent >= threshold -> VentSelection.RIGHT
            else -> VentSelection.NORMAL
        }
    }

    val needsRetest get() = updates < 3 || (left.streaks + right.streaks).any { it in 1..2 }

    companion object {
        /** A repeated read cannot advance counts. Reject inconsistent records as a whole. */
        fun observe(
            previous: HearingDiagnosticHistory?,
            record: SavedHearingDiagnostics,
            now: Instant,
        ): HearingDiagnosticHistory? {
            val oldest = now.atZone(ZoneOffset.UTC).minusMonths(12).toEpochSecond()
            fun next(ear: SavedEarMeasurement, last: EarFaultHistory?): EarFaultHistory? {
                val stamp = ear.timestamp.toLong()
                if (!ear.completed || ear.generalStatus !in 0..1 || ear.componentFlags == null ||
                    stamp <= 0 || stamp !in oldest..now.epochSecond) return null
                fun flagged(i: Int) = (ear.rawResult and (1u shl (7 + i))) != 0u
                if (last != null) {
                    if (stamp < last.timestamp) return null
                    if (stamp == last.timestamp)
                        return last.takeIf { (0..7).all { i -> flagged(i) == (last.streaks[i] > 0) } }
                }
                // On 9B47 status 1 may reuse old flags even after completion.
                if (ear.measurementStatus != 0) return null
                return EarFaultHistory(stamp, List(8) { i ->
                    if (flagged(i)) minOf(3, (last?.streaks?.get(i) ?: 0) + 1) else 0
                })
            }
            val left = next(record.left, previous?.left) ?: return null
            val right = next(record.right, previous?.right) ?: return null
            if (previous != null && left == previous.left && right == previous.right) return previous
            return HearingDiagnosticHistory(minOf(3, (previous?.updates ?: 0) + 1), left, right)
        }
    }
}
