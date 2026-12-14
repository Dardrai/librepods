/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

/** Snapshots come from the control channel, independently of Android's volume cache. */
internal data class VolumeProof(
    val generation: Long, val serial: Long, val confirmedMs: Long, val level: Int,
    val request: Int, val accepted: Int, val label: Int, val pending: Boolean,
) {
    companion object {
        fun parse(fields: LongArray?): VolumeProof? {
            if (fields == null || fields.size != 8 || fields[0] <= 0 ||
                fields[1] < 0 || fields[2] < 0 || (3..5).any { fields[it] !in -1L..127L } ||
                fields[6] !in -1L..15L || fields[7] !in 0L..1L) return null
            return VolumeProof(fields[0], fields[1], fields[2], fields[3].toInt(),
                fields[4].toInt(), fields[5].toInt(), fields[6].toInt(), fields[7] == 1L)
        }
    }
}

/** One sealed transaction. Only the original value can raise the volume.
 * An independently observed user change always wins, even on cancellation. */
internal class ExactVolumeRoundTrip private constructor(
    private val base: VolumeProof, val target: Int, started: Long,
) {
    companion object {
        const val SETTING = 2
        const val HOLDING = 3
        const val RESTORING = 4
        const val VERIFIED = 5
        const val BLOCKED = 6
        const val CHANGED = 7
        const val UNKNOWN = 8
        const val RESTORED_ONLY = 9
        private const val ACK_MS = 1400L
        fun begin(base: VolumeProof, target: Int, now: Long): ExactVolumeRoundTrip? {
            if (base.generation <= 0 || base.serial <= 0 || base.confirmedMs <= 0 ||
                now - base.confirmedMs !in 250L..300_000L || base.pending ||
                base.level !in 2..127 || target !in 1 until base.level) return null
            return ExactVolumeRoundTrip(base, target, now)
        }
    }

    var phase = SETTING
        private set
    val active get() = phase in SETTING..RESTORING
    private var setReply = -1
    private var restoreReply = -1
    private var deadline = started + ACK_MS
    private var issued = started
    fun result() = longArrayOf(phase.toLong(), base.level.toLong(), target.toLong(),
        setReply.toLong(), restoreReply.toLong())

    fun abandon() {
        if (active) phase = CHANGED
    }

    /** Returns the one compensating write, or null. Polling never repeats a write. */
    fun observe(p: VolumeProof, now: Long, cancel: Boolean): Int? {
        if (!active) return null
        val restoring = phase == RESTORING
        val wanted = if (restoring) base.level else target
        val expected = base.serial + if (restoring) 2 else 1
        if (p.generation != base.generation || p.serial !in expected-1..expected ||
            (p.serial == expected && (p.request != wanted || p.label !in 0..15))) {
            abandon()
            return null
        }
        if (p.serial != expected) {
            // Posting a command does not prove that the control channel sent it.
            if (now >= deadline) phase = UNKNOWN
            return null
        }
        if (phase == HOLDING) {
            if (p.level != target || p.accepted != target || p.pending) {
                abandon()
                return null
            }
            if (!cancel && now < deadline) return null
        } else {
            if (p.pending && now < deadline) return null
            val confirmed = !p.pending && p.level in 0..127 && p.accepted == p.level &&
                p.confirmedMs in issued..minOf(now, deadline)
            if (restoring) {
                if (confirmed) restoreReply = p.accepted
                phase = when {
                    restoreReply != base.level -> UNKNOWN
                    setReply == target -> VERIFIED
                    else -> RESTORED_ONLY
                }
                return null
            }
            if (confirmed) setReply = p.accepted
            if (setReply == target && !cancel) {
                phase = HOLDING
                deadline = now + 350
                return null
            }
        }
        // Even a lost or rounded reply may mean the temporary level was applied.
        // Restore only after witnessing our exact request on this same unmodified link.
        phase = RESTORING
        issued = now
        deadline = now + ACK_MS
        return base.level
    }
}
