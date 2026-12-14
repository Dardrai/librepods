/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

enum class RoomLevel { LOW, MODERATE, HIGH }

/** Reconstructed HearingTest room noise estimate. Feed every fresh report in order,
 * including reports received between UI samples. A level says nothing about fit. */
internal class SplRoom {
    var spectrumDb: List<Double> = emptyList()
        private set
    var level: RoomLevel? = null
        private set

    // Keep the four fractions independent, even when both input levels cross a limit.
    // The running Double sum can round differently from an integer count at a boundary.
    private class History {
        private val flags = IntArray(WINDOW) { 1 }
        var fraction = 1.0
            private set

        fun push(index: Int, above: Boolean) {
            val flag = if (above) 1 else 0
            fraction += (flag - flags[index]).toDouble() / WINDOW
            flags[index] = flag
        }

        fun reset() {
            flags.fill(1)
            fraction = 1.0
        }
    }

    private val instantHigh = History()
    private val steadyHigh = History()
    private val instantModerate = History()
    private val steadyModerate = History()
    private var cursor = 0
    private var samples = 0
    private var startedAt = 0L
    private var state = RoomLevel.HIGH
    private var age = 1

    fun reset() {
        instantHigh.reset()
        steadyHigh.reset()
        instantModerate.reset()
        steadyModerate.reset()
        cursor = 0
        samples = 0
        state = RoomLevel.HIGH
        age = 1
        level = null
        spectrumDb = emptyList()
    }

    fun update(bandsDb: List<Double>, instantaneousDbA: Double, stationaryDbA: Double, now: Long) {
        if (bandsDb.size != 8 || bandsDb.any { !it.isFinite() } ||
            !instantaneousDbA.isFinite() || !stationaryDbA.isFinite()) return reset()

        // Interpolate in log space. The last point repeats the eighth band.
        val previous = spectrumDb
        spectrumDb = List(16) { i ->
            val current = (bandsDb[i / 2] + bandsDb[minOf((i + 1) / 2, 7)]) * 0.5
            0.05 * previous.getOrElse(i) { 0.0 } + 0.95 * current
        }

        instantHigh.push(cursor, instantaneousDbA > 33)
        steadyHigh.push(cursor, stationaryDbA > 33)
        instantModerate.push(cursor, instantaneousDbA > 25)
        steadyModerate.push(cursor, stationaryDbA > 23)
        cursor = (cursor + 1) % WINDOW

        val upper = if (state == RoomLevel.HIGH) 0.40 else 0.50
        val lower = if (state == RoomLevel.LOW) 0.50 else 0.40
        val candidate = when {
            instantHigh.fraction > upper || steadyHigh.fraction > upper -> RoomLevel.HIGH
            instantModerate.fraction > lower || steadyModerate.fraction > lower -> RoomLevel.MODERATE
            else -> RoomLevel.LOW
        }
        // Minimum age applies to the current level. A new candidate can win in one update.
        if (age < MIN_AGE) age++
        if (age >= MIN_AGE && state != candidate) {
            state = candidate
            age = 0
        }

        // Also require a full observed window before displaying a result on Android.
        if (samples == 0) startedAt = now
        if (samples < WINDOW) samples++
        level = state.takeIf { samples == WINDOW && now - startedAt >= WARMUP_MS }
    }

    private companion object {
        const val WINDOW = 50
        const val MIN_AGE = 30
        const val WARMUP_MS = 3_500L
    }
}
