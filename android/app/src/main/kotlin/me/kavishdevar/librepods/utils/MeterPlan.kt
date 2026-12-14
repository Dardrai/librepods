/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlinx.coroutines.delay
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterFeed
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterReading
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CustomEq
import me.kavishdevar.librepods.core.devices.AppleState

/** Private relative-response comparison. A code is not an acoustic level. */
internal object MeterPlan {
    const val RATE = 48_000
    const val PERIOD = RATE * 4
    const val CHUNK = RATE / 100
    // Include routing, volume and ATT waits in the same silent prefix on both fresh tracks.
    const val BLIND_LEAD_IN = RATE * 3

    fun leadInWriteFrames(queued: Int) = (BLIND_LEAD_IN - queued).coerceIn(0, CHUNK)

    // Reserve at least one write of headroom to start the scheduled quiet block.
    fun blindReady(queued: Int, played: Int, underruns: Int) =
        queued == BLIND_LEAD_IN && played in 0..(BLIND_LEAD_IN - CHUNK) && underruns == 0

    // AudioTrack can accept part of a write. Silence and tone blocks must both
    // end at the exact boundary, even when the last write was short.
    fun writeFrames(position: Int, available: Int): Int =
        minOf(CHUNK, available, PERIOD - position % PERIOD)

    enum class Pattern(
        private val frequencies: IntArray,
        private val gains: IntArray,
        private val levels: IntArray = intArrayOf(9, 12),
    ) {
        STANDARD(
            intArrayOf(0, 1000, 0, 4000, 0, 0, 4000, 0, 1000, 0),
            intArrayOf(0, -42, 0, -42, 0, 0, -42, 0, -42, 0),
        ),
        EIGHT(
            intArrayOf(0, 8000, 0, 8000, 0, 0, 8000, 0, 8000, 0),
            intArrayOf(0, -42, 0, -48, 0, 0, -48, 0, -42, 0),
        ),
        MODE(
            intArrayOf(0, 8000, 0, 0, 8000, 0),
            intArrayOf(0, -60, 0, 0, -60, 0),
            intArrayOf(9, 9),
        );

        val blocksPerHalf = frequencies.size / 2
        val frames = PERIOD * blocksPerHalf
        fun hz(block: Int) = frequencies[block]
        fun db(block: Int) = gains[block]
        fun level(half: Int) = levels[half]
    }

    enum class Answer(val label: String) {
        FIRST("First"), SECOND("Second"), SAME("Same loudness"), UNSURE("Couldn’t tell"),
        MISSED("I missed one or both tones"),
    }

    // Sample existing reports only. A missing report must never inherit the UI's flat default.
    fun reportedEq(state: AppleState, session: Long): CustomEq? = state.customEq.takeIf {
        session > 0 && state.controlSession == session && state.customEqReported && state.requestedCustomEq == null
    }

    // Keep only the relevant marker. A speech event may have ended by the second snapshot.
    fun quietMarker(state: AppleState, session: Long): Long? =
        state.conversationAwarenessSequence.takeIf {
            session > 0 && state.controlSession == session && state.conversationAwarenessState !in 1..3
        }

    // Draw once per series. Revealing even the first order would give away the second.
    class BlindTrials private constructor(
        val pair: String,
        private val initialHalf: Int,
        private val trials: List<Trial>,
    ) {
        constructor(pair: String, first: Int = kotlin.random.Random.nextInt(2)) :
            this(pair, first, emptyList()) { require(first in 0..1) }

        class Trial(val session: Long, val modeHalf: Int, val csv: String,
                    val before: CustomEq?, val after: CustomEq?, val primaryRole: Int?,
                    val quiet: Boolean, val answer: Answer? = null) {
            fun answered(choice: Answer) = Trial(session, modeHalf, csv, before, after, primaryRole, quiet, choice)

            fun eqSummary() = when {
                before == null || after == null -> "Custom EQ · Couldn’t verify both readings"
                before != after -> "Custom EQ · Settings changed during this trial"
                !before.isEnabled() -> "Custom EQ · Reported off"
                else -> "Custom EQ · Reported on · Low ${before.low}, mid ${before.mid}, high ${before.high}"
            }

            fun louder() = when (answer) {
                Answer.FIRST, Answer.SECOND ->
                    if ((answer == Answer.FIRST) == (modeHalf == 0)) "Test mode" else "Ordinary playback"
                else -> checkNotNull(answer).label
            }
        }

        val awaitingAnswer get() = trials.isNotEmpty() && trials.last().answer == null
        val revealed get() = trials.takeIf { it.size == 2 && !awaitingAnswer }
        val interpretation: String? get() {
            val results = revealed ?: return null
            val (a, b) = results
            return when {
                results.any { it.answer == Answer.MISSED || it.answer == Answer.UNSURE } ->
                    "Inconclusive. Both tones need to be heard and compared in each trial."
                results.any { !it.quiet } ->
                    "Inconclusive. Conversation Awareness may have affected playback."
                results.any { it.before == null || it.after == null } ->
                    "Custom EQ couldn’t be verified across both trials. The cause of any difference is uncertain."
                results.any { it.before != it.after } ->
                    "Custom EQ changed during a trial."
                a.before != b.before ->
                    "Custom EQ differed between trials."
                a.answer == Answer.SAME && b.answer == Answer.SAME ->
                    "Both pairs sounded alike. That doesn’t establish equal output levels."
                a.answer == Answer.SAME || b.answer == Answer.SAME ->
                    "Only one trial had a louder tone. There’s no repeatable preference."
                a.answer == b.answer ->
                    "You chose the ${checkNotNull(a.answer).label.lowercase()} tone both times, even when the mode order changed."
                else -> "${a.louder()} sounded louder in both orders. Two choices can’t establish the size of the difference."
            }
        }
        val number get() = if (trials.isEmpty() || trials.first().answer == null) 1 else 2
        fun ready(session: Long) = session > 0 && !awaitingAnswer && trials.size < 2 &&
            trials.none { it.session == session }

        fun modeHalf(session: Long): Int {
            check(ready(session))
            return if (trials.isEmpty()) initialHalf else 1 - initialHalf
        }

        fun finish(session: Long, csv: String, before: CustomEq? = null, after: CustomEq? = null,
                   primaryRole: Int? = null, quiet: Boolean = false): BlindTrials {
            require(csv.isNotBlank())
            val trial = Trial(session, modeHalf(session), csv, before, after, primaryRole, quiet)
            return BlindTrials(pair, initialHalf, trials + trial)
        }

        fun answer(choice: Answer): BlindTrials {
            check(awaitingAnswer)
            val last = trials.last()
            return BlindTrials(pair, initialHalf, trials.dropLast(1) + last.answered(choice))
        }
    }

    fun tone(hz: Int, db: Int = -42): FloatArray {
        require(when (hz) {
            1000, 4000 -> db == -42
            8000 -> db == -42 || db == -48 || db == -60
            else -> false
        })
        val fade = RATE / 20
        val peak = 10.0.pow(db / 20.0)
        val wave = DoubleArray(RATE / hz) { sin(2 * PI * hz * it / RATE) * peak }
        val stereo = FloatArray(PERIOD * 2)
        repeat(PERIOD) { frame ->
            val ramp = minOf(frame, PERIOD - frame - 1, fade).toDouble() / fade
            val v = (wave[frame % wave.size] * ramp).toFloat()
            stereo[frame * 2] = v
            stereo[frame * 2 + 1] = v
        }
        return stereo
    }

    const val ROOM_MS = 6_000

    // Keep playback stopped. Use the same monotonic clock as RTBuddy, with no wall-clock timestamps.
    suspend fun room(feed: MeterFeed, readings: Readings, cue: (String) -> Unit): Boolean {
        fun now() = System.nanoTime() / 1_000_000L
        val start = now()
        var lastCue = -1
        while (true) {
            val elapsed = now() - start
            val batch = feed.drain() ?: return false
            for (reading in batch) readings.addRoom(start, reading)
            if (elapsed >= 3 * ROOM_MS) return readings.roomComplete()
            val second = (elapsed / 1000).toInt()
            if (second != lastCue) {
                lastCue = second
                val stage = when (second / 6) {
                    0 -> "Keep quiet"
                    1 -> "Gently rustle paper at arm’s length"
                    else -> "Stop and stay quiet"
                }
                cue("$stage · ${6 - second % 6} s")
            }
            delay(80)
        }
    }

    class Readings(
        private val source: MeterSource = MeterSource.BANDS,
        private val pattern: Pattern = Pattern.STANDARD,
    ) {
        private val rows = StringBuilder("block,hz,level,ms," +
            if (source == MeterSource.FAST) "fast,flags" else
                (1..8).joinToString(",") { "a$it" } + "," + (1..8).joinToString(",") { "b$it" } +
                    ",processed,external,weighted,transfer,flags,smoothing")
        private val counts = IntArray(pattern.blocksPerHalf * 2)
        // Require samples spanning at least two nominal 5 Hz periods in each
        // 1.1 s window. Two adjacent reports across the midpoint are insufficient.
        private val earliest = IntArray(counts.size * 2) { 4000 }
        private val latest = IntArray(counts.size * 2)
        fun settledHalf(half: Int): Boolean {
            val windows = pattern.blocksPerHalf * 2
            val first = half * windows
            return (first until first + windows).all { latest[it] - earliest[it] >= 400 }
        }
        fun addRoom(start: Long, reading: MeterReading) {
            val elapsed = reading.atMs - start
            if (elapsed !in 0L until 3L * ROOM_MS) return
            append((elapsed / ROOM_MS).toInt(), 0, 0, (elapsed % ROOM_MS).toInt(), reading)
        }
        fun roomComplete() = (0..2).all { counts[it] >= 2 }

        fun add(half: Int, frame: Int, now: Long, reading: MeterReading) {
            // Position at delivery, with the short delay between receipt and polling removed.
            // This does not estimate when the buds sampled the signal.
            val age = now - reading.atMs
            if (age !in 0L..200L) return
            val at = frame - age.toInt() * (RATE / 1000)
            if (at !in 0 until pattern.frames) return
            val block = pattern.blocksPerHalf * half + at / PERIOD
            val ms = (at % PERIOD) / (RATE / 1000)
            if (ms in 1600 until 3800) {
                val window = 2 * block + (ms - 1600) / 1100
                earliest[window] = minOf(earliest[window], ms)
                latest[window] = maxOf(latest[window], ms)
            }
            append(block, pattern.hz(block), pattern.level(half), ms, reading)
        }
        private fun append(block: Int, hz: Int, level: Int, ms: Int, reading: MeterReading) {
            val fast = source == MeterSource.FAST
            check(counts[block] < 8_000 / source.intervalMs)
            check(reading.codes.size == (if (fast) 0 else 16) && reading.extra.size == (if (fast) 2 else 6))
            counts[block]++
            rows.append("\n$block,$hz,$level,$ms,")
            if (!fast) rows.append(reading.codes.joinToString(",")).append(',')
            rows.append(reading.extra.joinToString(","))
        }
        fun csv() = rows.toString()
        fun count() = counts.sum()
    }
}

/** Pixel media indexes and the corresponding absolute volume. Only allow the
 * scheduled progression and restore. A user change invalidates ownership. */
internal class MeterVolume(private val original: VolumeProof) {
    companion object {
        const val BASE = 16
        fun absolute(index: Int) = when (index) {
            9 -> 46
            12 -> 61
            BASE -> 81
            else -> error("Unsupported test level")
        }
    }

    private var confirmed = original
    private var changedAt = 0L
    private var pending = false
    var index = BASE
        private set

    init {
        require(original.generation > 0 && original.serial > 0 && original.confirmedMs > 0 &&
            original.level == absolute(BASE) && !original.pending)
    }

    fun matches(p: VolumeProof?) = !pending && p == confirmed

    fun issue(next: Int, proof: VolumeProof, now: Long) {
        check(matches(proof) && now >= proof.confirmedMs)
        check(index == BASE && next == 9 || index == 9 && next == 12)
        pending = true
        index = next
        changedAt = now
    }

    fun confirm(p: VolumeProof, now: Long): Boolean {
        if (!pending || p.generation != original.generation || p.serial != confirmed.serial + 1 ||
            p.pending || p.request != absolute(index) || p.level != p.request || p.accepted != p.request ||
            p.label !in 0..15 || p.confirmedMs !in changedAt..now) return false
        confirmed = p
        pending = false
        return true
    }

    // An ambiguous reply can still leave Android at our lower setting. Release
    // only our own last request on this link, never an intervening gesture.
    fun canRestore(p: VolumeProof?, current: Int?) = index != BASE && current == index && p != null &&
        (matches(p) || pending && p.generation == original.generation &&
            (p == confirmed || p.serial == confirmed.serial + 1 && p.request == absolute(index)))
}
