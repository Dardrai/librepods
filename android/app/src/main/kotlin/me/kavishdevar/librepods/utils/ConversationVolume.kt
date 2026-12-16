/* Copyright (C) 2026 LibrePods contributors; GPL-3.0-or-later. */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.core.devices.AppleSettings
import kotlin.math.abs

internal fun AppleSettings.validConversationLevels(): Boolean =
    conversationAwarenessVolume in 0f..100f && conversationAwarenessReducedVolume in 0f..conversationAwarenessVolume

/** The app may restore volume only while its own last write still owns it. */
class ConversationVolume {
    var owner: Any? = null
        private set
    var speaking = false
        private set
    private var original: Int? = null
    private var confirmed: Int? = null
    private var requested: Int? = null
    private var pollsLeft = 0
    private var retried = false
    internal val awaitingReadback get() = requested != null
    private var target: Int? = null
    private var overridden = false
    private var stepSize = 1
    var pauseOnly = false
        private set

    fun owns(owner: Any): Boolean = this.owner === owner

    fun begin(current: Int, maximum: Int, percent: Number, relative: Boolean, stage: Int, owner: Any,
        captureActive: Boolean = false, reducedPercent: Number? = null, pauseMusic: Boolean = false): Boolean {
        if (captureActive || stage !in 1..3 || (stage != 1 && (!owns(owner) || !speaking))) return false
        val first = percent.toDouble()
        val second = reducedPercent?.toDouble()
        if (maximum < 0 || current !in 0..maximum || first !in 0.0..100.0 ||
            (second != null && second !in 0.0..100.0)) return false
        if (!owns(owner)) { clear(); this.owner = owner }
        if (!speaking) {
            if (original == null || !matches(current)) {
                original = current
                confirmed = current
                requested = null
                target = null
            }
            overridden = false
            pauseOnly = pauseMusic
        }
        speaking = true
        if (!observe(current, owner)) return true
        val baseline = checkNotNull(original)
        if (pauseOnly) {
            // Finish any previous owned restore, but never duck the paused player.
            transition(current, baseline)
            return true
        }
        val scale = if (relative) baseline else maximum
        fun level(value: Double): Int {
            // A nonzero setting should not silently turn a quiet track into a mute.
            if (value == 0.0 || scale == 0) return 0
            return (scale * value / 100).toInt().coerceAtLeast(1)
        }
        val cap = level(first)
        val reduced = second?.let { level(it.coerceAtMost(first)) } ?: level(first * 0.6)
        // A duplicate first-stage report can race the slider acknowledgement.
        // Only stage 3 may undo a deeper reduction, even while it is in flight.
        val ceiling = if (stage == 3) baseline else minOf(current, target ?: current)
        val next = minOf(ceiling, if (stage == 2) reduced else cap)
        transition(current, next)
        return true
    }

    private fun transition(current: Int, next: Int) {
        if (target == next) return
        target = next
        // At most ten writes per fade even on Android devices with 100+ volume steps.
        stepSize = ((abs(next - (requested ?: current)) + 9) / 10).coerceAtLeast(1)
    }

    fun end(current: Int, owner: Any): Boolean {
        if (!owns(owner)) return false
        if (!speaking) return false
        speaking = false
        if (!observe(current, owner) || original == null) return false
        transition(current, checkNotNull(original))
        return true
    }

    private fun matches(current: Int) = current == confirmed || current == requested

    // A write can take effect after setStreamVolume returns or throws. Only tolerate
    // the previous level until the new one has actually been observed.
    internal fun observe(current: Int, owner: Any): Boolean {
        if (!owns(owner) || overridden) return false
        if (!matches(current)) {
            overridden = true
            original = null
            requested = null
            target = null
            return false
        }
        if (current == requested) {
            confirmed = current
            requested = null
        }
        return true
    }

    fun step(current: Int, owner: Any): Int? {
        val destination = target ?: return null
        if (!observe(current, owner)) return null
        if (awaitingReadback && --pollsLeft > 0) return null
        if (current == destination) {
            requested = null
            if (!speaking) { original = null; target = null }
            return null
        }
        val next = current + (destination - current).coerceIn(-stepSize, stepSize)
        if (requested == next && retried) {
            // Stop a stalled fade. The last confirmed duck can still be restored at speech end.
            requested = null
            target = null
            if (!speaking) original = null
            return null
        }
        retried = requested == next
        requested = next
        pollsLeft = 4 // Four 50 ms polls per attempt, even if speech stages overlap.
        return next
    }

    /** Stop fading now. Give a write already in flight its remaining readback polls. */
    internal fun waitForCancellation(current: Int, owner: Any): Boolean {
        if (!observe(current, owner)) return false
        speaking = false
        target = null
        return awaitingReadback && pollsLeft-- > 0
    }

    /** If a write never landed, the previous confirmed step is still ours to restore. */
    fun cancel(current: Int, owner: Any, restoreAllowed: Boolean = true): Int? {
        if (!owns(owner)) return null
        val restore = original?.takeIf { restoreAllowed && !overridden && matches(current) && it != current }
        clear()
        return restore
    }

    private fun clear() {
        owner = null
        pauseOnly = false
        speaking = false
        original = null
        confirmed = null
        requested = null
        target = null
        overridden = false
    }
}
